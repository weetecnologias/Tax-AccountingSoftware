package com.taxpilot.gst;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.Money;
import com.taxpilot.common.validation.IndianStates;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.gst.GstData.Line;
import com.taxpilot.gst.GstData.Tax;
import com.taxpilot.invoicing.Invoice.GstTreatment;
import com.taxpilot.invoicing.InvoiceService;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Outward supplies (GSTR-1): tables 4, 5, 7, 8, 9B, 12 and 13, plus the JSON for the GST offline tool. */
@Component
public class Gstr1Calculator implements FilingCalculator {

    static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    private final GstData data;
    private final RuleService rules;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public Gstr1Calculator(GstData data, RuleService rules, JdbcTemplate jdbc, JsonMapper json) {
        this.data = data;
        this.rules = rules;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public boolean supports(String type) {
        return "GSTR1".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return true;
    }

    @Override
    public String calendarPrefix(String type) {
        return "GSTR1.";
    }

    /** Invoices split into the tables of the return. */
    private record Tables(List<Line> all, List<Line> b2b, List<Line> b2cl, List<Line> b2cs, List<Line> cdnr, List<Line> cdnur, List<Line> nil, List<Line> exports, List<Line> exportNotes) {
    }

    private Tables split(Scope s, RuleVersion limits) {
        List<Line> all = data.lines(s.gstRegistrationId(), s.from(), s.to(), true);
        BigDecimal large = limits.num("b2cLargeInvoice");
        List<Line> b2b = new ArrayList<>(), b2cl = new ArrayList<>(), b2cs = new ArrayList<>(), cdnr = new ArrayList<>(), cdnur = new ArrayList<>(), nil = new ArrayList<>(), exports = new ArrayList<>(), exportNotes = new ArrayList<>();
        for (Line l : all) {
            BigDecimal value = l.note() ? l.originalTotal() : l.invoiceTotal();
            boolean big = l.gstin() == null && l.inter() && value.compareTo(large) > 0;
            if (l.treatment().export()) (l.note() ? exportNotes : exports).add(l);
            else if (l.nil()) nil.add(l);
            else if (l.gstin() != null) (l.note() ? cdnr : b2b).add(l);
            else if (big) (l.note() ? cdnur : b2cl).add(l);
            else b2cs.add(l);
        }
        return new Tables(all, b2b, b2cl, b2cs, cdnr, cdnur, nil, exports, exportNotes);
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        RuleVersion limits = rules.resolve("GST.LIMITS", s.to()), rates = rules.resolve(InvoiceService.GST_RATES, s.to());
        r.rules().add(limits);
        r.rules().add(rates);
        Tables t = split(s, limits);
        Tax total = GstData.sum(t.all.stream());
        r.figure("Taxable value (net of credit notes)", total.taxable()).figure("IGST", total.igst()).figure("CGST", total.cgst())
                .figure("SGST / UTGST", total.sgst()).figure("Total tax", total.tax());
        r.section("4. Supplies to registered customers (B2B)", "GSTIN|Customer|Invoice|Date|Place of supply|#Rate %|#Taxable|#IGST|#CGST|#SGST", docs(t.b2b.stream().filter(l -> l.treatment() == GstTreatment.REGULAR).toList(), true), null);
        r.section("5. Large inter-state supplies to unregistered customers (B2CL)", "Customer|Invoice|Date|Place of supply|#Rate %|#Taxable|#IGST|#CGST|#SGST", docs(t.b2cl, false),
                "Invoices above Rs. " + limits.text("b2cLargeInvoice"));
        if (!t.exports.isEmpty()) r.section("6A. Exports", "Customer|Invoice|Date|Tax|Shipping bill|Port|#Rate %|#Taxable|#IGST", byRate(t.exports).stream().map(l -> List.of(l.party(), l.number(), l.date().format(DMY),
                l.treatment().withoutTax() ? "Without payment" : "With payment", l.shippingBill() == null ? "" : l.shippingBill() + " / " + l.shippingDate().format(DMY), l.port() == null ? "" : l.port(), rate(l.rate()), Money.str(l.tax().taxable()), Money.str(l.tax().igst()))).toList(), null);
        special(r, t.b2b, "6B. Supplies to SEZ units and developers", l -> l.treatment().sez());
        special(r, t.b2b, "6C. Deemed exports", l -> l.treatment() == GstTreatment.DEEMED_EXPORT);
        r.section("7. Other supplies to unregistered customers (B2CS)", "Place of supply|Type|#Rate %|#Taxable|#IGST|#CGST|#SGST", b2cs(t.b2cs).values().stream()
                .map(g -> List.of(state(g.pos), g.inter ? "Inter-state" : "Intra-state", rate(g.rate), Money.str(g.tax.taxable()), Money.str(g.tax.igst()), Money.str(g.tax.cgst()), Money.str(g.tax.sgst()))).toList(),
                "Credit notes to these customers are netted off");
        r.section("8. Nil rated and exempt supplies", "Type|Customers|#Value", nil(t.nil).entrySet().stream()
                .map(e -> List.of(e.getKey().startsWith("INTER") ? "Inter-state" : "Intra-state", e.getKey().endsWith("B2B") ? "Registered" : "Unregistered", Money.str(e.getValue()))).toList(), null);
        r.section("9B. Credit notes to registered customers", "GSTIN|Customer|Note|Date|Original|#Rate %|#Taxable|#IGST|#CGST|#SGST", notes(t.cdnr, true), null);
        r.section("9B. Credit notes against large inter-state supplies", "Customer|Note|Date|Original|#Rate %|#Taxable|#IGST|#CGST|#SGST", notes(t.cdnur, false), null);
        if (!t.exportNotes.isEmpty()) r.section("9B. Credit notes against exports", "Customer|Note|Date|Original|#Rate %|#Taxable|#IGST|#CGST|#SGST", notes(t.exportNotes, false), null);
        List<String> noBill = t.exports.stream().filter(l -> l.shippingBill() == null && l.hsn() != null && !l.hsn().startsWith("99")).map(Line::number).distinct().toList();
        if (!noBill.isEmpty()) r.warnings().add("No shipping bill is recorded for these goods exports: " + String.join(", ", noBill) + ". A refund needs it; it can be added later by amendment.");
        r.section("12. HSN summary", "Customers|HSN / SAC|#Rate %|#Quantity|#Taxable|#IGST|#CGST|#SGST", hsn(t.all).values().stream()
                .map(h -> List.of(h.b2b ? "Registered" : "Unregistered", h.code, rate(h.rate), h.qty.stripTrailingZeros().toPlainString(), Money.str(h.tax.taxable()), Money.str(h.tax.igst()), Money.str(h.tax.cgst()), Money.str(h.tax.sgst()))).toList(), null);
        r.section("13. Documents issued", "Document|From|To|#Count", issued(t.all).stream().map(d -> List.of(d.name, d.from, d.to, String.valueOf(d.count))).toList(), null);

        BigDecimal turnover = jdbc.queryForList("select previous_turnover from client_tax_profiles where client_id = ? and previous_turnover is not null", BigDecimal.class, s.clientId())
                .stream().findFirst().orElse(null);
        if (turnover == null) r.warnings().add("Previous year turnover is not recorded in the client's tax profile, so the HSN length was checked against the lower limit");
        int digits = turnover != null && turnover.compareTo(limits.num("hsnTurnover")) > 0 ? limits.integer("hsnDigitsLarge") : limits.integer("hsnDigitsSmall");
        List<String> bad = t.all.stream().filter(l -> l.hsn() == null || l.hsn().length() < digits).map(Line::number).distinct().toList();
        if (!bad.isEmpty()) r.blockers().add("HSN / SAC with at least " + digits + " digits is missing on: " + bad.stream().limit(10).collect(Collectors.joining(", ")) + (bad.size() > 10 ? " and " + (bad.size() - 10) + " more" : ""));
        long pending = jdbc.queryForObject("select count(*) from invoices where gst_registration_id = ? and invoice_type in ('SALES','CREDIT_NOTE') and status in ('DRAFT','PENDING_APPROVAL') and invoice_date between ? and ?",
                Long.class, s.gstRegistrationId(), s.from(), s.to());
        if (pending > 0) r.warnings().add(pending + " sales document(s) in this period are not posted and are not included");
        if (t.all.isEmpty()) r.warnings().add("There are no outward supplies in this period: this is a nil return");
        return r.with(Map.of("taxable", Money.str(total.taxable()), "igst", Money.str(total.igst()), "cgst", Money.str(total.cgst()), "sgst", Money.str(total.sgst()),
                "nil", Money.str(GstData.sum(t.nil.stream()).taxable())));
    }

    private static void special(Result r, List<Line> lines, String title, java.util.function.Predicate<Line> which) {
        List<Line> l = lines.stream().filter(which).toList();
        if (!l.isEmpty()) r.section(title, "GSTIN|Customer|Invoice|Date|Place of supply|#Rate %|#Taxable|#IGST|#CGST|#SGST", docs(l, true), null);
    }

    private static List<List<String>> docs(List<Line> lines, boolean gstin) {
        return byRate(lines).stream().map(l -> {
            List<String> c = new ArrayList<>();
            if (gstin) c.add(l.gstin());
            c.addAll(List.of(l.party(), l.number(), l.date().format(DMY), state(l.pos()), rate(l.rate()), Money.str(l.tax().taxable()), Money.str(l.tax().igst()), Money.str(l.tax().cgst()), Money.str(l.tax().sgst())));
            return c;
        }).toList();
    }

    private static List<List<String>> notes(List<Line> lines, boolean gstin) {
        return byRate(lines).stream().map(l -> {
            List<String> c = new ArrayList<>();
            if (gstin) c.add(l.gstin());
            c.addAll(List.of(l.party(), l.number(), l.date().format(DMY), l.originalNumber(), rate(l.rate()), Money.str(l.tax().taxable()), Money.str(l.tax().igst()), Money.str(l.tax().cgst()), Money.str(l.tax().sgst())));
            return c;
        }).toList();
    }

    /** One line per invoice and rate, as the return requires. */
    private static List<Line> byRate(List<Line> lines) {
        Map<String, Line> m = new LinkedHashMap<>();
        for (Line l : lines) m.merge(l.invoiceId() + "|" + rate(l.rate()), l, (a, b) -> new Line(a.invoiceId(), a.type(), a.number(), a.date(), a.party(), a.gstin(), a.pos(),
                a.inter(), a.reverseCharge(), a.invoiceTotal(), a.hsn(), a.description(), a.qty().add(b.qty()), a.rate(), a.tax().plus(b.tax()), a.originalNumber(), a.originalDate(), a.originalTotal(), a.treatment(), a.shippingBill(), a.shippingDate(), a.port()));
        return List.copyOf(m.values());
    }

    private record Cs(String pos, boolean inter, BigDecimal rate, Tax tax) {
    }

    private static Map<String, Cs> b2cs(List<Line> lines) {
        Map<String, Cs> m = new TreeMap<>();
        for (Line l : lines) m.merge(l.pos() + "|" + l.inter() + "|" + rate(l.rate()), new Cs(l.pos(), l.inter(), l.rate(), l.tax().times(l.sign())), (a, b) -> new Cs(a.pos, a.inter, a.rate, a.tax.plus(b.tax)));
        return m;
    }

    private static Map<String, BigDecimal> nil(List<Line> lines) {
        Map<String, BigDecimal> m = new TreeMap<>();
        for (Line l : lines) m.merge((l.inter() ? "INTER" : "INTRA") + (l.gstin() != null ? "B2B" : "B2C"), l.tax().times(l.sign()).taxable(), BigDecimal::add);
        return m;
    }

    private record Hsn(boolean b2b, String code, BigDecimal rate, BigDecimal qty, Tax tax, String description) {
    }

    private static Map<String, Hsn> hsn(List<Line> lines) {
        Map<String, Hsn> m = new TreeMap<>();
        for (Line l : lines) {
            String code = l.hsn() == null ? "Missing" : l.hsn();
            boolean b2b = l.gstin() != null;
            m.merge((b2b ? "1" : "2") + code + "|" + rate(l.rate()), new Hsn(b2b, code, l.rate(), l.qty().multiply(BigDecimal.valueOf(l.sign())), l.tax().times(l.sign()), l.description()),
                    (a, b) -> new Hsn(a.b2b, a.code, a.rate, a.qty.add(b.qty), a.tax.plus(b.tax), a.description));
        }
        return m;
    }

    private record Issued(int kind, String name, String from, String to, long count) {
    }

    private static List<Issued> issued(List<Line> lines) {
        List<Issued> out = new ArrayList<>();
        for (String type : List.of("SALES", "CREDIT_NOTE")) {
            Map<String, java.util.TreeSet<String>> series = new TreeMap<>();
            lines.stream().filter(l -> l.type().equals(type)).forEach(l -> series.computeIfAbsent(l.number().replaceAll("[0-9]+$", ""), k -> new java.util.TreeSet<>()).add(l.number()));
            series.values().forEach(n -> out.add(new Issued(type.equals("SALES") ? 1 : 5, type.equals("SALES") ? "Invoices for outward supply" : "Credit notes", n.first(), n.last(), n.size())));
        }
        return out;
    }

    // ------------------------------------------------------------ JSON for the GST offline tool

    @Override
    public boolean hasPortalFile(String type, LocalDate periodEnd) {
        return true;
    }

    @Override
    public byte[] portalFile(Scope s, JsonNode ignored) {
        Tables t = split(s, rules.resolve("GST.LIMITS", s.to()));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("gstin", data.gstin(s.gstRegistrationId()));
        root.put("fp", s.to().format(DateTimeFormatter.ofPattern("MMyyyy")));
        put(root, "b2b", group(t.b2b, Line::gstin).entrySet().stream().map(e -> Map.of("ctin", e.getKey(), "inv", documents(e.getValue(), false))).toList());
        put(root, "b2cl", group(t.b2cl, Line::pos).entrySet().stream().map(e -> Map.of("pos", e.getKey(), "inv", documents(e.getValue(), false))).toList());
        put(root, "exp", group(t.exports, l -> l.treatment().withoutTax() ? "WOPAY" : "WPAY").entrySet().stream().map(e -> Map.of("exp_typ", e.getKey(), "inv", exports(e.getValue()))).toList());
        put(root, "b2cs", b2cs(t.b2cs).values().stream().map(g -> {
            Map<String, Object> m = new LinkedHashMap<>(Map.of("sply_ty", g.inter ? "INTER" : "INTRA", "pos", g.pos, "typ", "OE"));
            m.putAll(amounts(g.rate, g.tax));
            return m;
        }).toList());
        put(root, "cdnr", group(t.cdnr, Line::gstin).entrySet().stream().map(e -> Map.of("ctin", e.getKey(), "nt", documents(e.getValue(), true))).toList());
        List<Map<String, Object>> cdnur = documents(t.cdnur, true);
        cdnur.forEach(n -> n.put("typ", "B2CL"));
        for (var e : group(t.exportNotes, l -> l.treatment().withoutTax() ? "EXPWOP" : "EXPWP").entrySet()) {
            List<Map<String, Object>> notes = documents(e.getValue(), true);
            notes.forEach(n -> {
                n.put("typ", e.getKey());
                n.remove("pos");
            });
            cdnur.addAll(notes);
        }
        put(root, "cdnur", cdnur);
        List<Map<String, Object>> nil = nil(t.nil).entrySet().stream().map(e -> Map.<String, Object>of("sply_ty", (e.getKey().startsWith("INTER") ? "INTR" : "INTRA") + (e.getKey().endsWith("B2B") ? "B2B" : "B2C"),
                "expt_amt", 0, "nil_amt", e.getValue(), "ngsup_amt", 0)).toList();
        if (!nil.isEmpty()) root.put("nil", Map.of("inv", nil));
        Map<String, Object> hsn = new LinkedHashMap<>();
        for (boolean b2b : new boolean[]{true, false}) {
            int n = 0;
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Hsn h : hsn(t.all).values()) {
                if (h.b2b != b2b) continue;
                Map<String, Object> m = new LinkedHashMap<>(Map.of("num", ++n, "hsn_sc", h.code, "uqc", h.code.startsWith("99") ? "NA" : "OTH", "qty", h.code.startsWith("99") ? 0 : h.qty.setScale(2, RoundingMode.HALF_UP)));
                m.putAll(amounts(h.rate, h.tax));
                rows.add(m);
            }
            put(hsn, b2b ? "hsn_b2b" : "hsn_b2c", rows);
        }
        if (!hsn.isEmpty()) root.put("hsn", hsn);
        List<Map<String, Object>> det = issued(t.all).stream().collect(Collectors.groupingBy(Issued::kind, TreeMap::new, Collectors.toList())).entrySet().stream().map(e -> {
            int[] n = {0};
            return Map.<String, Object>of("doc_num", e.getKey(), "docs", e.getValue().stream().map(d -> Map.of("num", ++n[0], "from", d.from, "to", d.to, "totnum", d.count, "cancel", 0, "net_issue", d.count)).toList());
        }).toList();
        if (!det.isEmpty()) root.put("doc_issue", Map.of("doc_det", det));
        return json.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
    }

    private static List<Map<String, Object>> documents(List<Line> lines, boolean note) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<UUID, List<Line>> docs = byRate(lines).stream().collect(Collectors.groupingBy(Line::invoiceId, LinkedHashMap::new, Collectors.toList()));
        for (List<Line> d : docs.values()) {
            Line f = d.getFirst();
            Map<String, Object> m = new LinkedHashMap<>();
            if (note) m.put("ntty", "C");
            m.put(note ? "nt_num" : "inum", f.number());
            m.put(note ? "nt_dt" : "idt", f.date().format(DMY));
            m.put("val", f.invoiceTotal());
            m.put("pos", f.pos());
            if (f.gstin() != null) {
                m.put("rchrg", "N");
                m.put("inv_typ", switch (f.treatment()) {
                    case SEZ_WITH_TAX -> "SEWP";
                    case SEZ_LUT -> "SEWOP";
                    case DEEMED_EXPORT -> "DE";
                    default -> "R";
                });
            }
            int[] n = {0};
            m.put("itms", d.stream().map(l -> Map.of("num", ++n[0], "itm_det", amounts(l.rate(), l.tax()))).toList());
            out.add(m);
        }
        return out;
    }

    /** Export items are not wrapped in item details, unlike all other tables. */
    private static List<Map<String, Object>> exports(List<Line> lines) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (List<Line> d : byRate(lines).stream().collect(Collectors.groupingBy(Line::invoiceId, LinkedHashMap::new, Collectors.toList())).values()) {
            Line f = d.getFirst();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("inum", f.number());
            m.put("idt", f.date().format(DMY));
            m.put("val", f.invoiceTotal());
            if (f.shippingBill() != null) {
                m.put("sbpcode", f.port());
                m.put("sbnum", f.shippingBill());
                m.put("sbdt", f.shippingDate().format(DMY));
            }
            m.put("itms", d.stream().map(l -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("txval", l.tax().taxable());
                x.put("rt", new BigDecimal(rate(l.rate())));
                x.put("iamt", l.tax().igst());
                x.put("csamt", 0);
                return x;
            }).toList());
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> amounts(BigDecimal rate, Tax t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rt", new BigDecimal(rate(rate)));
        m.put("txval", t.taxable());
        if (t.igst().signum() != 0) m.put("iamt", t.igst());
        if (t.cgst().signum() != 0) m.put("camt", t.cgst());
        if (t.sgst().signum() != 0) m.put("samt", t.sgst());
        m.put("csamt", 0);
        return m;
    }

    private static Map<String, List<Line>> group(List<Line> lines, java.util.function.Function<Line, String> by) {
        return lines.stream().collect(Collectors.groupingBy(by, TreeMap::new, Collectors.toList()));
    }

    private static void put(Map<String, Object> m, String k, List<?> v) {
        if (!v.isEmpty()) m.put(k, v);
    }

    static String rate(BigDecimal r) {
        return r.signum() == 0 ? "0" : r.stripTrailingZeros().toPlainString();
    }

    static String state(String code) {
        return code + " " + IndianStates.name(code);
    }

    static LocalDate dmy(String s) {
        return LocalDate.parse(s, DMY);
    }
}
