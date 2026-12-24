package com.taxpilot.budgets;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** Yearly budget per income and expense ledger, compared with posted figures. */
@Service
public class BudgetService {

    public record Row(UUID accountId, String code, String name, String accountType, String budget, String actual, String expectedToDate, String variance, String usedPercent) {
    }

    public record BudgetRequest(@NotNull UUID clientId, int startYear, @NotNull Map<UUID, String> amounts) {
    }

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final AuditService audit;

    public BudgetService(JdbcTemplate jdbc, ClientService clients, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.audit = audit;
    }

    /** Variance is actual less the budget for the months that have passed. */
    @Transactional(readOnly = true)
    public List<Row> list(UUID clientId, int startYear, LocalDate asOf) {
        clients.find(clientId);
        LocalDate from = LocalDate.of(startYear, 4, 1), end = from.plusYears(1).minusDays(1), to = asOf.isAfter(end) ? end : asOf;
        int months = to.isBefore(from) ? 0 : (to.getYear() - startYear) * 12 + to.getMonthValue() - 3;
        return jdbc.query("""
                select a.id, a.code, a.name, a.account_type, b.amount, coalesce((select sum(case when a.account_type='INCOME' then l.credit-l.debit else l.debit-l.credit end) from journal_entry_lines l
                  join journal_entries j on j.id=l.journal_entry_id where l.account_id=a.id and j.status in ('POSTED','REVERSED') and j.entry_type<>'CLOSING' and j.entry_date between ? and ?),0) actual
                from ledger_accounts a left join budgets b on b.account_id=a.id and b.start_year=? where a.client_id=? and not a.is_group and a.account_type in ('INCOME','EXPENSE') and (a.active or b.amount is not null) order by a.code""",
                (rs, i) -> {
                    BigDecimal budget = rs.getBigDecimal("amount"), actual = rs.getBigDecimal("actual");
                    BigDecimal due = budget == null ? null : budget.multiply(BigDecimal.valueOf(months)).divide(new BigDecimal("12"), 2, RoundingMode.HALF_UP);
                    return new Row(rs.getObject("id", UUID.class), rs.getString("code"), rs.getString("name"), rs.getString("account_type"), budget == null ? null : Money.str(budget), Money.str(actual), due == null ? null : Money.str(due),
                            due == null ? null : Money.str(actual.subtract(due)), budget == null || budget.signum() == 0 ? null : actual.multiply(new BigDecimal("100")).divide(budget, 1, RoundingMode.HALF_UP).toPlainString());
                }, from, to, startYear, clientId);
    }

    @Transactional
    public List<Row> save(BudgetRequest r) {
        clients.findOpen(r.clientId());
        r.amounts().forEach((account, raw) -> {
            if (jdbc.queryForObject("select count(*) from ledger_accounts where id=? and client_id=? and not is_group and account_type in ('INCOME','EXPENSE')", Long.class, account, r.clientId()) == 0) {
                throw ApiException.field("amounts", "Budgets are for income and expense ledgers of this client");
            }
            if (raw == null || raw.isBlank()) {
                jdbc.update("delete from budgets where client_id=? and start_year=? and account_id=?", r.clientId(), r.startYear(), account);
                return;
            }
            BigDecimal amount = Money.parse(raw, "amounts");
            if (amount.signum() < 0) throw ApiException.field("amounts", "Enter zero or a positive amount");
            jdbc.update("insert into budgets (client_id, organisation_id, start_year, account_id, amount) values (?,?,?,?,?) on conflict (client_id, start_year, account_id) do update set amount=excluded.amount", r.clientId(),
                    Organisations.current(), r.startYear(), account, amount);
        });
        audit.record("BUDGET_SAVED", "CLIENT", r.clientId(), r.clientId(), Map.of("year", r.startYear(), "accounts", r.amounts().size()));
        return list(r.clientId(), r.startYear(), LocalDate.now());
    }

    @RestController
    @RequestMapping("/api/v1/budgets")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public static class Controller {

        private final BudgetService service;

        public Controller(BudgetService service) {
            this.service = service;
        }

        @GetMapping
        public List<Row> list(@RequestParam UUID clientId, @RequestParam int startYear, @RequestParam(required = false) LocalDate asOf) {
            return service.list(clientId, startYear, asOf == null ? LocalDate.now() : asOf);
        }

        @PutMapping
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public List<Row> save(@Valid @RequestBody BudgetRequest r) {
            return service.save(r);
        }
    }
}
