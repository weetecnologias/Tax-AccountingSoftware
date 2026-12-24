package com.taxpilot.incometax;

import static com.taxpilot.incometax.TaxEngine.ZERO;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.taxpilot.accounting.Money;

/**
 * Sets losses off in the order of the Act: inside the same head, then against other heads, then losses of earlier years
 * (s.70 to 74 of the 1961 Act; s.108 to 112 of the 2025 Act). Within a step, income at normal rates is used first.
 */
final class LossSetOff {

    enum Head {
        SALARY("Salary"), HOUSE("House property"), BUSINESS("Business"), OTHER("Other sources"), STCG_OTHER("Short-term gains, normal rate"), STCG_EQUITY("Short-term gains, listed shares"),
        LTCG_OTHER("Long-term gains, other"), LTCG_EQUITY("Long-term gains, listed shares");

        final String label;

        Head(String label) {
            this.label = label;
        }
    }

    /** Losses of this year that are not a negative head, and losses of earlier years. */
    record Losses(BigDecimal shortTerm, BigDecimal longTerm, BigDecimal oldHouse, BigDecimal oldBusiness, BigDecimal oldShortTerm, BigDecimal oldLongTerm) {
    }

    private static final Head[] GAINS = {Head.STCG_OTHER, Head.STCG_EQUITY, Head.LTCG_OTHER, Head.LTCG_EQUITY}, LONG = {Head.LTCG_OTHER, Head.LTCG_EQUITY};

    final Map<Head, BigDecimal> income = new LinkedHashMap<>();
    final List<List<String>> steps = new ArrayList<>();
    /** Left for later years, by kind of loss. */
    final Map<String, BigDecimal> carry = new LinkedHashMap<>();
    BigDecimal businessLoss = ZERO, businessUsed = ZERO, houseLapsed = ZERO, salaryDeduction = ZERO;

    LossSetOff(Map<Head, BigDecimal> heads) {
        for (Head h : Head.values()) income.put(h, heads.getOrDefault(h, ZERO));
    }

    /** @param houseLimit house property loss allowed against other heads; zero in the new regime, where the rest lapses */
    LossSetOff run(Losses l, BigDecimal houseLimit) {
        // Long-term losses go first, because short-term losses have more places to go.
        BigDecimal lt = use("Long-term capital loss", l.longTerm, LONG), st = use("Short-term capital loss", l.shortTerm, GAINS);

        BigDecimal house = loss(Head.HOUSE), allowed = house.min(houseLimit);
        BigDecimal houseLeft = house.subtract(allowed).add(use("House property loss", allowed, Head.SALARY, Head.OTHER, Head.BUSINESS, Head.STCG_OTHER, Head.STCG_EQUITY, Head.LTCG_OTHER, Head.LTCG_EQUITY));
        if (houseLimit.signum() == 0) {
            houseLapsed = houseLeft;
            houseLeft = ZERO;
        }
        businessLoss = loss(Head.BUSINESS);
        BigDecimal business = use("Business loss", businessLoss, Head.HOUSE, Head.OTHER, Head.STCG_OTHER, Head.STCG_EQUITY, Head.LTCG_OTHER, Head.LTCG_EQUITY);
        businessUsed = businessLoss.subtract(business);

        keep("House property loss", houseLeft.add(use("Earlier house property loss", l.oldHouse, Head.HOUSE)));
        keep("Business loss", business.add(use("Earlier business loss", l.oldBusiness, Head.BUSINESS)));
        keep("Long-term capital loss", lt.add(use("Earlier long-term capital loss", l.oldLongTerm, LONG)));
        keep("Short-term capital loss", st.add(use("Earlier short-term capital loss", l.oldShortTerm, GAINS)));
        return this;
    }

    BigDecimal get(Head h) {
        return income.get(h);
    }

    private BigDecimal loss(Head h) {
        BigDecimal v = income.get(h);
        if (v.signum() >= 0) return ZERO;
        income.put(h, ZERO);
        return v.negate();
    }

    private void keep(String kind, BigDecimal v) {
        if (v.signum() > 0) carry.put(kind, v);
    }

    /** Returns what is left of the loss. */
    private BigDecimal use(String kind, BigDecimal loss, Head... against) {
        for (Head h : against) {
            BigDecimal x = loss.min(income.get(h).max(ZERO));
            if (x.signum() <= 0) continue;
            income.put(h, income.get(h).subtract(x));
            loss = loss.subtract(x);
            steps.add(List.of(kind, h.label, Money.str(x)));
        }
        return loss;
    }
}
