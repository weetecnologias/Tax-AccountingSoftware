package com.taxpilot.gst;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.Money;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.gst.GstData.Tax;
import com.taxpilot.invoicing.Invoice.GstTreatment;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;

/** Annual return: the year's books beside the GSTR-1, GSTR-3B and GSTR-2B figures held in TaxPilot, with differences. */
@Component
public class Gstr9Calculator implements FilingCalculator {

    private final GstData data;
    private final RuleService rules;
    private final JdbcTemplate jdbc;
    private final CommonCredit common;

    public Gstr9Calculator(GstData data, RuleService rules, JdbcTemplate jdbc, CommonCredit common) {
        this.common = common;
        this.data = data;
        this.rules = rules;
        this.jdbc = jdbc;
    }

    @Override
    public boolean supports(String type) {
        return "GSTR9".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return true;
    }

    @Override
    public String calendarPrefix(String type) {
        return "GSTR9";
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        RuleVersion limits = rules.resolve("GST.LIMITS", s.to());
        r.rules().add(limits);
        List<GstData.Line> out = data.lines(s.gstRegistrationId(), s.from(), s.to(), true), in = data.lines(s.gstRegistrationId(), s.from(), s.to(), false);
        Tax b2b = GstData.sum(out.stream().filter(l -> l.gstin() != null && l.rate().signum() > 0 && l.treatment() == GstTreatment.REGULAR)), b2c = GstData.sum(out.stream().filter(l -> l.gstin() == null && l.rate().signum() > 0 && l.treatment() == GstTreatment.REGULAR));
        Tax nil = GstData.sum(out.stream().filter(GstData.Line::nil)), rcm = GstData.sum(in.stream().filter(GstData.Line::reverseCharge));
        Tax expTax = of(out, GstTreatment.EXPORT_WITH_TAX), sezTax = of(out, GstTreatment.SEZ_WITH_TAX), deemed = of(out, GstTreatment.DEEMED_EXPORT), expLut = of(out, GstTreatment.EXPORT_LUT), sezLut = of(out, GstTreatment.SEZ_LUT);
        Tax books = b2b.plus(b2c).plus(nil).plus(expTax).plus(sezTax).plus(deemed).plus(expLut).plus(sezLut);
        r.section("4 and 5. Outward supplies (books)", "Particulars|#Taxable|#IGST|#CGST|#SGST", List.of(row("4A Unregistered customers", b2c), row("4B Registered customers", b2b), row("4C Exports with payment of tax", expTax),
                row("4D SEZ with payment of tax", sezTax), row("4E Deemed exports", deemed),
                row("4G Inward supplies under reverse charge", rcm), row("5A Exports without payment of tax", expLut), row("5B SEZ without payment of tax", sezLut), row("5D-5F Nil rated and exempt", nil), row("5N Turnover (books)", books)), null);
        Tax g1 = returned(s, "GSTR1", "taxable", "igst", "cgst", "sgst", ""), g3 = returned(s, "GSTR3B", "taxable", "igst", "cgst", "sgst", "->'outward'");
        g3 = new Tax(g3.taxable().add(amount(s, "GSTR3B", "->'outward'", "nil")).add(amount(s, "GSTR3B", "->'outward'", "zeroRated")), g3.igst(), g3.cgst(), g3.sgst());
        r.section("Books compared with returns", "Source|#Taxable|#IGST|#CGST|#SGST", List.of(row("Books", books), row("GSTR-1 (approved or filed)", g1), row("GSTR-3B (approved or filed)", g3),
                row("Books less GSTR-1", books.minus(g1)), row("Books less GSTR-3B", books.minus(g3))), null);
        Tax claimed = returned(s, "GSTR3B", null, "igst", "cgst", "sgst", "->'itc'");
        Tax twoB = jdbc.queryForObject("""
                select coalesce(sum(k*taxable),0), coalesce(sum(k*igst),0), coalesce(sum(k*cgst),0), coalesce(sum(k*sgst),0) from (select *, case when doc_type='CREDIT_NOTE' then -1 else 1 end k
                from gst_inward_docs where gst_registration_id=? and period_end between ? and ? and itc_available and not reverse_charge) d""", (rs, i) -> new Tax(rs.getBigDecimal(1).setScale(2), rs.getBigDecimal(2).setScale(2),
                rs.getBigDecimal(3).setScale(2), rs.getBigDecimal(4).setScale(2)), s.gstRegistrationId(), s.from(), s.to());
        r.section("6 and 8. Input tax credit", "Particulars|#IGST|#CGST|#SGST", List.of(itc("6. Credit taken in GSTR-3B (net)", claimed), itc("8A Credit in GSTR-2B", twoB), itc("Difference", claimed.minus(twoB))), null);
        common.yearly(s, rules.resolve(CommonCredit.RULE, s.to()), r);
        List<List<String>> paid = jdbc.query("select reference_no, paid_on, heads::text, total from tax_challans where tax='GST' and gst_registration_id=? and period_end between ? and ? order by paid_on",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2), Money.str(rs.getBigDecimal(4))), s.gstRegistrationId(), s.from(), s.to());
        r.section("9. Tax paid in cash", "Challan|Paid on|#Amount", paid, null);
        Map<String, Tax> hsn = new java.util.TreeMap<>();
        out.forEach(l -> hsn.merge((l.hsn() == null ? "Missing" : l.hsn()) + " @ " + Gstr1Calculator.rate(l.rate()) + "%", l.tax().times(l.sign()), Tax::plus));
        r.section("17. HSN summary of outward supplies", "HSN and rate|#Taxable|#IGST|#CGST|#SGST", hsn.entrySet().stream().map(e -> row(e.getKey(), e.getValue())).toList(), null);
        r.figure("Turnover (books)", books.taxable()).figure("Output tax", books.tax()).figure("Credit taken", claimed.tax());
        if (books.taxable().compareTo(limits.num("gstr9Turnover")) <= 0) r.warnings().add("Turnover of this GSTIN is within Rs. " + limits.text("gstr9Turnover") + ". GSTR-9 may be optional; the limit applies to the PAN's total turnover.");
        if (books.taxable().compareTo(limits.num("gstr9cTurnover")) > 0) r.warnings().add("Turnover is above Rs. " + limits.text("gstr9cTurnover") + ": GSTR-9C (reconciliation statement) is also needed and is not prepared here");
        if (books.minus(g3).tax().signum() != 0) r.warnings().add("Tax in the books differs from GSTR-3B. Check late entries, amendments and missing periods.");
        long periods = jdbc.queryForObject("select count(distinct period_end) from tax_filings where gst_registration_id=? and filing_type='GSTR3B' and status='FILED' and period_end between ? and ?", Long.class, s.gstRegistrationId(), s.from(), s.to());
        r.warnings().add(periods + " GSTR-3B return(s) of this year are recorded as filed");
        return r.with(Map.of("turnover", Money.str(books.taxable())));
    }

    private static Tax of(List<GstData.Line> lines, GstTreatment t) {
        return GstData.sum(lines.stream().filter(l -> l.treatment() == t));
    }

    /** Totals of the latest approved or filed revision of each period. */
    private Tax returned(Scope s, String type, String taxable, String igst, String cgst, String sgst, String path) {
        return new Tax(taxable == null ? Money.ZERO : amount(s, type, path, taxable), amount(s, type, path, igst), amount(s, type, path, cgst), amount(s, type, path, sgst));
    }

    private BigDecimal amount(Scope s, String type, String path, String field) {
        return jdbc.queryForObject("select coalesce(sum((v->>?)::numeric),0)::numeric(19,2) from (select distinct on (period_end) data->'values'" + path
                + " v from tax_filings where gst_registration_id=? and filing_type=? and status in ('APPROVED','FILED') and period_end between ? and ? order by period_end, revision_no desc) x",
                BigDecimal.class, field, s.gstRegistrationId(), type, s.from(), s.to());
    }

    private static List<String> row(String label, Tax t) {
        return List.of(label, Money.str(t.taxable()), Money.str(t.igst()), Money.str(t.cgst()), Money.str(t.sgst()));
    }

    private static List<String> itc(String label, Tax t) {
        return List.of(label, Money.str(t.igst()), Money.str(t.cgst()), Money.str(t.sgst()));
    }
}
