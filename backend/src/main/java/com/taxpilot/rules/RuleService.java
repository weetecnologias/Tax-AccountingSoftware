package com.taxpilot.rules;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;
import com.taxpilot.settings.SettingsService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The statutory rulebook shared by all firms: draft → expert review with passing tests → approval → active from its
 * start date. Approved versions never change; an amendment is a new version, and older periods keep the old one.
 */
@Service
public class RuleService {

    public record RuleSummary(UUID id, String code, String name, String category, String kind, UUID currentVersionId,
                              Integer currentVersionNo, String currentStatus, LocalDate effectiveFrom, LocalDate effectiveTo,
                              String legalReference, long awaitingReview, long drafts) {
    }

    public record VersionDto(UUID id, UUID ruleId, int versionNo, LocalDate effectiveFrom, LocalDate effectiveTo, String appliesTo,
                             String legalReference, String officialSource, String changeNote, JsonNode parameters,
                             JsonNode testCases, String status, String draftedBy, Instant draftedAt, String reviewedBy,
                             Instant reviewedAt, String reviewComment, List<RuleMath.TestResult> testResults) {
    }

    public record RuleDetail(UUID id, String code, String name, String category, String kind, List<VersionDto> versions) {
    }

    public record VersionRequest(@NotNull LocalDate effectiveFrom, LocalDate effectiveTo, @NotBlank @Size(max = 200) String appliesTo,
                                 @NotBlank @Size(max = 300) String legalReference, @NotBlank @Size(max = 500) String officialSource,
                                 @Size(max = 1000) String changeNote, @NotNull JsonNode parameters, @NotNull JsonNode testCases) {
    }

    public record NewRuleRequest(@NotBlank @Pattern(regexp = "^[A-Z][A-Z0-9_.]{2,59}$", message = "Use capitals, digits, dots and _") String code,
                                 @NotBlank @Size(max = 200) String name,
                                 @NotBlank @Pattern(regexp = "GST|INCOME_TAX|TDS|TCS|DUE_DATE|DEPRECIATION") String category,
                                 @NotBlank @Pattern(regexp = "SLAB_TAX|RATE_THRESHOLD|VALUES|LIST|DUE_DATE") String kind,
                                 @NotNull @Valid VersionRequest version) {
    }

    public record FirmImpact(String firm, long clients, long drafts, long finalised, long openDueDates) {
    }

    public record AffectedItem(UUID clientId, String client, String type, UUID entityId, String label, LocalDate appliesOn, boolean finalised) {
    }

    public record Impact(List<FirmImpact> firms, List<AffectedItem> ownItems) {
    }

    private static final String VERSION_COLS = """
            select v.*, r.code, r.name, r.kind, d.full_name drafter, w.full_name reviewer
            from tax_rule_versions v join tax_rules r on r.id = v.rule_id
            left join users d on d.id = v.drafted_by left join users w on w.id = v.reviewed_by
            """;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final TenantContext tenants;
    private final AuditService audit;
    private final SettingsService settings;
    private final ApplicationEventPublisher events;

    public RuleService(JdbcTemplate jdbc, JsonMapper json, TenantContext tenants, AuditService audit, SettingsService settings,
                       ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.tenants = tenants;
        this.audit = audit;
        this.settings = settings;
        this.events = events;
    }

    // ------------------------------------------------------------ used by calculations

    /** The version in force on a date: the approved one, otherwise the one awaiting review (marked provisional). */
    @Transactional(readOnly = true)
    public RuleVersion resolve(String code, LocalDate date) {
        return jdbc.query("""
                select v.*, r.code, r.name, r.kind from tax_rule_versions v join tax_rules r on r.id = v.rule_id
                where r.code = ? and v.status in ('APPROVED','IN_REVIEW') and v.effective_from <= ?
                  and (v.effective_to is null or v.effective_to >= ?)
                order by (v.status = 'APPROVED') desc, v.effective_from desc, v.version_no desc limit 1""",
                (rs, i) -> toRule(rs), code, date, date).stream().findFirst()
                .orElseThrow(() -> ApiException.conflict("RULE_MISSING", "No rule " + code + " is in force on " + date
                        + ". A tax expert must add one under Tax rules."));
    }

    /** Stops final results that rest on rules nobody has approved. */
    public void requireApproved(RuleVersion... rules) {
        String open = Arrays.stream(rules).filter(RuleVersion::provisional).map(r -> r.name() + " (version " + r.versionNo() + ")")
                .distinct().collect(Collectors.joining(", "));
        if (!open.isEmpty()) {
            throw ApiException.conflict("RULE_NOT_APPROVED", "A tax expert must approve these rules under Tax rules first: " + open);
        }
    }

    @Transactional
    public void recordUse(UUID clientId, String entityType, UUID entityId, String label, LocalDate appliesOn, boolean finalised,
                          RuleVersion... rules) {
        for (RuleVersion r : rules) {
            jdbc.update("""
                    insert into rule_usages (organisation_id, client_id, rule_id, version_id, entity_type, entity_id, entity_label, applies_on, final)
                    values (?,?,?,?,?,?,?,?,?) on conflict (entity_type, entity_id, rule_id) do update
                    set version_id = excluded.version_id, entity_label = excluded.entity_label, applies_on = excluded.applies_on,
                        final = excluded.final, used_at = now()""",
                    Organisations.current(), clientId, r.ruleId(), r.id(), entityType, entityId,
                    label.length() > 200 ? label.substring(0, 200) : label, appliesOn, finalised);
        }
    }

    // ------------------------------------------------------------ rulebook

    @Transactional(readOnly = true)
    public List<RuleSummary> list(String category, LocalDate on) {
        LocalDate date = on == null ? LocalDate.now() : on;
        return jdbc.query("""
                select r.*, c.id cid, c.version_no, c.status, c.effective_from, c.effective_to, c.legal_reference,
                  (select count(*) from tax_rule_versions v where v.rule_id = r.id and v.status = 'IN_REVIEW') awaiting,
                  (select count(*) from tax_rule_versions v where v.rule_id = r.id and v.status = 'DRAFT') drafts
                from tax_rules r left join lateral (select * from tax_rule_versions v where v.rule_id = r.id
                    and v.status in ('APPROVED','IN_REVIEW') and v.effective_from <= ? and (v.effective_to is null or v.effective_to >= ?)
                    order by (v.status = 'APPROVED') desc, v.effective_from desc, v.version_no desc limit 1) c on true
                where (?::text is null or r.category = ?) order by r.category, r.name""",
                (rs, i) -> new RuleSummary(uuid(rs, "id"), rs.getString("code"), rs.getString("name"), rs.getString("category"),
                        rs.getString("kind"), uuid(rs, "cid"), (Integer) rs.getObject("version_no"), rs.getString("status"),
                        date(rs, "effective_from"), date(rs, "effective_to"), rs.getString("legal_reference"),
                        rs.getLong("awaiting"), rs.getLong("drafts")), date, date, category, category);
    }

    public RuleDetail get(UUID ruleId) {
        return tenants.asSystem(() -> load(ruleId)); // reviewers belong to the platform firm, so names need system access
    }

    private RuleDetail load(UUID ruleId) {
        List<VersionDto> versions = jdbc.query(VERSION_COLS + " where v.rule_id = ? order by v.effective_from desc, v.version_no desc",
                (rs, i) -> toDto(rs), ruleId);
        return jdbc.query("select * from tax_rules where id = ?", (rs, i) -> new RuleDetail(uuid(rs, "id"), rs.getString("code"),
                rs.getString("name"), rs.getString("category"), rs.getString("kind"), versions), ruleId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Tax rule"));
    }

    public RuleDetail createRule(NewRuleRequest r) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            if (Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from tax_rules where code = ?)", Boolean.class, r.code()))) {
                throw ApiException.field("code", "A rule with this code already exists");
            }
            UUID id = UUID.randomUUID();
            jdbc.update("insert into tax_rules (id, code, name, category, kind) values (?,?,?,?,?)", id, r.code(), r.name().trim(),
                    r.category(), r.kind());
            insertVersion(id, r.kind(), r.version(), me);
            log(me, "TAX_RULE_CREATED", id, Map.of("code", r.code()));
            return load(id);
        });
    }

    public RuleDetail draft(UUID ruleId, VersionRequest r) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            RuleDetail rule = load(ruleId);
            insertVersion(ruleId, rule.kind(), r, me);
            log(me, "TAX_RULE_DRAFTED", ruleId, Map.of("code", rule.code(), "effectiveFrom", r.effectiveFrom().toString()));
            return load(ruleId);
        });
    }

    public RuleDetail updateDraft(UUID versionId, VersionRequest r) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            Row v = lock(versionId);
            if (!v.status.equals("DRAFT") && !v.status.equals("REJECTED")) throw notEditable();
            validate(v.kind, r);
            jdbc.update("""
                    update tax_rule_versions set effective_from=?, effective_to=?, applies_to=?, legal_reference=?, official_source=?,
                      change_note=?, parameters=?::jsonb, test_cases=?::jsonb, status='DRAFT', drafted_by=?, drafted_at=now(),
                      reviewed_by=null, reviewed_at=null, review_comment=null where id=?""",
                    r.effectiveFrom(), r.effectiveTo(), r.appliesTo().trim(), r.legalReference().trim(), r.officialSource().trim(),
                    blank(r.changeNote()), r.parameters().toString(), r.testCases().toString(), me.id(), versionId);
            log(me, "TAX_RULE_DRAFT_CHANGED", v.ruleId, Map.of("code", v.code, "version", v.versionNo));
            return load(v.ruleId);
        });
    }

    public RuleDetail deleteDraft(UUID versionId) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            Row v = lock(versionId);
            if (!v.status.equals("DRAFT") && !v.status.equals("REJECTED")) throw notEditable();
            jdbc.update("delete from tax_rule_versions where id = ?", versionId);
            log(me, "TAX_RULE_DRAFT_DELETED", v.ruleId, Map.of("code", v.code, "version", v.versionNo));
            return load(v.ruleId);
        });
    }

    public RuleDetail submit(UUID versionId) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            Row v = lock(versionId);
            if (!v.status.equals("DRAFT")) throw notEditable();
            requirePassingTests(versionId);
            jdbc.update("update tax_rule_versions set status='IN_REVIEW', submitted_by=? where id=?", me.id(), versionId);
            log(me, "TAX_RULE_SUBMITTED", v.ruleId, Map.of("code", v.code, "version", v.versionNo));
            return load(v.ruleId);
        });
    }

    public RuleDetail decide(UUID versionId, boolean approve, String comment) {
        CurrentUser me = CurrentUser.require();
        UUID[] makers = jdbc.query("select drafted_by, submitted_by from tax_rule_versions where id = ?",
                (rs, i) -> new UUID[]{uuid(rs, "drafted_by"), uuid(rs, "submitted_by")}, versionId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Rule version"));
        boolean self = approve && settings.checkApprover(me.id(), "approve", makers).selfApproval();
        if (!approve && blank(comment) == null) throw ApiException.field("comment", "Explain why the version is rejected");
        return tenants.asSystem(() -> {
            Row v = lock(versionId);
            if (!v.status.equals("IN_REVIEW")) throw ApiException.conflict("NOT_IN_REVIEW", "Only versions in review can be decided");
            boolean amendment = false;
            if (approve) {
                requirePassingTests(versionId);
                amendment = makeRoom(v);
            }
            jdbc.update("update tax_rule_versions set status=?, reviewed_by=?, reviewed_at=now(), review_comment=? where id=?",
                    approve ? "APPROVED" : "REJECTED", me.id(), blank(comment), versionId);
            log(me, approve ? "TAX_RULE_APPROVED" : "TAX_RULE_REJECTED", v.ruleId, Map.of("code", v.code, "version", v.versionNo,
                    "effectiveFrom", v.from.toString(), "selfApproved", self));
            if (approve) events.publishEvent(new RuleApprovedEvent(v.ruleId, versionId, amendment));
            return load(v.ruleId);
        });
    }

    /** Ends the approved version before the new one starts. Returns whether the new version amends an existing rule. */
    private boolean makeRoom(Row v) {
        record Prior(UUID id, LocalDate from, LocalDate to) {
        }
        List<Prior> prior = jdbc.query("select id, effective_from, effective_to from tax_rule_versions where rule_id=? and status='APPROVED'",
                (rs, i) -> new Prior(uuid(rs, "id"), date(rs, "effective_from"), date(rs, "effective_to")), v.ruleId);
        for (Prior p : prior) {
            boolean overlaps = (v.to == null || !p.from.isAfter(v.to)) && (p.to == null || !p.to.isBefore(v.from));
            if (!overlaps) continue;
            if (p.from.isAfter(v.from)) {
                throw ApiException.conflict("LATER_VERSION", "An approved version starting " + p.from
                        + " overlaps. Set an end date before it, or amend that version instead.");
            }
            if (v.to != null && (p.to == null || p.to.isAfter(v.to))) {
                throw ApiException.conflict("GAP", "The current version continues after " + v.to
                        + ". Leave the end date empty, or draft the following version first.");
            }
            if (p.from.equals(v.from)) jdbc.update("update tax_rule_versions set status='SUPERSEDED' where id=?", p.id);
            else jdbc.update("update tax_rule_versions set effective_to=? where id=?", v.from.minusDays(1), p.id);
        }
        return prior.stream().anyMatch(p -> !p.from.isAfter(v.from));
    }

    /** What an amendment touches: counts per firm for the platform, and the caller's own records in detail. */
    public Impact impact(UUID versionId) {
        CurrentUser me = CurrentUser.require();
        String range = """
                 from tax_rule_versions v join %s and (v.effective_to is null or %s <= v.effective_to) where v.id = ?""";
        List<AffectedItem> own = tenants.inFirm(me.organisationId(), () -> jdbc.query("""
                select u.client_id, c.display_name, u.entity_type, u.entity_id, u.entity_label, u.applies_on, u.final
                """ + range.formatted("rule_usages u on u.rule_id = v.rule_id and u.applies_on >= v.effective_from", "u.applies_on")
                .replace("where", "left join clients c on c.id = u.client_id where") + " order by u.final, u.applies_on desc limit 200",
                (rs, i) -> new AffectedItem(uuid(rs, "client_id"), rs.getString("display_name"), rs.getString("entity_type"),
                        uuid(rs, "entity_id"), rs.getString("entity_label"), date(rs, "applies_on"), rs.getBoolean("final")), versionId));
        if (!me.has("TAX_RULES_WRITE") && !me.has("TAX_RULES_APPROVE")) return new Impact(List.of(), own);
        List<FirmImpact> firms = tenants.asSystem(() -> jdbc.query("""
                select o.name, coalesce(x.clients,0) clients, coalesce(x.drafts,0) drafts, coalesce(x.finals,0) finals, coalesce(w.n,0) due
                from organisations o
                left join (select u.organisation_id oid, count(distinct u.client_id) clients, count(*) filter (where not u.final) drafts,
                           count(*) filter (where u.final) finals from tax_rule_versions v join rule_usages u on u.rule_id = v.rule_id
                           and u.applies_on >= v.effective_from and (v.effective_to is null or u.applies_on <= v.effective_to)
                           where v.id = ? group by 1) x on x.oid = o.id
                left join (select i.organisation_id oid, count(*) n from tax_rule_versions v join tax_rule_versions s on s.rule_id = v.rule_id
                           join work_items i on i.due_rule_version_id = s.id and i.status in ('PENDING','IN_PROGRESS','REVIEW')
                           and i.period_end >= v.effective_from where v.id = ? group by 1) w on w.oid = o.id
                where x.oid is not null or w.oid is not null order by o.name""",
                (rs, i) -> new FirmImpact(rs.getString("name"), rs.getLong("clients"), rs.getLong("drafts"), rs.getLong("finals"),
                        rs.getLong("due")), versionId, versionId));
        return new Impact(firms, own);
    }

    // ------------------------------------------------------------ helpers

    private record Row(UUID ruleId, String code, String kind, int versionNo, String status, LocalDate from, LocalDate to) {
    }

    private Row lock(UUID versionId) {
        return jdbc.query("select v.*, r.code, r.kind from tax_rule_versions v join tax_rules r on r.id = v.rule_id where v.id = ? for update",
                (rs, i) -> new Row(uuid(rs, "rule_id"), rs.getString("code"), rs.getString("kind"), rs.getInt("version_no"),
                        rs.getString("status"), date(rs, "effective_from"), date(rs, "effective_to")), versionId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Rule version"));
    }

    private void insertVersion(UUID ruleId, String kind, VersionRequest r, CurrentUser me) {
        validate(kind, r);
        jdbc.update("""
                insert into tax_rule_versions (rule_id, version_no, effective_from, effective_to, applies_to, legal_reference, official_source,
                  change_note, parameters, test_cases, drafted_by)
                values (?, (select coalesce(max(version_no),0)+1 from tax_rule_versions where rule_id=?), ?,?,?,?,?,?,?::jsonb,?::jsonb,?)""",
                ruleId, ruleId, r.effectiveFrom(), r.effectiveTo(), r.appliesTo().trim(), r.legalReference().trim(),
                r.officialSource().trim(), blank(r.changeNote()), r.parameters().toString(), r.testCases().toString(), me.id());
    }

    private static void validate(String kind, VersionRequest r) {
        if (r.effectiveTo() != null && r.effectiveTo().isBefore(r.effectiveFrom())) {
            throw ApiException.field("effectiveTo", "The end date is before the start date");
        }
        if (!r.parameters().isObject() || !r.testCases().isArray()) throw ApiException.field("parameters", "Invalid rule values");
        RuleVersion v = new RuleVersion(null, null, "RULE", "", kind, 0, r.effectiveFrom(), r.effectiveTo(), "DRAFT", r.parameters());
        try {
            switch (kind) {
                case "SLAB_TAX" -> {
                    java.math.BigDecimal last = java.math.BigDecimal.ZERO;
                    List<JsonNode> slabs = v.rows("slabs");
                    if (slabs.isEmpty()) throw ApiException.field("parameters", "Add at least one slab");
                    for (int i = 0; i < slabs.size(); i++) {
                        String up = slabs.get(i).path("upTo").asString("");
                        percent(slabs.get(i).path("rate").asString(""));
                        if (up.isBlank() != (i == slabs.size() - 1)) {
                            throw ApiException.field("parameters", "Only the last slab has no upper limit");
                        }
                        if (!up.isBlank()) {
                            java.math.BigDecimal u = new java.math.BigDecimal(up);
                            if (u.compareTo(last) <= 0) throw ApiException.field("parameters", "Slab limits must increase");
                            last = u;
                        }
                    }
                }
                case "RATE_THRESHOLD" -> {
                    percent(v.text("rateIndividual"));
                    percent(v.text("rateOther"));
                    v.optNum("thresholdSingle");
                    v.optNum("thresholdYear");
                    v.optNum("thresholdYearOthers");
                }
                case "DUE_DATE" -> {
                    if (v.integer("day") < 1 || v.integer("day") > 31 || v.integer("monthOffset") < 0 || v.integer("monthOffset") > 24) {
                        throw ApiException.field("parameters", "Enter a day from 1 to 31 and a month offset from 0 to 24");
                    }
                    for (JsonNode o : v.rows("overrides")) {
                        LocalDate.parse(o.path("periodEnd").asString());
                        LocalDate.parse(o.path("dueDate").asString());
                    }
                }
                case "LIST" -> {
                    if (v.rows("items").isEmpty()) throw ApiException.field("parameters", "Add at least one row");
                }
                default -> {
                    if (r.parameters().isEmpty()) throw ApiException.field("parameters", "Add at least one value");
                }
            }
        } catch (NumberFormatException | ArithmeticException | java.time.format.DateTimeParseException e) {
            throw ApiException.field("parameters", "Numbers must be plain numbers and dates must be YYYY-MM-DD");
        }
    }

    private static void percent(String s) {
        java.math.BigDecimal v = new java.math.BigDecimal(s);
        if (v.signum() < 0 || v.compareTo(new java.math.BigDecimal(100)) > 0) {
            throw ApiException.field("parameters", "Rates must be between 0 and 100");
        }
    }

    private void requirePassingTests(UUID versionId) {
        VersionDto v = jdbc.query(VERSION_COLS + " where v.id = ?", (rs, i) -> toDto(rs), versionId).getFirst();
        if (v.testResults().isEmpty()) throw ApiException.conflict("NO_TESTS", "Add at least one test case");
        if (v.testResults().stream().anyMatch(t -> !t.passed())) {
            throw ApiException.conflict("TESTS_FAILED", "Every test case must pass first");
        }
    }

    private void log(CurrentUser me, String action, UUID ruleId, Map<String, ?> details) {
        audit.recordAs(me.id(), me.email(), action, "TAX_RULE", ruleId, null, details);
    }

    private static ApiException notEditable() {
        return new ApiException(HttpStatus.CONFLICT, "NOT_DRAFT", "Only drafts can be changed. Create a new version instead.");
    }

    private RuleVersion toRule(ResultSet rs) throws SQLException {
        return new RuleVersion(uuid(rs, "id"), uuid(rs, "rule_id"), rs.getString("code"), rs.getString("name"), rs.getString("kind"),
                rs.getInt("version_no"), date(rs, "effective_from"), date(rs, "effective_to"), rs.getString("status"),
                json.readTree(rs.getString("parameters")));
    }

    private VersionDto toDto(ResultSet rs) throws SQLException {
        RuleVersion v = toRule(rs);
        JsonNode tests = json.readTree(rs.getString("test_cases"));
        return new VersionDto(v.id(), v.ruleId(), v.versionNo(), v.from(), v.to(), rs.getString("applies_to"),
                rs.getString("legal_reference"), rs.getString("official_source"), rs.getString("change_note"), v.params(), tests,
                v.status(), rs.getString("drafter"), rs.getTimestamp("drafted_at").toInstant(), rs.getString("reviewer"),
                rs.getTimestamp("reviewed_at") == null ? null : rs.getTimestamp("reviewed_at").toInstant(),
                rs.getString("review_comment"), RuleMath.runTests(v, tests));
    }

    private static UUID uuid(ResultSet rs, String c) throws SQLException {
        return rs.getObject(c, UUID.class);
    }

    private static LocalDate date(ResultSet rs, String c) throws SQLException {
        return rs.getObject(c, LocalDate.class);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @RestController
    @RequestMapping("/api/v1/tax-rules")
    @PreAuthorize("hasAnyAuthority('DASHBOARD_READ','TAX_RULES_WRITE','TAX_RULES_APPROVE')")
    public static class Controller {

        public record Decision(@Size(max = 1000) String comment) {
        }

        private final RuleService service;

        public Controller(RuleService service) {
            this.service = service;
        }

        @GetMapping
        public List<RuleSummary> list(@RequestParam(required = false) String category, @RequestParam(required = false) LocalDate on) {
            return service.list(category, on);
        }

        @GetMapping("/{id}")
        public RuleDetail get(@PathVariable UUID id) {
            return service.get(id);
        }

        @GetMapping("/versions/{id}/impact")
        public Impact impact(@PathVariable UUID id) {
            return service.impact(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_RULES_WRITE')")
        public RuleDetail create(@Valid @RequestBody NewRuleRequest r) {
            return service.createRule(r);
        }

        @PostMapping("/{id}/versions")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_RULES_WRITE')")
        public RuleDetail draft(@PathVariable UUID id, @Valid @RequestBody VersionRequest r) {
            return service.draft(id, r);
        }

        @PutMapping("/versions/{id}")
        @PreAuthorize("hasAuthority('TAX_RULES_WRITE')")
        public RuleDetail update(@PathVariable UUID id, @Valid @RequestBody VersionRequest r) {
            return service.updateDraft(id, r);
        }

        @DeleteMapping("/versions/{id}")
        @PreAuthorize("hasAuthority('TAX_RULES_WRITE')")
        public RuleDetail delete(@PathVariable UUID id) {
            return service.deleteDraft(id);
        }

        @PostMapping("/versions/{id}/submit")
        @PreAuthorize("hasAuthority('TAX_RULES_WRITE')")
        public RuleDetail submit(@PathVariable UUID id) {
            return service.submit(id);
        }

        @PostMapping("/versions/{id}/approve")
        @PreAuthorize("hasAuthority('TAX_RULES_APPROVE')")
        public RuleDetail approve(@PathVariable UUID id, @Valid @RequestBody(required = false) Decision d) {
            return service.decide(id, true, d == null ? null : d.comment());
        }

        @PostMapping("/versions/{id}/reject")
        @PreAuthorize("hasAuthority('TAX_RULES_APPROVE')")
        public RuleDetail reject(@PathVariable UUID id, @Valid @RequestBody Decision d) {
            return service.decide(id, false, d.comment());
        }
    }
}
