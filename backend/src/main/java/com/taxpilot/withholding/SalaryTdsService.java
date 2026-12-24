package com.taxpilot.withholding;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.accounting.Money;
import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.incometax.SalaryEstimate;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.withholding.WithholdingService.Entry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Employees of a client and tax on their salaries at the average rate of the year (s.392 of the 2025 Act, s.192 before). */
@Service
public class SalaryTdsService {

    /** @param declared see {@link SalaryEstimate}; also salaryExpected, previousSalary and previousTds */
    public record EmployeeRequest(UUID clientId, @NotBlank @Size(max = 75) String name, String pan, LocalDate joinedOn, LocalDate leftOn, @NotBlank String monthlySalary, Map<String, String> declared, Boolean active) {
    }

    public record Employee(UUID id, String name, String panMasked, LocalDate joinedOn, LocalDate leftOn, String monthlySalary, JsonNode declared, boolean active, String paidThisYear, String deductedThisYear) {
    }

    public record SalaryRequest(@NotNull UUID employeeId, @NotNull LocalDate eventDate, @NotBlank String amount) {
    }

    public record RunRequest(@NotNull UUID clientId, @NotNull LocalDate eventDate) {
    }

    public record RunResult(int recorded, List<String> skipped) {
    }

    public record Preview(String estimatedSalary, String estimatedIncome, String yearTax, String alreadyDeducted, String rate, String taxAmount, String net, String reason, boolean provisional) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ClientService clients;
    private final RuleService rules;
    private final SalaryEstimate estimates;
    private final WithholdingService withholding;
    private final FieldEncryptor encryptor;
    private final AuditService audit;

    public SalaryTdsService(JdbcTemplate jdbc, JsonMapper json, ClientService clients, RuleService rules, SalaryEstimate estimates, WithholdingService withholding, FieldEncryptor encryptor, AuditService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.clients = clients;
        this.rules = rules;
        this.estimates = estimates;
        this.withholding = withholding;
        this.encryptor = encryptor;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Employee> employees(UUID clientId) {
        clients.find(clientId);
        LocalDate from = WithholdingService.fyStart(LocalDate.now());
        return jdbc.query("""
                select e.*, coalesce(sum(w.amount),0) paid, coalesce(sum(w.tax_amount),0) tax from employees e left join withholding_entries w on w.employee_id = e.id and w.event_date >= ?
                where e.client_id = ? group by e.id order by e.active desc, lower(e.name)""", (rs, i) -> new Employee(rs.getObject("id", UUID.class), rs.getString("name"), WithholdingService.masked(rs.getString("pan_last4")),
                rs.getObject("joined_on", LocalDate.class), rs.getObject("left_on", LocalDate.class), Money.str(rs.getBigDecimal("monthly_salary")), json.readTree(rs.getString("declared")), rs.getBoolean("active"),
                Money.str(rs.getBigDecimal("paid")), Money.str(rs.getBigDecimal("tax"))), from, clientId);
    }

    @Transactional
    public Employee save(UUID id, EmployeeRequest r) {
        UUID client = id == null ? r.clientId() : jdbc.queryForList("select client_id from employees where id = ?", UUID.class, id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Employee"));
        if (client == null) throw ApiException.field("clientId", "Choose the client");
        clients.findOpen(client);
        String pan = r.pan() == null || r.pan().isBlank() ? null : r.pan().trim().toUpperCase();
        if (pan != null && !pan.matches("[A-Z]{3}P[A-Z][0-9]{4}[A-Z]")) throw ApiException.field("pan", "Enter a person's PAN, for example ABCPE1234F");
        if (r.leftOn() != null && r.joinedOn() != null && r.leftOn().isBefore(r.joinedOn())) throw ApiException.field("leftOn", "The last day is before the joining date");
        BigDecimal monthly = Money.parse(r.monthlySalary(), "monthlySalary");
        JsonNode declared = json.valueToTree(r.declared() == null ? Map.of() : r.declared());
        estimates.of(WithholdingService.fyStart(LocalDate.now()).plusYears(1).minusDays(1), monthly.multiply(new BigDecimal("12")), declared); // rejects amounts that cannot be read
        UUID key = id == null ? UUID.randomUUID() : id;
        if (id == null) jdbc.update("insert into employees (id, organisation_id, client_id, name, monthly_salary) values (?,?,?,?,?)", key, Organisations.current(), client, r.name().trim(), monthly);
        jdbc.update("update employees set name=?, joined_on=?, left_on=?, monthly_salary=?, declared=?::jsonb, active=?, updated_at=now() where id=?", r.name().trim(), r.joinedOn(), r.leftOn(), monthly, declared.toString(),
                r.active() == null || r.active(), key);
        // An empty PAN on an existing employee means "unchanged"; the stored one is never sent to the screen.
        if (pan != null) jdbc.update("update employees set pan_encrypted=?, pan_last4=? where id=?", encryptor.encryptString(pan), pan.substring(6), key);
        audit.record(id == null ? "EMPLOYEE_ADDED" : "EMPLOYEE_CHANGED", "EMPLOYEE", key, client, Map.of("name", r.name().trim()));
        return employees(client).stream().filter(e -> e.id().equals(key)).findFirst().orElseThrow();
    }

    private record Calc(UUID client, String name, boolean pan, RuleVersion rule, SalaryEstimate.Estimate estimate, BigDecimal salary, BigDecimal deducted, BigDecimal amount, BigDecimal rate, BigDecimal tax, String reason) {
    }

    private Calc calculate(SalaryRequest r) {
        Map<String, Object> e = jdbc.queryForList("select * from employees where id = ?", r.employeeId()).stream().findFirst().orElseThrow(() -> ApiException.field("employeeId", "Employee not found"));
        UUID client = (UUID) e.get("client_id");
        clients.find(client);
        LocalDate on = r.eventDate(), from = WithholdingService.fyStart(on), end = from.plusYears(1).minusDays(1);
        LocalDate left = e.get("left_on") == null ? null : ((java.sql.Date) e.get("left_on")).toLocalDate(), joined = e.get("joined_on") == null ? null : ((java.sql.Date) e.get("joined_on")).toLocalDate();
        if (joined != null && on.isBefore(joined)) throw ApiException.field("eventDate", "This is before the joining date");
        BigDecimal amount = Money.parse(r.amount(), "amount");
        if (amount.signum() <= 0) throw ApiException.field("amount", "Enter an amount above zero");
        JsonNode declared = json.readTree(e.get("declared").toString());
        Map<String, Object> y = jdbc.queryForMap("select coalesce(sum(amount),0) a, coalesce(sum(tax_amount),0) t from withholding_entries where employee_id=? and event_date between ? and ?", r.employeeId(), from, end);
        BigDecimal paid = (BigDecimal) y.get("a"), deducted = (BigDecimal) y.get("t");
        LocalDate last = left != null && left.isBefore(end) ? left : end;
        long months = Math.max(0, ChronoUnit.MONTHS.between(YearMonth.from(on), YearMonth.from(last)));
        BigDecimal ahead = ((BigDecimal) e.get("monthly_salary")).multiply(BigDecimal.valueOf(months)).add(money(declared, "salaryExpected"));
        BigDecimal salary = paid.add(amount).add(ahead).add(money(declared, "previousSalary"));
        SalaryEstimate.Estimate est = estimates.of(end, salary, declared);
        // What is still to be deducted is spread over the salary still to be paid, so earlier differences correct themselves.
        BigDecimal left2 = est.tax().subtract(deducted).subtract(money(declared, "previousTds")).max(BigDecimal.ZERO);
        BigDecimal tax = left2.multiply(amount).divide(amount.add(ahead), 0, RoundingMode.HALF_UP);
        RuleVersion rule = rules.resolve("TDS.SALARY", on);
        boolean pan = e.get("pan_encrypted") != null;
        String reason = tax.signum() == 0 ? "No tax on the estimated income of the year" : "Average rate on the estimated income of the year";
        BigDecimal least = RuleMath.percent(amount, rule.num("noPanRate")).setScale(0, RoundingMode.HALF_UP);
        if (!pan && tax.signum() > 0 && least.compareTo(tax) > 0) {
            tax = least;
            reason = "Higher rate: PAN not available";
        }
        BigDecimal rate = tax.multiply(new BigDecimal("100")).divide(amount, 3, RoundingMode.HALF_UP);
        return new Calc(client, (String) e.get("name"), pan, rule, est, salary, deducted, amount, rate, tax.setScale(2), reason);
    }

    private static BigDecimal money(JsonNode n, String field) {
        String t = n.path(field).asString("");
        return t.isBlank() ? Money.ZERO : Money.parse(t, field);
    }

    @Transactional(readOnly = true)
    public Preview preview(SalaryRequest r) {
        Calc c = calculate(r);
        return new Preview(Money.str(c.salary), Money.str(c.estimate.income()), Money.str(c.estimate.tax()), Money.str(c.deducted), c.rate.stripTrailingZeros().toPlainString(), Money.str(c.tax), Money.str(c.amount.subtract(c.tax)), c.reason,
                c.rule.provisional() || c.estimate.rules().stream().anyMatch(RuleVersion::provisional));
    }

    @Transactional
    public Entry record(SalaryRequest r) {
        Calc c = calculate(r);
        return withholding.save(new WithholdingService.NewEntry("SALARY", c.client, null, r.employeeId(), c.name, c.rule, true, c.pan, r.eventDate(), c.amount, c.tax.signum() == 0 ? Money.ZERO : c.amount, c.rate, c.tax, c.reason, "2140",
                Map.of("estimatedIncome", Money.str(c.estimate.income()), "yearTax", Money.str(c.estimate.tax()))), c.estimate.rules().toArray(RuleVersion[]::new));
    }

    /** Records the usual monthly salary of everyone who has none in that month yet. */
    @Transactional
    public RunResult run(RunRequest r) {
        clients.find(r.clientId());
        YearMonth month = YearMonth.from(r.eventDate());
        List<String> skipped = new ArrayList<>();
        int n = 0;
        for (var e : jdbc.queryForList("select e.id, e.name, e.monthly_salary, exists (select 1 from withholding_entries w where w.employee_id=e.id and w.event_date between ? and ?) done from employees e where e.client_id=? and e.active "
                + "and (e.joined_on is null or e.joined_on <= ?) and (e.left_on is null or e.left_on >= ?) order by e.name", month.atDay(1), month.atEndOfMonth(), r.clientId(), r.eventDate(), month.atDay(1))) {
            if ((Boolean) e.get("done")) skipped.add(e.get("name") + ": already recorded this month");
            else if (((BigDecimal) e.get("monthly_salary")).signum() == 0) skipped.add(e.get("name") + ": no monthly salary");
            else {
                record(new SalaryRequest((UUID) e.get("id"), r.eventDate(), Money.str((BigDecimal) e.get("monthly_salary"))));
                n++;
            }
        }
        return new RunResult(n, skipped);
    }

    @RestController
    @RequestMapping("/api/v1/withholding")
    @PreAuthorize("hasAuthority('TAX_READ')")
    static class Controller {
        private final SalaryTdsService service;

        Controller(SalaryTdsService service) {
            this.service = service;
        }

        @GetMapping("/employees")
        List<Employee> employees(@RequestParam UUID clientId) {
            return service.employees(clientId);
        }

        @PostMapping("/employees")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        Employee add(@Valid @RequestBody EmployeeRequest r) {
            return service.save(null, r);
        }

        @PutMapping("/employees/{id}")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        Employee change(@PathVariable UUID id, @Valid @RequestBody EmployeeRequest r) {
            return service.save(id, r);
        }

        @PostMapping("/salaries/preview")
        Preview preview(@Valid @RequestBody SalaryRequest r) {
            return service.preview(r);
        }

        @PostMapping("/salaries")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        Entry record(@Valid @RequestBody SalaryRequest r) {
            return service.record(r);
        }

        @PostMapping("/salaries/run")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        RunResult run(@Valid @RequestBody RunRequest r) {
            return service.run(r);
        }
    }
}
