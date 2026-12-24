package com.taxpilot.work;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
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

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.EntityType;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.notifications.NotificationService;
import com.taxpilot.rules.RuleApprovedEvent;
import com.taxpilot.rules.RuleMath;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** The compliance calendar (generated from the client's registrations and the due-date rules) and office tasks. */
@Service
public class WorkService {

    private static final Logger log = LoggerFactory.getLogger(WorkService.class);
    static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");
    /** States whose quarterly GSTR-3B falls due on the 22nd; the rest on the 24th. */
    private static final java.util.Set<String> GROUP_A = java.util.Set.of("22", "23", "24", "26", "27", "29", "30", "31", "32",
            "33", "34", "35", "36", "37");
    private static final String OPEN = "('PENDING','IN_PROGRESS','REVIEW')";

    public record WorkItem(UUID id, UUID clientId, String clientName, String kind, String typeCode, String title, String description,
                           String gstin, LocalDate periodStart, LocalDate periodEnd, LocalDate dueDate, boolean dueDateProvisional,
                           String status, String priority, UUID assigneeId, String assigneeName, LocalDate completedOn,
                           String referenceNo, boolean overdue, long version) {
    }

    public record Summary(long overdue, long dueToday, long dueThisWeek, long open, long mine, long doneThisMonth) {
    }

    public record TaskRequest(UUID clientId, @NotBlank @Size(max = 200) String title, @Size(max = 2000) String description,
                              @NotNull LocalDate dueDate, @Pattern(regexp = "LOW|NORMAL|HIGH") String priority, UUID assigneeId) {
    }

    public record UpdateRequest(@NotBlank @Pattern(regexp = "PENDING|IN_PROGRESS|REVIEW|DONE|NOT_APPLICABLE") String status,
                                @Pattern(regexp = "LOW|NORMAL|HIGH") String priority, UUID assigneeId, LocalDate dueDate,
                                LocalDate completedOn, @Size(max = 100) String referenceNo, @Size(max = 2000) String description,
                                @NotNull Long version) {
    }

    public record TaxProfile(boolean businessIncome, boolean taxAudit, boolean tdsApplicable, boolean tcsApplicable,
                             boolean advanceTax, String previousTurnover) {
    }

    private final JdbcTemplate jdbc;
    private final RuleService rules;
    private final ClientService clients;
    private final NotificationService notifications;
    private final AuditService audit;
    private final TenantContext tenants;

    public WorkService(JdbcTemplate jdbc, RuleService rules, ClientService clients, NotificationService notifications,
                       AuditService audit, TenantContext tenants) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.clients = clients;
        this.notifications = notifications;
        this.audit = audit;
        this.tenants = tenants;
    }

    // ------------------------------------------------------------ calendar generation

    @Transactional
    public int generate(UUID clientId, String financialYear) {
        Client c = clients.find(clientId);
        int created = generateFor(c.getId(), c.getEntityType(), c.getTan(), startYear(financialYear));
        audit.record("COMPLIANCE_GENERATED", "CLIENT", clientId, clientId, Map.of("financialYear", financialYear, "created", created));
        return created;
    }

    private int generateFor(UUID clientId, EntityType entity, String tan, int startYear) {
        TaxProfile p = profile(clientId);
        LocalDate fyStart = LocalDate.of(startYear, 4, 1), fyEnd = LocalDate.of(startYear + 1, 3, 31);
        int n = 0;
        record Reg(UUID id, String state, String type, String frequency, LocalDate from) {
        }
        for (Reg g : jdbc.query("select id, state_code, registration_type, filing_frequency, effective_date from gst_registrations "
                + "where client_id = ? and status = 'ACTIVE'", (rs, i) -> new Reg(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getObject(5, LocalDate.class)), clientId)) {
            boolean monthly = "MONTHLY".equals(g.frequency);
            if ("COMPOSITION".equals(g.type)) {
                for (int q = 0; q < 4; q++) n += add(clientId, "DUE.CMP08", "CMP-08", g.id, g.from, fyStart.plusMonths(3L * q), 3);
                n += add(clientId, "DUE.GSTR4", "GSTR-4 annual return", g.id, g.from, fyStart, 12);
                continue;
            }
            if (!"REGULAR".equals(g.type) && !g.type.startsWith("SEZ")) continue; // other types file returns not covered here
            String threeB = "DUE.GSTR3B.QUARTERLY." + (GROUP_A.contains(g.state) ? "A" : "B");
            if (monthly) {
                for (int m = 0; m < 12; m++) {
                    n += add(clientId, "DUE.GSTR1.MONTHLY", "GSTR-1", g.id, g.from, fyStart.plusMonths(m), 1);
                    n += add(clientId, "DUE.GSTR3B.MONTHLY", "GSTR-3B", g.id, g.from, fyStart.plusMonths(m), 1);
                }
            } else {
                for (int q = 0; q < 4; q++) {
                    n += add(clientId, "DUE.GSTR1.QUARTERLY", "GSTR-1", g.id, g.from, fyStart.plusMonths(3L * q), 3);
                    n += add(clientId, threeB, "GSTR-3B", g.id, g.from, fyStart.plusMonths(3L * q), 3);
                }
            }
            n += add(clientId, "DUE.GSTR9", "GSTR-9 annual return", g.id, g.from, fyStart, 12);
        }
        if (tan != null || p.tdsApplicable() || p.tcsApplicable()) {
            for (int m = 0; m < 12; m++) n += add(clientId, "DUE.TDS.PAYMENT", "TDS / TCS deposit", null, null, fyStart.plusMonths(m), 1);
            for (int q = 0; q < 4; q++) {
                n += add(clientId, "DUE.TDS.STATEMENT", "Quarterly TDS statement", null, null, fyStart.plusMonths(3L * q), 3);
                if (p.tcsApplicable()) {
                    n += add(clientId, "DUE.TCS.STATEMENT", "Quarterly TCS statement", null, null, fyStart.plusMonths(3L * q), 3);
                }
            }
        }
        boolean company = entity == EntityType.PRIVATE_LIMITED || entity == EntityType.PUBLIC_LIMITED || entity == EntityType.ONE_PERSON_COMPANY;
        String itr = company || p.taxAudit() ? "DUE.ITR.AUDIT" : p.businessIncome() ? "DUE.ITR.BUSINESS" : "DUE.ITR.GENERAL";
        n += add(clientId, itr, "Income tax return", null, null, fyStart, 12);
        if (p.taxAudit()) n += add(clientId, "DUE.TAX_AUDIT", "Tax audit report", null, null, fyStart, 12);
        if (p.advanceTax()) {
            RuleVersion adv = rules.resolve("DUE.ADVANCE_TAX", fyEnd);
            for (var row : adv.rows("items")) {
                int month = Integer.parseInt(row.path("month").asString()), day = Integer.parseInt(row.path("day").asString());
                LocalDate due = LocalDate.of(month < 4 ? startYear + 1 : startYear, month, day);
                n += insert(clientId, "ADVANCE_TAX." + row.path("instalment").asString(), "Advance tax, instalment "
                        + row.path("instalment").asString() + " (" + row.path("cumulativePercent").asString() + "% by this date)",
                        null, fyStart, fyEnd, due, adv);
            }
        }
        return n;
    }

    private int add(UUID clientId, String rule, String title, UUID reg, LocalDate registeredFrom, LocalDate start, int months) {
        LocalDate end = start.plusMonths(months).minusDays(1);
        if (registeredFrom != null && registeredFrom.isAfter(end)) return 0;
        RuleVersion r = rules.resolve(rule, end);
        String period = months == 1 ? " " + YearMonth.from(end).format(java.time.format.DateTimeFormatter.ofPattern("MMM yyyy", java.util.Locale.ENGLISH))
                : months == 3 ? " Q" + ((end.getMonthValue() + 8) / 3 % 4 + 1) + " " + fyLabel(start) : " " + fyLabel(start);
        return insert(clientId, rule.substring(4), title + period, reg, start, end, RuleMath.dueDate(r, end), r);
    }

    private int insert(UUID clientId, String type, String title, UUID reg, LocalDate from, LocalDate to, LocalDate due, RuleVersion r) {
        return jdbc.update("""
                insert into work_items (organisation_id, client_id, kind, type_code, title, gst_registration_id, period_start, period_end,
                  due_date, due_rule_version_id, assignee_id)
                select c.organisation_id, c.id, 'COMPLIANCE', ?, ?, ?, ?, ?, ?, ?, c.accountant_id from clients c where c.id = ?
                on conflict do nothing""", type, title, reg, from, to, due, r.id(), clientId);
    }

    /** An approved due-date amendment moves open items of every firm to the new date in the same transaction. */
    @EventListener
    void onRuleApproved(RuleApprovedEvent e) {
        record Item(UUID id, LocalDate periodEnd) {
        }
        String code = jdbc.queryForObject("select code from tax_rules where id = ?", String.class, e.ruleId());
        if (!code.startsWith("DUE.") || code.equals("DUE.ADVANCE_TAX")) return;
        for (Item i : jdbc.query("""
                select i.id, i.period_end from work_items i join tax_rule_versions o on o.id = i.due_rule_version_id
                join tax_rule_versions n on n.id = ? where o.rule_id = n.rule_id and i.status in %s and i.period_end >= n.effective_from
                  and (n.effective_to is null or i.period_end <= n.effective_to)""".formatted(OPEN),
                (rs, n) -> new Item(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class)), e.versionId())) {
            RuleVersion r = rules.resolve(code, i.periodEnd);
            jdbc.update("update work_items set due_date=?, due_rule_version_id=?, updated_at=now(), version=version+1 where id=?",
                    RuleMath.dueDate(r, i.periodEnd), r.id(), i.id);
        }
    }

    // ------------------------------------------------------------ daily job

    @Scheduled(cron = "0 0 7 * * *", zone = "Asia/Kolkata")
    public void daily() {
        runDaily(LocalDate.now(IST));
    }

    /** Extends every active client's calendar and sends one reminder per person per day. */
    public void runDaily(LocalDate today) {
        List<UUID> firms = tenants.asSystem(() -> jdbc.queryForList("select id from organisations where status = 'ACTIVE'", UUID.class));
        for (UUID firm : firms) {
            try {
                tenants.inFirm(firm, () -> {
                    int year = today.getMonthValue() >= 4 ? today.getYear() : today.getYear() - 1;
                    jdbc.query("select id, entity_type, tan from clients where status = 'ACTIVE'", (rs, i) -> new Object[]{
                            rs.getObject(1, UUID.class), EntityType.valueOf(rs.getString(2)), rs.getString(3)})
                            .forEach(c -> generateFor((UUID) c[0], (EntityType) c[1], (String) c[2], year));
                    remind(today);
                    return null;
                });
            } catch (RuntimeException e) { // one firm's problem must not stop the others
                log.error("Daily compliance job failed for firm {}", firm, e);
            }
        }
    }

    private void remind(LocalDate today) {
        jdbc.query("""
                select i.assignee_id, count(*) filter (where i.due_date < ?) overdue, count(*) filter (where i.due_date = ?) today,
                  count(*) filter (where i.due_date > ? and i.due_date <= ?) soon
                from work_items i join users u on u.id = i.assignee_id and u.active
                where i.status in %s and i.due_date <= ? group by i.assignee_id""".formatted(OPEN), (rs, n) -> new Object[]{
                        rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getLong(4)},
                today, today, today, today.plusDays(7), today.plusDays(7)).forEach(r -> {
            long overdue = (long) r[1], now = (long) r[2], soon = (long) r[3];
            notifications.notify(List.of((UUID) r[0]), "DUE_DATES", overdue + now > 0 ? "URGENT" : "WARNING",
                    "Your deadlines: " + now + " due today, " + soon + " in the next 7 days, " + overdue + " overdue", null,
                    "/compliance?mine=1", "due:" + today);
        });
    }

    // ------------------------------------------------------------ queries and changes

    private static final String SELECT = """
            select i.*, c.display_name, g.gstin, u.full_name, v.status rule_status from work_items i
            left join clients c on c.id = i.client_id left join gst_registrations g on g.id = i.gst_registration_id
            left join users u on u.id = i.assignee_id left join tax_rule_versions v on v.id = i.due_rule_version_id
            """;

    @Transactional(readOnly = true)
    public List<WorkItem> list(UUID clientId, LocalDate from, LocalDate to, String status, boolean mine, String kind) {
        List<Object> args = new ArrayList<>();
        StringBuilder w = new StringBuilder(" where true");
        if (clientId != null) { w.append(" and i.client_id = ?"); args.add(clientId); }
        if (from != null) { w.append(" and i.due_date >= ?"); args.add(from); }
        if (to != null) { w.append(" and i.due_date <= ?"); args.add(to); }
        if ("OPEN".equals(status)) w.append(" and i.status in ").append(OPEN);
        else if (status != null) { w.append(" and i.status = ?"); args.add(status); }
        if (kind != null) { w.append(" and i.kind = ?"); args.add(kind); }
        if (mine) { w.append(" and i.assignee_id = ?"); args.add(CurrentUser.require().id()); }
        return jdbc.query(SELECT + w + " order by i.due_date, c.display_name, i.title limit 1000", (rs, i) -> map(rs), args.toArray());
    }

    @Transactional(readOnly = true)
    public Summary summary() {
        LocalDate t = LocalDate.now(IST);
        return jdbc.queryForObject("""
                select count(*) filter (where status in %1$s and due_date < ?), count(*) filter (where status in %1$s and due_date = ?),
                  count(*) filter (where status in %1$s and due_date between ? and ?), count(*) filter (where status in %1$s),
                  count(*) filter (where status in %1$s and assignee_id = ? and due_date <= ?),
                  count(*) filter (where status = 'DONE' and completed_on >= ?) from work_items""".formatted(OPEN),
                (rs, i) -> new Summary(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6)),
                t, t, t, t.plusDays(7), CurrentUser.require().id(), t.plusDays(30), t.withDayOfMonth(1));
    }

    @Transactional
    public WorkItem createTask(TaskRequest r) {
        if (r.clientId() != null) clients.find(r.clientId());
        requireStaff(r.assigneeId());
        CurrentUser me = CurrentUser.require();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into work_items (id, organisation_id, client_id, kind, type_code, title, description, due_date, priority, assignee_id, created_by)
                values (?,?,?,'TASK','TASK',?,?,?,?,?,?)""", id, Organisations.current(), r.clientId(), r.title().trim(), r.description(),
                r.dueDate(), r.priority() == null ? "NORMAL" : r.priority(), r.assigneeId(), me.id());
        audit.record("TASK_CREATED", "WORK_ITEM", id, r.clientId(), Map.of("title", r.title().trim()));
        tellAssignee(id, r.assigneeId(), r.title().trim(), r.dueDate(), 0);
        return get(id);
    }

    @Transactional
    public WorkItem update(UUID id, UpdateRequest r) {
        WorkItem i = get(id);
        CurrentUser me = CurrentUser.require();
        requireStaff(r.assigneeId());
        boolean done = r.status().equals("DONE");
        String ref = r.referenceNo() == null || r.referenceNo().isBlank() ? null : r.referenceNo().trim();
        if (done && i.kind().equals("COMPLIANCE") && ref == null) {
            throw ApiException.field("referenceNo", "Enter the ARN, acknowledgement or challan number from the official portal");
        }
        LocalDate on = done ? (r.completedOn() == null ? LocalDate.now(IST) : r.completedOn()) : null;
        if (on != null && on.isAfter(LocalDate.now(IST))) throw ApiException.field("completedOn", "The completion date cannot be in the future");
        if (r.dueDate() != null && !r.dueDate().equals(i.dueDate()) && i.kind().equals("COMPLIANCE")) {
            throw ApiException.field("dueDate", "Statutory due dates come from the tax rules");
        }
        int n = jdbc.update("""
                update work_items set status=?, priority=?, assignee_id=?, due_date=?, completed_on=?, completed_by=?, reference_no=?,
                  description=?, updated_at=now(), version=version+1 where id=? and version=?""", r.status(),
                r.priority() == null ? i.priority() : r.priority(), r.assigneeId(), r.dueDate() == null ? i.dueDate() : r.dueDate(), on,
                done ? me.id() : null, ref, r.description(), id, r.version());
        if (n == 0) throw ApiException.conflict("STALE_VERSION", "Someone else changed this item. Reload and try again.");
        Map<String, Object> d = new java.util.LinkedHashMap<>(Map.of("title", i.title(), "from", i.status(), "to", r.status()));
        if (ref != null) d.put("reference", ref);
        audit.record("WORK_ITEM_UPDATED", "WORK_ITEM", id, i.clientId(), d);
        if (r.assigneeId() != null && !r.assigneeId().equals(i.assigneeId())) tellAssignee(id, r.assigneeId(), i.title(), i.dueDate(), r.version() + 1);
        return get(id);
    }

    /** Called by the return modules when a filing is recorded, so the calendar needs no second entry. */
    @Transactional
    public void completeFiling(UUID clientId, String typePrefix, UUID gstRegistrationId, LocalDate periodEnd, LocalDate filedOn, String reference) {
        jdbc.update("""
                update work_items set status='DONE', completed_on=?, completed_by=?, reference_no=?, updated_at=now(), version=version+1
                where client_id=? and kind='COMPLIANCE' and type_code like ? and period_end=? and status in %s
                  and (?::uuid is null or gst_registration_id = ?)""".formatted(OPEN), filedOn, CurrentUser.require().id(), reference,
                clientId, typePrefix + "%", periodEnd, gstRegistrationId, gstRegistrationId);
    }

    private void tellAssignee(UUID item, UUID assignee, String title, LocalDate due, long version) {
        if (assignee == null || assignee.equals(CurrentUser.require().id())) return;
        notifications.notify(List.of(assignee), "TASK", "INFO", "Assigned to you: " + title, "Due " + due, "/compliance?mine=1",
                "task:" + item + ":" + version);
    }

    private void requireStaff(UUID user) {
        if (user != null && !Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from users where id = ? and active and client_id is null)", Boolean.class, user))) {
            throw ApiException.field("assigneeId", "Choose an active staff member");
        }
    }

    @Transactional(readOnly = true)
    public WorkItem get(UUID id) {
        return jdbc.query(SELECT + " where i.id = ?", (rs, n) -> map(rs), id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Task"));
    }

    @Transactional(readOnly = true)
    public TaxProfile profile(UUID clientId) {
        return jdbc.query("select * from client_tax_profiles where client_id = ?", (rs, i) -> new TaxProfile(rs.getBoolean("business_income"),
                rs.getBoolean("tax_audit"), rs.getBoolean("tds_applicable"), rs.getBoolean("tcs_applicable"), rs.getBoolean("advance_tax"),
                rs.getBigDecimal("previous_turnover") == null ? null : rs.getBigDecimal("previous_turnover").toPlainString()), clientId)
                .stream().findFirst().orElse(new TaxProfile(true, false, false, false, true, null));
    }

    @Transactional
    public TaxProfile saveProfile(UUID clientId, TaxProfile p) {
        clients.find(clientId);
        java.math.BigDecimal turnover = p.previousTurnover() == null || p.previousTurnover().isBlank() ? null
                : com.taxpilot.accounting.Money.parse(p.previousTurnover(), "previousTurnover");
        jdbc.update("""
                insert into client_tax_profiles (client_id, organisation_id, business_income, tax_audit, tds_applicable, tcs_applicable, advance_tax, previous_turnover)
                values (?,?,?,?,?,?,?,?) on conflict (client_id) do update set business_income=excluded.business_income, tax_audit=excluded.tax_audit,
                  tds_applicable=excluded.tds_applicable, tcs_applicable=excluded.tcs_applicable, advance_tax=excluded.advance_tax,
                  previous_turnover=excluded.previous_turnover, updated_at=now()""", clientId, Organisations.current(), p.businessIncome(),
                p.taxAudit(), p.tdsApplicable(), p.tcsApplicable(), p.advanceTax(), turnover);
        audit.record("TAX_PROFILE_UPDATED", "CLIENT", clientId, clientId, Map.of("taxAudit", p.taxAudit(), "businessIncome", p.businessIncome()));
        return profile(clientId);
    }

    private static WorkItem map(ResultSet rs) throws SQLException {
        LocalDate due = rs.getObject("due_date", LocalDate.class);
        String status = rs.getString("status");
        String rule = rs.getString("rule_status");
        return new WorkItem(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), rs.getString("display_name"),
                rs.getString("kind"), rs.getString("type_code"), rs.getString("title"), rs.getString("description"), rs.getString("gstin"),
                rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class), due,
                rule != null && !rule.equals("APPROVED") && !rule.equals("SUPERSEDED"), status, rs.getString("priority"),
                rs.getObject("assignee_id", UUID.class), rs.getString("full_name"), rs.getObject("completed_on", LocalDate.class),
                rs.getString("reference_no"), !status.equals("DONE") && !status.equals("NOT_APPLICABLE") && due.isBefore(LocalDate.now(IST)),
                rs.getLong("version"));
    }

    /** "2026-27" → 2026. */
    public static int startYear(String fy) {
        if (fy == null || !fy.matches("20\\d{2}-\\d{2}") || (Integer.parseInt(fy.substring(2, 4)) + 1) % 100 != Integer.parseInt(fy.substring(5))) {
            throw ApiException.field("financialYear", "Enter the year like 2026-27");
        }
        return Integer.parseInt(fy.substring(0, 4));
    }

    public static String fyLabel(LocalDate d) {
        int y = d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1;
        return y + "-" + String.format("%02d", (y + 1) % 100);
    }

    @RestController
    @RequestMapping("/api/v1/work")
    @PreAuthorize("hasAuthority('WORK_READ')")
    public static class Controller {

        public record GenerateRequest(@NotNull UUID clientId, @NotBlank String financialYear) {
        }

        private final WorkService service;

        public Controller(WorkService service) {
            this.service = service;
        }

        @GetMapping("/items")
        public List<WorkItem> list(@RequestParam(required = false) UUID clientId, @RequestParam(required = false) LocalDate from,
                                   @RequestParam(required = false) LocalDate to, @RequestParam(required = false) String status,
                                   @RequestParam(defaultValue = "false") boolean mine, @RequestParam(required = false) String kind) {
            return service.list(clientId, from, to, status, mine, kind);
        }

        @GetMapping("/summary")
        public Summary summary() {
            return service.summary();
        }

        @PostMapping("/generate")
        @PreAuthorize("hasAuthority('WORK_WRITE')")
        public Map<String, Integer> generate(@Valid @RequestBody GenerateRequest r) {
            return Map.of("created", service.generate(r.clientId(), r.financialYear()));
        }

        @PostMapping("/tasks")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('WORK_WRITE')")
        public WorkItem create(@Valid @RequestBody TaskRequest r) {
            return service.createTask(r);
        }

        @PutMapping("/items/{id}")
        @PreAuthorize("hasAuthority('WORK_WRITE')")
        public WorkItem update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest r) {
            return service.update(id, r);
        }

        @GetMapping("/tax-profiles/{clientId}")
        public TaxProfile profile(@PathVariable UUID clientId) {
            return service.profile(clientId);
        }

        @PutMapping("/tax-profiles/{clientId}")
        @PreAuthorize("hasAuthority('WORK_WRITE')")
        public TaxProfile saveProfile(@PathVariable UUID clientId, @Valid @RequestBody TaxProfile p) {
            return service.saveProfile(clientId, p);
        }
    }
}
