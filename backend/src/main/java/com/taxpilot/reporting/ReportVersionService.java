package com.taxpilot.reporting;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.common.crypto.BlindIndex;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.settings.SettingsService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.json.JsonMapper;

/**
 * Review of reports before they leave the firm. Preparing a report freezes its content as a numbered version; a second
 * person approves or returns it. If the books change afterwards the version keeps its figures and is shown as out of date.
 */
@Service
public class ReportVersionService {

    public record Version(UUID id, UUID clientId, ReportExportService.Report report, String title, String period, int versionNo, String status, String preparedBy, Instant preparedAt,
                          String reviewedBy, Instant reviewedAt, String comment, boolean selfReviewed, boolean canReview) {
    }

    /** {@code changed}: the books now give different figures from the latest version. */
    public record State(Version latest, boolean changed) {
    }

    public record PrepareRequest(@NotNull UUID clientId, @NotNull ReportExportService.Report report, @NotNull @Valid ReportExportService.Params params) {
    }

    public record ReviewRequest(boolean approve, @Size(max = 1000) String comment) {
    }

    /** What is stored: the report itself, without who asked for it or when. */
    record Content(String title, String clientLine, String periodLine, List<ReportDocument.Column> columns, List<ReportDocument.Row> rows, List<String> notes) {
        static Content of(ReportDocument d) {
            return new Content(d.title, d.clientLine, d.periodLine, d.columns, d.rows, d.notes);
        }
    }

    private static final String SELECT = """
            select v.*, v.content->>'title' title, p.full_name prepared_name, r.full_name reviewed_name from report_versions v
            join users p on p.id = v.prepared_by left join users r on r.id = v.reviewed_by where\s""";

    private final ReportExportService exports;
    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final SettingsService settings;
    private final AuditService audit;
    private final JsonMapper json;

    public ReportVersionService(ReportExportService exports, JdbcTemplate jdbc, ClientService clients, SettingsService settings, AuditService audit, JsonMapper json) {
        this.exports = exports;
        this.jdbc = jdbc;
        this.clients = clients;
        this.settings = settings;
        this.audit = audit;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public List<Version> list(UUID clientId) {
        clients.find(clientId);
        return jdbc.query(SELECT + "v.client_id = ? order by v.prepared_at desc limit 300", this::map, clientId);
    }

    @Transactional(readOnly = true)
    public State state(UUID clientId, ReportExportService.Report report, ReportExportService.Params params) {
        clients.find(clientId);
        return latest(clientId, report, params).map(v -> new State(v, !hashOf(v.id()).equals(hash(Content.of(exports.build(report, clientId, params)))))).orElse(new State(null, false));
    }

    @Transactional
    public Version prepare(PrepareRequest r) {
        clients.find(r.clientId());
        jdbc.queryForList("select id from clients where id = ? for update", UUID.class, r.clientId());
        ReportDocument d = exports.build(r.report(), r.clientId(), r.params());
        Content content = Content.of(d);
        String hash = hash(content);
        Version last = latest(r.clientId(), r.report(), r.params()).orElse(null);
        if (last != null && !"RETURNED".equals(last.status()) && hashOf(last.id()).equals(hash)) {
            throw ApiException.conflict("NOTHING_CHANGED", "Version " + last.versionNo() + " already has these figures");
        }
        UUID id = UUID.randomUUID();
        int no = last == null ? 1 : last.versionNo() + 1;
        jdbc.update("insert into report_versions (id, organisation_id, client_id, report, params, period_label, version_no, content, content_hash, prepared_by) values (?,?,?,?,?,?,?,?::jsonb,?,?)", id, Organisations.current(), r.clientId(),
                r.report().name(), r.params().key(), d.periodLine, no, json.writeValueAsString(content), hash, CurrentUser.require().id());
        audit.record("REPORT_PREPARED", "REPORT", id, r.clientId(), Map.of("report", r.report().name(), "version", no));
        return find(id);
    }

    @Transactional
    public Version review(UUID id, ReviewRequest r) {
        Version v = find(id);
        jdbc.queryForList("select id from report_versions where id = ? for update", UUID.class, id);
        if (!"PREPARED".equals(find(id).status())) throw ApiException.conflict("INVALID_TRANSITION", "This version was already reviewed");
        if (!r.approve() && (r.comment() == null || r.comment().isBlank())) throw ApiException.field("comment", "Say what needs to change");
        UUID me = CurrentUser.require().id();
        boolean self = settings.checkApprover(me, "review", preparer(id)).selfApproval();
        jdbc.update("update report_versions set status = ?, reviewed_by = ?, reviewed_at = now(), review_comment = ?, self_reviewed = ? where id = ?", r.approve() ? "REVIEWED" : "RETURNED", me,
                r.comment() == null || r.comment().isBlank() ? null : r.comment().trim(), self, id);
        audit.record(r.approve() ? "REPORT_REVIEWED" : "REPORT_RETURNED", "REPORT", id, v.clientId(), Map.of("report", v.report().name(), "version", v.versionNo(), "selfReviewed", self));
        return find(id);
    }

    /** The stored version exactly as it was reviewed, with its sign-off. */
    @Transactional
    public ReportExportService.Exported export(UUID id, ReportExportService.Format format) {
        Version v = find(id);
        Content c = json.readValue(jdbc.queryForObject("select content from report_versions where id = ?", String.class, id), Content.class);
        ReportDocument d = new ReportDocument(c.title(), c.clientLine(), c.periodLine(), settings.letterhead(), exports.me(), Instant.now());
        d.columns.addAll(c.columns());
        d.rows.addAll(c.rows());
        d.notes.addAll(c.notes());
        d.note(ReportExportService.signOff(v));
        return exports.render(d, format, v.report().name() + "-v" + v.versionNo(), v.clientId(), Map.of("report", v.report().name(), "version", v.versionNo()));
    }

    /** The version a fresh export matches, so its sign-off can be printed on it. */
    java.util.Optional<Version> matching(UUID clientId, ReportExportService.Report report, ReportExportService.Params params, ReportDocument d) {
        return latest(clientId, report, params).filter(v -> hashOf(v.id()).equals(hash(Content.of(d))));
    }

    private java.util.Optional<Version> latest(UUID clientId, ReportExportService.Report report, ReportExportService.Params params) {
        return jdbc.query(SELECT + "v.client_id = ? and v.report = ? and v.params = ? order by v.version_no desc limit 1", this::map, clientId, report.name(), params.key()).stream().findFirst();
    }

    private Version find(UUID id) {
        Version v = jdbc.query(SELECT + "v.id = ?", this::map, id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Report version"));
        clients.find(v.clientId());
        return v;
    }

    private String hashOf(UUID id) {
        return jdbc.queryForObject("select content_hash from report_versions where id = ?", String.class, id);
    }

    private UUID preparer(UUID id) {
        return jdbc.queryForObject("select prepared_by from report_versions where id = ?", UUID.class, id);
    }

    private String hash(Content c) {
        return BlindIndex.sha256Hex(json.writeValueAsString(c));
    }

    private Version map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        CurrentUser me = CurrentUser.require();
        String status = rs.getString("status");
        boolean mine = me.id().equals(rs.getObject("prepared_by", UUID.class));
        return new Version(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), ReportExportService.Report.valueOf(rs.getString("report")), rs.getString("title"), rs.getString("period_label"), rs.getInt("version_no"), status,
                rs.getString("prepared_name"), rs.getTimestamp("prepared_at").toInstant(), rs.getString("reviewed_name"), rs.getTimestamp("reviewed_at") == null ? null : rs.getTimestamp("reviewed_at").toInstant(), rs.getString("review_comment"),
                rs.getBoolean("self_reviewed"), "PREPARED".equals(status) && me.has("ACCOUNTING_APPROVE") && (!mine || settings.allowSelfApproval()));
    }

    @RestController
    @RequestMapping("/api/v1/accounting/report-versions")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ')")
    public static class Controller {
        private final ReportVersionService service;

        public Controller(ReportVersionService service) {
            this.service = service;
        }

        @GetMapping
        public List<Version> list(@RequestParam UUID clientId) {
            return service.list(clientId);
        }

        @GetMapping("/state")
        public State state(@RequestParam UUID clientId, @RequestParam ReportExportService.Report report, ReportExportService.Params params) {
            return service.state(clientId, report, params);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('ACCOUNTING_WRITE')")
        public Version prepare(@Valid @RequestBody PrepareRequest r) {
            return service.prepare(r);
        }

        @PostMapping("/{id}/review")
        @PreAuthorize("hasAuthority('ACCOUNTING_APPROVE')")
        public Version review(@PathVariable UUID id, @Valid @RequestBody ReviewRequest r) {
            return service.review(id, r);
        }

        @GetMapping("/{id}/export")
        public ResponseEntity<byte[]> export(@PathVariable UUID id, @RequestParam(defaultValue = "PDF") String format) {
            return ReportingController.file(service.export(id, ReportExportService.Format.parse(format)));
        }
    }
}
