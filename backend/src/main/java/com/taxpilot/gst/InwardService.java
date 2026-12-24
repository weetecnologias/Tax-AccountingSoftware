package com.taxpilot.gst;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.security.CurrentUser;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** GSTR-2B: import (portal JSON or CSV), matching with the purchase register, IMS decisions and credit eligibility. */
@Service
public class InwardService {

    private static final BigDecimal TOLERANCE = BigDecimal.ONE;
    private static final String CSV_HEADER = "supplier_gstin,supplier_name,doc_type,doc_number,doc_date,taxable,igst,cgst,sgst,cess,reverse_charge,itc_available";

    /** {@code common}: used for taxable and exempt supplies, so rules 42 and 43 apply. */
    public record Credit(String eligibility, String reason, boolean common, boolean capitalGoods, boolean partPrivate, boolean claimed) {
        static Credit of(java.sql.ResultSet rs) throws java.sql.SQLException {
            return new Credit(rs.getString("e"), rs.getString("reason"), rs.getBoolean("common"), rs.getBoolean("capital_goods"), rs.getBoolean("part_private"), rs.getBoolean("claimed"));
        }
    }

    public record InwardDoc(UUID id, LocalDate periodEnd, String supplierGstin, String supplierName, String docType, String docNumber, LocalDate docDate,
                            boolean reverseCharge, boolean itcAvailable, String itcReason, String taxable, String igst, String cgst, String sgst, String cess,
                            String matchStatus, String matchNote, UUID invoiceId, String invoiceNumber, String bookTax, boolean manualMatch, String imsAction, String imsRemark, Credit credit) {
    }

    public record BookOnly(UUID invoiceId, String number, LocalDate date, String supplier, String gstin, String taxable, String tax, Credit credit) {
    }

    public record Reconciliation(LocalDate periodEnd, long matched, long mismatch, long probable, long missingInBooks, long missingIn2b, String taxIn2b, String taxMatched,
                                 List<InwardDoc> docs, List<BookOnly> booksOnly) {
    }

    public record Overdue(UUID invoiceId, String supplier, String number, LocalDate date, long days, String unpaid, String creditToReverse) {
    }

    private record Doc(String gstin, String name, String type, String number, LocalDate date, boolean rcm, boolean itc, String reason, BigDecimal taxable, BigDecimal igst,
                       BigDecimal cgst, BigDecimal sgst, BigDecimal cess) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final AuditService audit;
    private final com.taxpilot.rules.RuleService rules;

    public InwardService(JdbcTemplate jdbc, JsonMapper json, AuditService audit, com.taxpilot.rules.RuleService rules) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.rules = rules;
    }

    // ------------------------------------------------------------ import

    @Transactional
    public Reconciliation importFile(UUID reg, YearMonth period, MultipartFile file) {
        UUID client = clientOf(reg);
        String gstin = jdbc.queryForObject("select gstin from gst_registrations where id = ?", String.class, reg);
        String text;
        try {
            text = new String(file.getBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw ApiException.badRequest("UNREADABLE", "The file could not be read");
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<Doc> docs = text.startsWith("{") ? portalJson(text, gstin, period) : csv(text);
        LocalDate end = period.atEndOfMonth();
        if (jdbc.queryForObject("select count(*) from tax_filings where gst_registration_id=? and filing_type='GSTR3B' and period_start<=? and period_end>=? and status in ('APPROVED','FILED')", Long.class, reg, end, end) > 0) {
            throw ApiException.conflict("PERIOD_FINAL", "GSTR-3B for this period is approved. Reopen it before importing again.");
        }
        // IMS decisions and manual matches survive a re-import of the same document
        jdbc.update("delete from gst_inward_docs where gst_registration_id=? and period_end=? and ims_action='NONE' and not manual_match", reg, end);
        for (Doc d : docs) {
            jdbc.update("""
                    insert into gst_inward_docs (organisation_id, client_id, gst_registration_id, period_end, supplier_gstin, supplier_name, doc_type, doc_number, doc_date,
                      reverse_charge, itc_available, itc_reason, taxable, igst, cgst, sgst, cess) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    on conflict (gst_registration_id, period_end, supplier_gstin, doc_type, doc_number) do update set doc_date=excluded.doc_date, taxable=excluded.taxable,
                      igst=excluded.igst, cgst=excluded.cgst, sgst=excluded.sgst, cess=excluded.cess, itc_available=excluded.itc_available, itc_reason=excluded.itc_reason""",
                    Organisations.current(), client, reg, end, d.gstin, d.name, d.type, d.number, d.date, d.rcm, d.itc, d.reason, d.taxable, d.igst, d.cgst, d.sgst, d.cess);
        }
        match(reg);
        audit.record("GSTR2B_IMPORTED", "GST_REGISTRATION", reg, client, Map.of("period", period.toString(), "documents", docs.size()));
        return reconciliation(reg, period);
    }

    private List<Doc> portalJson(String text, String gstin, YearMonth period) {
        JsonNode data;
        try {
            data = json.readTree(text).path("data");
        } catch (RuntimeException e) {
            throw ApiException.badRequest("BAD_FILE", "This is not a valid JSON file");
        }
        if (!data.path("docdata").isObject()) throw ApiException.badRequest("BAD_FILE", "This is not a GSTR-2B file from the GST portal");
        if (!gstin.equals(data.path("gstin").asString(""))) throw ApiException.badRequest("WRONG_GSTIN", "This file belongs to GSTIN " + data.path("gstin").asString("(none)"));
        String prd = data.path("rtnprd").asString("");
        if (!prd.equals("%02d%d".formatted(period.getMonthValue(), period.getYear()))) throw ApiException.badRequest("WRONG_PERIOD", "This file is for return period " + prd);
        List<Doc> out = new ArrayList<>();
        for (JsonNode s : data.path("docdata").path("b2b")) for (JsonNode i : s.path("inv")) out.add(portalDoc(s, i, "INVOICE", i.path("inum").asString("")));
        for (JsonNode s : data.path("docdata").path("cdnr")) {
            for (JsonNode n : s.path("nt")) out.add(portalDoc(s, n, "D".equals(n.path("typ").asString("C")) ? "DEBIT_NOTE" : "CREDIT_NOTE", n.path("ntnum").asString("")));
        }
        return out;
    }

    private static Doc portalDoc(JsonNode s, JsonNode d, String type, String number) {
        BigDecimal[] t = {Money.ZERO, Money.ZERO, Money.ZERO, Money.ZERO, Money.ZERO};
        String[] f = {"txval", "igst", "cgst", "sgst", "cess"};
        try {
            for (int i = 0; i < 5; i++) {
                if (d.has(f[i])) t[i] = Money.of(new BigDecimal(d.path(f[i]).asString("0")));
                else for (JsonNode item : d.path("items")) t[i] = t[i].add(Money.of(new BigDecimal(item.path(f[i]).asString("0"))));
            }
            String ctin = s.path("ctin").asString("");
            if (ctin.length() != 15 || number.isBlank()) throw new NumberFormatException();
            return new Doc(ctin, s.path("trdnm").asString(null), type, number, Gstr1Calculator.dmy(d.path("dt").asString("")), "Y".equals(d.path("rev").asString("N")),
                    !"N".equals(d.path("itcavl").asString("Y")), d.path("rsn").asString(null), t[0], t[1], t[2], t[3], t[4]);
        } catch (NumberFormatException | DateTimeParseException e) {
            throw ApiException.badRequest("BAD_FILE", "Document " + number + " in the file cannot be read");
        }
    }

    private static List<Doc> csv(String text) {
        String[] rows = text.split("\\R");
        if (!rows[0].replace(" ", "").equalsIgnoreCase(CSV_HEADER)) throw ApiException.badRequest("BAD_FILE", "The first line must be: " + CSV_HEADER);
        List<Doc> out = new ArrayList<>();
        for (int i = 1; i < rows.length; i++) {
            if (rows[i].isBlank()) continue;
            String[] c = rows[i].split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            try {
                for (int k = 0; k < c.length; k++) c[k] = c[k].strip().replaceAll("^\"|\"$", "");
                String type = c[2].toUpperCase().replace(' ', '_');
                if (c.length != 12 || c[0].length() != 15 || c[3].isBlank() || !List.of("INVOICE", "CREDIT_NOTE", "DEBIT_NOTE").contains(type)) throw new IllegalArgumentException();
                BigDecimal[] n = new BigDecimal[5];
                for (int k = 0; k < 5; k++) n[k] = c[5 + k].isBlank() ? Money.ZERO : Money.parse(c[5 + k], "row");
                out.add(new Doc(c[0].toUpperCase(), c[1], type, c[3], LocalDate.parse(c[4]), c[10].equalsIgnoreCase("Y"), !c[11].equalsIgnoreCase("N"), null, n[0], n[1], n[2], n[3], n[4]));
            } catch (RuntimeException e) {
                throw ApiException.badRequest("BAD_ROW", "Line " + (i + 1) + " cannot be read. Use dates like 2026-11-30 and plain amounts.");
            }
        }
        return out;
    }

    // ------------------------------------------------------------ matching

    private record Book(UUID id, String gstin, String type, String number, LocalDate date, BigDecimal taxable, BigDecimal tax) {
    }

    /** Same supplier and same number (ignoring case, zeros and punctuation), then same supplier and same amounts. */
    private void match(UUID reg) {
        jdbc.update("update gst_inward_docs set match_status='MISSING_IN_BOOKS', invoice_id=null, match_note=null where gst_registration_id=? and not manual_match", reg);
        List<Book> books = jdbc.query("""
                select i.id, p.gstin, case when i.invoice_type='PURCHASE' then 'INVOICE' else 'CREDIT_NOTE' end t, coalesce(i.supplier_invoice_number, i.invoice_number) no, i.invoice_date,
                  i.taxable_total, i.igst_total+i.cgst_total+i.sgst_total tax from invoices i join parties p on p.id=i.party_id
                where i.gst_registration_id=? and i.status='POSTED' and i.invoice_type in ('PURCHASE','DEBIT_NOTE') and p.gstin is not null
                  and not exists (select 1 from gst_inward_docs d where d.invoice_id=i.id and d.manual_match)""", (rs, n) -> new Book(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getObject(5, LocalDate.class), rs.getBigDecimal(6), rs.getBigDecimal(7)), reg);
        record Open(UUID id, String gstin, String type, String number, LocalDate date, BigDecimal taxable, BigDecimal tax) {
        }
        List<Open> open = jdbc.query("select id, supplier_gstin, doc_type, doc_number, doc_date, taxable, igst+cgst+sgst from gst_inward_docs where gst_registration_id=? and not manual_match order by period_end, doc_date",
                (rs, n) -> new Open(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, LocalDate.class), rs.getBigDecimal(6), rs.getBigDecimal(7)), reg);
        Map<String, List<Book>> byNumber = new HashMap<>();
        for (Book b : books) byNumber.computeIfAbsent(b.gstin + "|" + b.type + "|" + normal(b.number), k -> new ArrayList<>()).add(b);
        java.util.Set<UUID> used = new java.util.HashSet<>(), done = new java.util.HashSet<>();
        for (Open d : open) {
            Book b = byNumber.getOrDefault(d.gstin + "|" + d.type + "|" + normal(d.number), List.of()).stream().filter(x -> !used.contains(x.id)
                    && com.taxpilot.work.WorkService.fyLabel(x.date).equals(com.taxpilot.work.WorkService.fyLabel(d.date))).findFirst().orElse(null);
            if (b == null) continue;
            BigDecimal diff = b.tax.subtract(d.tax), taxableDiff = b.taxable.subtract(d.taxable);
            boolean same = diff.abs().compareTo(TOLERANCE) <= 0 && taxableDiff.abs().compareTo(TOLERANCE) <= 0;
            String note = same ? (b.date.equals(d.date) ? null : "Dates differ: books " + b.date) : "Books less 2B: taxable " + Money.str(taxableDiff) + ", tax " + Money.str(diff);
            link(d.id, b.id, same ? "MATCHED" : "MISMATCH", note);
            used.add(b.id);
            done.add(d.id);
        }
        for (Open d : open) {
            if (done.contains(d.id)) continue;
            Book b = books.stream().filter(x -> !used.contains(x.id) && x.gstin.equals(d.gstin) && x.type.equals(d.type) && x.tax.subtract(d.tax).abs().compareTo(TOLERANCE) <= 0
                    && x.taxable.subtract(d.taxable).abs().compareTo(TOLERANCE) <= 0).findFirst().orElse(null);
            if (b == null) continue;
            link(d.id, b.id, "PROBABLE", "Same amounts, but the books show number " + b.number + " dated " + b.date + ". Confirm the match.");
            used.add(b.id);
        }
    }

    private void link(UUID doc, UUID invoice, String status, String note) {
        jdbc.update("update gst_inward_docs set invoice_id=?, match_status=?, match_note=? where id=?", invoice, status, note, doc);
    }

    static String normal(String number) {
        return number.toUpperCase().replaceAll("[^A-Z0-9]", "").replaceAll("(?<![0-9])0+(?=[0-9])", "");
    }

    @Transactional
    public Reconciliation reconciliation(UUID reg, YearMonth period) {
        LocalDate end = period.atEndOfMonth();
        clientOf(reg);
        List<InwardDoc> docs = jdbc.query("""
                select d.*, coalesce(i.supplier_invoice_number, i.invoice_number) no, i.igst_total+i.cgst_total+i.sgst_total btax, coalesce(x.eligibility,'ELIGIBLE') e, x.reason, x.common, x.capital_goods, x.part_private,
                  x.claimed_filing_id is not null claimed from gst_inward_docs d left join invoices i on i.id=d.invoice_id left join itc_decisions x on x.invoice_id=i.id
                where d.gst_registration_id=? and d.period_end=? order by d.match_status desc, d.supplier_name, d.doc_date""", (rs, n) -> new InwardDoc(rs.getObject("id", UUID.class), end,
                rs.getString("supplier_gstin"), rs.getString("supplier_name"), rs.getString("doc_type"), rs.getString("doc_number"), rs.getObject("doc_date", LocalDate.class),
                rs.getBoolean("reverse_charge"), rs.getBoolean("itc_available"), rs.getString("itc_reason"), Money.str(rs.getBigDecimal("taxable")), Money.str(rs.getBigDecimal("igst")),
                Money.str(rs.getBigDecimal("cgst")), Money.str(rs.getBigDecimal("sgst")), Money.str(rs.getBigDecimal("cess")), rs.getString("match_status"), rs.getString("match_note"),
                rs.getObject("invoice_id", UUID.class), rs.getString("no"), rs.getBigDecimal("btax") == null ? null : Money.str(rs.getBigDecimal("btax")), rs.getBoolean("manual_match"),
                rs.getString("ims_action"), rs.getString("ims_remark"), rs.getObject("invoice_id") == null ? null : Credit.of(rs)), reg, end);
        List<BookOnly> only = jdbc.query("""
                select i.id, i.supplier_invoice_number, i.invoice_date, p.name, p.gstin, i.taxable_total, i.igst_total+i.cgst_total+i.sgst_total tax, coalesce(x.eligibility,'ELIGIBLE') e, x.reason, x.common, x.capital_goods, x.part_private,
                  x.claimed_filing_id is not null claimed from invoices i join parties p on p.id=i.party_id left join itc_decisions x on x.invoice_id=i.id
                where i.gst_registration_id=? and i.status='POSTED' and i.invoice_type='PURCHASE' and not i.reverse_charge and i.invoice_date <= ? and i.igst_total+i.cgst_total+i.sgst_total > 0
                  and x.claimed_filing_id is null and not exists (select 1 from gst_inward_docs d where d.invoice_id=i.id and d.period_end <= ? and d.match_status in ('MATCHED','MISMATCH'))
                order by i.invoice_date""", (rs, n) -> new BookOnly(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, LocalDate.class), rs.getString(4), rs.getString(5),
                Money.str(rs.getBigDecimal(6)), Money.str(rs.getBigDecimal(7)), Credit.of(rs)), reg, end, end);
        BigDecimal all = Money.ZERO, matched = Money.ZERO;
        for (InwardDoc d : docs) {
            BigDecimal t = new BigDecimal(d.igst()).add(new BigDecimal(d.cgst())).add(new BigDecimal(d.sgst())).multiply(BigDecimal.valueOf(d.docType().equals("CREDIT_NOTE") ? -1 : 1));
            all = all.add(t);
            if (d.matchStatus().equals("MATCHED")) matched = matched.add(t);
        }
        return new Reconciliation(end, count(docs, "MATCHED"), count(docs, "MISMATCH"), count(docs, "PROBABLE"), count(docs, "MISSING_IN_BOOKS"), only.size(), Money.str(all), Money.str(matched), docs, only);
    }

    private static long count(List<InwardDoc> d, String s) {
        return d.stream().filter(x -> x.matchStatus().equals(s)).count();
    }

    @Transactional
    public Reconciliation rematch(UUID reg, YearMonth period) {
        clientOf(reg);
        match(reg);
        return reconciliation(reg, period);
    }

    /** Confirms a probable match, links another purchase invoice, or removes a link (invoiceId null). */
    @Transactional
    public void setMatch(UUID doc, UUID invoiceId) {
        Map<String, Object> d = doc(doc);
        if (invoiceId == null) {
            jdbc.update("update gst_inward_docs set invoice_id=null, manual_match=false, match_status='MISSING_IN_BOOKS', match_note=null where id=?", doc);
        } else {
            List<Map<String, Object>> i = jdbc.queryForList("select i.igst_total+i.cgst_total+i.sgst_total tax from invoices i where i.id=? and i.gst_registration_id=? and i.status='POSTED' and i.invoice_type in ('PURCHASE','DEBIT_NOTE')", invoiceId, d.get("gst_registration_id"));
            if (i.isEmpty()) throw ApiException.field("invoiceId", "Choose a posted purchase invoice of the same GSTIN");
            if (jdbc.queryForObject("select count(*) from gst_inward_docs where invoice_id=? and id<>? and manual_match", Long.class, invoiceId, doc) > 0) {
                throw ApiException.conflict("ALREADY_MATCHED", "This purchase invoice is already matched with another document");
            }
            jdbc.update("update gst_inward_docs set invoice_id=null, match_status='MISSING_IN_BOOKS', match_note=null where invoice_id=? and id<>?", invoiceId, doc);
            BigDecimal diff = ((BigDecimal) i.getFirst().get("tax")).subtract((BigDecimal) d.get("igst")).subtract((BigDecimal) d.get("cgst")).subtract((BigDecimal) d.get("sgst"));
            boolean same = diff.abs().compareTo(TOLERANCE) <= 0;
            jdbc.update("update gst_inward_docs set invoice_id=?, manual_match=true, match_status=?, match_note=? where id=?", invoiceId, same ? "MATCHED" : "MISMATCH",
                    "Matched by hand" + (same ? "" : ". Books less 2B: tax " + Money.str(diff)), doc);
        }
        audit.record("GSTR2B_MATCH_CHANGED", "GST_INWARD_DOC", doc, (UUID) d.get("client_id"), Map.of("document", d.get("doc_number"), "invoiceId", String.valueOf(invoiceId)));
    }

    @Transactional
    public void ims(UUID doc, String action, String remark) {
        Map<String, Object> d = doc(doc);
        if ("REJECT".equals(action) && (remark == null || remark.isBlank())) throw ApiException.field("remark", "Give the reason for rejecting the document");
        jdbc.update("update gst_inward_docs set ims_action=?, ims_remark=? where id=?", action, remark == null || remark.isBlank() ? null : remark.trim(), doc);
        audit.record("IMS_DECISION", "GST_INWARD_DOC", doc, (UUID) d.get("client_id"), Map.of("document", d.get("doc_number"), "action", action));
    }

    private Map<String, Object> doc(UUID id) {
        return jdbc.queryForList("select * from gst_inward_docs where id=?", id).stream().findFirst().orElseThrow(() -> ApiException.notFound("GSTR-2B document"));
    }

    @Transactional
    public void eligibility(UUID invoiceId, String eligibility, String reason, boolean common, boolean capitalGoods, boolean partPrivate) {
        Map<String, Object> i = jdbc.queryForList("select i.client_id, d.claimed_filing_id from invoices i left join itc_decisions d on d.invoice_id=i.id where i.id=? and i.invoice_type='PURCHASE' and i.status='POSTED'", invoiceId)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("Posted purchase invoice"));
        if (i.get("claimed_filing_id") != null) throw ApiException.conflict("ALREADY_CLAIMED", "Credit on this invoice is part of an approved GSTR-3B. Reopen the return, or reverse the credit in a later return.");
        String why = reason == null || reason.isBlank() ? null : reason.trim();
        if (!"ELIGIBLE".equals(eligibility) && why == null) throw ApiException.field("reason", "Give the reason, for example section 17(5) motor vehicle");
        if (common && !"ELIGIBLE".equals(eligibility)) throw ApiException.field("common", "Credit that is not eligible is not shared");
        jdbc.update("""
                insert into itc_decisions (invoice_id, organisation_id, client_id, eligibility, reason, decided_by, common, capital_goods, part_private) values (?,?,?,?,?,?,?,?,?)
                on conflict (invoice_id) do update set eligibility=excluded.eligibility, reason=excluded.reason, decided_by=excluded.decided_by, common=excluded.common,
                  capital_goods=excluded.capital_goods, part_private=excluded.part_private""", invoiceId, Organisations.current(),
                i.get("client_id"), eligibility, why, CurrentUser.require().id(), common, common && capitalGoods, common && partPrivate);
        audit.record("ITC_DECISION", "INVOICE", invoiceId, (UUID) i.get("client_id"), Map.of("eligibility", eligibility, "reason", why == null ? "" : why, "common", common, "capitalGoods", common && capitalGoods));
    }

    /** Rule 37: credit on purchase invoices unpaid for more than the allowed days. Payments are applied to the oldest invoice first. */
    @Transactional(readOnly = true)
    public List<Overdue> unpaid(UUID reg, LocalDate asOf) {
        UUID client = clientOf(reg);
        int limit = rules.resolve("GST.ITC", asOf).integer("supplierPaymentDays");
        return jdbc.query("""
                with bal as (select l.party_id, sum(l.credit - l.debit) due from journal_entry_lines l join journal_entries j on j.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id
                    where j.client_id=? and j.status in ('POSTED','REVERSED') and j.entry_date<=? and a.template_code='IN-STANDARD:2110' and l.party_id is not null group by 1),
                inv as (select i.*, p.name, coalesce(sum(i.grand_total) over (partition by i.party_id order by i.invoice_date desc, i.id desc rows between unbounded preceding and 1 preceding),0) newer
                    from invoices i join parties p on p.id=i.party_id where i.client_id=? and i.invoice_type='PURCHASE' and i.status='POSTED' and i.invoice_date<=? and not i.reverse_charge)
                select i.id, i.name, i.supplier_invoice_number, i.invoice_date, least(i.grand_total, greatest(0, b.due - i.newer)) unpaid, i.grand_total, i.igst_total+i.cgst_total+i.sgst_total tax
                from inv i join bal b on b.party_id=i.party_id where i.gst_registration_id=? and i.invoice_date < ? and least(i.grand_total, greatest(0, b.due - i.newer)) > 0 and i.igst_total+i.cgst_total+i.sgst_total > 0
                order by i.invoice_date""", (rs, n) -> new Overdue(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, LocalDate.class),
                java.time.temporal.ChronoUnit.DAYS.between(rs.getObject(4, LocalDate.class), asOf), Money.str(rs.getBigDecimal(5)),
                Money.str(rs.getBigDecimal(7).multiply(rs.getBigDecimal(5)).divide(rs.getBigDecimal(6), 2, java.math.RoundingMode.HALF_UP))),
                client, asOf, client, asOf, reg, asOf.minusDays(limit));
    }

    /** {@code toCheck}: supplier documents that are not fully matched. */
    public record Progress(boolean clientActive, long sales, long purchases, long notPosted, long supplierDocuments, long toCheck) {
    }

    /** Counts behind the list of GST steps for one period. GSTR-2B of a quarter is stored under its last month. */
    @Transactional(readOnly = true)
    public Progress progress(UUID reg, LocalDate from, LocalDate to) {
        if (to.isBefore(from)) throw ApiException.field("to", "Choose a valid period");
        clientOf(reg);
        return jdbc.queryForObject("""
                select c.status='ACTIVE',
                  (select count(*) from invoices i where i.gst_registration_id=g.id and i.invoice_date between ? and ? and i.status='POSTED' and i.invoice_type in ('SALES','CREDIT_NOTE')),
                  (select count(*) from invoices i where i.gst_registration_id=g.id and i.invoice_date between ? and ? and i.status='POSTED' and i.invoice_type in ('PURCHASE','DEBIT_NOTE')),
                  (select count(*) from invoices i where i.gst_registration_id=g.id and i.invoice_date between ? and ? and i.status in ('DRAFT','PENDING_APPROVAL')),
                  (select count(*) from gst_inward_docs d where d.gst_registration_id=g.id and d.period_end=?),
                  (select count(*) from gst_inward_docs d where d.gst_registration_id=g.id and d.period_end=? and d.match_status<>'MATCHED')
                from gst_registrations g join clients c on c.id=g.client_id where g.id=?""",
                (rs, n) -> new Progress(rs.getBoolean(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6)), from, to, from, to, from, to, to, to, reg);
    }

    private UUID clientOf(UUID reg) {
        return jdbc.queryForList("select client_id from gst_registrations where id=?", UUID.class, reg).stream().findFirst().orElseThrow(() -> ApiException.notFound("GST registration"));
    }

    @RestController
    @RequestMapping("/api/v1/gst")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        public record MatchRequest(UUID invoiceId) {
        }

        public record ImsRequest(@NotBlank @Pattern(regexp = "NONE|ACCEPT|REJECT|PENDING") String action, @Size(max = 300) String remark) {
        }

        public record EligibilityRequest(@NotBlank @Pattern(regexp = "ELIGIBLE|BLOCKED|INELIGIBLE") String eligibility, @Size(max = 300) String reason, Boolean common, Boolean capitalGoods, Boolean partPrivate) {
        }

        private final InwardService service;

        public Controller(InwardService service) {
            this.service = service;
        }

        @GetMapping("/{reg}/reconciliation")
        public Reconciliation get(@PathVariable UUID reg, @RequestParam YearMonth period) {
            return service.reconciliation(reg, period);
        }

        @GetMapping("/{reg}/progress")
        public Progress progress(@PathVariable UUID reg, @RequestParam LocalDate from, @RequestParam LocalDate to) {
            return service.progress(reg, from, to);
        }

        @GetMapping("/{reg}/unpaid-suppliers")
        public List<Overdue> unpaid(@PathVariable UUID reg, @RequestParam LocalDate asOf) {
            return service.unpaid(reg, asOf);
        }

        @PostMapping("/{reg}/gstr2b")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Reconciliation importFile(@PathVariable UUID reg, @RequestParam YearMonth period, @RequestParam MultipartFile file) {
            return service.importFile(reg, period, file);
        }

        @PostMapping("/{reg}/rematch")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Reconciliation rematch(@PathVariable UUID reg, @RequestParam YearMonth period) {
            return service.rematch(reg, period);
        }

        @PutMapping("/inward/{id}/match")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void match(@PathVariable UUID id, @RequestBody MatchRequest r) {
            service.setMatch(id, r.invoiceId());
        }

        @PutMapping("/inward/{id}/ims")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void ims(@PathVariable UUID id, @Valid @RequestBody ImsRequest r) {
            service.ims(id, r.action(), r.remark());
        }

        @PutMapping("/itc/{invoiceId}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void eligibility(@PathVariable UUID invoiceId, @Valid @RequestBody EligibilityRequest r) {
            service.eligibility(invoiceId, r.eligibility(), r.reason(), Boolean.TRUE.equals(r.common()), Boolean.TRUE.equals(r.capitalGoods()), Boolean.TRUE.equals(r.partPrivate()));
        }
    }
}
