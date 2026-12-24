package com.taxpilot.gst;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.Money;
import com.taxpilot.filings.FilingCalculator.Result;
import com.taxpilot.filings.FilingCalculator.Scope;
import com.taxpilot.gst.GstData.Tax;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Credit on purchases used for both taxable and exempt supplies. Rule 42 (inputs and services): D1 = E / F × common credit,
 * plus D2 = 5% where part is for private use. Rule 43 (capital goods): the credit is spread over 60 months and the exempt
 * share of each month is reversed. Zero-rated supplies are never exempt here (s.17(2)).
 */
@Component
class CommonCredit {

    static final String RULE = "GST.COMMON_CREDIT";

    record Share(BigDecimal exempt, BigDecimal turnover) {
        /** E / F held between 0 and 1. */
        BigDecimal of(BigDecimal amount) {
            if (turnover.signum() <= 0) return Money.ZERO;
            BigDecimal e = exempt.max(BigDecimal.ZERO).min(turnover);
            return amount.multiply(e).divide(turnover, 2, RoundingMode.HALF_UP);
        }

        Tax of(Tax t) {
            return new Tax(Money.ZERO, of(t.igst()), of(t.cgst()), of(t.sgst()));
        }
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    CommonCredit(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Reversal for the period, with its working added to the return. Zero when nothing is marked as common. */
    Tax reversal(Scope s, RuleVersion rule, List<UUID> claimed, BigDecimal exempt, BigDecimal turnover, Result r, Map<String, Object> values) {
        Tax inputs = Tax.ZERO, partPrivate = Tax.ZERO;
        for (UUID id : claimed) {
            for (Map<String, Object> d : jdbc.queryForList("""
                    select d.part_private, i.igst_total - coalesce(n.i, 0) i, i.cgst_total - coalesce(n.c, 0) c, i.sgst_total - coalesce(n.s, 0) s
                    from itc_decisions d join invoices i on i.id = d.invoice_id
                    left join lateral (select sum(igst_total) i, sum(cgst_total) c, sum(sgst_total) s from invoices x where x.original_invoice_id = i.id and x.status = 'POSTED' and x.invoice_date <= ?) n on true
                    where d.invoice_id = ? and d.common and not d.capital_goods""", s.to(), id)) {
                Tax t = new Tax(Money.ZERO, (BigDecimal) d.get("i"), (BigDecimal) d.get("c"), (BigDecimal) d.get("s"));
                inputs = inputs.plus(t);
                if ((Boolean) d.get("part_private")) partPrivate = partPrivate.plus(t);
            }
        }
        int life = rule.integer("capitalGoodsMonths");
        Tax capital = jdbc.queryForObject("""
                select coalesce(sum(i.igst_total), 0), coalesce(sum(i.cgst_total), 0), coalesce(sum(i.sgst_total), 0)
                from itc_decisions d join invoices i on i.id = d.invoice_id left join tax_filings f on f.id = d.claimed_filing_id
                where i.gst_registration_id = ? and d.common and d.capital_goods and (i.id = any(?) or f.period_end < ?) and i.invoice_date + make_interval(months => ?) > ?""",
                (rs, n) -> new Tax(Money.ZERO, Money.of(rs.getBigDecimal(1)), Money.of(rs.getBigDecimal(2)), Money.of(rs.getBigDecimal(3))),
                s.gstRegistrationId(), claimed.toArray(UUID[]::new), s.from(), life, s.from());
        if (inputs.tax().signum() == 0 && capital.tax().signum() == 0) return Tax.ZERO;
        r.rules().add(rule);

        Share share = new Share(exempt, turnover);
        if (turnover.signum() <= 0) {
            Share last = last(s);
            r.warnings().add(last == null ? "There is no turnover in this period or an earlier one, so no common credit was reversed. Check Rules 42 and 43."
                    : "There is no turnover in this period, so the exempt share of the last period with turnover was used (Rule 42)");
            if (last != null) share = last;
        }
        if (exempt.signum() < 0) r.warnings().add("Credit notes exceed exempt supplies in this period, so the exempt share was taken as nil");
        int months = (int) Math.max(1, ChronoUnit.MONTHS.between(s.from(), s.to().plusDays(1)));
        Tax monthly = each(capital, v -> v.multiply(BigDecimal.valueOf(months)).divide(BigDecimal.valueOf(life), 2, RoundingMode.HALF_UP));
        Tax d1 = share.of(inputs), d2 = each(partPrivate, v -> v.multiply(rule.num("privateUsePercent")).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)), te = share.of(monthly);
        Tax total = d1.plus(d2).plus(te);
        r.section("Rules 42 and 43: credit shared with exempt supplies", "Particulars|#IGST|#CGST|#SGST", List.of(row("Common credit on inputs and services (C2)", inputs), row("Exempt share (D1)", d1),
                row("Private use, " + rule.text("privateUsePercent") + "% (D2)", d2), row("Common capital goods: credit for this period (1/" + life + " a month)", monthly), row("Exempt share of capital goods (Te)", te), row("To reverse", total)),
                "Exempt supplies Rs. " + Money.str(share.exempt) + " out of turnover Rs. " + Money.str(share.turnover) + ". Zero-rated supplies count as taxable.");
        Map<String, Object> v = new LinkedHashMap<>(Map.of("exempt", Money.str(share.exempt), "turnover", Money.str(share.turnover)));
        v.put("inputs", heads(inputs));
        v.put("d1", heads(d1));
        v.put("d2", heads(d2));
        v.put("total", heads(total));
        values.put("commonCredit", v);
        return total;
    }

    private Share last(Scope s) {
        return jdbc.queryForList("""
                select data->'values'->'turnover' from tax_filings where gst_registration_id = ? and filing_type = 'GSTR3B' and period_end < ? and status in ('APPROVED','FILED')
                  and (data->'values'->'turnover'->>'total')::numeric > 0 order by period_end desc, revision_no desc limit 1""", String.class, s.gstRegistrationId(), s.from())
                .stream().findFirst().map(json::readTree).map(n -> new Share(new BigDecimal(n.path("exempt").asString()), new BigDecimal(n.path("total").asString()))).orElse(null);
    }

    /** Rule 42(2): the exempt share worked out again for the whole year against what was reversed month by month. */
    void yearly(Scope s, RuleVersion rule, Result r) {
        List<JsonNode> months = jdbc.queryForList("""
                select distinct on (period_end) data->'values' from tax_filings where gst_registration_id = ? and filing_type = 'GSTR3B' and status in ('APPROVED','FILED') and period_end between ? and ?
                order by period_end, revision_no desc""", String.class, s.gstRegistrationId(), s.from(), s.to()).stream().map(json::readTree).toList();
        Tax inputs = Tax.ZERO, reversed = Tax.ZERO;
        BigDecimal exempt = Money.ZERO, turnover = Money.ZERO;
        for (JsonNode m : months) {
            inputs = inputs.plus(heads(m.path("commonCredit").path("inputs")));
            reversed = reversed.plus(heads(m.path("commonCredit").path("d1")));
            exempt = exempt.add(new BigDecimal(m.path("turnover").path("exempt").asString("0")));
            turnover = turnover.add(new BigDecimal(m.path("turnover").path("total").asString("0")));
        }
        if (inputs.tax().signum() == 0) return;
        r.rules().add(rule);
        Tax due = new Share(exempt, turnover).of(inputs), diff = due.minus(reversed);
        LocalDate by = LocalDate.of(s.to().getYear(), rule.integer("settleByMonth"), 1);
        r.section("Rule 42: exempt share for the whole year", "Particulars|#IGST|#CGST|#SGST", List.of(row("Common credit of the year (C2)", inputs), row("Exempt share for the year", due), row("Reversed in the monthly returns", reversed),
                row("Difference: more to reverse, or (minus) to claim back", diff)), "Exempt supplies Rs. " + Money.str(exempt) + " out of turnover Rs. " + Money.str(turnover) + ". Enter the difference in GSTR-3B not later than the return for "
                + by.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " " + by.getYear() + ". On a further reversal, interest at " + rule.text("interest") + "% a year runs from 1 April " + s.to().getYear() + ".");
        if (diff.igst().signum() > 0 || diff.cgst().signum() > 0 || diff.sgst().signum() > 0) r.warnings().add("More credit must be reversed for the year under Rule 42. See the yearly working.");
    }

    private static Tax each(Tax t, java.util.function.UnaryOperator<BigDecimal> f) {
        return new Tax(Money.ZERO, f.apply(t.igst()), f.apply(t.cgst()), f.apply(t.sgst()));
    }

    private static Map<String, String> heads(Tax t) {
        return Map.of("igst", Money.str(t.igst()), "cgst", Money.str(t.cgst()), "sgst", Money.str(t.sgst()));
    }

    static Tax heads(JsonNode n) {
        return new Tax(Money.ZERO, new BigDecimal(n.path("igst").asString("0.00")), new BigDecimal(n.path("cgst").asString("0.00")), new BigDecimal(n.path("sgst").asString("0.00")));
    }

    private static List<String> row(String label, Tax t) {
        return List.of(label, Money.str(t.igst()), Money.str(t.cgst()), Money.str(t.sgst()));
    }
}
