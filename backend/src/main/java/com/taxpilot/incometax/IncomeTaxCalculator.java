package com.taxpilot.incometax;

import static com.taxpilot.incometax.TaxEngine.ZERO;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.FinancialReportService;
import com.taxpilot.accounting.Money;
import com.taxpilot.assets.AssetService;
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.EntityType;
import com.taxpilot.common.ApiException;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.incometax.LossSetOff.Head;
import com.taxpilot.incometax.TaxEngine.Special;
import com.taxpilot.incometax.TaxEngine.Tax;
import com.taxpilot.incometax.TaxEngine.Tier;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.work.WorkService;

import tools.jackson.databind.json.JsonMapper;

/** Income tax computation for a financial year: heads of income, deductions, both regimes, tax, interest and refund. */
@Component
public class IncomeTaxCalculator implements FilingCalculator {

    private static final Set<EntityType> PEOPLE = Set.of(EntityType.INDIVIDUAL, EntityType.PROPRIETORSHIP, EntityType.HUF, EntityType.AOP, EntityType.BOI);
    private static final Set<EntityType> FIRMS = Set.of(EntityType.PARTNERSHIP_FIRM, EntityType.LLP);
    private static final Set<EntityType> COMPANIES = Set.of(EntityType.PRIVATE_LIMITED, EntityType.PUBLIC_LIMITED, EntityType.ONE_PERSON_COMPANY);

    private final JdbcTemplate jdbc;
    private final RuleService rules;
    private final ClientService clients;
    private final FinancialReportService reports;
    private final AssetService assets;
    private final WorkService work;
    private final JsonMapper json;

    public IncomeTaxCalculator(JdbcTemplate jdbc, RuleService rules, ClientService clients, FinancialReportService reports, AssetService assets, WorkService work, JsonMapper json) {
        this.json = json;
        this.jdbc = jdbc;
        this.rules = rules;
        this.clients = clients;
        this.reports = reports;
        this.assets = assets;
        this.work = work;
    }

    @Override
    public boolean supports(String type) {
        return "INCOME_TAX".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    @Override
    public String calendarPrefix(String type) {
        return "ITR.";
    }

    /** One column of the comparison. {@code payable} is after minimum tax and its credit. */
    private record Column(String name, LossSetOff heads, BigDecimal salary, BigDecimal deductions, Tax tax, Minimum minimum, BigDecimal creditUsed, BigDecimal newCredit, BigDecimal payable) {
        List<BigDecimal> lines() {
            BigDecimal special = special(heads).total(), normal = tax.total().subtract(special), gross = heads.get(Head.SALARY).add(heads.get(Head.HOUSE)).add(heads.get(Head.BUSINESS)).add(heads.get(Head.STCG_OTHER)).add(heads.get(Head.OTHER));
            return List.of(heads.get(Head.SALARY), heads.get(Head.HOUSE), heads.get(Head.BUSINESS), heads.get(Head.STCG_OTHER), heads.get(Head.OTHER), special, gross.add(special), deductions, normal.add(special), tax.onNormal(), tax.onSpecial(),
                    tax.rebate(), tax.surcharge(), tax.surchargeRelief(), tax.cess(), tax.payable(), minimum == null || !minimum.applies ? ZERO : minimum.tax.payable(), creditUsed, payable);
        }
    }

    /** Minimum alternate tax or alternate minimum tax worked out beside the normal tax. */
    private record Minimum(String name, String baseLabel, BigDecimal base, Tax tax, boolean applies, boolean givesCredit, BigDecimal creditLimit) {
    }

    private static Column column(String name, LossSetOff heads, BigDecimal salary, BigDecimal deductions, Tax tax, Minimum m, BigDecimal credit) {
        BigDecimal regular = tax.payable();
        if (m != null && m.applies && m.tax.payable().compareTo(regular) > 0) return new Column(name, heads, salary, deductions, tax, m, ZERO, m.givesCredit ? m.tax.payable().subtract(regular) : ZERO, m.tax.payable());
        BigDecimal used = m == null ? ZERO : credit.min(m.creditLimit.max(ZERO));
        return new Column(name, heads, salary, deductions, tax, m, used, ZERO, regular.subtract(used));
    }

    private static Special special(LossSetOff h) {
        return new Special(h.get(Head.STCG_EQUITY), h.get(Head.LTCG_EQUITY), h.get(Head.LTCG_OTHER));
    }

    @Override
    public Result compute(Scope s) {
        LocalDate end = s.to();
        if (s.from().getMonthValue() != 4 || s.from().getDayOfMonth() != 1 || !end.equals(s.from().plusYears(1).minusDays(1))) throw ApiException.field("periodEnd", "Choose a full financial year");
        Client c = clients.find(s.clientId());
        EntityType type = c.getEntityType();
        WorkService.TaxProfile profile = work.profile(s.clientId());
        Result r = new Result();
        boolean person = PEOPLE.contains(type), individual = type == EntityType.INDIVIDUAL || type == EntityType.PROPRIETORSHIP;
        if (!person && !FIRMS.contains(type) && !COMPANIES.contains(type)) r.blockers().add("Computation for " + type.label() + " is not supported");
        if (s.yes("nonResident")) r.blockers().add("Computation for non-residents is not supported");
        RuleVersion gains = rule(r, "IT.CAPITAL_GAINS", end), cess = rule(r, "IT.CESS", end), late = rule(r, "IT.INTEREST", end), advance = rule(r, "DUE.ADVANCE_TAX", end);

        // business income from the books
        BigDecimal business = ZERO;
        if (!s.text("presumptiveIncome").isEmpty()) {
            business = s.amount("presumptiveIncome");
            r.warnings().add("Presumptive income is used instead of the books. Check the turnover limits.");
            BigDecimal bank = s.amount("turnoverBank"), cash = s.amount("turnoverCash");
            if (bank.add(cash).signum() > 0) {
                RuleVersion p = rule(r, "IT.PRESUMPTIVE", end);
                BigDecimal least = "44ADA".equals(s.text("presumptiveSection")) ? RuleMath.percent(bank.add(cash), p.num("profession")) : RuleMath.percent(bank, p.num("digital")).add(RuleMath.percent(cash, p.num("cash")));
                if (business.compareTo(least) < 0) r.warnings().add("Presumptive income is below the least allowed for this turnover, Rs. " + Money.str(least));
            }
        } else if (profile.businessIncome()) {
            var pl = reports.profitAndLoss(s.clientId(), s.from(), end, null, null);
            BigDecimal net = new BigDecimal(pl.netProfit()), bookDep = jdbc.queryForObject("""
                    select coalesce(sum(l.debit-l.credit),0) from journal_entry_lines l join journal_entries j on j.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id
                    where j.client_id=? and j.status in ('POSTED','REVERSED') and j.entry_type<>'CLOSING' and j.entry_date between ? and ? and a.template_code='IN-STANDARD:5400'""", BigDecimal.class, s.clientId(), s.from(), end);
            BigDecimal taxDep = ZERO, blockGain = ZERO;
            for (var b : assets.blocks(s.clientId(), s.from().getYear(), r.rules()).values()) {
                taxDep = taxDep.add(b.depreciation());
                blockGain = blockGain.add(b.gain());
            }
            BigDecimal disallowed = s.amount("disallowances"), elsewhere = s.amount("incomeOfOtherHeads"), allowed = s.amount("otherAllowances");
            business = net.add(bookDep).add(disallowed).subtract(taxDep).subtract(elsewhere).subtract(allowed);
            r.section("Business income", "Particulars|#Amount", List.of(line("Net profit as per books", net), line("Add: depreciation in the books", bookDep), line("Add: expenses not allowed (43B, 40, 40A and others)", disallowed),
                    line("Less: depreciation under income tax", taxDep), line("Less: income taxed under other heads", elsewhere), line("Less: other amounts allowed", allowed), line("Business income", business)), null);
            if (blockGain.signum() > 0) r.warnings().add("Include Rs. " + Money.str(blockGain) + " short-term gain on depreciable assets under other short-term gains");
            long open = jdbc.queryForObject("select count(*) from journal_entries where client_id=? and status in ('DRAFT','PENDING_APPROVAL','APPROVED') and entry_date between ? and ?", Long.class, s.clientId(), s.from(), end);
            if (open > 0) r.warnings().add(open + " journal(s) of this year are not posted and are not included");
        }
        LossSetOff.Losses losses = new LossSetOff.Losses(s.amount("shortTermLoss"), s.amount("longTermLoss"), s.amount("broughtForwardHouseLoss"), s.amount("broughtForwardBusinessLoss"), s.amount("broughtForwardShortTermLoss"),
                s.amount("broughtForwardLongTermLoss"));
        BigDecimal partC = s.amount("profitDeductions"), addBack = s.amount("amtAddBack"), credit = s.amount("minimumTaxCredit");
        BigDecimal interest = s.amount("savingsInterest").add(s.amount("otherInterest")), other = interest.add(s.amount("dividend")).add(s.amount("otherIncome"));

        List<Column> cols = new ArrayList<>();
        String[] labels = {"Salary after standard deduction", "House property", "Business or profession", "Short-term gains, normal rate", "Other sources", "Gains at special rates", "Gross total income", "Less: deductions", "Total income",
                "Tax at normal rates", "Tax at special rates", "Less: rebate", "Surcharge", "Less: marginal relief", "Health and education cess", "Tax on total income", "Minimum tax, if it applies", "Less: credit for earlier minimum tax", "Tax payable"};
        RuleVersion oldLimits = rules.resolve("IT.OLD.LIMITS", end);
        BigDecimal rent = s.amount("rentReceived").subtract(s.amount("municipalTax")).max(ZERO), loan = s.amount("homeLoanInterest"), houseLimit = oldLimits.num("homeLoanInterest");
        BigDecimal letOut = rent.subtract(RuleMath.percent(rent, new BigDecimal("30")));
        if (person) {
            String age = s.text("age");
            RuleVersion surcharge = rule(r, "IT.SURCHARGE.INDIVIDUAL", end);
            for (boolean fresh : new boolean[]{true, false}) {
                RuleVersion limits = rule(r, fresh ? "IT.NEW.LIMITS" : "IT.OLD.LIMITS", end);
                RuleVersion slabs = rule(r, fresh ? "IT.NEW.SLABS" : !individual ? "IT.OLD.SLABS.GENERAL" : "80".equals(age) ? "IT.OLD.SLABS.SUPER_SENIOR" : "60".equals(age) ? "IT.OLD.SLABS.SENIOR" : "IT.OLD.SLABS.GENERAL", end);
                BigDecimal salary = individual ? s.amount("salary").subtract(fresh ? ZERO : s.amount("exemptAllowances").add(s.amount("professionalTax"))).max(ZERO) : ZERO;
                BigDecimal standard = limits.num("standardDeduction").min(salary);
                salary = salary.subtract(standard);
                // Interest on a self-occupied house counts only in the old regime, up to the limit.
                BigDecimal house = rent.signum() > 0 ? letOut.subtract(loan) : fresh ? ZERO : loan.min(houseLimit).negate();
                LossSetOff h = heads(s, salary, house, business, other).run(losses, fresh ? ZERO : houseLimit);
                BigDecimal gross = h.get(Head.SALARY).add(h.get(Head.HOUSE)).add(h.get(Head.BUSINESS)).add(h.get(Head.STCG_OTHER)).add(h.get(Head.OTHER));
                BigDecimal ded = fresh ? s.amount("employerNps") : oldDeductions(s, limits, "60".equals(age) || "80".equals(age), interest).add(partC.min(h.get(Head.BUSINESS)));
                ded = ded.min(gross);
                BigDecimal normal = TaxEngine.round10(gross.subtract(ded));
                h.salaryDeduction = standard;
                Special sp = special(h);
                Tax t = TaxEngine.individual(new TaxEngine.IndividualRules(slabs, limits, surcharge, gains, cess.num("rate"), fresh, individual), normal, sp);
                Minimum amt = fresh ? null : amt(s, r, t, normal, sp, partC.min(h.get(Head.BUSINESS)), addBack, credit, tiers(surcharge), cess.num("rate"), gains, true);
                cols.add(column(fresh ? "New regime" : "Old regime", h, salary, ded, t, amt, credit));
            }
        } else {
            LossSetOff h = heads(s, ZERO, rent.signum() > 0 ? letOut.subtract(loan) : ZERO, business, other).run(losses, houseLimit);
            Special sp = special(h);
            BigDecimal gross = h.get(Head.HOUSE).add(h.get(Head.BUSINESS)).add(h.get(Head.STCG_OTHER)).add(h.get(Head.OTHER)), profitLinked = partC.min(h.get(Head.BUSINESS)), ded = s.amount("otherDeductions").add(profitLinked).min(gross);
            BigDecimal normal = TaxEngine.round10(gross.subtract(ded));
            if (FIRMS.contains(type) || !COMPANIES.contains(type)) {
                RuleVersion f = rule(r, "IT.FIRM", end);
                List<Tier> tiers = List.of(new Tier(f.num("surchargeAbove"), f.num("surchargeRate")));
                Tax t = TaxEngine.flat(f.num("rate"), tiers, cess.num("rate"), normal, sp, gains);
                cols.add(column("Firm / LLP", h, ZERO, ded, t, amt(s, r, t, normal, sp, profitLinked, addBack, credit, tiers, cess.num("rate"), gains, false), credit));
                r.warnings().add("Partners' interest and salary must be within the limits of the partnership deed and section 40(b).");
            } else {
                RuleVersion f = rule(r, "IT.COMPANY", end);
                BigDecimal turnover = profile.previousTurnover() == null ? null : new BigDecimal(profile.previousTurnover());
                boolean small = turnover != null && turnover.compareTo(f.num("smallTurnoverLimit")) <= 0;
                if (turnover == null) r.warnings().add("Turnover is not recorded in the tax profile, so the higher normal rate is used");
                BigDecimal normalNoDed = TaxEngine.round10(gross);
                Tax a = TaxEngine.flat(f.num("concessionalRate"), List.of(new Tier(ZERO, f.num("concessionalSurcharge"))), cess.num("rate"), normalNoDed, sp, gains);
                RuleVersion mat = rule(r, "IT.MAT", end);
                // No minimum tax here; from tax year 2026-27 a share of the year's tax can be met from old credit.
                Minimum concession = new Minimum("MAT", "", ZERO, a, false, false, RuleMath.percent(a.payable(), mat.num("concessionalCreditPercent")));
                cols.add(column("Concessional regime (115BAA)", h, ZERO, ZERO, a, concession, credit));
                List<Tier> tiers = List.of(new Tier(f.num("surcharge1Above"), f.num("surcharge1Rate")), new Tier(f.num("surcharge2Above"), f.num("surcharge2Rate")));
                Tax b = TaxEngine.flat(f.num(small ? "smallRate" : "normalRate"), tiers, cess.num("rate"), normal, sp, gains);
                BigDecimal net = new BigDecimal(reports.profitAndLoss(s.clientId(), s.from(), end, null, null).netProfit()), book = net.add(s.amount("bookProfitAdditions")).subtract(s.amount("bookProfitReductions"));
                Tax m = TaxEngine.flat(mat.num("rate"), tiers, cess.num("rate"), book.max(ZERO), new Special(ZERO, ZERO, ZERO), gains);
                r.section("Minimum alternate tax: book profit", "Particulars|#Amount", List.of(line("Net profit as per books", net), line("Add: income tax, reserves, provisions and others", s.amount("bookProfitAdditions")),
                        line("Less: exempt income, loss or depreciation brought forward and others", s.amount("bookProfitReductions")), line("Book profit", book), line("Tax at " + mat.text("rate") + "% with surcharge and cess", m.payable())),
                        "Applies only at normal rates. " + (mat.text("newCredit").equals("yes") ? "Tax above the normal amount becomes credit for later years." : "It is a final tax: no credit is carried forward."));
                BigDecimal room = "yes".equals(mat.text("normalCredit")) ? b.payable().subtract(m.payable()) : ZERO;
                cols.add(column("Normal rates", h, ZERO, ded, b, new Minimum("MAT", "Book profit", book, m, true, "yes".equals(mat.text("newCredit")), room), credit));
                if (credit.signum() > 0 && mat.num("concessionalCreditPercent").signum() > 0) r.warnings().add("Old MAT credit is used only in the concessional column, and only if the company first opted for that regime for a year from 1 April 2026. Clear the credit if it opted earlier.");
            }
        }
        Column chosen = cols.stream().filter(x -> x.name.toUpperCase().startsWith(s.text("regime").isEmpty() ? "?" : s.text("regime"))).findFirst()
                .orElseGet(() -> cols.stream().reduce((a, b) -> b.payable.compareTo(a.payable) < 0 ? b : a).orElseThrow());
        LossSetOff set = chosen.heads;
        if (set.businessLoss.signum() > 0) {
            r.warnings().add("Business loss of Rs. " + Money.str(set.businessLoss) + ": Rs. " + Money.str(set.businessUsed) + " is set off against other income of the year except salary, and Rs. " + Money.str(set.businessLoss.subtract(set.businessUsed))
                    + " is left to carry forward.");
        }
        if (set.houseLapsed.signum() > 0) r.warnings().add("House property loss of Rs. " + Money.str(set.houseLapsed) + " cannot be set off or carried forward in the new regime");
        List<List<String>> table = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            List<String> row = new ArrayList<>(List.of(labels[i]));
            for (Column k : cols) row.add(Money.str(k.lines().get(i)));
            table.add(row);
        }
        r.section(cols.size() > 1 ? "Regime comparison" : "Computation", "Particulars" + String.join("", cols.stream().map(k -> "|#" + k.name).toList()), table, "Used for the return: " + chosen.name
                + (cols.size() > 1 && s.text("regime").isEmpty() ? " (lower tax)" : ""));
        if (!set.steps.isEmpty()) r.section("Losses set off", "Loss|Set off against|#Amount", set.steps, "Used in this order. Exempt long-term gains on listed shares are also reduced first by law.");
        Map<String, BigDecimal> carry = new LinkedHashMap<>(set.carry);
        BigDecimal creditLeft = credit.subtract(chosen.creditUsed).add(chosen.newCredit);
        if (creditLeft.signum() > 0) carry.put("Minimum tax credit", creditLeft);
        if (!carry.isEmpty()) r.section("Carried forward to later years", "Item|#Amount", carry.entrySet().stream().map(e -> line(e.getKey(), e.getValue())).toList(),
                "Business and capital losses are carried forward for 8 years and only when the return is filed on time; minimum tax credit for 15 years. Take out any amount that is too old.");
        previousYear(s, r);

        // taxes already paid
        BigDecimal tds = s.text("tdsCredit").isEmpty() ? statementTds(s, r) : s.amount("tdsCredit");
        record Paid(LocalDate on, BigDecimal amount, boolean advance) {
        }
        List<Paid> paid = jdbc.query("select paid_on, coalesce((heads->>'ADVANCE_TAX')::numeric,0), coalesce((heads->>'SELF_ASSESSMENT')::numeric,0) from tax_challans where client_id=? and tax='INCOME_TAX' and period_end=? order by paid_on",
                (rs, i) -> List.of(new Paid(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2), true), new Paid(rs.getObject(1, LocalDate.class), rs.getBigDecimal(3), false)), s.clientId(), end).stream().flatMap(List::stream).filter(p -> p.amount.signum() > 0).toList();
        BigDecimal adv = paid.stream().filter(p -> p.advance && !p.on.isAfter(end)).map(Paid::amount).reduce(ZERO, BigDecimal::add), self = paid.stream().map(Paid::amount).reduce(ZERO, BigDecimal::add).subtract(adv);
        BigDecimal assessed = chosen.payable.subtract(tds).max(ZERO);

        // interest and fee
        BigDecimal i234a = ZERO, i234b = ZERO, i234c = ZERO, fee = ZERO;
        boolean senior = individual && Set.of("60", "80").contains(s.text("age")) && business.signum() == 0;
        String itr = COMPANIES.contains(type) || profile.taxAudit() ? "DUE.ITR.AUDIT" : profile.businessIncome() ? "DUE.ITR.BUSINESS" : "DUE.ITR.GENERAL";
        LocalDate due = RuleMath.dueDate(rule(r, itr, end), end), filing = s.text("filingDate").isEmpty() ? null : LocalDate.parse(s.text("filingDate"));
        if (assessed.compareTo(late.num("advanceTaxMinimum")) >= 0 && !senior) {
            for (var row : advance.rows("items")) {
                int month = Integer.parseInt(row.path("month").asString());
                LocalDate on = LocalDate.of(month < 4 ? end.getYear() : s.from().getYear(), month, Integer.parseInt(row.path("day").asString()));
                BigDecimal done = paid.stream().filter(p -> p.advance && !p.on.isAfter(on)).map(Paid::amount).reduce(ZERO, BigDecimal::add);
                if (done.compareTo(RuleMath.percent(assessed, new BigDecimal(row.path("safePercent").asString()))) < 0) {
                    BigDecimal shortfall = hundreds(RuleMath.percent(assessed, new BigDecimal(row.path("cumulativePercent").asString())).subtract(done));
                    i234c = i234c.add(RuleMath.percent(shortfall, late.num("deferralMonthly").multiply(new BigDecimal(row.path("months").asString()))));
                }
            }
            if (adv.compareTo(RuleMath.percent(assessed, late.num("advanceTaxSafePercent"))) < 0 && filing != null) {
                i234b = RuleMath.percent(hundreds(assessed.subtract(adv)), late.num("advanceTaxShortfallMonthly").multiply(BigDecimal.valueOf(months(end.plusDays(1), filing))));
            }
        }
        if (filing != null && filing.isAfter(due)) {
            i234a = RuleMath.percent(hundreds(assessed.subtract(adv).subtract(self).max(ZERO)), late.num("lateFilingMonthly").multiply(BigDecimal.valueOf(months(due.plusDays(1), filing))));
            fee = chosen.tax.total().compareTo(late.num("lateFeeSmallIncome")) <= 0 ? late.num("lateFeeSmall") : late.num("lateFee");
        } else if (filing == null) r.warnings().add("Enter the planned filing date to compute interest for late payment and late filing");
        BigDecimal charges = i234a.add(i234b).add(i234c).add(fee), balance = chosen.payable.add(charges).subtract(tds).subtract(adv).subtract(self);
        r.section("Tax paid and balance", "Particulars|#Amount", List.of(line("Tax payable", chosen.payable), line("Interest for late filing (234A)", i234a), line("Interest for short advance tax (234B)", i234b),
                line("Interest for deferred instalments (234C)", i234c), line("Late filing fee (234F)", fee), line("Less: TDS and TCS", tds), line("Less: advance tax", adv), line("Less: self-assessment tax", self),
                line(balance.signum() < 0 ? "Refund" : "Balance payable", TaxEngine.round10(balance).abs())), "Due date of the return: " + due + ". Section numbers of the 1961 Act are shown; the 2025 Act applies from 1 April 2026.");

        compareStatements(s, r, interest);
        // ITR-1 and ITR-4 take exempt gains on listed shares, but no other gains and no losses to use or carry forward.
        boolean gainsEntered = Stream.of("stcgEquity", "stcgOther", "ltcgOther", "shortTermLoss", "longTermLoss", "broughtForwardBusinessLoss", "broughtForwardHouseLoss", "broughtForwardShortTermLoss", "broughtForwardLongTermLoss", "minimumTaxCredit",
                "profitDeductions").anyMatch(x -> s.amount(x).signum() > 0);
        String form = form(type, chosen.tax.total(), profile, s, !gainsEntered && carry.isEmpty() && s.amount("ltcgEquity").compareTo(gains.num("ltcgEquityExempt")) <= 0);
        r.figures().add(new Figure("Regime", chosen.name));
        r.figure("Total income", chosen.tax.total()).figure("Tax payable", chosen.payable).figure("Taxes paid", tds.add(adv).add(self)).figure(balance.signum() < 0 ? "Refund" : "Balance payable", TaxEngine.round10(balance).abs());
        r.figures().add(new Figure("Return form", form));
        if (!profile.taxAudit() && profile.businessIncome()) r.warnings().add("The tax profile says no tax audit is needed. Check the turnover limits.");
        r.warnings().add("The department's own utility must be used to create and file the return; TaxPilot prepares the figures");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("regime", chosen.name);
        v.put("totalIncome", Money.str(chosen.tax.total()));
        v.put("tax", Money.str(chosen.payable));
        v.put("balance", Money.str(TaxEngine.round10(balance)));
        v.put("form", form);
        v.put("carryForward", carry.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> Money.str(e.getValue()))));
        if (Set.of("ITR-1", "ITR-4").contains(form)) {
            Map<String, String> d = new LinkedHashMap<>();
            for (Head h : Head.values()) d.put(h.name(), Money.str(set.get(h)));
            d.put("regime", chosen.name.startsWith("Old") ? "OLD" : "NEW");
            Tax t = chosen.tax;
            Object[] pairs = {"standardDeduction", set.salaryDeduction, "deductions", chosen.deductions, "normal", t.onNormal(), "special", t.onSpecial(), "rebate", t.rebate(), "surcharge", t.surcharge().subtract(t.surchargeRelief()), "cess", t.cess(), "payable", chosen.payable,
                    "i234a", i234a, "i234b", i234b, "i234c", i234c, "fee", fee, "tds", tds, "advance", adv, "self", self, "balance", TaxEngine.round10(balance), "total", t.total()};
            for (int i = 0; i < pairs.length; i += 2) d.put((String) pairs[i], Money.str((BigDecimal) pairs[i + 1]));
            d.put("onTime", String.valueOf(filing == null || !filing.isAfter(due)));
            v.put("itr", d);
        }
        return r.with(v);
    }

    private RuleVersion rule(Result r, String code, LocalDate on) {
        RuleVersion v = rules.resolve(code, on);
        r.rules().add(v);
        return v;
    }

    private static LossSetOff heads(Scope s, BigDecimal salary, BigDecimal house, BigDecimal business, BigDecimal other) {
        return new LossSetOff(Map.of(Head.SALARY, salary, Head.HOUSE, house, Head.BUSINESS, business, Head.OTHER, other, Head.STCG_OTHER, s.amount("stcgOther"), Head.STCG_EQUITY, s.amount("stcgEquity"),
                Head.LTCG_OTHER, s.amount("ltcgOther"), Head.LTCG_EQUITY, s.amount("ltcgEquity")));
    }

    private static List<Tier> tiers(RuleVersion surcharge) {
        List<Tier> out = new ArrayList<>();
        surcharge.rows("items").forEach(x -> out.add(new Tier(new BigDecimal(x.path("above").asString()), new BigDecimal(x.path("rate").asString()))));
        return out;
    }

    /** Null when no profit-linked deduction is claimed and there is no old credit to use. */
    private Minimum amt(Scope s, Result r, Tax t, BigDecimal normal, Special sp, BigDecimal partC, BigDecimal addBack, BigDecimal credit, List<Tier> tiers, BigDecimal cess, RuleVersion gains, boolean limited) {
        BigDecimal added = partC.add(addBack);
        if (added.signum() == 0 && credit.signum() == 0) return null;
        RuleVersion rule = rule(r, "IT.AMT", s.to());
        BigDecimal base = normal.add(sp.total()).add(added);
        Tax m = TaxEngine.flat(rule.num("rate"), tiers, cess, base, new Special(ZERO, ZERO, ZERO), gains);
        boolean applies = added.signum() > 0 && (!limited || base.compareTo(rule.num("threshold")) > 0);
        r.section("Alternate minimum tax: adjusted total income", "Particulars|#Amount", List.of(line("Total income", normal.add(sp.total())), line("Add: profit-linked deductions", partC), line("Add: investment-linked deduction less depreciation", addBack),
                line("Adjusted total income", base), line("Tax at " + rule.text("rate") + "% with surcharge and cess", m.payable())), applies ? "Applies if it is more than the tax on total income." : "Does not apply this year; it only limits how much old credit can be used.");
        return new Minimum("AMT", "Adjusted total income", base, m, applies, true, t.payable().subtract(m.payable()));
    }

    /** Losses and credits left by last year's approved computation should appear in this one. */
    private void previousYear(Scope s, Result r) {
        jdbc.queryForList("select data->'values'->'carryForward' from tax_filings where client_id=? and filing_type='INCOME_TAX' and period_end=? and status in ('APPROVED','FILED') order by revision_no desc limit 1", String.class, s.clientId(), s.from().minusDays(1))
                .stream().filter(java.util.Objects::nonNull).findFirst().map(json::readTree).ifPresent(p -> {
                    Map<String, String> fields = Map.of("House property loss", "broughtForwardHouseLoss", "Business loss", "broughtForwardBusinessLoss", "Short-term capital loss", "broughtForwardShortTermLoss", "Long-term capital loss", "broughtForwardLongTermLoss",
                            "Minimum tax credit", "minimumTaxCredit");
                    fields.forEach((kind, field) -> {
                        if (p.has(kind) && s.amount(field).signum() == 0) r.warnings().add(kind + " of Rs. " + p.path(kind).asString() + " was left by last year's computation but is not entered in this one");
                    });
                });
    }

    private static BigDecimal oldDeductions(Scope s, RuleVersion l, boolean senior, BigDecimal interest) {
        BigDecimal savings = senior ? interest.min(l.num("limit80TTB")) : s.amount("savingsInterest").min(l.num("limit80TTA"));
        return s.amount("d80C").min(l.num("limit80C")).add(s.amount("d80CCD1B").min(l.num("limit80CCD1B"))).add(s.amount("d80D").min(l.num(senior ? "limit80DSenior" : "limit80D")))
                .add(s.amount("d80DParents").min(l.num(s.yes("parentsSenior") ? "limit80DSenior" : "limit80D"))).add(savings).add(s.amount("employerNps")).add(s.amount("otherDeductions")).setScale(2, RoundingMode.HALF_UP);
    }

    private static List<String> line(String label, BigDecimal v) {
        return List.of(label, Money.str(v));
    }

    private static BigDecimal hundreds(BigDecimal v) {
        return v.max(ZERO).divide(new BigDecimal("100"), 0, RoundingMode.DOWN).multiply(new BigDecimal("100"));
    }

    private static long months(LocalDate from, LocalDate to) {
        return to.isBefore(from) ? 0 : ChronoUnit.MONTHS.between(YearMonth.from(from), YearMonth.from(to)) + 1;
    }

    /** Form 26AS wins; certificates are used only when no 26AS lines were entered, so the same tax is not counted twice. */
    private BigDecimal statementTds(Scope s, Result r) {
        Map<String, BigDecimal> m = new LinkedHashMap<>();
        jdbc.query("select source, sum(tax_deducted) from tax_statement_lines where client_id=? and start_year=? and accepted group by source", rs -> { m.put(rs.getString(1), rs.getBigDecimal(2)); }, s.clientId(), s.from().getYear());
        BigDecimal certificates = m.getOrDefault("FORM16", ZERO).add(m.getOrDefault("FORM16A", ZERO));
        if (!m.containsKey("26AS")) {
            if (certificates.signum() > 0) r.warnings().add("TDS credit comes from Form 16/16A. Import Form 26AS to confirm it.");
            return certificates;
        }
        if (certificates.signum() > 0 && certificates.compareTo(m.get("26AS")) != 0) r.warnings().add("TDS in Form 26AS (Rs. " + Money.str(m.get("26AS")) + ") differs from the certificates (Rs. " + Money.str(certificates) + ")");
        return m.get("26AS");
    }

    private void compareStatements(Scope s, Result r, BigDecimal interest) {
        Map<String, BigDecimal> entered = Map.of("SALARY", s.amount("salary"), "INTEREST", interest, "DIVIDEND", s.amount("dividend"), "RENT", s.amount("rentReceived"));
        List<List<String>> rows = jdbc.query("select category, sum(amount) from tax_statement_lines where client_id=? and start_year=? and source='AIS' and accepted group by category order by category", (rs, i) -> {
            BigDecimal mine = entered.get(rs.getString(1)), ais = rs.getBigDecimal(2);
            if (mine != null && ais.compareTo(mine) > 0) r.warnings().add("AIS shows more " + rs.getString(1).toLowerCase().replace('_', ' ') + " income than entered. Correct the income or mark the AIS line as not accepted.");
            return List.of(rs.getString(1).replace('_', ' '), Money.str(ais), mine == null ? "Check in the books" : Money.str(mine), mine == null ? "" : Money.str(ais.subtract(mine)));
        }, s.clientId(), s.from().getYear());
        r.section("AIS compared with the computation", "Income|#AIS|#Entered|#Difference", rows, rows.isEmpty() ? "No AIS lines have been entered" : null);
    }

    private static String form(EntityType type, BigDecimal income, WorkService.TaxProfile p, Scope s, boolean simple) {
        boolean presumptive = !s.text("presumptiveIncome").isEmpty() && simple && income.compareTo(new BigDecimal("5000000")) <= 0;
        if (COMPANIES.contains(type)) return "ITR-6";
        if (FIRMS.contains(type)) return presumptive && type != EntityType.LLP ? "ITR-4" : "ITR-5";
        if (type == EntityType.AOP || type == EntityType.BOI) return "ITR-5";
        if (presumptive) return "ITR-4";
        if (p.businessIncome() || !s.text("presumptiveIncome").isEmpty()) return "ITR-3";
        return type != EntityType.HUF && income.compareTo(new BigDecimal("5000000")) <= 0 && simple ? "ITR-1" : "ITR-2";
    }
}
