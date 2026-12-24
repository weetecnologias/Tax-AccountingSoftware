package com.taxpilot.incometax;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.taxpilot.filings.FilingCalculator.Scope;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;

import tools.jackson.databind.JsonNode;

/** Tax for the year on an employee's estimated salary and what the employee declared to the employer. */
@Component
public class SalaryEstimate {

    public record Estimate(BigDecimal income, BigDecimal tax, List<RuleVersion> rules) {
    }

    private final RuleService rules;

    SalaryEstimate(RuleService rules) {
        this.rules = rules;
    }

    /** @param declared regime (OLD or NEW), age, and the deduction fields of the income tax computation */
    public Estimate of(LocalDate yearEnd, BigDecimal grossSalary, JsonNode declared) {
        Scope s = new Scope(null, null, "SALARY", null, yearEnd.minusYears(1).plusDays(1), yearEnd, declared);
        boolean fresh = !"OLD".equals(s.text("regime"));
        String age = s.text("age");
        List<RuleVersion> used = new ArrayList<>();
        RuleVersion limits = rule(used, fresh ? "IT.NEW.LIMITS" : "IT.OLD.LIMITS", yearEnd), surcharge = rule(used, "IT.SURCHARGE.INDIVIDUAL", yearEnd), gains = rule(used, "IT.CAPITAL_GAINS", yearEnd), cess = rule(used, "IT.CESS", yearEnd),
                slabs = rule(used, fresh ? "IT.NEW.SLABS" : "80".equals(age) ? "IT.OLD.SLABS.SUPER_SENIOR" : "60".equals(age) ? "IT.OLD.SLABS.SENIOR" : "IT.OLD.SLABS.GENERAL", yearEnd);
        BigDecimal salary = grossSalary.subtract(fresh ? BigDecimal.ZERO : s.amount("exemptAllowances").add(s.amount("professionalTax"))).max(BigDecimal.ZERO);
        salary = salary.subtract(limits.num("standardDeduction").min(salary));
        // An employer may take only a house property loss into account, and only the old regime allows it (s.392(4)(b)).
        BigDecimal gross = salary.add(s.amount("otherIncome")).subtract(fresh ? BigDecimal.ZERO : s.amount("homeLoanInterest").min(limits.num("homeLoanInterest"))).max(BigDecimal.ZERO);
        BigDecimal deductions = fresh ? s.amount("employerNps") : IncomeTaxCalculator.oldDeductions(s, limits, !age.isEmpty(), BigDecimal.ZERO);
        BigDecimal income = TaxEngine.round10(gross.subtract(deductions).max(BigDecimal.ZERO));
        BigDecimal tax = TaxEngine.individual(new TaxEngine.IndividualRules(slabs, limits, surcharge, gains, cess.num("rate"), fresh, true), income, new TaxEngine.Special(TaxEngine.ZERO, TaxEngine.ZERO, TaxEngine.ZERO)).payable();
        return new Estimate(income, tax, used);
    }

    private RuleVersion rule(List<RuleVersion> used, String code, LocalDate on) {
        RuleVersion v = rules.resolve(code, on);
        used.add(v);
        return v;
    }
}
