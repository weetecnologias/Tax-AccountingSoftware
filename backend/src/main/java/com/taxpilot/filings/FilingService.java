package com.taxpilot.filings;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
import com.taxpilot.clients.Client;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.ClientStatus;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.notifications.NotificationService;
import com.taxpilot.reporting.ReportDocument;
import com.taxpilot.reporting.ReportRenderer;
import com.taxpilot.rules.RuleService;
import com.taxpilot.rules.RuleVersion;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.settings.SettingsService;
import com.taxpilot.work.WorkService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The shared life of a return. TaxPilot never files with a government portal: it prepares, checks and approves the return,
 * the user files it on the official portal, and then records the acknowledgement number here.
 */
@Service
public class FilingService {

    public record FilingDto(UUID id, UUID clientId, String clientName, String type, UUID gstRegistrationId, String gstin,
                            LocalDate periodStart, LocalDate periodEnd, int revisionNo, String status, JsonNode inputs, JsonNode data,
                            boolean provisional, String preparedBy, Instant preparedAt, String approvedBy, Instant approvedAt,
                            boolean selfApproved, String reviewComment, LocalDate filedOn, String referenceNo, boolean booksChanged,
                            boolean hasPortalFile, List<String> allowedActions, long version) {
    }

    public record PrepareRequest(@NotNull UUID clientId, @NotBlank String type, UUID gstRegistrationId, @NotNull LocalDate periodStart,
                                 @NotNull LocalDate periodEnd, JsonNode inputs) {
    }

    private record Row(UUID id, UUID clientId, String type, UUID reg, LocalDate from, LocalDate to, int revision, String status,
                       JsonNode inputs, JsonNode data, UUID preparedBy, UUID submittedBy, long version) {
    }

    private static final String SELECT = """
            select f.*, c.display_name, g.gstin, p.full_name preparer, a.full_name approver from tax_filings f
            join clients c on c.id = f.client_id left join gst_registrations g on g.id = f.gst_registration_id
            left join users p on p.id = f.prepared_by left join users a on a.id = f.approved_by
            """;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final List<FilingCalculator> calculators;
    private final ClientService clients;
    private final RuleService rules;
    private final SettingsService settings;
    private final AuditService audit;
    private final NotificationService notifications;
    private final WorkService work;

    public FilingService(JdbcTemplate jdbc, JsonMapper json, List<FilingCalculator> calculators, ClientService clients, RuleService rules,
                         SettingsService settings, AuditService audit, NotificationService notifications, WorkService work) {
        this.jdbc = jdbc;
        this.json = json;
        this.calculators = calculators;
        this.clients = clients;
        this.rules = rules;
        this.settings = settings;
        this.audit = audit;
        this.notifications = notifications;
        this.work = work;
    }

    @Transactional(readOnly = true)
    public List<FilingDto> list(UUID clientId, List<String> types, LocalDate from, LocalDate to) {
        return jdbc.query(SELECT + """
                 where (?::uuid is null or f.client_id = ?) and (cardinality(?::text[]) = 0 or f.filing_type = any(?::text[]))
                 and (?::date is null or f.period_end >= ?) and (?::date is null or f.period_end <= ?)
                 order by f.period_end desc, f.filing_type, f.revision_no desc limit 500""", (rs, i) -> dto(rs, false),
                clientId, clientId, types.toArray(String[]::new), types.toArray(String[]::new), from, from, to, to);
    }

    @Transactional(readOnly = true)
    public FilingDto get(UUID id) {
        return jdbc.query(SELECT + " where f.id = ?", (rs, i) -> dto(rs, true), id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Return"));
    }

    /** Computes from the current books. A draft is recalculated in place; a filed return starts a revision. */
    @Transactional
    public FilingDto prepare(PrepareRequest r) {
        CurrentUser me = CurrentUser.require();
        Client c = clients.find(r.clientId());
        if (c.getStatus() != ClientStatus.ACTIVE) throw ApiException.conflict("CLIENT_NOT_ACTIVE", "Returns can be prepared only for active clients");
        FilingCalculator calc = calculator(r.type());
        if (calc.needsRegistration()) {
            if (r.gstRegistrationId() == null || jdbc.queryForObject("select count(*) from gst_registrations where id = ? and client_id = ?",
                    Long.class, r.gstRegistrationId(), r.clientId()) == 0) {
                throw ApiException.field("gstRegistrationId", "Choose the client's GSTIN");
            }
        }
        if (r.periodEnd().isBefore(r.periodStart())) throw ApiException.field("periodEnd", "Choose a valid period");
        UUID reg = calc.needsRegistration() ? r.gstRegistrationId() : null;
        JsonNode inputs = r.inputs() == null || r.inputs().isNull() ? json.createObjectNode() : r.inputs();
        if (!inputs.isObject()) throw ApiException.field("inputs", "Invalid inputs");
        Row last = jdbc.query("""
                select f.* from tax_filings f where client_id=? and filing_type=? and period_end=?
                and gst_registration_id is not distinct from ?::uuid order by revision_no desc limit 1 for update""", (rs, i) -> row(rs),
                r.clientId(), r.type(), r.periodEnd(), reg).stream().findFirst().orElse(null);
        if (last != null && !last.status.equals("DRAFT") && !last.status.equals("FILED")) {
            throw ApiException.conflict("NOT_DRAFT", "This return is in review or approved. Reopen it to change it.");
        }
        boolean update = last != null && last.status.equals("DRAFT");
        UUID id = update ? last.id : UUID.randomUUID();
        FilingCalculator.Result res = calc.compute(new FilingCalculator.Scope(id, r.clientId(), r.type(), reg, r.periodStart(), r.periodEnd(), inputs));
        boolean provisional = res.rules().stream().anyMatch(RuleVersion::provisional);
        String data = json.writeValueAsString(strip(res));
        if (update) {
            jdbc.update("update tax_filings set inputs=?::jsonb, data=?::jsonb, provisional=?, period_start=?, prepared_by=?, prepared_at=now(), version=version+1 where id=?",
                    inputs.toString(), data, provisional, r.periodStart(), me.id(), id);
        } else {
            jdbc.update("""
                    insert into tax_filings (id, organisation_id, client_id, filing_type, gst_registration_id, period_start, period_end, revision_no,
                      inputs, data, provisional, prepared_by) values (?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?,?)""", id, Organisations.current(),
                    r.clientId(), r.type(), reg, r.periodStart(), r.periodEnd(), last == null ? 0 : last.revision + 1, inputs.toString(), data,
                    provisional, me.id());
        }
        use(id, r.clientId(), r.type(), r.periodEnd(), res.rules(), false);
        audit.record("RETURN_PREPARED", "TAX_FILING", id, r.clientId(), Map.of("type", r.type(), "periodEnd", r.periodEnd().toString()));
        return get(id);
    }

    /** Rule objects are recorded separately; only their names and versions are stored with the figures. */
    private Map<String, Object> strip(FilingCalculator.Result r) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("figures", r.figures());
        m.put("sections", r.sections());
        m.put("warnings", r.warnings());
        m.put("blockers", r.blockers());
        m.put("values", r.values());
        m.put("rules", r.rules().stream().distinct().map(v -> Map.of("id", v.ruleId().toString(), "name", v.name(), "version", v.versionNo(),
                "approved", !v.provisional())).distinct().toList());
        return m;
    }

    private void use(UUID id, UUID clientId, String type, LocalDate end, List<RuleVersion> used, boolean fin) {
        rules.recordUse(clientId, "TAX_FILING", id, type.replace('_', ' ') + " for period ending " + end, end, fin,
                used.stream().distinct().toArray(RuleVersion[]::new));
    }

    @Transactional
    public FilingDto submit(UUID id) {
        Row f = lock(id, "DRAFT");
        requireNoBlockers(f.data);
        UUID me = CurrentUser.require().id();
        jdbc.update("update tax_filings set status='IN_REVIEW', submitted_by=?, review_comment=null, version=version+1 where id=?", me, id);
        audit.record("RETURN_SUBMITTED", "TAX_FILING", id, f.clientId, Map.of("type", f.type));
        notifications.approvalNeeded(f.clientId, me, label(f), "/returns/" + id, "approve:" + id + ":" + (f.version + 1));
        return get(id);
    }

    @Transactional
    public FilingDto approve(UUID id, String comment) {
        Row f = lock(id, "IN_REVIEW");
        CurrentUser me = CurrentUser.require();
        boolean self = settings.checkApprover(me.id(), "approve", f.preparedBy, f.submittedBy).selfApproval();
        FilingCalculator calc = calculator(f.type);
        FilingCalculator.Scope s = scope(f);
        FilingCalculator.Result now = calc.compute(s);
        if (changed(f, now)) {
            throw ApiException.conflict("BOOKS_CHANGED", "The books or rules changed after this return was prepared. Send it back and recalculate it.");
        }
        rules.requireApproved(now.rules().toArray(RuleVersion[]::new));
        requireNoBlockers(f.data);
        jdbc.update("update tax_filings set status='APPROVED', approved_by=?, approved_at=now(), self_approved=?, review_comment=?, provisional=false, version=version+1 where id=?",
                me.id(), self, blank(comment), id);
        calc.onApproved(s, f.data.path("values"));
        use(id, f.clientId, f.type, f.to, now.rules(), true);
        audit.record("RETURN_APPROVED", "TAX_FILING", id, f.clientId, Map.of("type", f.type, "selfApproved", self));
        return get(id);
    }

    /** Sends a return in review back, or reopens an approved one that has not been filed. */
    @Transactional
    public FilingDto reopen(UUID id, String reason) {
        if (blank(reason) == null) throw ApiException.field("reason", "Give a reason");
        Row f = lock(id, "IN_REVIEW", "APPROVED");
        jdbc.update("update tax_filings set status='DRAFT', approved_by=null, approved_at=null, self_approved=false, submitted_by=null, review_comment=?, version=version+1 where id=?",
                reason.trim(), id);
        if (f.status.equals("APPROVED")) calculator(f.type).onReopened(scope(f));
        jdbc.update("delete from filing_shares where filing_id=?", id); // the client must see the corrected version afresh
        audit.record("RETURN_REOPENED", "TAX_FILING", id, f.clientId, Map.of("type", f.type, "reason", reason.trim()));
        notifications.notify(List.of(f.preparedBy), "REJECTED", "WARNING", "Returned for correction: " + label(f), reason.trim(), "/returns/" + id, null);
        return get(id);
    }

    @Transactional
    public FilingDto recordFiled(UUID id, LocalDate filedOn, String reference) {
        Row f = lock(id, "APPROVED");
        if (!calculator(f.type).fileable()) throw ApiException.conflict("NOT_FILED", "This schedule is not filed on a portal");
        if (blank(reference) == null) throw ApiException.field("referenceNo", "Enter the acknowledgement number from the official portal");
        if (filedOn == null || filedOn.isAfter(LocalDate.now()) || filedOn.isBefore(f.from)) {
            throw ApiException.field("filedOn", "Enter the date shown on the acknowledgement");
        }
        CurrentUser me = CurrentUser.require();
        jdbc.update("update tax_filings set status='FILED', filed_on=?, filed_by=?, reference_no=?, version=version+1 where id=?", filedOn,
                me.id(), reference.trim(), id);
        FilingCalculator calc = calculator(f.type);
        calc.onFiled(scope(f), f.data.path("values"), filedOn);
        String item = calc.calendarPrefix(f.type);
        if (item != null) work.completeFiling(f.clientId, item, f.reg, f.to, filedOn, reference.trim());
        audit.record("RETURN_FILED_RECORDED", "TAX_FILING", id, f.clientId, Map.of("type", f.type, "reference", reference.trim(), "filedOn", filedOn.toString()));
        return get(id);
    }

    @Transactional
    public void delete(UUID id) {
        Row f = lock(id, "DRAFT");
        jdbc.update("delete from rule_usages where entity_type='TAX_FILING' and entity_id=?", id);
        jdbc.update("delete from tax_filings where id=?", id);
        audit.record("RETURN_DRAFT_DELETED", "TAX_FILING", id, f.clientId, Map.of("type", f.type));
    }

    /** Not read-only: making some files is recorded in the audit log. */
    @Transactional
    public ResponseEntity<byte[]> export(UUID id, String format) {
        FilingDto f = get(id);
        String base = f.type() + "-" + f.periodEnd() + (f.gstin() == null ? "" : "-" + f.gstin());
        if ("JSON".equals(format)) {
            if (!f.status().equals("APPROVED") && !f.status().equals("FILED")) {
                throw ApiException.conflict("NOT_APPROVED", "The portal file is available after approval");
            }
            Row r = jdbc.query("select * from tax_filings where id = ?", (rs, i) -> row(rs), id).getFirst();
            FilingCalculator calc = calculator(f.type());
            // The file is made from the books, so they must still say what the approver saw.
            if (changed(r, calc.compute(scope(r)))) throw ApiException.conflict("BOOKS_CHANGED", "The books changed after this return was approved, so the file would not match it."
                    + (f.status().equals("FILED") ? "" : " Send it back and recalculate it."));
            byte[] file = calc.portalFile(scope(r), r.data);
            if (file == null) throw ApiException.badRequest("NO_FILE", "This return has no portal file");
            return file(base + "." + calc.portalFileExtension(), calc.portalFileExtension().equals("json") ? "application/json" : "text/plain", file);
        }
        ReportDocument d = new ReportDocument(f.type().replace('_', ' ') + (f.status().equals("DRAFT") || f.status().equals("IN_REVIEW") ? " (DRAFT)" : ""),
                f.clientName() + (f.gstin() == null ? "" : "  |  GSTIN " + f.gstin()), "Period " + f.periodStart() + " to " + f.periodEnd(),
                settings.letterhead(), CurrentUser.require().email(), Instant.now());
        int width = 2;
        for (JsonNode s : f.data().path("sections")) width = Math.max(width, s.path("columns").size());
        for (int i = 0; i < width; i++) d.column(i == 0 ? "Particulars" : "", i > 0, i == 0 ? 3 : 2);
        for (JsonNode n : f.data().path("figures")) d.row(ReportDocument.Style.SUBTOTAL, pad(List.of(n.path("label").asString(), n.path("value").asString()), width));
        for (JsonNode s : f.data().path("sections")) {
            d.row(ReportDocument.Style.SECTION, pad(List.of(s.path("title").asString()), width));
            d.row(ReportDocument.Style.MUTED, pad(s.path("columns").valueStream().map(c -> c.path("label").asString()).toList(), width));
            for (JsonNode row : s.path("rows")) d.row(ReportDocument.Style.NORMAL, pad(row.valueStream().map(v -> v.asString("")).toList(), width));
        }
        f.data().path("warnings").forEach(w -> d.note(w.asString()));
        if (f.provisional()) d.note("Provisional: at least one tax rule used here has not been approved by a tax expert.");
        if (f.referenceNo() != null) d.note("Filed on " + f.filedOn() + ", acknowledgement " + f.referenceNo());
        return "XLSX".equals(format)
                ? file(base + ".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ReportRenderer.xlsx(d))
                : file(base + ".pdf", "application/pdf", ReportRenderer.pdf(d));
    }

    // ------------------------------------------------------------ helpers

    private static List<String> pad(List<String> cells, int width) {
        List<String> out = new java.util.ArrayList<>(cells);
        while (out.size() < width) out.add("");
        return out;
    }

    public static ResponseEntity<byte[]> file(String name, String type, byte[] data) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, type)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name.replaceAll("[^A-Za-z0-9._-]", "_") + "\"").body(data);
    }

    private boolean changed(Row f, FilingCalculator.Result now) {
        JsonNode fresh = json.readTree(json.writeValueAsString(Map.of("s", now.sections(), "f", now.figures())));
        return !fresh.path("s").equals(f.data.path("sections")) || !fresh.path("f").equals(f.data.path("figures"));
    }

    private static void requireNoBlockers(JsonNode data) {
        if (!data.path("blockers").isEmpty()) {
            throw ApiException.conflict("BLOCKED", "Resolve first: " + String.join("; ", data.path("blockers").valueStream().map(JsonNode::asString).toList()));
        }
    }

    private FilingCalculator calculator(String type) {
        return calculators.stream().filter(c -> c.supports(type)).findFirst()
                .orElseThrow(() -> ApiException.field("type", "Unknown return type"));
    }

    private static FilingCalculator.Scope scope(Row f) {
        return new FilingCalculator.Scope(f.id, f.clientId, f.type, f.reg, f.from, f.to, f.inputs);
    }

    private static String label(Row f) {
        return f.type.replace('_', ' ') + " for period ending " + f.to;
    }

    private Row lock(UUID id, String... allowed) {
        Row f = jdbc.query("select * from tax_filings where id = ? for update", (rs, i) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Return"));
        if (!List.of(allowed).contains(f.status)) {
            throw ApiException.conflict("INVALID_TRANSITION", "This action is not available for a return with status " + f.status.toLowerCase().replace('_', ' '));
        }
        return f;
    }

    private Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), rs.getString("filing_type"),
                rs.getObject("gst_registration_id", UUID.class), rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class),
                rs.getInt("revision_no"), rs.getString("status"), json.readTree(rs.getString("inputs")), json.readTree(rs.getString("data")),
                rs.getObject("prepared_by", UUID.class), rs.getObject("submitted_by", UUID.class), rs.getLong("version"));
    }

    private FilingDto dto(ResultSet rs, boolean full) throws SQLException {
        Row f = row(rs);
        CurrentUser me = CurrentUser.require();
        boolean maker = me.id().equals(f.preparedBy) || me.id().equals(f.submittedBy);
        List<String> actions = new java.util.ArrayList<>();
        switch (f.status) {
            case "DRAFT" -> { if (me.has("TAX_WRITE")) actions.addAll(List.of("RECALCULATE", "SUBMIT", "DELETE")); }
            case "IN_REVIEW" -> { if (me.has("TAX_APPROVE")) { if (!maker || settings.allowSelfApproval()) actions.add("APPROVE"); actions.add("REOPEN"); } }
            case "APPROVED" -> { if (me.has("TAX_WRITE") && calculator(f.type).fileable()) actions.add("RECORD_FILED"); if (me.has("TAX_APPROVE")) actions.add("REOPEN"); }
            default -> { if (me.has("TAX_WRITE")) actions.add("REVISE"); }
        }
        boolean stale = false;
        if (full && !f.status.equals("FILED")) {
            try {
                stale = changed(f, calculator(f.type).compute(scope(f)));
            } catch (ApiException e) {
                stale = true;
            }
        }
        JsonNode data = full ? f.data : json.valueToTree(Map.of("figures", f.data.path("figures")));
        return new FilingDto(f.id, f.clientId, rs.getString("display_name"), f.type, f.reg, rs.getString("gstin"), f.from, f.to, f.revision,
                f.status, f.inputs, data, rs.getBoolean("provisional"), rs.getString("preparer"), rs.getTimestamp("prepared_at").toInstant(),
                rs.getString("approver"), rs.getTimestamp("approved_at") == null ? null : rs.getTimestamp("approved_at").toInstant(),
                rs.getBoolean("self_approved"), rs.getString("review_comment"), rs.getObject("filed_on", LocalDate.class),
                rs.getString("reference_no"), stale, calculator(f.type).hasPortalFile(f.type, f.to), actions, f.version);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @RestController
    @RequestMapping("/api/v1/returns")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        public record Comment(@Size(max = 1000) String reason) {
        }

        public record Filed(@NotNull LocalDate filedOn, @NotBlank @Size(max = 100) String referenceNo) {
        }

        private final FilingService service;

        public Controller(FilingService service) {
            this.service = service;
        }

        @GetMapping
        public List<FilingDto> list(@RequestParam(required = false) UUID clientId, @RequestParam(defaultValue = "") List<String> type,
                                    @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
            return service.list(clientId, type, from, to);
        }

        @GetMapping("/{id}")
        public FilingDto get(@PathVariable UUID id) {
            return service.get(id);
        }

        @GetMapping("/{id}/export")
        public ResponseEntity<byte[]> export(@PathVariable UUID id, @RequestParam String format) {
            return service.export(id, format);
        }

        @PutMapping
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public FilingDto prepare(@Valid @RequestBody PrepareRequest r) {
            return service.prepare(r);
        }

        @PostMapping("/{id}/submit")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public FilingDto submit(@PathVariable UUID id) {
            return service.submit(id);
        }

        @PostMapping("/{id}/approve")
        @PreAuthorize("hasAuthority('TAX_APPROVE')")
        public FilingDto approve(@PathVariable UUID id, @Valid @RequestBody(required = false) Comment c) {
            return service.approve(id, c == null ? null : c.reason());
        }

        @PostMapping("/{id}/reopen")
        @PreAuthorize("hasAuthority('TAX_APPROVE')")
        public FilingDto reopen(@PathVariable UUID id, @Valid @RequestBody Comment c) {
            return service.reopen(id, c.reason());
        }

        @PostMapping("/{id}/filed")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public FilingDto filed(@PathVariable UUID id, @Valid @RequestBody Filed f) {
            return service.recordFiled(id, f.filedOn(), f.referenceNo());
        }

        @DeleteMapping("/{id}")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public void delete(@PathVariable UUID id) {
            service.delete(id);
        }
    }
}
