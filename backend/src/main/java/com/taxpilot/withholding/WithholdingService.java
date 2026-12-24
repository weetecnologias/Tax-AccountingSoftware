package com.taxpilot.withholding;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.AccountingDtos.JournalLineRequest;
import com.taxpilot.accounting.AccountingDtos.JournalRequest;
import com.taxpilot.accounting.JournalEntry;
import com.taxpilot.accounting.JournalService;
import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.EntityType;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.gst.GstLedgers;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.work.WorkService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** TDS deducted and TCS collected: calculation from the rules, accounting entry, and the quarterly statement working. */
@Service
public class WithholdingService implements FilingCalculator {

    public record EntryRequest(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "TDS|TCS") String tax, @NotNull UUID partyId, @NotBlank String ruleCode, @NotNull LocalDate eventDate,
                               @NotBlank String amount) {
    }

    public record Preview(String section, String rate, String taxedAmount, String taxAmount, String net, String reason, boolean panAvailable, boolean individual, String paidThisYear,
                          boolean provisional, String ruleName, int ruleVersion) {
    }

    /** One deduction ready to be saved. {@code debit} is the ledger that owes the payee. */
    record NewEntry(String kind, UUID clientId, UUID partyId, UUID employeeId, String payee, RuleVersion rule, boolean individual, boolean pan, LocalDate date, BigDecimal amount, BigDecimal taxed, BigDecimal rate, BigDecimal tax, String note,
                    String debit, Map<String, Object> details) {
    }

    public record DeductorRequest(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "[KMFPTJBQ]") String category, @NotBlank @Size(max = 75) String personName, @NotBlank @Size(max = 20) String designation, String personPan,
                                  @NotBlank @Pattern(regexp = "\\d{10}", message = "Enter 10 digits") String phone, @NotBlank @Email @Size(max = 75) String email) {
    }

    public record Deductor(String category, String personName, String designation, String personPanMasked, String phone, String email) {
    }

    public record Entry(UUID id, String kind, UUID partyId, String party, String pan, String ruleCode, String section, LocalDate eventDate, String amount, String taxedAmount, String rate, String taxAmount,
                        String note, UUID challanId, String challanNo, UUID journalId, String journalStatus) {
    }

    private final JdbcTemplate jdbc;
    private final RuleService rules;
    private final ClientService clients;
    private final JournalService journals;
    private final AuditService audit;
    private final WorkService work;
    private final FieldEncryptor encryptor;
    private final JsonMapper json;

    public WithholdingService(JdbcTemplate jdbc, RuleService rules, ClientService clients, JournalService journals, AuditService audit, WorkService work, FieldEncryptor encryptor, JsonMapper json) {
        this.work = work;
        this.encryptor = encryptor;
        this.json = json;
        this.jdbc = jdbc;
        this.rules = rules;
        this.clients = clients;
        this.journals = journals;
        this.audit = audit;
    }

    private record Calc(RuleVersion rule, RuleMath.Withholding w, BigDecimal amount, BigDecimal ytd, boolean pan, boolean individual, String party) {
    }

    private Calc calculate(EntryRequest r) {
        clients.find(r.clientId());
        if (!r.ruleCode().startsWith(r.tax() + ".") || r.ruleCode().equals("TDS.LATE") || r.ruleCode().equals("TDS.SALARY") || r.ruleCode().startsWith("TDS.NR.")) throw ApiException.field("ruleCode", "Choose the nature of payment");
        BigDecimal amount = Money.parse(r.amount(), "amount");
        if (amount.signum() <= 0) throw ApiException.field("amount", "Enter an amount above zero");
        Map<String, Object> p = jdbc.queryForList("select name, coalesce(pan, substring(gstin from 3 for 10)) pan from parties where id=? and client_id=?", r.partyId(), r.clientId())
                .stream().findFirst().orElseThrow(() -> ApiException.field("partyId", "Customer or vendor not found"));
        String pan = (String) p.get("pan");
        boolean individual = pan != null && (pan.charAt(3) == 'P' || pan.charAt(3) == 'H');
        LocalDate from = fyStart(r.eventDate());
        Map<String, Object> y = jdbc.queryForMap("select coalesce(sum(amount),0) a, coalesce(sum(amount),0)-coalesce(sum(taxed_amount),0) u from withholding_entries where client_id=? and party_id=? and rule_code=? and event_date between ? and ?",
                r.clientId(), r.partyId(), r.ruleCode(), from, from.plusYears(1).minusDays(1));
        RuleVersion rule = rules.resolve(r.ruleCode(), r.eventDate());
        BigDecimal ytd = (BigDecimal) y.get("a");
        return new Calc(rule, RuleMath.withhold(rule, amount, ytd, ((BigDecimal) y.get("u")).max(BigDecimal.ZERO), individual, pan != null, pan != null && pan.charAt(3) == 'P'), amount, ytd, pan != null, individual, (String) p.get("name"));
    }

    @Transactional(readOnly = true)
    public Preview preview(EntryRequest r) {
        Calc c = calculate(r);
        BigDecimal net = r.tax().equals("TDS") ? c.amount.subtract(c.w.tax()) : c.amount.add(c.w.tax());
        return new Preview(c.rule.text("section"), c.w.rate().stripTrailingZeros().toPlainString(), Money.str(c.w.base()), Money.str(c.w.tax()), Money.str(net), c.w.reason(), c.pan, c.individual,
                Money.str(c.ytd), c.rule.provisional(), c.rule.name(), c.rule.versionNo());
    }

    /** Saves the entry even below the limit, because later payments count it towards the yearly total. */
    @Transactional
    public Entry create(EntryRequest r) {
        Calc c = calculate(r);
        return save(new NewEntry("RESIDENT", r.clientId(), r.partyId(), null, c.party, c.rule, c.individual, c.pan, r.eventDate(), c.amount, c.w.base(), c.w.rate(), c.w.tax(), c.w.reason(), r.tax().equals("TDS") ? "2110" : "1130", Map.of()));
    }

    /** Checks the rules are approved, makes the draft journal and stores the entry with every rule version it used. */
    @Transactional
    Entry save(NewEntry e, RuleVersion... alsoUsed) {
        List<RuleVersion> used = new ArrayList<>(List.of(e.rule));
        used.addAll(List.of(alsoUsed));
        used.forEach(rules::requireApproved);
        if (e.date.isAfter(LocalDate.now())) throw ApiException.field("eventDate", "The date cannot be in the future");
        String tax = e.rule.code().substring(0, 3), section = e.rule.text("section");
        UUID id = UUID.randomUUID(), journal = null;
        if (e.tax.signum() > 0) {
            String amount = Money.str(e.tax), text = tax + " " + section + ", " + e.payee;
            UUID payable = GstLedgers.account(jdbc, e.clientId, "2130"), other = GstLedgers.account(jdbc, e.clientId, e.debit);
            List<JournalLineRequest> lines = List.of(e.partyId == null ? new JournalLineRequest(other, amount, null, text) : new JournalLineRequest(other, amount, null, text, e.partyId), new JournalLineRequest(payable, null, amount, text));
            journal = journals.create(new JournalRequest(e.clientId, e.date, JournalEntry.Type.GENERAL, text + " on Rs. " + Money.str(e.taxed), null, lines, null), "wh-" + id).journal().id();
        }
        String note = e.note != null && e.note.length() > 300 ? e.note.substring(0, 300) : e.note;
        jdbc.update("""
                insert into withholding_entries (id, organisation_id, client_id, tax, kind, party_id, employee_id, rule_code, rule_version_id, section, individual, pan_available, event_date, amount, taxed_amount, rate, tax_amount,
                  note, details, journal_id, created_by) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?)""", id, Organisations.current(), e.clientId, tax, e.kind, e.partyId, e.employeeId, e.rule.code(), e.rule.id(),
                section, e.individual, e.pan, e.date, e.amount, e.taxed, e.rate, e.tax, note, json.writeValueAsString(e.details), journal, CurrentUser.require().id());
        rules.recordUse(e.clientId, "WITHHOLDING", id, tax + " " + e.payee, e.date, true, used.toArray(RuleVersion[]::new));
        audit.record("WITHHOLDING_RECORDED", "WITHHOLDING", id, e.clientId, Map.of("tax", tax, "kind", e.kind, "section", section, "amount", Money.str(e.amount), "deducted", Money.str(e.tax)));
        return list(e.clientId, tax, e.date, e.date).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
    }

    @Transactional
    public void delete(UUID id) {
        Map<String, Object> e = jdbc.queryForList("select w.*, j.status js from withholding_entries w left join journal_entries j on j.id=w.journal_id where w.id=? for update of w", id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Entry"));
        if (e.get("challan_id") != null) throw ApiException.conflict("PAID", "This tax is already deposited and cannot be removed");
        if ("POSTED".equals(e.get("js"))) throw ApiException.conflict("POSTED", "Its journal is posted. Reverse the journal instead.");
        if (e.get("journal_id") != null && !"CANCELLED".equals(e.get("js"))) journals.cancel((UUID) e.get("journal_id"));
        jdbc.update("delete from rule_usages where entity_type='WITHHOLDING' and entity_id=?", id);
        jdbc.update("delete from withholding_entries where id=?", id);
        audit.record("WITHHOLDING_DELETED", "WITHHOLDING", id, (UUID) e.get("client_id"), Map.of("amount", e.get("amount").toString()));
    }

    @Transactional(readOnly = true)
    public List<Entry> list(UUID clientId, String tax, LocalDate from, LocalDate to) {
        return jdbc.query("""
                select w.*, coalesce(p.name, m.name) payee, case when m.id is null then coalesce(p.pan, substring(p.gstin from 3 for 10)) else '••••••' || m.pan_last4 end pan, c.reference_no, j.status js from withholding_entries w left join parties p on p.id=w.party_id
                left join employees m on m.id=w.employee_id left join tax_challans c on c.id=w.challan_id left join journal_entries j on j.id=w.journal_id
                where w.client_id=? and w.tax=? and w.event_date between ? and ? order by w.event_date, payee""", (rs, i) -> entry(rs), clientId, tax, from, to);
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        return new Entry(rs.getObject("id", UUID.class), rs.getString("kind"), rs.getObject("party_id", UUID.class), rs.getString("payee"), rs.getString("pan"), rs.getString("rule_code"), rs.getString("section"),
                rs.getObject("event_date", LocalDate.class), Money.str(rs.getBigDecimal("amount")), Money.str(rs.getBigDecimal("taxed_amount")), rs.getBigDecimal("rate").stripTrailingZeros().toPlainString(),
                Money.str(rs.getBigDecimal("tax_amount")), rs.getString("note"), rs.getObject("challan_id", UUID.class), rs.getString("reference_no"), rs.getObject("journal_id", UUID.class), rs.getString("js"));
    }

    /** Shown instead of a full PAN; null when there is none. */
    static String masked(String last4) {
        return last4 == null ? null : "••••••" + last4;
    }

    static LocalDate fyStart(LocalDate d) {
        return LocalDate.of(d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1, 4, 1);
    }

    // ------------------------------------------------------------ quarterly statement

    private static final Map<String, String> KINDS = Map.of("TDS_STATEMENT", "RESIDENT", "TCS_STATEMENT", "RESIDENT", "TDS_SALARY", "SALARY", "TDS_NON_RESIDENT", "NON_RESIDENT");
    private static final Map<String, String> RULE_FOR_FORM = Map.of("TDS_STATEMENT", "TDS.CONTRACTOR", "TCS_STATEMENT", "TCS.SCRAP", "TDS_SALARY", "TDS.SALARY", "TDS_NON_RESIDENT", "TDS.NR.OTHER");
    /** Purchase of property is reported in its own challan-cum-statement, never here. */
    private static final String NOT_HERE = "TDS.PROPERTY";

    @Override
    public boolean supports(String type) {
        return KINDS.containsKey(type);
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    /** The TDS date in the calendar is met when every statement the quarter needs is filed. */
    @Override
    public void onFiled(Scope s, JsonNode values, LocalDate filedOn) {
        String tax = s.type().substring(0, 3);
        long open = jdbc.queryForObject("""
                select count(distinct w.kind) from withholding_entries w where w.client_id=? and w.tax=? and w.event_date between ? and ? and w.tax_amount > 0 and not exists (select 1 from tax_filings f
                  where f.client_id=w.client_id and f.period_end=? and f.status='FILED' and f.filing_type = case when w.tax='TCS' then 'TCS_STATEMENT' when w.kind='SALARY' then 'TDS_SALARY' when w.kind='NON_RESIDENT' then 'TDS_NON_RESIDENT' else 'TDS_STATEMENT' end)""",
                Long.class, s.clientId(), tax, s.from(), s.to(), s.to());
        String reference = jdbc.queryForObject("select reference_no from tax_filings where id=?", String.class, s.filingId());
        if (open == 0) work.completeFiling(s.clientId(), tax + ".STATEMENT", null, s.to(), filedOn, reference);
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        if (s.from().getDayOfMonth() != 1 || s.from().getMonthValue() % 3 != 1 || !s.to().equals(s.from().plusMonths(3).minusDays(1))) throw ApiException.field("periodEnd", "Choose a quarter");
        String tax = s.type().substring(0, 3), kind = KINDS.get(s.type());
        String tan = jdbc.queryForObject("select tan from clients where id=?", String.class, s.clientId());
        if (tan == null) r.blockers().add("Add the client's TAN to the client record");
        RuleVersion late = rules.resolve("TDS.LATE", s.to()), due = rules.resolve("DUE.TDS.PAYMENT", s.to()), stmt = rules.resolve("DUE." + tax + ".STATEMENT", s.to());
        r.rules().addAll(List.of(late, due, stmt));
        record Item(Entry e, LocalDate paidOn, UUID version) {
        }
        List<Item> items = jdbc.query("""
                select w.*, coalesce(p.name, m.name) payee, case when m.id is null then coalesce(p.pan, substring(p.gstin from 3 for 10)) else '••••••' || m.pan_last4 end pan, c.reference_no, c.paid_on, j.status js from withholding_entries w left join parties p on p.id=w.party_id
                left join employees m on m.id=w.employee_id
                left join tax_challans c on c.id=w.challan_id left join journal_entries j on j.id=w.journal_id
                where w.client_id=? and w.tax=? and w.event_date between ? and ? and w.tax_amount > 0 and w.kind=? and w.rule_code <> ? order by w.section, payee, w.event_date""",
                (rs, i) -> new Item(entry(rs), rs.getObject("paid_on", LocalDate.class), rs.getObject("rule_version_id", UUID.class)), s.clientId(), tax, s.from(), s.to(), kind, NOT_HERE);
        BigDecimal amount = Money.ZERO, deducted = Money.ZERO, interest = Money.ZERO;
        List<List<String>> rows = new ArrayList<>();
        Map<String, BigDecimal[]> party = new LinkedHashMap<>();
        for (Item it : items) {
            Entry e = it.e;
            BigDecimal t = new BigDecimal(e.taxAmount());
            amount = amount.add(new BigDecimal(e.amount()));
            deducted = deducted.add(t);
            LocalDate dueOn = RuleMath.dueDate(due, YearMonth.from(e.eventDate()).atEndOfMonth());
            BigDecimal i = Money.ZERO;
            if (it.paidOn != null && it.paidOn.isAfter(dueOn)) { // each month or part of a month from the date of deduction
                long months = ChronoUnit.MONTHS.between(YearMonth.from(e.eventDate()), YearMonth.from(it.paidOn)) + 1;
                i = t.multiply(late.num("latePaymentMonthly")).multiply(BigDecimal.valueOf(months)).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            }
            interest = interest.add(i);
            rows.add(List.of(e.party(), e.pan() == null ? "Not available" : e.pan(), e.section(), e.eventDate().toString(), e.amount(), e.rate(), e.taxAmount(), e.challanNo() == null ? "Not paid" : e.challanNo(), Money.str(i)));
            BigDecimal[] sum = party.computeIfAbsent(e.party() + "|" + (e.pan() == null ? "" : e.pan()), k -> new BigDecimal[]{Money.ZERO, Money.ZERO});
            sum[0] = sum[0].add(new BigDecimal(e.amount()));
            sum[1] = sum[1].add(t);
        }
        long unpaid = items.stream().filter(i -> i.paidOn == null).count(), noPan = items.stream().filter(i -> i.e.pan() == null).count();
        if (unpaid > 0) r.blockers().add(unpaid + " deduction(s) are not linked to a paid challan");
        if (noPan > 0) r.warnings().add(noPan + " deduction(s) have no PAN: the higher rate was used");
        String oldNew = s.to().isBefore(LocalDate.of(2026, 4, 1)) ? Map.of("TDS_STATEMENT", "26Q", "TCS_STATEMENT", "27EQ", "TDS_SALARY", "24Q", "TDS_NON_RESIDENT", "27Q").get(s.type()) : rules.resolve(RULE_FOR_FORM.get(s.type()), s.to()).text("form");
        r.section("Deductions", "Party|PAN|Section|Date|#Amount|#Rate %|#Tax|Challan|#Interest for late payment", rows, "Statement form " + oldNew);
        r.section("Challans", "Challan|BSR code|Paid on|#Total", jdbc.query("""
                select distinct c.reference_no, c.bsr_code, c.paid_on, c.total from tax_challans c join withholding_entries w on w.challan_id=c.id where w.client_id=? and w.tax=? and w.event_date between ? and ? and w.kind=? order by 3""",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2) == null ? "" : rs.getString(2), rs.getString(3), Money.str(rs.getBigDecimal(4))), s.clientId(), tax, s.from(), s.to(), kind), null);
        r.section("Totals per party (compare with the certificates downloaded from TRACES)", "Party|PAN|#Amount|#Tax", party.entrySet().stream()
                .map(e -> List.of(e.getKey().split("\\|", -1)[0], e.getKey().split("\\|", -1)[1], Money.str(e.getValue()[0]), Money.str(e.getValue()[1]))).toList(), null);
        LocalDate dueOn = RuleMath.dueDate(stmt, s.to());
        BigDecimal fee = Money.ZERO;
        if (!s.text("filingDate").isEmpty()) {
            long days = Math.max(0, ChronoUnit.DAYS.between(dueOn, LocalDate.parse(s.text("filingDate"))));
            fee = late.num("lateStatementPerDay").multiply(BigDecimal.valueOf(days)).min(deducted).setScale(2);
        }
        r.figure("Amount paid or credited", amount).figure(tax + " total", deducted).figure("Interest for late payment", interest).figure("Late statement fee", fee);
        boolean file = hasPortalFile(s.type(), s.to());
        r.warnings().add("Due on " + dueOn + ". " + (file ? "After approval, download the text file, check it in the department's File Validation Utility with the challan (.csi) file, and upload the .fvu file it makes. Not yet tried in the utility."
                : s.type().equals("TDS_SALARY") && s.to().getMonthValue() == 3 ? "The layout of the last quarter's salary details is not published, so prepare this statement in the department's own utility from these figures."
                : "Prepare the official file with the department's utility from these figures."));
        for (var x : jdbc.queryForList("select kind, count(*) n from withholding_entries where client_id=? and tax=? and event_date between ? and ? and tax_amount > 0 and kind <> ? group by kind", s.clientId(), tax, s.from(), s.to(), kind)) {
            r.warnings().add(x.get("n") + " deduction(s) on " + Map.of("RESIDENT", "payments to residents", "SALARY", "salaries", "NON_RESIDENT", "payments to non-residents").get(x.get("kind")) + " belong to a separate statement");
        }
        long property = jdbc.queryForObject("select count(*) from withholding_entries where client_id=? and tax=? and event_date between ? and ? and tax_amount > 0 and rule_code=?", Long.class, s.clientId(), tax, s.from(), s.to(), NOT_HERE);
        if (property > 0) r.warnings().add(property + " deduction(s) on property purchases are reported in Form 141, not here");
        return r.with(Map.of("tax", Money.str(deducted), "form", oldNew));
    }

    // ------------------------------------------------------------ official file

    /** Four-digit payment codes of the Form 140 layout. A rule can carry its own in {@code paymentCode}. */
    private static final Map<String, String> CODES = Map.ofEntries(Map.entry("TDS.TECHNICAL", "1026"), Map.entry("TDS.PROFESSIONAL", "1027"), Map.entry("TDS.DIRECTOR", "1028"), Map.entry("TDS.COMMISSION", "1006"), Map.entry("TDS.RENT.BUILDING", "1009"),
            Map.entry("TDS.RENT.PLANT", "1008"), Map.entry("TDS.INTEREST", "1022"), Map.entry("TDS.GOODS", "1031"), Map.entry("TDS.PARTNER", "1067"), Map.entry("TDS.PERQUISITE", "1033"), Map.entry("TDS.DIVIDEND", "1029"));

    /** Layouts for tax years from 2026-27, except salary details of the last quarter and TCS. */
    @Override
    public boolean hasPortalFile(String type, LocalDate to) {
        return KINDS.containsKey(type) && !type.startsWith("TCS") && to.isAfter(LocalDate.of(2026, 4, 1)) && !(type.equals("TDS_SALARY") && to.getMonthValue() == 3);
    }

    @Override
    public String portalFileExtension() {
        return "txt";
    }

    @Override
    public byte[] portalFile(Scope s, JsonNode data) {
        if (!hasPortalFile(s.type(), s.to())) return null;
        if (!CurrentUser.require().has("CLIENT_PII_READ")) throw ApiException.forbidden("NOT_ALLOWED", "This file contains full PANs, which your role cannot see");
        Map<UUID, List<TdsFile.Payee>> byChallan = new LinkedHashMap<>();
        jdbc.query("""
                select w.*, coalesce(p.name, m.name) payee, coalesce(p.pan, substring(p.gstin from 3 for 10)) pan, m.pan_encrypted, v.parameters, n.* from withholding_entries w join tax_rule_versions v on v.id=w.rule_version_id
                left join parties p on p.id=w.party_id left join employees m on m.id=w.employee_id left join non_resident_payees n on n.party_id=w.party_id and w.kind='NON_RESIDENT' join tax_challans c on c.id=w.challan_id
                where w.client_id=? and w.tax='TDS' and w.kind=? and w.rule_code <> ? and w.event_date between ? and ? and w.tax_amount > 0 order by c.paid_on, c.reference_no, w.event_date, payee""", rs -> {
            JsonNode rule = json.readTree(rs.getString("parameters")), d = json.readTree(rs.getString("details"));
            String code = rule.path("paymentCode").asString(""), ruleCode = rs.getString("rule_code"), flag = d.path("flag").asString("");
            if (code.isEmpty()) code = ruleCode.equals("TDS.CONTRACTOR") ? (rs.getBoolean("individual") ? "1023" : "1024") : CODES.get(ruleCode);
            byte[] encrypted = rs.getBytes("pan_encrypted");
            String pan = encrypted == null ? rs.getString("pan") : encryptor.decryptString(encrypted), kind = rs.getString("kind");
            // Deducted at the higher rate for want of a PAN
            if (flag.isEmpty() && !kind.equals("NON_RESIDENT") && !rs.getBoolean("pan_available") && rs.getString("note") != null && rs.getString("note").startsWith("Higher rate")) flag = "C";
            if (flag.equals("C")) pan = null;
            TdsFile.NonResident abroad = !kind.equals("NON_RESIDENT") ? null : new TdsFile.NonResident(rs.getInt("status_code"), rs.getBoolean("old_regime"), rule.path("nature").asString(), rs.getInt("country_code"), d.path("grossUp").asString().equals("Y"),
                    d.path("basis").asString("A"), d.path("form145").asString(""), rs.getString("address"), rs.getString("email"), rs.getString("phone"), rs.getString("foreign_tax_id"));
            byChallan.computeIfAbsent(rs.getObject("challan_id", UUID.class), k -> new ArrayList<>()).add(new TdsFile.Payee(pan, rs.getString("payee"), code, rs.getObject("event_date", LocalDate.class), rs.getBigDecimal("amount"), rs.getBigDecimal("tax_amount"),
                    rs.getBigDecimal("rate"), flag, abroad));
        }, s.clientId(), KINDS.get(s.type()), NOT_HERE, s.from(), s.to());
        List<TdsFile.Challan> challans = new ArrayList<>();
        byChallan.forEach((id, payees) -> {
            Map<String, Object> c = jdbc.queryForMap("select reference_no, bsr_code, paid_on, heads::text h from tax_challans where id=?", id);
            JsonNode h = json.readTree((String) c.get("h"));
            challans.add(new TdsFile.Challan((String) c.get("reference_no"), (String) c.get("bsr_code"), ((java.sql.Date) c.get("paid_on")).toLocalDate(), new BigDecimal(h.path("TAX").asString("0")), new BigDecimal(h.path("INTEREST").asString("0")),
                    new BigDecimal(h.path("LATE_FEE").asString("0")), payees));
        });
        Client c = clients.find(s.clientId());
        Map<String, Object> a = jdbc.queryForList("select line1, line2, city, state_code, pincode from client_addresses where client_id=? order by created_at limit 1", s.clientId()).stream().findFirst().orElse(Map.of());
        Map<String, Object> person = jdbc.queryForList("select * from tds_deductors where client_id=?", s.clientId()).stream().findFirst().orElse(Map.of());
        String gstin = jdbc.queryForList("select gstin from gst_registrations where client_id=? and status='ACTIVE' order by created_at limit 1", String.class, s.clientId()).stream().findFirst().orElse(null);
        TdsFile file = new TdsFile();
        if (c.getEntityType() == EntityType.GOVERNMENT || c.getEntityType() == EntityType.LOCAL_AUTHORITY) file.missing.add("Government deductors are not supported: use the department's own utility");
        String personPan = person.get("pan_encrypted") == null ? null : encryptor.decryptString((byte[]) person.get("pan_encrypted"));
        List<String> address = new ArrayList<>();
        for (String k : new String[]{"line1", "line2", "city"}) if (a.get(k) != null) address.add((String) a.get(k));
        TdsFile.Deductor d = new TdsFile.Deductor(c.getTan(), clients.panOf(c), c.getLegalName() == null || c.getLegalName().isBlank() ? c.getDisplayName() : c.getLegalName(), person.isEmpty() ? category(c.getEntityType()) : (String) person.get("category"), gstin,
                address, (String) a.get("state_code"), (String) a.get("pincode"), c.getEmail(), c.getPhone(), (String) person.get("person_name"), (String) person.get("designation"), personPan, (String) person.get("email"), (String) person.get("phone"));
        byte[] out = file.build(rules.resolve(RULE_FOR_FORM.get(s.type()), s.to()).text("form"), s.from(), s.to(), LocalDate.now(), d, challans, previousToken(s));
        if (!file.missing.isEmpty()) throw ApiException.conflict("FILE_INCOMPLETE", "Add these before downloading the file: " + String.join("; ", file.missing));
        audit.record("TDS_FILE_CREATED", "TAX_FILING", s.filingId(), s.clientId(), Map.of("type", s.type(), "periodEnd", s.to().toString()));
        return out;
    }

    /** The 15-digit token of the last regular statement of the same form, typed by the user or recorded when it was filed here. */
    private String previousToken(Scope s) {
        String typed = s.text("previousToken");
        if (!typed.isEmpty()) {
            if (!typed.matches("\\d{15}")) throw ApiException.conflict("FILE_INCOMPLETE", "The token number of the earlier statement has 15 digits");
            return typed;
        }
        return jdbc.queryForList("select reference_no from tax_filings where client_id=? and filing_type=? and status='FILED' and period_end < ? and period_end > '2026-04-01' order by period_end desc limit 1", String.class, s.clientId(), s.type(), s.to())
                .stream().filter(x -> x != null && x.matches("\\d{15}")).findFirst().orElse(null);
    }

    private static String category(EntityType t) {
        return switch (t) {
            case PRIVATE_LIMITED, PUBLIC_LIMITED, ONE_PERSON_COMPANY -> "K";
            case PARTNERSHIP_FIRM, LLP -> "F";
            case AOP, SOCIETY -> "P";
            case TRUST -> "T";
            case BOI -> "B";
            case ARTIFICIAL_JURIDICAL_PERSON -> "J";
            default -> "Q";
        };
    }

    @Transactional(readOnly = true)
    public Deductor deductor(UUID clientId) {
        Client c = clients.find(clientId);
        return jdbc.query("select * from tds_deductors where client_id=?", (rs, i) -> new Deductor(rs.getString("category"), rs.getString("person_name"), rs.getString("designation"), masked(rs.getString("pan_last4")), rs.getString("phone"), rs.getString("email")), clientId)
                .stream().findFirst().orElse(new Deductor(category(c.getEntityType()), null, null, null, null, null));
    }

    @Transactional
    public Deductor saveDeductor(DeductorRequest r) {
        clients.findOpen(r.clientId());
        String pan = r.personPan() == null ? "" : r.personPan().trim().toUpperCase();
        boolean known = jdbc.queryForObject("select count(*) from tds_deductors where client_id=?", Long.class, r.clientId()) > 0;
        if (pan.isEmpty() ? !known : !pan.matches("[A-Z]{3}P[A-Z][0-9]{4}[A-Z]")) throw ApiException.field("personPan", "Enter a person's PAN, for example ABCPE1234F");
        if (known) {
            jdbc.update("update tds_deductors set category=?, person_name=?, designation=?, phone=?, email=?, updated_at=now() where client_id=?", r.category(), r.personName().trim(), r.designation().trim(), r.phone(), r.email().trim(), r.clientId());
            if (!pan.isEmpty()) jdbc.update("update tds_deductors set pan_encrypted=?, pan_last4=? where client_id=?", encryptor.encryptString(pan), pan.substring(6), r.clientId());
        } else {
            jdbc.update("insert into tds_deductors (client_id, organisation_id, category, person_name, designation, pan_encrypted, pan_last4, phone, email) values (?,?,?,?,?,?,?,?,?)", r.clientId(), Organisations.current(), r.category(), r.personName().trim(),
                    r.designation().trim(), encryptor.encryptString(pan), pan.substring(6), r.phone(), r.email().trim());
        }
        audit.record("TDS_DEDUCTOR_SAVED", "CLIENT", r.clientId(), r.clientId(), Map.of("person", r.personName().trim()));
        return deductor(r.clientId());
    }

    @RestController
    @RequestMapping("/api/v1/withholding")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        private final WithholdingService service;

        public Controller(WithholdingService service) {
            this.service = service;
        }

        @GetMapping
        public List<Entry> list(@RequestParam UUID clientId, @RequestParam String tax, @RequestParam LocalDate from, @RequestParam LocalDate to) {
            return service.list(clientId, tax, from, to);
        }

        @GetMapping("/deductor")
        public Deductor deductor(@RequestParam UUID clientId) {
            return service.deductor(clientId);
        }

        @PutMapping("/deductor")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Deductor saveDeductor(@Valid @RequestBody DeductorRequest r) {
            return service.saveDeductor(r);
        }

        @PostMapping("/preview")
        public Preview preview(@Valid @RequestBody EntryRequest r) {
            return service.preview(r);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Entry create(@Valid @RequestBody EntryRequest r) {
            return service.create(r);
        }

        @DeleteMapping("/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void delete(@PathVariable UUID id) {
            service.delete(id);
        }
    }
}
