package com.taxpilot.assistant;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import com.taxpilot.common.ApiException;
import com.taxpilot.filings.FilingService;
import com.taxpilot.gst.InwardService;
import com.taxpilot.invoicing.ReceivablesService;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;

/**
 * The checks each specialist runs. They are fixed programs that only read one client's records, so every figure comes from
 * the books. The language model may explain and rank what they find; it cannot add to it.
 * Titles and details hold no names or tax numbers, because they may be sent to the model. Evidence may hold names and stays here.
 */
@Component
public class TeamChecks {

    public enum Specialist {
        ACCOUNTING("Accounting"), GST("GST"), INCOME_TAX("Income tax & TDS"), AUDIT("Audit & compliance");

        final String label;

        Specialist(String label) {
            this.label = label;
        }
    }

    public enum Severity { HIGH, MEDIUM, LOW }

    public record Evidence(String what, String date, String amount) {
    }

    /** {@code affects} is what this specialist tells the others about the finding. */
    public record Finding(String check, Specialist specialist, Severity severity, String title, String detail, List<Evidence> evidence, Map<Specialist, String> affects, String link) {
    }

    /** Result of one check: OK, FOUND, NOT_APPLICABLE, or NOT_CHECKED with the reason. */
    public record Checked(Specialist specialist, String name, String result, String note) {
    }

    public record Outcome(List<Finding> findings, List<Checked> checked) {
    }

    private static final int SHOWN = 12;
    private static final String POSTED = " e.status='POSTED' and e.client_id=? ";

    private final JdbcTemplate jdbc;
    private final RuleService rules;
    private final ReceivablesService receivables;
    private final InwardService inward;
    private final FilingService filings;

    public TeamChecks(JdbcTemplate jdbc, RuleService rules, ReceivablesService receivables, InwardService inward, FilingService filings) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.receivables = receivables;
        this.inward = inward;
        this.filings = filings;
    }

    private static final class NotApplicable extends RuntimeException {
        NotApplicable(String why) {
            super(why, null, false, false);
        }
    }

    private static final class Collector {
        final List<Finding> findings = new ArrayList<>();
        final List<Checked> checked = new ArrayList<>();

        /** The work returns null when all is well. */
        void run(Specialist who, String name, Supplier<Finding> work) {
            try {
                Finding f = work.get();
                if (f != null) findings.add(f);
                checked.add(new Checked(who, name, f == null ? "OK" : "FOUND", null));
            } catch (NotApplicable e) {
                checked.add(new Checked(who, name, "NOT_APPLICABLE", e.getMessage()));
            } catch (ApiException e) {
                checked.add(new Checked(who, name, "NOT_CHECKED", e.getMessage()));
            }
        }
    }

    /** Not one transaction: a check that cannot run must not spoil the others. */
    public Outcome run(UUID client, LocalDate from, LocalDate to) {
        Collector c = new Collector();
        accounting(c, client, from, to);
        gst(c, client, from, to);
        incomeTax(c, client, from, to);
        audit(c, client, from, to);
        return new Outcome(c.findings, c.checked);
    }

    // ---------------------------------------------------------------- accounting

    private void accounting(Collector c, UUID client, LocalDate from, LocalDate to) {
        Specialist me = Specialist.ACCOUNTING;
        String books = "/accounting?clientId=" + client + "&tab=";
        c.run(me, "Debits equal credits", () -> {
            List<Evidence> bad = list("select 'Journal '||e.entry_number, e.entry_date, abs(sum(l.debit)-sum(l.credit)) from journal_entries e join journal_entry_lines l on l.journal_entry_id=e.id where" + POSTED
                    + "and e.entry_date<=? group by e.id having sum(l.debit)<>sum(l.credit) order by e.entry_date", client, to);
            return bad.isEmpty() ? null : new Finding("BOOKS_UNBALANCED", me, Severity.HIGH, count(bad, "posted entry does", "posted entries do") + " not balance",
                    "Debits and credits differ by Rs. " + sum(bad) + ". No report or return can be relied on until this is corrected.", bad,
                    Map.of(Specialist.GST, "Do not finalise a return yet.", Specialist.INCOME_TAX, "The profit is not reliable yet."), books + "journals");
        });
        c.run(me, "Work waiting for approval", () -> {
            List<Evidence> open = list("select * from (select case i.invoice_type when 'SALES' then 'Sales invoice, ' when 'PURCHASE' then 'Purchase bill, ' else 'Note, ' end||p.name, i.invoice_date d, i.grand_total from invoices i join parties p on p.id=i.party_id"
                    + " where i.client_id=? and i.status in ('DRAFT','PENDING_APPROVAL') and i.invoice_date between ? and ? union all select 'Journal, '||e.narration, e.entry_date, e.total_debit from journal_entries e where e.client_id=?"
                    + " and e.status in ('DRAFT','PENDING_APPROVAL','APPROVED') and e.entry_date between ? and ?) x order by d", client, from, to, client, from, to);
            return open.isEmpty() ? null : new Finding("UNPOSTED", me, Severity.MEDIUM, count(open, "document is", "documents are") + " not posted yet",
                    "Rs. " + sum(open) + " is missing from the books, reports and returns.", open,
                    Map.of(Specialist.GST, "Invoices among these are not in GSTR-1 or GSTR-3B.", Specialist.INCOME_TAX, "The profit will change once these are posted."), books + "journals");
        });
        c.run(me, "Cash in hand never below zero", () -> {
            List<Evidence> low = list("select 'Cash in hand', d, -bal from (select d, bal, row_number() over (order by bal) n from (select e.entry_date d, sum(sum(l.debit-l.credit)) over (order by e.entry_date) bal"
                    + " from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.subtype='CASH' and e.entry_date<=? group by e.entry_date) t where bal<0) z where n<=12 order by d", client, to);
            return low.isEmpty() ? null : new Finding("CASH_NEGATIVE", me, Severity.HIGH, "Cash in hand falls below zero",
                    "Cash cannot be negative, so a receipt is missing or a payment is recorded twice or on the wrong date. The largest shortfall is Rs. " + max(low) + ".", low,
                    Map.of(Specialist.INCOME_TAX, "An officer may treat negative cash as income not disclosed.", Specialist.AUDIT, "Ask for the cash book and vouchers of these days."), books + "cash-book");
        });
        c.run(me, "Purchase bills entered twice", () -> {
            List<Evidence> twice = list("select p.name||', bill '||coalesce(i.supplier_invoice_number,'without number'), i.invoice_date, i.grand_total from invoices i join parties p on p.id=i.party_id where i.client_id=? and i.invoice_type='PURCHASE'"
                    + " and i.status<>'CANCELLED' and i.invoice_date between ? and ? and exists (select 1 from invoices o where o.client_id=i.client_id and o.id<>i.id and o.party_id=i.party_id and o.invoice_type='PURCHASE' and o.status<>'CANCELLED' and ("
                    + "(regexp_replace(upper(o.supplier_invoice_number),'[^A-Z0-9]','','g')=regexp_replace(upper(i.supplier_invoice_number),'[^A-Z0-9]','','g') and abs(o.invoice_date-i.invoice_date)<200) or (o.invoice_date=i.invoice_date and o.grand_total=i.grand_total))) order by p.name, i.invoice_date", client, from, to);
            return twice.isEmpty() ? null : new Finding("DUPLICATE_BILL", me, Severity.HIGH, count(twice, "purchase bill looks", "purchase bills look") + " like a repeat",
                    "Same supplier with the same bill number, or the same date and amount. Together they total Rs. " + sum(twice) + ".", twice,
                    Map.of(Specialist.GST, "Input credit may have been taken twice.", Specialist.INCOME_TAX, "Expenses may be overstated."), books + "invoices");
        });
        c.run(me, "Balances on the usual side", () -> {
            List<Evidence> odd = list("select a.code||' '||a.name, null::date, abs(sum(l.debit-l.credit)) from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED
                    + "and e.entry_date<=? and a.account_type in ('ASSET','LIABILITY') and coalesce(a.subtype,'') not in ('CASH','BANK','CONTRA_ASSET','TAX','GST_INPUT','GST_OUTPUT','GST_RCM') group by a.id, a.code, a.name, a.account_type"
                    + " having (a.account_type='ASSET' and sum(l.debit-l.credit)<0) or (a.account_type='LIABILITY' and sum(l.credit-l.debit)<0) order by a.code", client, to);
            return odd.isEmpty() ? null : new Finding("WRONG_SIDE", me, Severity.MEDIUM, count(odd, "account has", "accounts have") + " a balance on the unusual side",
                    "An asset shows a credit balance or a liability shows a debit balance. An entry may be in the wrong account, or an advance needs its own account.", odd, Map.of(), books + "trial-balance");
        });
        c.run(me, "Customers paying late", () -> {
            var a = receivables.ageing(client, ReceivablesService.Kind.RECEIVABLE, to);
            List<Evidence> late = a.rows().stream().filter(r -> new BigDecimal(r.buckets().get(4)).signum() > 0).map(r -> new Evidence(r.partyName(), null, r.buckets().get(4))).toList();
            return late.isEmpty() ? null : new Finding("OLD_RECEIVABLES", me, Severity.MEDIUM, count(late, "customer owes", "customers owe") + " money for over 90 days",
                    "Rs. " + sum(late) + " is more than 90 days past due.", late, Map.of(Specialist.INCOME_TAX, "Consider whether any of it is a bad debt."), books + "ageing");
        });
        c.run(me, "Bank statement matched", () -> {
            List<Evidence> open = list("select coalesce(t.description,'Bank line'), t.txn_date, greatest(t.withdrawal,t.deposit) from bank_transactions t where t.client_id=? and t.status='UNMATCHED' and t.txn_date between ? and ? order by t.txn_date", client, from, to);
            if (!open.isEmpty()) return new Finding("BANK_UNMATCHED", me, Severity.MEDIUM, count(open, "bank line is", "bank lines are") + " not in the books",
                    "Total: Rs. " + sum(open) + ".", open, Map.of(Specialist.GST, "Deposits may include sales not invoiced yet."), books + "bank");
            boolean used = yes("select exists (select 1 from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.subtype='BANK' and e.entry_date between ? and ?)", client, from, to);
            if (!used) throw new NotApplicable("No bank entries in this period");
            if (yes("select exists (select 1 from bank_transactions where client_id=? and txn_date between ? and ?)", client, from, to)) return null;
            return new Finding("BANK_NOT_CHECKED", me, Severity.MEDIUM, "No bank statement was compared with the books",
                    "The books have bank entries for this year, but no statement was imported, so nobody has confirmed the bank balance.", List.of(),
                    Map.of(Specialist.AUDIT, "The bank balance has no outside evidence yet."), books + "bank");
        });
    }

    // ---------------------------------------------------------------- GST

    private void gst(Collector c, UUID client, LocalDate from, LocalDate to) {
        Specialist me = Specialist.GST;
        String tax = "/tax?clientId=" + client + "&tab=", books = "/accounting?clientId=" + client + "&tab=";
        List<UUID> regs = jdbc.queryForList("select id from gst_registrations where client_id=? and status='ACTIVE'", UUID.class, client);
        Runnable registered = () -> {
            if (regs.isEmpty()) throw new NotApplicable("The client has no active GST registration");
        };
        c.run(me, "GST returns filed on time", () -> {
            registered.run();
            calendar(client, "like", from);
            List<Evidence> late = list("select title, due_date, null::numeric from work_items where client_id=? and kind='COMPLIANCE' and type_code like 'GST%' and status in ('PENDING','IN_PROGRESS','REVIEW') and due_date<? and period_end between ? and ? order by due_date", client, to, from, to);
            return late.isEmpty() ? null : new Finding("GST_OVERDUE", me, Severity.HIGH, count(late, "GST return is", "GST returns are") + " past the due date and not marked as filed",
                    "The oldest was due on " + day(late.getFirst().date()) + ". Late fee and interest may be growing. If they were filed on the portal, record the filing here.", late,
                    Map.of(Specialist.AUDIT, "Repeated late filing should go in the review notes.", Specialist.ACCOUNTING, "Set aside late fee and interest once they are worked out."), "/compliance?clientId=" + client);
        });
        c.run(me, "Books unchanged since each return", () -> {
            registered.run();
            List<Evidence> stale = new ArrayList<>();
            for (UUID id : jdbc.queryForList("select id from tax_filings where client_id=? and filing_type in ('GSTR1','GSTR3B') and status in ('IN_REVIEW','APPROVED') and period_start>=? order by period_start", UUID.class, client, from)) {
                var f = filings.get(id);
                if (f.booksChanged()) stale.add(new Evidence(f.type() + " to " + f.periodEnd(), f.periodEnd().toString(), null));
            }
            return stale.isEmpty() ? null : new Finding("RETURN_STALE", me, Severity.HIGH, count(stale, "prepared return no longer matches", "prepared returns no longer match") + " the books",
                    "Entries or tax rules changed after the return was prepared. Send it back and recalculate before filing.", stale, Map.of(Specialist.AUDIT, "Find out why closed work was changed."), tax + "returns");
        });
        c.run(me, "Credit unpaid beyond the time limit", () -> {
            registered.run();
            List<Evidence> old = new ArrayList<>();
            for (UUID r : regs) inward.unpaid(r, to).forEach(o -> old.add(new Evidence(o.supplier() + ", bill " + o.number() + ", " + o.days() + " days", o.date().toString(), o.creditToReverse())));
            int days = rule("GST.ITC", to).integer("supplierPaymentDays");
            return old.isEmpty() ? null : new Finding("ITC_UNPAID", me, Severity.HIGH, count(old, "supplier bill is", "supplier bills are") + " unpaid for more than " + days + " days",
                    "Input credit of Rs. " + sum(old) + " may have to be reversed with interest until the suppliers are paid.", old,
                    Map.of(Specialist.ACCOUNTING, "Check whether these were paid but recorded without the supplier's name.", Specialist.INCOME_TAX, "Dues to small enterprises unpaid at year end may not be deductible."), tax + "reconciliation");
        });
        c.run(me, "Purchases agree with GSTR-2B", () -> {
            registered.run();
            List<Evidence> months = list("select 'Purchases of '||to_char(date_trunc('month',i.invoice_date),'Mon YYYY'), (date_trunc('month',i.invoice_date)+interval '1 month - 1 day')::date, sum(i.cgst_total+i.sgst_total+i.igst_total) from invoices i where i.client_id=? and i.invoice_type='PURCHASE'"
                    + " and i.status='POSTED' and not i.reverse_charge and i.invoice_date between ? and ? and i.cgst_total+i.sgst_total+i.igst_total>0 and not exists (select 1 from gst_inward_docs d where d.client_id=i.client_id and date_trunc('month',d.period_end)=date_trunc('month',i.invoice_date))"
                    + " and (date_trunc('month',i.invoice_date)+interval '1 month 13 days')::date<? group by date_trunc('month',i.invoice_date) order by 2", client, from, to, to);
            List<Evidence> diff = list("select coalesce(d.supplier_name,'Supplier')||', '||coalesce(d.doc_number,'')||case d.match_status when 'MISMATCH' then ' (amounts differ)' when 'PROBABLE' then ' (probable match)' else ' (not in books)' end, d.doc_date, d.igst+d.cgst+d.sgst"
                    + " from gst_inward_docs d where d.client_id=? and d.match_status<>'MATCHED' and d.period_end between ? and ? order by d.doc_date", client, from, to);
            if (!diff.isEmpty()) return new Finding("ITC_MISMATCH", me, Severity.HIGH, count(diff, "supplier document differs", "supplier documents differ") + " between GSTR-2B and the books",
                    "Tax of Rs. " + sum(diff) + " needs checking before credit is claimed." + (months.isEmpty() ? "" : " GSTR-2B is also missing for " + months.size() + " months."), diff, Map.of(Specialist.ACCOUNTING, "Some purchase bills may not be entered yet."), tax + "reconciliation");
            return months.isEmpty() ? null : new Finding("NO_2B", me, Severity.MEDIUM, "GSTR-2B was not imported for " + months.size() + (months.size() == 1 ? " month" : " months"),
                    "Input credit of Rs. " + sum(months) + " in the books has not been compared with what suppliers reported.", months, Map.of(Specialist.AUDIT, "Credit has no outside evidence yet."), tax + "reconciliation");
        });
        c.run(me, "Credit only from registered suppliers", () -> {
            List<Evidence> bad = list("select p.name||', bill '||coalesce(i.supplier_invoice_number,''), i.invoice_date, i.cgst_total+i.sgst_total+i.igst_total from invoices i join parties p on p.id=i.party_id where i.client_id=? and i.invoice_type='PURCHASE' and i.status='POSTED'"
                    + " and not i.reverse_charge and p.gstin is null and i.cgst_total+i.sgst_total+i.igst_total>0 and i.invoice_date between ? and ? order by i.invoice_date", client, from, to);
            return bad.isEmpty() ? null : new Finding("ITC_NO_GSTIN", me, Severity.HIGH, count(bad, "purchase bill charges", "purchase bills charge") + " GST but the supplier has no GSTIN here",
                    "Credit of Rs. " + sum(bad) + " cannot be supported. Add the GSTIN or remove the tax.", bad, Map.of(Specialist.ACCOUNTING, "Correct the supplier's details."), books + "parties");
        });
        c.run(me, "One GST rate per product code", () -> {
            List<Evidence> mixed = list("select 'HSN/SAC '||l.hsn_sac||' sold at '||string_agg(distinct trim_scale(l.gst_rate)::text||'%',', '), max(i.invoice_date), sum(l.taxable_value) from invoice_lines l join invoices i on i.id=l.invoice_id where i.client_id=? and i.invoice_type='SALES'"
                    + " and i.status='POSTED' and i.gst_treatment='REGULAR' and l.hsn_sac is not null and i.invoice_date between ? and ? group by l.hsn_sac having count(distinct l.gst_rate)>1 order by 1", client, from, to);
            return mixed.isEmpty() ? null : new Finding("RATE_MIXED", me, Severity.MEDIUM, count(mixed, "product code was", "product codes were") + " sold at more than one GST rate",
                    "This can be right when a rate changed or a price limit applies. Otherwise tax was charged at a wrong rate.", mixed, Map.of(), books + "invoices");
        });
        c.run(me, "Product codes on sales invoices", () -> {
            registered.run();
            List<Evidence> none = list("select 'Invoice '||i.invoice_number, i.invoice_date, i.taxable_total from invoices i where i.client_id=? and i.invoice_type='SALES' and i.status='POSTED' and i.invoice_date between ? and ? and exists (select 1 from invoice_lines l where l.invoice_id=i.id and coalesce(l.hsn_sac,'')='') order by i.invoice_date", client, from, to);
            return none.isEmpty() ? null : new Finding("NO_HSN", me, Severity.MEDIUM, count(none, "sales invoice has", "sales invoices have") + " a line without an HSN or SAC code",
                    "GSTR-1 needs the code summary.", none, Map.of(), books + "invoices");
        });
    }

    // ---------------------------------------------------------------- income tax and TDS

    private void incomeTax(Collector c, UUID client, LocalDate from, LocalDate to) {
        Specialist me = Specialist.INCOME_TAX;
        String tax = "/tax?clientId=" + client + "&tab=", books = "/accounting?clientId=" + client + "&tab=";
        c.run(me, "TDS deposited on time", () -> {
            RuleVersion r = rule("DUE.TDS.PAYMENT", to);
            List<Evidence> open = list("select w.section||coalesce(', '||p.name,', '||m.name,''), w.event_date, w.tax_amount from withholding_entries w left join parties p on p.id=w.party_id left join employees m on m.id=w.employee_id where w.client_id=? and w.tax='TDS' and w.challan_id is null and w.tax_amount>0 and w.event_date<=?"
                    + " and case when extract(month from w.event_date)=3 then (date_trunc('month',w.event_date)+interval '1 month')::date+?-1 else (date_trunc('month',w.event_date)+interval '1 month')::date+?-1 end < ? order by w.event_date", client, to, r.integer("marchDay"), r.integer("day"), to);
            return open.isEmpty() ? null : new Finding("TDS_NOT_DEPOSITED", me, Severity.HIGH, "TDS of Rs. " + sum(open) + " is past its deposit date",
                    count(open, "deduction has", "deductions have") + " no challan recorded here. Interest runs for each month of delay, and the expense may be disallowed.", open,
                    Map.of(Specialist.ACCOUNTING, "If it was paid, record the challan.", Specialist.AUDIT, "Late TDS is reported in the tax audit."), tax + "challans");
        });
        c.run(me, "TDS on professional fees", () -> missingTds(me, client, from, to, "TDS.PROFESSIONAL", "'IN-STANDARD:5520'", "Professional and legal fees", "thresholdYear", tax));
        c.run(me, "TDS on rent", () -> missingTds(me, client, from, to, "TDS.RENT.BUILDING", "'IN-STANDARD:5510'", "Rent", "thresholdSingle", tax));
        c.run(me, "TDS on salaries", () -> {
            BigDecimal paid = amount("select coalesce(sum(l.debit-l.credit),0) from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.template_code='IN-STANDARD:5210' and e.entry_type<>'CLOSING' and e.entry_date between ? and ?", client, from, to);
            if (paid.signum() <= 0) throw new NotApplicable("No salaries in the books");
            if (yes("select exists (select 1 from employees where client_id=?)", client)) return null;
            return new Finding("NO_EMPLOYEES", me, Severity.MEDIUM, "Salaries were paid but no employee is listed", "Rs. " + inr(paid) + " of salaries is in the books. Add the employees so that TDS on salary can be worked out.", List.of(), Map.of(), tax + "tds");
        });
        c.run(me, "PAN held for TDS", () -> {
            List<Evidence> none = list("select w.section||coalesce(', '||p.name,', '||m.name,''), w.event_date, w.tax_amount from withholding_entries w left join parties p on p.id=w.party_id left join employees m on m.id=w.employee_id where w.client_id=? and not w.pan_available and w.event_date between ? and ? order by w.event_date", client, from, to);
            return none.isEmpty() ? null : new Finding("TDS_NO_PAN", me, Severity.MEDIUM, count(none, "deduction was", "deductions were") + " made without a PAN", "A higher rate applies without a PAN, and the payee cannot claim the credit easily. Ask for the PAN.", none, Map.of(), tax + "tds");
        });
        c.run(me, "Large payments and receipts in cash", () -> {
            RuleVersion r = rule("IT.CASH_LIMITS", to);
            List<Evidence> cash = list("select * from (select 'Paid in cash: '||max(e.narration), e.entry_date d, sum(l.credit) from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.subtype='CASH' and l.credit>? and e.entry_date between ? and ?"
                    + " and exists (select 1 from journal_entry_lines x join ledger_accounts y on y.id=x.account_id where x.journal_entry_id=e.id and x.debit>0 and (y.account_type='EXPENSE' or y.subtype='PAYABLE')) group by e.id, e.entry_date"
                    + " union all select 'Received in cash: '||max(e.narration), e.entry_date, sum(l.debit) from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.subtype='CASH' and l.debit>=? and e.entry_date between ? and ?"
                    + " and not exists (select 1 from journal_entry_lines x join ledger_accounts y on y.id=x.account_id where x.journal_entry_id=e.id and x.credit>0 and y.subtype='BANK') group by e.id, e.entry_date) z order by d", client, r.num("expensePerDay"), from, to, client, r.num("receipt"), from, to);
            return cash.isEmpty() ? null : new Finding("CASH_LIMIT", me, Severity.HIGH, count(cash, "cash entry is", "cash entries are") + " above the income tax limits",
                    "Expenses paid in cash above Rs. " + inr(r.num("expensePerDay")) + " a day to one person may be disallowed, and receiving Rs. " + inr(r.num("receipt")) + " or more in cash can bring a penalty.", cash, Map.of(Specialist.AUDIT, "These are reported in the tax audit."), books + "cash-book");
        });
        c.run(me, "TDS credit agrees with Form 26AS", () -> {
            int year = from.getMonthValue() >= 4 ? from.getYear() : from.getYear() - 1;
            if (!yes("select exists (select 1 from tax_statement_lines where client_id=? and start_year=?)", client, year)) throw new NotApplicable("No AIS or Form 26AS lines were entered for this year");
            BigDecimal stated = amount("select coalesce(sum(tax_deducted),0) from tax_statement_lines where client_id=? and start_year=? and accepted is not false", client, year);
            BigDecimal books26 = amount("select coalesce(sum(l.debit-l.credit),0) from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.template_code='IN-STANDARD:1150' and e.entry_date between ? and ?", client, from, to);
            return stated.compareTo(books26) == 0 ? null : new Finding("TDS_CREDIT", me, Severity.MEDIUM, "TDS credit differs from the department's statement", "The statement shows Rs. " + inr(stated) + " and the books show Rs. " + inr(books26) + ".", List.of(),
                    Map.of(Specialist.ACCOUNTING, "Check receipts recorded net of TDS."), tax + "statements");
        });
    }

    private Finding missingTds(Specialist me, UUID client, LocalDate from, LocalDate to, String ruleCode, String accounts, String label, String limitField, String tax) {
        BigDecimal limit = rule(ruleCode, to).num(limitField);
        boolean yearly = limitField.equals("thresholdYear");
        String base = " from journal_entry_lines l join journal_entries e on e.id=l.journal_entry_id join ledger_accounts a on a.id=l.account_id where" + POSTED + "and a.template_code=" + accounts + " and e.entry_type<>'CLOSING' and e.entry_date between ? and ?";
        List<Evidence> over = yearly ? list("select '" + label + " for the year', max(e.entry_date), sum(l.debit-l.credit)" + base + " having sum(l.debit-l.credit)>?", client, from, to, limit)
                : list("select '" + label + " of '||to_char(date_trunc('month',e.entry_date),'Mon YYYY'), max(e.entry_date), sum(l.debit-l.credit)" + base + " group by date_trunc('month',e.entry_date) having sum(l.debit-l.credit)>? order by 2", client, from, to, limit);
        if (over.isEmpty() || yes("select exists (select 1 from withholding_entries where client_id=? and rule_code=? and event_date between ? and ?)", client, ruleCode, from, to)) return null;
        return new Finding(ruleCode.replace('.', '_') + "_MISSING", me, Severity.HIGH, label + " above the TDS limit, but no TDS is recorded",
                "Rs. " + sum(over) + " is in the books" + (yearly ? "" : " in " + over.size() + " months above the limit") + ". The limit is Rs. " + inr(limit) + (yearly ? " a year" : " a month") + " per person. Check who was paid and whether the client had to deduct tax.", over,
                Map.of(Specialist.ACCOUNTING, "Record who was paid, so that the limit can be checked for each person.", Specialist.AUDIT, "Missing TDS is reported in the tax audit."), tax + "tds");
    }

    // ---------------------------------------------------------------- audit and compliance

    private void audit(Collector c, UUID client, LocalDate from, LocalDate to) {
        Specialist me = Specialist.AUDIT;
        String tax = "/tax?clientId=" + client + "&tab=";
        c.run(me, "Second person approved the work", () -> {
            List<Evidence> self = list("select * from (select coalesce('Invoice '||i.invoice_number,'Purchase bill '||coalesce(i.supplier_invoice_number,'')), i.invoice_date d, i.grand_total from invoices i where i.client_id=? and i.self_approved and i.invoice_date between ? and ?"
                    + " union all select 'Return '||f.filing_type||' to '||f.period_end, f.period_end, null from tax_filings f where f.client_id=? and f.self_approved and f.period_end between ? and ?"
                    + " union all select 'Journal '||e.entry_number, e.entry_date, e.total_debit from journal_entries e where e.client_id=? and e.status='POSTED' and e.approved_by=e.prepared_by and e.entry_date between ? and ? and not exists (select 1 from invoices i where i.journal_entry_id=e.id)) x order by d", client, from, to, client, from, to, client, from, to);
            return self.isEmpty() ? null : new Finding("SELF_APPROVED", me, Severity.MEDIUM, count(self, "item was", "items were") + " approved by the person who prepared it", "Ask another person to look at these, because nobody else has.", self, Map.of(), "/accounting?clientId=" + client + "&tab=journals");
        });
        c.run(me, "Invoice numbers without gaps", () -> {
            List<Evidence> gaps = list("select 'Missing after '||num, invoice_date, null::numeric from (select invoice_number num, invoice_date, regexp_replace(invoice_number,'[0-9]+$','') pre, substring(invoice_number from '([0-9]+)$')::numeric n, lead(substring(invoice_number from '([0-9]+)$')::numeric)"
                    + " over (partition by gst_registration_id, regexp_replace(invoice_number,'[0-9]+$','') order by substring(invoice_number from '([0-9]+)$')::numeric) nx from invoices where client_id=? and invoice_type='SALES' and invoice_number ~ '[0-9]+$' and invoice_date between ? and ?) t where nx>n+1 order by num", client, from, to);
            return gaps.isEmpty() ? null : new Finding("NUMBER_GAP", me, Severity.MEDIUM, count(gaps, "gap", "gaps") + " in the sales invoice numbers", "GSTR-1 lists the documents issued, and a missing number must be explained.", gaps, Map.of(Specialist.GST, "Report cancelled numbers in the documents table of GSTR-1."), "/accounting?clientId=" + client + "&tab=invoices");
        });
        c.run(me, "Other filings and payments on time", () -> {
            calendar(client, "not like", from);
            List<Evidence> late = list("select title, due_date, null::numeric from work_items where client_id=? and kind='COMPLIANCE' and type_code not like 'GST%' and status in ('PENDING','IN_PROGRESS','REVIEW') and due_date<? and period_end>=? order by due_date", client, to, from);
            return late.isEmpty() ? null : new Finding("COMPLIANCE_OVERDUE", me, Severity.HIGH, count(late, "other filing or payment is", "other filings or payments are") + " overdue", "The oldest was due on " + day(late.getFirst().date()) + ".", late,
                    Map.of(Specialist.INCOME_TAX, "Interest may apply to late advance tax or TDS."), "/compliance?clientId=" + client);
        });
        c.run(me, "Notices answered", () -> {
            List<Evidence> open = list("select tax||' notice '||reference_no, reply_due, demand from tax_notices where client_id=? and status not in ('REPLIED','CLOSED') order by reply_due", client);
            if (open.isEmpty()) return null;
            boolean soon = open.stream().anyMatch(e -> !LocalDate.parse(e.date()).isAfter(to.plusDays(14)));
            return new Finding("NOTICE_OPEN", me, soon ? Severity.HIGH : Severity.MEDIUM, count(open, "notice is", "notices are") + " waiting for a reply", "The first reply is due on " + day(open.getFirst().date()) + ".", open,
                    Map.of(Specialist.GST, "Check the returns of the notice period.", Specialist.INCOME_TAX, "Check the figures the notice questions."), tax + "notices");
        });
        c.run(me, "Identity papers verified", () -> {
            if (!yes("select exists (select 1 from kyc_items where client_id=?)", client)) return new Finding("KYC_NONE", me, Severity.LOW, "No identity papers are on file", "The checklist of identity papers has not been started for this client.", List.of(), Map.of(), "/clients/" + client);
            List<Evidence> open = list("select label, expires_on, null::numeric from kyc_items where client_id=? and (status not in ('VERIFIED','NOT_APPLICABLE') or expires_on<?) order by label", client, to);
            return open.isEmpty() ? null : new Finding("KYC_OPEN", me, Severity.LOW, count(open, "identity paper is", "identity papers are") + " not verified or out of date", "Complete the checklist on the client's page.", open, Map.of(), "/clients/" + client);
        });
        c.run(me, "Entries recorded close to their date", () -> {
            Long all = jdbc.queryForObject("select count(*) from journal_entries e where" + POSTED + "and e.entry_date between ? and ?", Long.class, client, from, to);
            List<Evidence> late = list("select 'Journal '||e.entry_number||', posted '||e.posted_at::date, e.entry_date, e.total_debit from journal_entries e where" + POSTED + "and e.entry_date between ? and ? and e.posted_at::date-e.entry_date>60 order by e.entry_date", client, from, to);
            return late.isEmpty() ? null : new Finding("LATE_ENTRIES", me, Severity.LOW, count(late, "entry was", "entries were") + " posted more than 60 days after the date", "That is out of " + all + " entries this year. Normal when old books are brought in; otherwise ask why.", late, Map.of(), "/accounting?clientId=" + client + "&tab=journals");
        });
    }

    // ---------------------------------------------------------------- helpers

    /** Without due dates nothing can be overdue, which must not look like "all filed". */
    private void calendar(UUID client, String like, LocalDate from) {
        if (!yes("select exists (select 1 from work_items where client_id=? and kind='COMPLIANCE' and type_code " + like + " 'GST%' and period_end>=?)", client, from))
            throw ApiException.conflict("NO_CALENDAR", "The client's calendar of due dates has not been created. Create it under Compliance & Tasks.");
    }

    /** A check that rests on a rule nobody has approved is reported as not checked. */
    private RuleVersion rule(String code, LocalDate on) {
        RuleVersion r = rules.resolve(code, on);
        rules.requireApproved(r);
        return r;
    }

    private static final RowMapper<Evidence> ROW = (rs, i) -> new Evidence(rs.getString(1), rs.getObject(2, LocalDate.class) == null ? null : rs.getObject(2, LocalDate.class).toString(),
            rs.getBigDecimal(3) == null ? null : rs.getBigDecimal(3).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());

    private List<Evidence> list(String sql, Object... args) {
        return jdbc.query(sql, ROW, args);
    }

    private boolean yes(String sql, Object... args) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, args));
    }

    private BigDecimal amount(String sql, Object... args) {
        return jdbc.queryForObject(sql, BigDecimal.class, args).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private static String count(List<?> list, String one, String many) {
        return list.size() + " " + (list.size() == 1 ? one : many);
    }

    private static String sum(List<Evidence> list) {
        return inr(list.stream().filter(e -> e.amount() != null).map(e -> new BigDecimal(e.amount())).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private static String max(List<Evidence> list) {
        return inr(list.stream().map(e -> new BigDecimal(e.amount())).max(BigDecimal::compareTo).orElseThrow());
    }

    /** 1234567.50 as 12,34,567.50; whole rupees without decimals. */
    static String inr(BigDecimal value) {
        String s = value.setScale(2, java.math.RoundingMode.HALF_UP).abs().toPlainString(), whole = s.substring(0, s.length() - 3), end = s.substring(s.length() - 3);
        String grouped = whole.length() <= 3 ? whole : whole.substring(0, whole.length() - 3).replaceAll("(?<=\\d)(?=(\\d\\d)+$)", ",") + "," + whole.substring(whole.length() - 3);
        return (value.signum() < 0 ? "-" : "") + grouped + (end.equals(".00") ? "" : end);
    }

    private static String day(String iso) {
        return LocalDate.parse(iso).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.ENGLISH));
    }

    /** Stored evidence is cut short; the count in the title is always complete. */
    static List<Evidence> shown(List<Evidence> all) {
        return all.size() <= SHOWN ? all : all.subList(0, SHOWN);
    }

    static Map<String, String> affects(Finding f) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Specialist s : Specialist.values()) if (f.affects().containsKey(s)) m.put(s.name(), f.affects().get(s));
        return m;
    }
}
