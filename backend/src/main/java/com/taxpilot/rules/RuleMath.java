package com.taxpilot.rules;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import tools.jackson.databind.JsonNode;

/** Deterministic calculations driven only by rule parameters. No rate or date is written in code. */
public final class RuleMath {

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private RuleMath() {
    }

    public record SlabPart(BigDecimal from, BigDecimal to, BigDecimal rate, BigDecimal amount, BigDecimal tax) {
    }

    public static List<SlabPart> slabs(RuleVersion rule, BigDecimal amount) {
        List<SlabPart> out = new ArrayList<>();
        BigDecimal from = BigDecimal.ZERO;
        for (JsonNode s : rule.rows("slabs")) {
            String up = s.path("upTo").asString("");
            BigDecimal to = up.isBlank() ? null : new BigDecimal(up);
            BigDecimal rate = new BigDecimal(s.path("rate").asString());
            BigDecimal top = to == null ? amount : amount.min(to);
            BigDecimal part = top.subtract(from).max(BigDecimal.ZERO);
            out.add(new SlabPart(from, to, rate, part, percent(part, rate)));
            if (to == null) break;
            from = to;
        }
        return out;
    }

    public static BigDecimal slabTax(RuleVersion rule, BigDecimal amount) {
        return slabs(rule, amount).stream().map(SlabPart::tax).reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
    }

    public record Withholding(BigDecimal base, BigDecimal rate, BigDecimal tax, String reason) {
    }

    /**
     * TDS/TCS on one payment.
     *
     * @param yearToDate    earlier payments of this nature to the payee in the year
     * @param priorUntaxed  part of yearToDate on which no tax was deducted because the limit had not been crossed
     */
    public static Withholding withhold(RuleVersion rule, BigDecimal amount, BigDecimal yearToDate, BigDecimal priorUntaxed,
                                       boolean individual, boolean hasPan) {
        return withhold(rule, amount, yearToDate, priorUntaxed, individual, hasPan, individual);
    }

    /** @param person a single human being. {@code individual} also covers a Hindu undivided family, which some limits leave out. */
    public static Withholding withhold(RuleVersion rule, BigDecimal amount, BigDecimal yearToDate, BigDecimal priorUntaxed,
                                       boolean individual, boolean hasPan, boolean person) {
        BigDecimal rate = rule.num(individual ? "rateIndividual" : "rateOther");
        String reason = "Limit crossed";
        if (!hasPan && rule.optNum("noPanRate").isPresent() && rule.num("noPanRate").compareTo(rate) > 0) {
            rate = rule.num("noPanRate");
            reason = "Higher rate: PAN not available";
        }
        var single = rule.optNum("thresholdSingle");
        var year = rule.optNum(person || rule.text("thresholdYearOthers").isBlank() ? "thresholdYear" : "thresholdYearOthers");
        BigDecimal total = yearToDate.add(amount);
        BigDecimal base;
        if (single.isEmpty() && year.isEmpty()) {
            base = amount;
            reason = hasPan ? "No limit for this payment type" : reason;
        } else if (year.isPresent() && total.compareTo(year.get()) > 0) {
            base = "EXCESS".equals(rule.text("basis")) ? amount.min(total.subtract(year.get())) : amount.add(priorUntaxed);
        } else if (single.isPresent() && amount.compareTo(single.get()) > 0) {
            base = amount;
        } else {
            return new Withholding(BigDecimal.ZERO.setScale(2), rate, BigDecimal.ZERO.setScale(2), "Below the limit");
        }
        return new Withholding(base.setScale(2, RoundingMode.HALF_UP), rate, percent(base, rate), reason);
    }

    public static LocalDate dueDate(RuleVersion rule, LocalDate periodEnd) {
        for (JsonNode o : rule.rows("overrides")) {
            if (periodEnd.toString().equals(o.path("periodEnd").asString(""))) return LocalDate.parse(o.path("dueDate").asString());
        }
        boolean march = periodEnd.getMonthValue() == 3;
        int offset = (march ? rule.optNum("marchMonthOffset") : java.util.Optional.<BigDecimal>empty())
                .orElseGet(() -> rule.num("monthOffset")).intValueExact();
        int day = (march ? rule.optNum("marchDay") : java.util.Optional.<BigDecimal>empty())
                .orElseGet(() -> rule.num("day")).intValueExact();
        YearMonth m = YearMonth.from(periodEnd).plusMonths(offset);
        return m.atDay(Math.min(day, m.lengthOfMonth()));
    }

    /** The date whose GST rate applies: two of the three events decide it, so it is the middle date (s.14 CGST Act). */
    public static LocalDate gstRateDate(LocalDate supply, LocalDate invoice, LocalDate payment) {
        if (supply == null && payment == null) return invoice;
        LocalDate[] d = {Objects.requireNonNullElse(supply, invoice), invoice, Objects.requireNonNullElse(payment, LocalDate.MAX)};
        Arrays.sort(d);
        return d[1];
    }

    public static BigDecimal percent(BigDecimal amount, BigDecimal rate) {
        return amount.multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    public record TestResult(int number, String input, String expected, String actual, boolean passed) {
    }

    /** Runs the version's own test cases. A version cannot be approved unless it has tests and all pass. */
    public static List<TestResult> runTests(RuleVersion rule, JsonNode cases) {
        List<TestResult> out = new ArrayList<>();
        int i = 0;
        for (JsonNode c : cases) {
            i++;
            JsonNode in = c.path("input");
            String expected = c.path("expect").asString("");
            String actual;
            try {
                actual = switch (rule.kind()) {
                    case "SLAB_TAX" -> slabTax(rule, dec(in, "amount")).toPlainString();
                    case "RATE_THRESHOLD" -> withhold(rule, dec(in, "amount"), dec(in, "yearToDate"), BigDecimal.ZERO,
                            "INDIVIDUAL".equals(in.path("payee").asString("")), !"no".equals(in.path("pan").asString("yes")))
                            .tax().toPlainString();
                    case "DUE_DATE" -> dueDate(rule, LocalDate.parse(in.path("periodEnd").asString())).toString();
                    case "LIST" -> rule.item(in.path("key").asString(""), in.path("value").asString(""))
                            .map(r -> r.path(c.path("field").asString("")).asString("")).orElse("(no such row)");
                    default -> rule.text(in.path("field").asString(""));
                };
            } catch (RuntimeException e) {
                actual = "Error: " + e.getMessage();
            }
            out.add(new TestResult(i, in.toString(), expected, actual, same(expected, actual)));
        }
        return out;
    }

    private static boolean same(String a, String b) {
        try {
            return new BigDecimal(a).compareTo(new BigDecimal(b)) == 0;
        } catch (NumberFormatException e) {
            return !a.isBlank() && a.equals(b);
        }
    }

    private static BigDecimal dec(JsonNode in, String field) {
        String t = in.path(field).asString("");
        return t.isBlank() ? BigDecimal.ZERO : new BigDecimal(t);
    }
}
