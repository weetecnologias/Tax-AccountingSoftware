package com.taxpilot.reporting;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.taxpilot.accounting.Money;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.filings.FilingCalculator;

/** CMA data for a bank: two years from the books, then projections from the user's assumptions (operating statement, balance sheet, MPBF, fund flow, ratios). */
@Component
class CmaCalculator implements FilingCalculator {

    private enum Item {
        SALES, OTHER_INCOME, MATERIALS, SALARIES, OTHER_EXPENSES, DEPRECIATION, FINANCE, TAX,
        CASH, RECEIVABLES, STOCK, OTHER_CURRENT, FIXED, OTHER_LONG, PAYABLES, OTHER_CURRENT_LIABILITIES, BANK_LIMIT, TERM_LOANS, NET_WORTH,
        NEW_LOAN, REPAID, CAPEX, DRAWINGS, CAPITAL_IN
    }

    /** Standard chart codes and where they go. Accounts added later follow their nearest parent. */
    private static final Map<String, Item> CODES = Map.ofEntries(Map.entry("4100", Item.SALES), Map.entry("4200", Item.OTHER_INCOME), Map.entry("5100", Item.MATERIALS), Map.entry("5200", Item.SALARIES), Map.entry("5300", Item.FINANCE),
            Map.entry("5400", Item.DEPRECIATION), Map.entry("1110", Item.CASH), Map.entry("1120", Item.CASH), Map.entry("1130", Item.RECEIVABLES), Map.entry("1190", Item.STOCK), Map.entry("1210", Item.FIXED), Map.entry("1220", Item.FIXED),
            Map.entry("1200", Item.OTHER_LONG), Map.entry("2110", Item.PAYABLES), Map.entry("2170", Item.BANK_LIMIT), Map.entry("2200", Item.TERM_LOANS));
    private static final Map<String, Item> DEFAULTS = Map.of("INCOME", Item.OTHER_INCOME, "EXPENSE", Item.OTHER_EXPENSES, "ASSET", Item.OTHER_CURRENT, "LIABILITY", Item.OTHER_CURRENT_LIABILITIES, "EQUITY", Item.NET_WORTH);
    private static final BigDecimal YEAR = new BigDecimal("365"), HUNDRED = new BigDecimal("100");

    private final JdbcTemplate jdbc;
    private final ClientService clients;

    CmaCalculator(JdbcTemplate jdbc, ClientService clients) {
        this.jdbc = jdbc;
        this.clients = clients;
    }

    /** One year's figures. */
    private static final class Year {
        final String label;
        final Map<Item, BigDecimal> v = new EnumMap<>(Item.class);

        Year(String label) {
            this.label = label;
            for (Item i : Item.values()) v.put(i, Money.ZERO);
        }

        BigDecimal get(Item... items) {
            return Arrays.stream(items).map(v::get).reduce(Money.ZERO, BigDecimal::add);
        }

        void set(Item i, BigDecimal x) {
            v.put(i, x.setScale(2, RoundingMode.HALF_UP));
        }

        BigDecimal beforeTax() {
            return get(Item.SALES, Item.OTHER_INCOME).subtract(get(Item.MATERIALS, Item.SALARIES, Item.OTHER_EXPENSES, Item.DEPRECIATION, Item.FINANCE));
        }

        BigDecimal profit() {
            return beforeTax().subtract(get(Item.TAX));
        }

        BigDecimal currentAssets() {
            return get(Item.CASH, Item.RECEIVABLES, Item.STOCK, Item.OTHER_CURRENT);
        }

        BigDecimal creditors() {
            return get(Item.PAYABLES, Item.OTHER_CURRENT_LIABILITIES);
        }

        BigDecimal assets() {
            return currentAssets().add(get(Item.FIXED, Item.OTHER_LONG));
        }
    }

    @Override
    public boolean supports(String type) {
        return "CMA".equals(type);
    }

    @Override
    public boolean needsRegistration() {
        return false;
    }

    @Override
    public boolean fileable() {
        return false;
    }

    @Override
    public Result compute(Scope s) {
        if (!s.to().equals(s.from().plusYears(1).minusDays(1))) throw ApiException.field("periodEnd", "Choose a full financial year");
        clients.find(s.clientId());
        Result r = new Result();
        int years = s.text("years").isEmpty() ? 3 : whole(s, "years");
        if (years < 1 || years > 5) throw ApiException.field("years", "Between 1 and 5 years");
        Map<UUID, Item> items = classify(s.clientId());
        List<Year> all = new ArrayList<>(List.of(actual(s, items, s.from().minusYears(1), s.to().minusYears(1)), actual(s, items, s.from(), s.to())));
        Year base = all.getLast();
        if (base.get(Item.SALES).signum() == 0) r.blockers().add("There are no sales in the books for the base year, so nothing can be projected");
        else for (int i = 0; i < years; i++) all.add(project(s, all.getLast(), base, s.from().plusYears(i + 1), i, r));
        if (LocalDate.now().isBefore(s.to())) r.warnings().add("The base year has not ended, so its figures are what the books hold so far");

        statement(r, "Form II: operating statement", all, null, row("Sales", y -> y.get(Item.SALES)), row("Other income", y -> y.get(Item.OTHER_INCOME)), row("Materials and purchases", y -> y.get(Item.MATERIALS)), row("Salaries and wages", y -> y.get(Item.SALARIES)),
                row("Other expenses", y -> y.get(Item.OTHER_EXPENSES)), row("Depreciation", y -> y.get(Item.DEPRECIATION)), row("Interest and bank charges", y -> y.get(Item.FINANCE)), row("Profit before tax", Year::beforeTax), row("Income tax", y -> y.get(Item.TAX)),
                row("Net profit", Year::profit));
        statement(r, "Form III: balance sheet", all, "Books of earlier years show tax only where it was entered.", row("Net worth", y -> y.get(Item.NET_WORTH)), row("Term loans", y -> y.get(Item.TERM_LOANS)), row("Bank borrowing for working capital", y -> y.get(Item.BANK_LIMIT)),
                row("Suppliers", y -> y.get(Item.PAYABLES)), row("Other current liabilities", y -> y.get(Item.OTHER_CURRENT_LIABILITIES)), row("Total liabilities", y -> y.get(Item.NET_WORTH, Item.TERM_LOANS, Item.BANK_LIMIT).add(y.creditors())),
                row("Fixed assets, net", y -> y.get(Item.FIXED)), row("Investments and deposits", y -> y.get(Item.OTHER_LONG)), row("Current assets", Year::currentAssets), row("Total assets", Year::assets));
        statement(r, "Form IV: current assets and current liabilities", all, null, row("Stock", y -> y.get(Item.STOCK)), row("Customers", y -> y.get(Item.RECEIVABLES)), row("Cash and bank", y -> y.get(Item.CASH)), row("Other current assets", y -> y.get(Item.OTHER_CURRENT)),
                row("Total current assets", Year::currentAssets), row("Suppliers", y -> y.get(Item.PAYABLES)), row("Other current liabilities", y -> y.get(Item.OTHER_CURRENT_LIABILITIES)), row("Total, without bank borrowing", Year::creditors));
        Function<Year, BigDecimal> gap = y -> y.currentAssets().subtract(y.creditors());
        statement(r, "Form V: maximum permissible bank finance", all, "Method 1: 75% of the working capital gap. Method 2: 75% of current assets less other current liabilities. Turnover method: 20% of sales. The bank chooses the method.",
                row("Working capital gap", gap), row("Method 1", y -> percent(gap.apply(y), "75").max(Money.ZERO)), row("Method 2", y -> percent(y.currentAssets(), "75").subtract(y.creditors()).max(Money.ZERO)), row("Turnover method", y -> percent(y.get(Item.SALES), "20")),
                row("Bank borrowing used or proposed", y -> y.get(Item.BANK_LIMIT)));
        List<Year> ahead = all.subList(2, all.size());
        if (!ahead.isEmpty()) statement(r, "Form VI: fund flow, projected years", ahead, null, row("Net profit", Year::profit), row("Depreciation", y -> y.get(Item.DEPRECIATION)), row("Capital brought in", y -> y.get(Item.CAPITAL_IN)), row("New term loans", y -> y.get(Item.NEW_LOAN)),
                row("Total sources", y -> y.profit().add(y.get(Item.DEPRECIATION, Item.CAPITAL_IN, Item.NEW_LOAN))), row("Fixed assets bought", y -> y.get(Item.CAPEX)), row("Term loans repaid", y -> y.get(Item.REPAID)), row("Drawings or dividend", y -> y.get(Item.DRAWINGS)),
                row("Left for working capital", y -> y.profit().add(y.get(Item.DEPRECIATION, Item.CAPITAL_IN, Item.NEW_LOAN)).subtract(y.get(Item.CAPEX, Item.REPAID, Item.DRAWINGS))));
        statement(r, "Ratios", all, "Debt service cover is shown for projected years, where repayments are known.", row("Current ratio", y -> ratio(y.currentAssets(), y.creditors().add(y.get(Item.BANK_LIMIT)))),
                row("Outside liabilities to net worth", y -> ratio(y.get(Item.TERM_LOANS, Item.BANK_LIMIT).add(y.creditors()), y.get(Item.NET_WORTH))), row("Net profit to sales, %", y -> ratio(y.profit().multiply(HUNDRED), y.get(Item.SALES))),
                row("Customers, days of sales", y -> ratio(y.get(Item.RECEIVABLES).multiply(YEAR), y.get(Item.SALES))), row("Stock, days of purchases", y -> ratio(y.get(Item.STOCK).multiply(YEAR), y.get(Item.MATERIALS))),
                row("Debt service cover", y -> ahead.contains(y) ? ratio(y.profit().add(y.get(Item.DEPRECIATION, Item.FINANCE)), y.get(Item.FINANCE, Item.REPAID)) : Money.ZERO));
        if (!ahead.isEmpty()) {
            Year next = ahead.getFirst();
            r.figure("Projected sales, " + next.label, next.get(Item.SALES)).figure("Projected net profit, " + next.label, next.profit()).figure("Bank finance, method 2", percent(next.currentAssets(), "75").subtract(next.creditors()).max(Money.ZERO))
                    .figure("Bank finance, turnover method", percent(next.get(Item.SALES), "20"));
            r.warnings().add("Projections follow the assumptions entered. They are estimates, not results.");
        }
        return r;
    }

    /** Cash is the balancing figure; a negative balance means the plan is short of funds. */
    private static Year project(Scope s, Year last, Year base, LocalDate from, int i, Result r) {
        Year y = new Year(label(from) + " projected");
        BigDecimal growth = rate(s, "salesGrowth", i, BigDecimal.ZERO), expense = rate(s, "expenseGrowth", i, growth);
        BigDecimal sales = grow(last.get(Item.SALES), growth), materials = sales.multiply(rate(s, "materialPercent", i, share(base.get(Item.MATERIALS), base.get(Item.SALES)))).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        y.set(Item.SALES, sales);
        y.set(Item.OTHER_INCOME, last.get(Item.OTHER_INCOME));
        y.set(Item.MATERIALS, materials);
        y.set(Item.SALARIES, grow(last.get(Item.SALARIES), expense));
        y.set(Item.OTHER_EXPENSES, grow(last.get(Item.OTHER_EXPENSES), expense));
        y.set(Item.CAPEX, amount(s, "capex", i));
        y.set(Item.NEW_LOAN, amount(s, "newTermLoan", i));
        y.set(Item.CAPITAL_IN, amount(s, "capitalIntroduced", i));
        y.set(Item.DRAWINGS, amount(s, "drawings", i));
        BigDecimal loans = last.get(Item.TERM_LOANS).add(y.get(Item.NEW_LOAN));
        y.set(Item.REPAID, amount(s, "termLoanRepayment", i).min(loans));
        y.set(Item.TERM_LOANS, loans.subtract(y.get(Item.REPAID)));
        BigDecimal block = last.get(Item.FIXED).add(y.get(Item.CAPEX));
        y.set(Item.DEPRECIATION, percent(block, rate(s, "depreciationPercent", i, share(base.get(Item.DEPRECIATION), base.get(Item.FIXED, Item.DEPRECIATION))).toPlainString()));
        y.set(Item.FIXED, block.subtract(y.get(Item.DEPRECIATION)));
        String limit = at(s, "bankLimit", i);
        y.set(Item.BANK_LIMIT, limit == null ? last.get(Item.BANK_LIMIT) : Money.parse(limit, "bankLimit"));
        y.set(Item.FINANCE, percent(loans.add(y.get(Item.BANK_LIMIT)), rate(s, "interestRate", i, share(base.get(Item.FINANCE), base.get(Item.TERM_LOANS, Item.BANK_LIMIT))).toPlainString()));
        y.set(Item.TAX, percent(y.beforeTax().max(BigDecimal.ZERO), rate(s, "taxPercent", i, BigDecimal.ZERO).toPlainString()));
        if (i == 0 && s.text("taxPercent").isEmpty()) r.warnings().add("No income tax rate was entered, so projected profits are before tax");
        y.set(Item.RECEIVABLES, days(sales, rate(s, "receivableDays", i, daysOf(base.get(Item.RECEIVABLES), base.get(Item.SALES)))));
        y.set(Item.STOCK, days(materials, rate(s, "stockDays", i, daysOf(base.get(Item.STOCK), base.get(Item.MATERIALS)))));
        y.set(Item.PAYABLES, days(materials, rate(s, "payableDays", i, daysOf(base.get(Item.PAYABLES), base.get(Item.MATERIALS)))));
        for (Item same : new Item[]{Item.OTHER_CURRENT, Item.OTHER_LONG, Item.OTHER_CURRENT_LIABILITIES}) y.set(same, last.get(same));
        y.set(Item.NET_WORTH, last.get(Item.NET_WORTH).add(y.profit()).add(y.get(Item.CAPITAL_IN)).subtract(y.get(Item.DRAWINGS)));
        y.set(Item.CASH, y.get(Item.NET_WORTH, Item.TERM_LOANS, Item.BANK_LIMIT).add(y.creditors()).subtract(y.assets()));
        if (y.get(Item.CASH).signum() < 0) r.warnings().add(y.label + " is short of funds by Rs. " + Money.str(y.get(Item.CASH).negate()) + ". Raise the limit, the loan or the capital, or lower the drawings.");
        return y;
    }

    private Year actual(Scope s, Map<UUID, Item> items, LocalDate from, LocalDate to) {
        Year y = new Year(label(from) + " books");
        jdbc.query("""
                select l.account_id, a.account_type t, sum(l.debit - l.credit) v from journal_entry_lines l join journal_entries j on j.id = l.journal_entry_id join ledger_accounts a on a.id = l.account_id
                where j.client_id = ? and j.status in ('POSTED','REVERSED') and j.entry_date <= ? and (a.account_type not in ('INCOME','EXPENSE') or j.entry_date >= ? and j.entry_type <> 'CLOSING') group by 1, 2""", rs -> {
            Item i = items.get(rs.getObject(1, UUID.class));
            boolean debit = rs.getString(2).equals("ASSET") || rs.getString(2).equals("EXPENSE");
            y.v.merge(i, debit ? rs.getBigDecimal(3) : rs.getBigDecimal(3).negate(), BigDecimal::add);
        }, s.clientId(), to, from);
        // Net worth includes profits of years that are not closed yet, so it is assets less what is owed.
        y.set(Item.NET_WORTH, y.assets().subtract(y.creditors()).subtract(y.get(Item.TERM_LOANS, Item.BANK_LIMIT)));
        return y;
    }

    private Map<UUID, Item> classify(UUID client) {
        record Account(UUID id, UUID parent, String type, String code) {
        }
        Map<UUID, Account> all = new HashMap<>();
        jdbc.query("select id, parent_id, account_type, template_code from ledger_accounts where client_id = ?", rs -> {
            String code = rs.getString(4);
            all.put(rs.getObject(1, UUID.class), new Account(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), code == null ? "" : code.substring(code.indexOf(':') + 1)));
        }, client);
        Map<UUID, Item> out = new HashMap<>();
        for (Account a : all.values()) {
            Item found = null;
            for (Account x = a; x != null && found == null; x = x.parent == null ? null : all.get(x.parent)) found = CODES.get(x.code);
            out.put(a.id, found == null ? DEFAULTS.get(a.type) : found);
        }
        return out;
    }

    // ------------------------------------------------------------ arithmetic and assumptions

    private static Map.Entry<String, Function<Year, BigDecimal>> row(String label, Function<Year, BigDecimal> f) {
        return Map.entry(label, f);
    }

    @SafeVarargs
    private static void statement(Result r, String title, List<Year> years, String note, Map.Entry<String, Function<Year, BigDecimal>>... rows) {
        r.section(title, "Particulars" + String.join("", years.stream().map(y -> "|#" + y.label).toList()), Arrays.stream(rows).map(e -> {
            List<String> line = new ArrayList<>(List.of(e.getKey()));
            years.forEach(y -> line.add(Money.str(e.getValue().apply(y))));
            return line;
        }).toList(), note);
    }

    /** One figure for all years, or one for each year separated by semicolons; the last one repeats. */
    private static String at(Scope s, String field, int i) {
        String t = s.text(field);
        if (t.isEmpty()) return null;
        String[] parts = t.split(";");
        return parts[Math.min(i, parts.length - 1)].trim();
    }

    private static BigDecimal amount(Scope s, String field, int i) {
        String t = at(s, field, i);
        return t == null ? Money.ZERO : Money.parse(t, field);
    }

    private static BigDecimal rate(Scope s, String field, int i, BigDecimal otherwise) {
        String t = at(s, field, i);
        if (t == null) return otherwise;
        try {
            BigDecimal v = com.taxpilot.common.Numbers.parse(t);
            if (v.abs().compareTo(new BigDecimal("1000")) > 0 || v.signum() < 0 && !field.endsWith("Growth")) throw new NumberFormatException();
            return v;
        } catch (NumberFormatException e) {
            throw ApiException.field(field, "Enter a number, or one number for each year separated by semicolons");
        }
    }

    private static int whole(Scope s, String field) {
        try {
            return Integer.parseInt(s.text(field));
        } catch (NumberFormatException e) {
            throw ApiException.field(field, "Enter a whole number");
        }
    }

    private static String label(LocalDate from) {
        return from.getYear() + "-" + String.format("%02d", (from.getYear() + 1) % 100);
    }

    private static BigDecimal percent(BigDecimal v, String rate) {
        return v.multiply(new BigDecimal(rate)).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal grow(BigDecimal v, BigDecimal rate) {
        return v.add(percent(v, rate.toPlainString()));
    }

    /** Part as a percentage of the whole, kept precise because it is applied to later years. */
    private static BigDecimal share(BigDecimal part, BigDecimal whole) {
        return whole.signum() == 0 ? BigDecimal.ZERO : part.multiply(HUNDRED).divide(whole, 6, RoundingMode.HALF_UP);
    }

    private static BigDecimal daysOf(BigDecimal balance, BigDecimal flow) {
        return flow.signum() == 0 ? BigDecimal.ZERO : balance.multiply(YEAR).divide(flow, 6, RoundingMode.HALF_UP);
    }

    private static BigDecimal days(BigDecimal flow, BigDecimal days) {
        return flow.multiply(days).divide(YEAR, 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal ratio(BigDecimal a, BigDecimal b) {
        return b.signum() == 0 ? Money.ZERO : a.divide(b, 2, RoundingMode.HALF_UP);
    }
}
