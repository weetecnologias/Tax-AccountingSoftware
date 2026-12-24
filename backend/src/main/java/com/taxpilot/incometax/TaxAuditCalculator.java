package com.taxpilot.incometax;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.FinancialReportService;
import com.taxpilot.accounting.Money;
import com.taxpilot.assets.AssetService;
import com.taxpilot.filings.FilingCalculator;
import com.taxpilot.rules.RuleService;

/** Working paper for the tax audit report: the Form 3CD clauses that can be answered from the books. */
@Component
public class TaxAuditCalculator implements FilingCalculator {

    private final JdbcTemplate jdbc;
    private final FinancialReportService reports;
    private final AssetService assets;
    private final RuleService rules;

    public TaxAuditCalculator(JdbcTemplate jdbc, FinancialReportService reports, AssetService assets, RuleService rules) {
        this.jdbc = jdbc;
        this.reports = reports;
        this.assets = assets;
        this.rules = rules;
    }

    @Override
    public boolean supports(String type) {
        return "TAX_AUDIT".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    @Override
    public String calendarPrefix(String type) {
        return "TAX_AUDIT";
    }

    @Override
    public Result compute(Scope s) {
        Result r = new Result();
        r.rules().add(rules.resolve("DUE.TAX_AUDIT", s.to()));
        List<List<String>> dep = new ArrayList<>();
        assets.blocks(s.clientId(), s.from().getYear(), r.rules()).forEach((k, b) -> dep.add(List.of(k.replace('_', ' '), b.rate().toPlainString(), Money.str(b.opening()), Money.str(b.full().add(b.half())), Money.str(b.sold()), Money.str(b.depreciation()), Money.str(b.closing()))));
        r.section("Clause 18. Depreciation", "Block|#Rate %|#Opening WDV|#Additions|#Deductions|#Depreciation|#Closing WDV", dep, null);
        r.section("Clause 34. Tax deducted at source", "Section|#Amount paid|#Amount taxed|#Tax deducted|#Tax deposited", jdbc.query("""
                select section, sum(amount), sum(taxed_amount), sum(tax_amount), coalesce(sum(tax_amount) filter (where challan_id is not null),0) from withholding_entries
                where client_id=? and event_date between ? and ? group by section order by section""", (rs, i) -> List.of(rs.getString(1), Money.str(rs.getBigDecimal(2)), Money.str(rs.getBigDecimal(3)), Money.str(rs.getBigDecimal(4)), Money.str(rs.getBigDecimal(5))),
                s.clientId(), s.from(), s.to()), null);
        var now = reports.profitAndLoss(s.clientId(), s.from(), s.to(), s.from().minusYears(1), s.from().minusDays(1));
        BigDecimal turnover = section(now, "Revenue from Operations", false), before = section(now, "Revenue from Operations", true), purchases = section(now, "Cost of Materials and Purchases", false), purchasesBefore = section(now, "Cost of Materials and Purchases", true);
        BigDecimal net = new BigDecimal(now.netProfit()), netBefore = now.previousNetProfit() == null ? Money.ZERO : new BigDecimal(now.previousNetProfit());
        r.section("Clause 40. Turnover and ratios", "Particulars|#This year|#Previous year", List.of(List.of("Turnover", Money.str(turnover), Money.str(before)), List.of("Turnover less purchases / turnover, %", ratio(turnover.subtract(purchases), turnover), ratio(before.subtract(purchasesBefore), before)),
                List.of("Net profit / turnover, %", ratio(net, turnover), ratio(netBefore, before))), "Opening and closing stock are included only when posted in the books");
        r.section("Clause 44. Expenditure by GST registration of the supplier", "Suppliers|#Taxable value|#Total", jdbc.query("""
                select case when p.gstin is null then 'Not registered under GST' else 'Registered under GST' end k, sum(case when i.invoice_type='PURCHASE' then 1 else -1 end * i.taxable_total), sum(case when i.invoice_type='PURCHASE' then 1 else -1 end * i.grand_total)
                from invoices i join parties p on p.id=i.party_id where i.client_id=? and i.status='POSTED' and i.invoice_type in ('PURCHASE','DEBIT_NOTE') and i.invoice_date between ? and ? group by 1 order by 1""",
                (rs, i) -> List.of(rs.getString(1), Money.str(rs.getBigDecimal(2)), Money.str(rs.getBigDecimal(3))), s.clientId(), s.from(), s.to()), "Purchase invoices only; journals without an invoice are not included");
        r.figure("Turnover", turnover).figure("Net profit", net);
        r.warnings().add("Only the clauses shown here come from the books. The auditor must complete, verify and sign the remaining clauses of Form 3CD.");
        return r.with(Map.of("turnover", Money.str(turnover)));
    }

    private static BigDecimal section(FinancialReportService.ProfitAndLoss p, String title, boolean previous) {
        return java.util.stream.Stream.concat(p.income().stream(), p.expenses().stream()).filter(x -> title.equals(x.title())).map(x -> previous ? x.previousTotal() : x.total())
                .filter(java.util.Objects::nonNull).map(BigDecimal::new).findFirst().orElse(Money.ZERO);
    }

    private static String ratio(BigDecimal a, BigDecimal b) {
        return b.signum() == 0 ? "0.00" : a.multiply(new BigDecimal("100")).divide(b, 2, RoundingMode.HALF_UP).toPlainString();
    }
}
