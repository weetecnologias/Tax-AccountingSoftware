package com.taxpilot.incometax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;

/** Tax on a total income. Pure arithmetic on rule parameters, so it can be tested without a database. */
final class TaxEngine {

    static final BigDecimal ZERO = new BigDecimal("0.00");

    private TaxEngine() {
    }

    /** Special-rate incomes: listed shares short term, listed shares long term, other long term. */
    record Special(BigDecimal stcgEquity, BigDecimal ltcgEquity, BigDecimal ltcgOther) {
        BigDecimal total() {
            return stcgEquity.add(ltcgEquity).add(ltcgOther);
        }
    }

    record Tax(BigDecimal total, BigDecimal onNormal, BigDecimal onSpecial, BigDecimal rebate, BigDecimal surcharge, BigDecimal surchargeRelief, BigDecimal cess, BigDecimal payable) {
    }

    record IndividualRules(RuleVersion slabs, RuleVersion limits, RuleVersion surcharge, RuleVersion gains, BigDecimal cess, boolean newRegime, boolean rebateAllowed) {
    }

    static Tax individual(IndividualRules r, BigDecimal normal, Special sp) {
        BigDecimal income = normal.add(sp.total());
        BigDecimal[] t = parts(r, normal, sp);
        BigDecimal afterRebate = t[0].add(t[1]).subtract(t[2]);
        BigDecimal[] s = surcharge(income, t, sp, r);
        BigDecimal sur = s[0], relief = ZERO;
        // Marginal relief: tax plus surcharge may not exceed the amount payable at the limit by more than the income above it.
        BigDecimal limit = limitBelow(r.surcharge, income);
        if (limit != null) {
            BigDecimal excess = income.subtract(limit);
            BigDecimal normalAt = normal.subtract(excess).max(ZERO);
            BigDecimal[] at = parts(r, normalAt, sp);
            BigDecimal atLimit = at[0].add(at[1]).subtract(at[2]);
            BigDecimal cap = atLimit.add(surcharge(limit, at, sp, r)[0]).add(excess);
            relief = afterRebate.add(sur).subtract(cap).max(ZERO).min(sur);
        }
        BigDecimal base = afterRebate.add(sur).subtract(relief), cess = RuleMath.percent(base, r.cess);
        return new Tax(income, t[0], t[1], t[2], sur, relief, cess, round10(base.add(cess)));
    }

    /** [tax on normal income, tax on special incomes, rebate] */
    private static BigDecimal[] parts(IndividualRules r, BigDecimal normal, Special sp) {
        BigDecimal exemption = new BigDecimal(r.slabs.rows("slabs").getFirst().path("upTo").asString());
        BigDecimal spare = exemption.subtract(normal).max(ZERO); // unused basic exemption reduces special incomes (residents)
        BigDecimal st = sp.stcgEquity, le = sp.ltcgEquity.subtract(r.gains.num("ltcgEquityExempt")).max(ZERO), lo = sp.ltcgOther;
        BigDecimal u = spare.min(st);
        st = st.subtract(u);
        spare = spare.subtract(u);
        u = spare.min(lo);
        lo = lo.subtract(u);
        spare = spare.subtract(u);
        le = le.subtract(spare.min(le));
        BigDecimal onNormal = RuleMath.slabTax(r.slabs, normal);
        BigDecimal onStcg = RuleMath.percent(st, r.gains.num("stcgEquityRate")), onLtcgOther = RuleMath.percent(lo, r.gains.num("ltcgOtherRate"));
        BigDecimal onSpecial = onStcg.add(RuleMath.percent(le, r.gains.num("ltcgEquityRate"))).add(onLtcgOther);
        BigDecimal income = normal.add(sp.total()), limit = r.limits.num("rebateIncomeLimit"), rebate = ZERO;
        if (r.rebateAllowed) {
            BigDecimal eligible = r.newRegime ? onNormal : onNormal.add(onStcg).add(onLtcgOther); // never against s.112A gains
            if (income.compareTo(limit) <= 0) rebate = eligible.min(r.limits.num("rebateMax"));
            else if ("yes".equals(r.limits.text("rebateMarginalRelief"))) rebate = onNormal.subtract(income.subtract(limit)).max(ZERO);
        }
        return new BigDecimal[]{onNormal, onSpecial, rebate.setScale(2, RoundingMode.HALF_UP)};
    }

    private static BigDecimal[] surcharge(BigDecimal income, BigDecimal[] t, Special sp, IndividualRules r) {
        BigDecimal normalRate = ZERO, specialRate = ZERO;
        // The rates above Rs 2 crore depend on income other than the special-rate gains.
        BigDecimal withoutSpecial = income.subtract(sp.total());
        for (JsonNode row : r.surcharge.rows("items")) {
            BigDecimal above = new BigDecimal(row.path("above").asString()), rate = new BigDecimal(row.path(r.newRegime ? "newRegimeRate" : "rate").asString()), special = new BigDecimal(row.path("specialIncomeRate").asString());
            if (income.compareTo(above) > 0) {
                specialRate = special;
                normalRate = withoutSpecial.compareTo(above) > 0 ? rate : normalRate.max(special);
            }
        }
        BigDecimal normalTax = t[0].subtract(t[2]).max(ZERO);
        return new BigDecimal[]{RuleMath.percent(normalTax, normalRate).add(RuleMath.percent(t[1], specialRate))};
    }

    private static BigDecimal limitBelow(RuleVersion surcharge, BigDecimal income) {
        BigDecimal best = null;
        for (JsonNode row : surcharge.rows("items")) {
            BigDecimal above = new BigDecimal(row.path("above").asString());
            if (income.compareTo(above) > 0) best = above;
        }
        return best;
    }

    record Tier(BigDecimal above, BigDecimal rate) {
    }

    /** Firms and companies: one rate, surcharge by income with marginal relief, or a flat surcharge when a tier starts at zero. */
    static Tax flat(BigDecimal rate, List<Tier> tiers, BigDecimal cessRate, BigDecimal normal, Special sp, RuleVersion gains) {
        BigDecimal income = normal.add(sp.total()), onNormal = RuleMath.percent(normal, rate);
        BigDecimal onSpecial = RuleMath.percent(sp.stcgEquity, gains.num("stcgEquityRate")).add(RuleMath.percent(sp.ltcgEquity.subtract(gains.num("ltcgEquityExempt")).max(ZERO), gains.num("ltcgEquityRate")))
                .add(RuleMath.percent(sp.ltcgOther, gains.num("ltcgOtherRate")));
        BigDecimal base = onNormal.add(onSpecial), sur = ZERO, relief = ZERO, previousRate = ZERO;
        for (Tier t : tiers) {
            if (income.compareTo(t.above) <= 0) break;
            sur = RuleMath.percent(base, t.rate);
            relief = ZERO;
            if (t.above.signum() > 0) {
                BigDecimal excess = income.subtract(t.above), atLimit = base.subtract(RuleMath.percent(excess.min(normal), rate));
                BigDecimal cap = atLimit.add(RuleMath.percent(atLimit, previousRate)).add(excess);
                relief = base.add(sur).subtract(cap).max(ZERO).min(sur);
            }
            previousRate = t.rate;
        }
        BigDecimal net = base.add(sur).subtract(relief), cess = RuleMath.percent(net, cessRate);
        return new Tax(income, onNormal, onSpecial, ZERO, sur, relief, cess, round10(net.add(cess)));
    }

    /** Income and tax are rounded to the nearest ten rupees. */
    static BigDecimal round10(BigDecimal v) {
        return v.divide(BigDecimal.TEN, 0, RoundingMode.HALF_UP).multiply(BigDecimal.TEN).setScale(2);
    }
}
