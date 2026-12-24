package com.taxpilot.imports;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import com.taxpilot.accounting.AccountType;
import com.taxpilot.accounting.AccountingDtos.AccountRequest;
import com.taxpilot.accounting.AccountingDtos.JournalLineRequest;
import com.taxpilot.accounting.AccountingDtos.JournalRequest;
import com.taxpilot.accounting.ChartOfAccountsService;
import com.taxpilot.accounting.JournalEntry;
import com.taxpilot.accounting.JournalService;
import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.crypto.BlindIndex;

/** Reads a Tally XML export (masters and vouchers), shows what it contains, and turns it into ledgers and draft journals. */
@Service
public class TallyImportService {

    /** accountId is the existing ledger that will be used; null means a new ledger is created under the group. */
    public record LedgerPlan(String name, String tallyGroup, AccountType type, String openingBalance, boolean debit, UUID accountId, String accountName) {
    }

    public record Preview(List<LedgerPlan> ledgers, int vouchers, int alreadyImported, LocalDate from, LocalDate to, String openingDifference, List<String> problems, Integer ledgersCreated, Integer journalsCreated) {
    }

    private record Ledger(String name, String group, BigDecimal opening) {
    }

    private record Line(String ledger, BigDecimal debit, BigDecimal credit) {
    }

    private record Voucher(String key, String type, String number, LocalDate date, String narration, List<Line> lines) {
    }

    private record Parsed(Map<String, Ledger> ledgers, List<Voucher> vouchers, List<String> problems) {
    }

    private record Kind(AccountType type, String parent) {
    }

    /** Tally's fixed groups and the matching group in the standard chart. */
    private static final Map<String, Kind> GROUPS = new HashMap<>();

    static {
        put(AccountType.ASSET, "1100", "current assets", "bank accounts", "cash-in-hand", "deposits (asset)", "loans & advances (asset)", "stock-in-hand", "sundry debtors", "misc. expenses (asset)");
        put(AccountType.ASSET, "1200", "fixed assets", "investments");
        put(AccountType.LIABILITY, "2100", "current liabilities", "duties & taxes", "provisions", "sundry creditors", "suspense a/c", "branch / divisions", "bank od a/c", "bank occ a/c");
        put(AccountType.LIABILITY, "2200", "loans (liability)", "secured loans", "unsecured loans");
        put(AccountType.EQUITY, "3000", "capital account", "reserves & surplus", "retained earnings");
        put(AccountType.INCOME, "4100", "sales accounts", "direct incomes", "income (direct)");
        put(AccountType.INCOME, "4200", "indirect incomes", "income (indirect)");
        put(AccountType.EXPENSE, "5100", "purchase accounts", "direct expenses", "expenses (direct)");
        put(AccountType.EXPENSE, "5500", "indirect expenses", "expenses (indirect)");
    }

    private static void put(AccountType type, String parent, String... names) {
        for (String n : names) GROUPS.put(n, new Kind(type, parent));
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final ChartOfAccountsService chart;
    private final JournalService journals;
    private final AuditService audit;

    public TallyImportService(JdbcTemplate jdbc, ClientService clients, ChartOfAccountsService chart, JournalService journals, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.chart = chart;
        this.journals = journals;
        this.audit = audit;
    }

    /** With commit false nothing is written. The import is all or nothing and can be repeated without duplicates. */
    @Transactional
    public Preview run(UUID clientId, LocalDate openingOn, MultipartFile file, boolean commit) {
        clients.findOpen(clientId);
        Parsed p = parse(read(file));
        Map<String, UUID> existing = new HashMap<>();
        Map<UUID, String> names = new HashMap<>();
        jdbc.query("select id, name, code from ledger_accounts where client_id=? and not is_group and active", rs -> {
            existing.put(rs.getString(2).toLowerCase(Locale.ROOT), rs.getObject(1, UUID.class));
            names.put(rs.getObject(1, UUID.class), rs.getString(3) + " " + rs.getString(2));
        }, clientId);
        alias(existing, "cash", "1110", clientId);
        List<String> problems = new ArrayList<>(p.problems);
        List<LedgerPlan> plans = new ArrayList<>();
        BigDecimal opening = Money.ZERO;
        for (Ledger l : p.ledgers.values()) {
            Kind k = GROUPS.get(l.group.toLowerCase(Locale.ROOT));
            UUID id = existing.get(l.name.toLowerCase(Locale.ROOT));
            if (k == null && id == null) problems.add("Ledger \"" + l.name + "\": the group \"" + l.group + "\" is not known");
            opening = opening.add(l.opening);
            plans.add(new LedgerPlan(l.name, l.group, k == null ? null : k.type, Money.str(l.opening.abs()), l.opening.signum() >= 0, id, id == null ? null : names.get(id)));
        }
        for (Voucher v : p.vouchers) {
            for (Line l : v.lines) {
                if (!p.ledgers.containsKey(l.ledger.toLowerCase(Locale.ROOT)) && !existing.containsKey(l.ledger.toLowerCase(Locale.ROOT))) {
                    problems.add(label(v) + ": the ledger \"" + l.ledger + "\" is not in the file. Export masters together with vouchers.");
                }
            }
        }
        List<Voucher> fresh = p.vouchers.stream().filter(v -> jdbc.queryForObject("select count(*) from journal_entries where client_id=? and idempotency_key=?", Long.class, clientId, v.key) == 0).toList();
        if (opening.signum() != 0) problems.add("Opening balances do not agree: difference Rs. " + Money.str(opening.abs()));
        List<LocalDate> dates = p.vouchers.stream().map(Voucher::date).sorted().toList();
        Integer ledgers = null, entries = null;
        if (commit) {
            if (!problems.isEmpty()) throw ApiException.conflict("PROBLEMS", "Correct these first: " + String.join("; ", problems.subList(0, Math.min(3, problems.size()))));
            ledgers = 0;
            entries = 0;
            Map<String, UUID> ids = new HashMap<>(existing);
            for (LedgerPlan l : plans) {
                if (l.accountId != null) continue;
                Kind k = GROUPS.get(l.tallyGroup.toLowerCase(Locale.ROOT));
                UUID parent = jdbc.queryForList("select id from ledger_accounts where client_id=? and code=? and is_group", UUID.class, clientId, k.parent).stream().findFirst().orElse(null);
                ids.put(l.name.toLowerCase(Locale.ROOT), chart.create(new AccountRequest(clientId, nextCode(clientId, k.parent), cut(l.name, 150), k.type, null, parent, false, true, "Imported from Tally: " + cut(l.tallyGroup, 100), null, null)).id());
                ledgers++;
            }
            String openingKey = "tally-opening-" + openingOn;
            if (plans.stream().anyMatch(l -> new BigDecimal(l.openingBalance).signum() != 0) && jdbc.queryForObject("select count(*) from journal_entries where client_id=? and idempotency_key=?", Long.class, clientId, openingKey) == 0) {
                List<JournalLineRequest> lines = plans.stream().filter(l -> new BigDecimal(l.openingBalance).signum() != 0).map(l -> new JournalLineRequest(ids.get(l.name.toLowerCase(Locale.ROOT)), l.debit ? l.openingBalance : null,
                        l.debit ? null : l.openingBalance, "Opening balance")).toList();
                journals.create(new JournalRequest(clientId, openingOn, JournalEntry.Type.OPENING, "Opening balances from Tally", "TALLY-OPENING", lines, null), openingKey);
                entries++;
            }
            for (Voucher v : fresh) {
                journals.create(new JournalRequest(clientId, v.date, JournalEntry.Type.GENERAL, cut(v.type + (v.narration.isEmpty() ? "" : ": " + v.narration), 500), cut("TALLY " + v.number, 50),
                        v.lines.stream().map(l -> new JournalLineRequest(ids.get(l.ledger.toLowerCase(Locale.ROOT)), l.debit == null ? null : Money.str(l.debit), l.credit == null ? null : Money.str(l.credit), null)).toList(), null), v.key);
                entries++;
            }
            audit.record("TALLY_IMPORTED", "CLIENT", clientId, clientId, Map.of("ledgers", ledgers, "journals", entries));
        }
        return new Preview(plans, p.vouchers.size(), p.vouchers.size() - fresh.size(), dates.isEmpty() ? null : dates.getFirst(), dates.isEmpty() ? null : dates.getLast(), Money.str(opening), problems.stream().distinct().limit(100).toList(), ledgers, entries);
    }

    private void alias(Map<String, UUID> existing, String tally, String code, UUID clientId) {
        jdbc.queryForList("select id from ledger_accounts where client_id=? and template_code=? and active", UUID.class, clientId, "IN-STANDARD:" + code).stream().findFirst().ifPresent(id -> existing.putIfAbsent(tally, id));
    }

    private String nextCode(UUID clientId, String parent) {
        for (int i = 1; i < 10000; i++) {
            String code = parent + "-T" + i;
            if (jdbc.queryForObject("select count(*) from ledger_accounts where client_id=? and code=?", Long.class, clientId, code) == 0) return code;
        }
        throw ApiException.conflict("TOO_MANY", "Too many imported ledgers in one group");
    }

    // ------------------------------------------------------------ file

    private static String read(MultipartFile file) {
        try {
            byte[] d = file.getBytes();
            if (d.length == 0 || d.length > 20 * 1024 * 1024) throw ApiException.field("file", "Choose a Tally XML file up to 20 MB");
            boolean utf16 = d.length > 1 && ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xFE || (d[0] & 0xFF) == 0xFE && (d[1] & 0xFF) == 0xFF);
            Charset cs = utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
            // Tally writes control characters that XML does not allow
            return new String(d, cs).replace("\uFEFF", "").replaceAll("&#(x[0-9A-Fa-f]{1,2}|[0-9]{1,2});", " ").replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", " ");
        } catch (IOException e) {
            throw ApiException.field("file", "The file could not be read");
        }
    }

    private static Parsed parse(String xml) {
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setExpandEntityReferences(false);
            var b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            doc = b.parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw ApiException.field("file", "This is not a readable Tally XML export");
        }
        Map<String, String> parents = new HashMap<>();
        for (Element g : elements(doc.getDocumentElement(), "GROUP")) parents.put(g.getAttribute("NAME").trim().toLowerCase(Locale.ROOT), text(g, "PARENT"));
        List<String> problems = new ArrayList<>();
        Map<String, Ledger> ledgers = new LinkedHashMap<>();
        for (Element l : elements(doc.getDocumentElement(), "LEDGER")) {
            String name = l.getAttribute("NAME").trim(), group = text(l, "PARENT");
            if (name.isEmpty() || name.equalsIgnoreCase("Profit & Loss A/c") && amount(text(l, "OPENINGBALANCE")).signum() == 0) continue;
            if (name.equalsIgnoreCase("Profit & Loss A/c")) group = "Reserves & Surplus";
            for (int i = 0; i < 10 && !GROUPS.containsKey(group.toLowerCase(Locale.ROOT)) && parents.containsKey(group.toLowerCase(Locale.ROOT)); i++) group = parents.get(group.toLowerCase(Locale.ROOT));
            ledgers.put(name.toLowerCase(Locale.ROOT), new Ledger(name, group, amount(text(l, "OPENINGBALANCE")).negate())); // Tally: negative is debit
        }
        List<Voucher> vouchers = new ArrayList<>();
        for (Element v : elements(doc.getDocumentElement(), "VOUCHER")) {
            if ("Yes".equalsIgnoreCase(text(v, "ISCANCELLED")) || "Yes".equalsIgnoreCase(text(v, "ISOPTIONAL"))) continue;
            String type = text(v, "VOUCHERTYPENAME").isEmpty() ? v.getAttribute("VCHTYPE") : text(v, "VOUCHERTYPENAME"), number = text(v, "VOUCHERNUMBER"), raw = text(v, "DATE");
            if (type.toLowerCase(Locale.ROOT).contains("order") || type.toLowerCase(Locale.ROOT).contains("note") && type.toLowerCase(Locale.ROOT).contains("delivery") || type.toLowerCase(Locale.ROOT).contains("receipt note")) continue; // no accounting effect
            LocalDate date;
            try {
                date = LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE);
            } catch (DateTimeParseException e) {
                problems.add(type + " " + number + ": unreadable date \"" + raw + "\"");
                continue;
            }
            List<Line> lines = new ArrayList<>();
            BigDecimal sum = Money.ZERO;
            for (String tag : List.of("ALLLEDGERENTRIES.LIST", "LEDGERENTRIES.LIST", "ALLINVENTORYENTRIES.LIST/ACCOUNTINGALLOCATIONS.LIST", "INVENTORYENTRIES.LIST/ACCOUNTINGALLOCATIONS.LIST")) {
                for (Element e : path(v, tag)) {
                    BigDecimal a = amount(text(e, "AMOUNT"));
                    if (a.signum() == 0) continue;
                    sum = sum.add(a);
                    lines.add(new Line(text(e, "LEDGERNAME"), a.signum() < 0 ? a.negate() : null, a.signum() > 0 ? a : null));
                }
            }
            if (lines.isEmpty()) continue;
            if (sum.signum() != 0) problems.add(type + " " + number + " of " + date + ": debit and credit differ by Rs. " + Money.str(sum.abs()));
            String id = text(v, "GUID").isEmpty() ? type + "|" + number + "|" + raw + "|" + lines : text(v, "GUID");
            vouchers.add(new Voucher("tally-" + BlindIndex.sha256Hex(id.getBytes(StandardCharsets.UTF_8)).substring(0, 40), type, number, date, text(v, "NARRATION"), lines));
        }
        if (ledgers.isEmpty() && vouchers.isEmpty()) throw ApiException.field("file", "No ledgers or vouchers were found. Export \"All Masters\" or \"Day Book\" from Tally in XML format.");
        return new Parsed(ledgers, vouchers, problems);
    }

    private static List<Element> elements(Element root, String tag) {
        NodeList n = root.getElementsByTagName(tag);
        List<Element> out = new ArrayList<>(n.getLength());
        for (int i = 0; i < n.getLength(); i++) out.add((Element) n.item(i));
        return out;
    }

    private static List<Element> path(Element from, String path) {
        List<Element> level = List.of(from);
        for (String tag : path.split("/")) level = level.stream().flatMap(e -> children(e, tag).stream()).toList();
        return level;
    }

    private static List<Element> children(Element e, String tag) {
        List<Element> out = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element c && c.getTagName().equals(tag)) out.add(c);
        return out;
    }

    private static String text(Element e, String tag) {
        return children(e, tag).stream().findFirst().map(c -> c.getTextContent().trim()).orElse("");
    }

    private static BigDecimal amount(String raw) {
        if (raw.isEmpty()) return Money.ZERO;
        try {
            return new BigDecimal(raw.replace(",", "").trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw ApiException.field("file", "The amount \"" + cut(raw, 40) + "\" could not be read. Foreign currency vouchers are not supported.");
        }
    }

    private static String label(Voucher v) {
        return v.type + " " + v.number + " of " + v.date;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    @RestController
    @RequestMapping("/api/v1/imports/tally")
    @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
    public static class Controller {

        private final TallyImportService service;

        public Controller(TallyImportService service) {
            this.service = service;
        }

        @PostMapping
        public Preview run(@RequestParam UUID clientId, @RequestParam LocalDate openingOn, @RequestParam(defaultValue = "false") boolean commit, @RequestPart("file") MultipartFile file) {
            return service.run(clientId, openingOn, file, commit);
        }
    }
}
