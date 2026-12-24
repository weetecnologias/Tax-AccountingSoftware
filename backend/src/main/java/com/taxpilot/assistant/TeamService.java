package com.taxpilot.assistant;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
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
import com.taxpilot.jobs.JobService;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.work.WorkService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Starts reviews by the AI team, shows them, and records what a person decided about each finding. */
@Service
public class TeamService {

    /** One review with opinions asks the model up to nine times. */
    private static final int AI_RUNS_PER_DAY = 20;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    public record StartRequest(@NotNull UUID clientId, @Size(max = 1000) String question, boolean useAi, LocalDate asOf) {
    }

    public record TaskRequest(@NotNull LocalDate dueDate, UUID assigneeId) {
    }

    public record DismissRequest(@NotBlank @Size(max = 500) String reason) {
    }

    public record TeamStatus(boolean aiAvailable, boolean aiEnabled, int aiRunsLeftToday) {
    }

    public record RunSummary(UUID id, Instant createdAt, String createdBy, String status, boolean useAi, long open, long urgent) {
    }

    public record ClientSummary(UUID clientId, String clientName, UUID runId, String status, Instant checkedAt, long urgent, long medium, long low) {
    }

    public record FindingDto(UUID id, String ref, String specialist, String severity, String title, String detail, JsonNode evidence, JsonNode affects, String link, String decision, String decisionNote, String decidedBy,
                             UUID workItemId, boolean mayDismiss) {
    }

    public record MessageDto(int round, String author, boolean ok, JsonNode body, String sent, String model) {
    }

    public record RunDto(UUID id, UUID clientId, String clientName, String question, LocalDate from, LocalDate to, String status, boolean useAi, String step, JsonNode checked, JsonNode conclusion, String error, String createdBy,
                         Instant createdAt, Instant finishedAt, long inputTokens, long outputTokens, List<FindingDto> findings, List<MessageDto> messages) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ClientService clients;
    private final AssistantService assistant;
    private final JobService jobs;
    private final WorkService work;
    private final AuditService audit;

    public TeamService(JdbcTemplate jdbc, JsonMapper json, ClientService clients, AssistantService assistant, JobService jobs, WorkService work, AuditService audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.clients = clients;
        this.assistant = assistant;
        this.jobs = jobs;
        this.work = work;
        this.audit = audit;
    }

    public TeamStatus status() {
        var s = assistant.status();
        return new TeamStatus(s.available(), s.enabled(), Math.max(0, AI_RUNS_PER_DAY - aiRunsToday()));
    }

    private int aiRunsToday() {
        return jdbc.queryForObject("select count(*) from team_runs where use_ai and organisation_id=? and created_at > now() - interval '24 hours'", Integer.class, Organisations.current());
    }

    @Transactional
    public RunDto start(StartRequest r) {
        clients.find(r.clientId());
        if (r.useAi()) {
            var s = assistant.status();
            if (!s.available() || !s.enabled()) throw ApiException.conflict("ASSISTANT_OFF", "The AI is switched off for your firm. The team can still run its checks.");
            if (aiRunsToday() >= AI_RUNS_PER_DAY) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_RUNS", "Your firm used its " + AI_RUNS_PER_DAY + " AI reviews for today. The checks can still run without AI.");
        }
        String question = r.question() == null || r.question().isBlank() ? null : r.question().trim();
        if (question != null && !r.useAi()) throw ApiException.field("question", "Only the AI can answer a question. Switch it on for this review or leave the question empty.");
        LocalDate today = LocalDate.now(INDIA), to = r.asOf() == null ? today : r.asOf();
        if (to.isAfter(today) || to.isBefore(today.minusYears(8))) throw ApiException.field("asOf", "Choose a date in the last eight years, not in the future");
        UUID id = queue(r.clientId(), question, r.useAi(), false, to);
        audit.record("AI_TEAM_STARTED", "CLIENT", r.clientId(), r.clientId(), Map.of("useAi", r.useAi()));
        return get(id);
    }

    /** Fixed checks only, so a firm can look over every client at no cost. */
    @Transactional
    public Map<String, Integer> startAll() {
        List<UUID> all = jdbc.queryForList("select c.id from clients c where c.status='ACTIVE' and not exists (select 1 from team_runs t where t.client_id=c.id and t.status in ('QUEUED','RUNNING')) order by c.display_name", UUID.class);
        all.forEach(c -> queue(c, null, false, true, LocalDate.now(INDIA)));
        audit.record("AI_TEAM_STARTED", "ORGANISATION", Organisations.current(), null, Map.of("clients", all.size()));
        return Map.of("started", all.size());
    }

    private UUID queue(UUID client, String question, boolean useAi, boolean quiet, LocalDate to) {
        UUID id = UUID.randomUUID(), me = CurrentUser.require().id();
        try {
            jdbc.update("insert into team_runs (id, organisation_id, client_id, question, period_from, period_to, use_ai, created_by) values (?,?,?,?,?,?,?,?)", id, Organisations.current(), client, question,
                    LocalDate.of(WorkService.startYear(WorkService.fyLabel(to)), 4, 1), to, useAi, me);
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("ALREADY_RUNNING", "The team is already looking at this client");
        }
        jobs.enqueue(Organisations.current(), client, me, TeamJob.TYPE, "AI team review", Map.of("runId", id.toString(), "quiet", quiet), 1);
        return id;
    }

    @Transactional(readOnly = true)
    public List<ClientSummary> overview() {
        return jdbc.query("""
                select c.id, c.display_name, t.id run_id, t.status, t.finished_at, count(f.id) filter (where f.severity='HIGH') h, count(f.id) filter (where f.severity='MEDIUM') m, count(f.id) filter (where f.severity='LOW') l
                from clients c left join lateral (select * from team_runs r where r.client_id=c.id order by r.created_at desc limit 1) t on true left join team_findings f on f.run_id=t.id and f.decision='OPEN'
                where c.status='ACTIVE' group by c.id, c.display_name, t.id, t.status, t.finished_at order by h desc, m desc, c.display_name""", (rs, i) -> new ClientSummary(rs.getObject("id", UUID.class), rs.getString("display_name"),
                rs.getObject("run_id", UUID.class), rs.getString("status"), at(rs.getTimestamp("finished_at")), rs.getLong("h"), rs.getLong("m"), rs.getLong("l")));
    }

    @Transactional(readOnly = true)
    public List<RunSummary> list(UUID client) {
        return jdbc.query("select t.*, u.full_name, (select count(*) from team_findings f where f.run_id=t.id and f.decision='OPEN') o, (select count(*) from team_findings f where f.run_id=t.id and f.decision='OPEN' and f.severity='HIGH') h"
                + " from team_runs t join users u on u.id=t.created_by where t.client_id=? order by t.created_at desc limit 20", (rs, i) -> new RunSummary(rs.getObject("id", UUID.class), at(rs.getTimestamp("created_at")), rs.getString("full_name"),
                rs.getString("status"), rs.getBoolean("use_ai"), rs.getLong("o"), rs.getLong("h")), client);
    }

    @Transactional(readOnly = true)
    public RunDto get(UUID id) {
        CurrentUser me = CurrentUser.require();
        List<FindingDto> findings = jdbc.query("select f.*, u.full_name from team_findings f left join users u on u.id=f.decided_by where f.run_id=? order by length(f.ref), f.ref", (rs, i) -> new FindingDto(rs.getObject("id", UUID.class), rs.getString("ref"),
                rs.getString("specialist"), rs.getString("severity"), rs.getString("title"), rs.getString("detail"), json.readTree(rs.getString("evidence")), json.readTree(rs.getString("affects")), rs.getString("link"), rs.getString("decision"),
                rs.getString("decision_note"), rs.getString("full_name"), rs.getObject("work_item_id", UUID.class), mayDismiss(me, rs.getString("severity"))), id);
        long[] tokens = new long[2];
        List<MessageDto> messages = jdbc.query("select * from team_messages where run_id=? order by round, array_position(array['ACCOUNTING','GST','INCOME_TAX','AUDIT','COORDINATOR']::varchar[], author)", (rs, i) -> {
            tokens[0] += rs.getLong("input_tokens");
            tokens[1] += rs.getLong("output_tokens");
            return new MessageDto(rs.getInt("round"), rs.getString("author"), rs.getBoolean("ok"), json.readTree(rs.getString("body")), rs.getString("sent"), rs.getString("model"));
        }, id);
        return jdbc.query("select t.*, c.display_name, u.full_name from team_runs t join clients c on c.id=t.client_id join users u on u.id=t.created_by where t.id=?", (rs, i) -> new RunDto(id, rs.getObject("client_id", UUID.class),
                rs.getString("display_name"), rs.getString("question"), rs.getObject("period_from", LocalDate.class), rs.getObject("period_to", LocalDate.class), rs.getString("status"), rs.getBoolean("use_ai"), rs.getString("step"),
                json.readTree(rs.getString("checked")), rs.getString("conclusion") == null ? null : json.readTree(rs.getString("conclusion")), rs.getString("error"), rs.getString("full_name"), at(rs.getTimestamp("created_at")),
                at(rs.getTimestamp("finished_at")), tokens[0], tokens[1], findings, messages), id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Review"));
    }

    /** Only someone who approves work may wave an urgent finding away. */
    private static boolean mayDismiss(CurrentUser me, String severity) {
        return me.has("WORK_WRITE") && (!severity.equals("HIGH") || me.has("ACCOUNTING_APPROVE") || me.has("TAX_APPROVE"));
    }

    private Map<String, Object> open(UUID finding) {
        Map<String, Object> f = jdbc.queryForList("select * from team_findings where id=? for update", finding).stream().findFirst().orElseThrow(() -> ApiException.notFound("Finding"));
        if (!"OPEN".equals(f.get("decision"))) throw ApiException.conflict("ALREADY_DECIDED", "Someone already dealt with this finding");
        return f;
    }

    @Transactional
    public RunDto task(UUID finding, TaskRequest r) {
        Map<String, Object> f = open(finding);
        UUID client = (UUID) f.get("client_id");
        var item = work.createTask(new WorkService.TaskRequest(client, (String) f.get("title"), f.get("detail") + "\n\nFrom the AI team's review, finding " + f.get("ref") + ".", r.dueDate(), "HIGH".equals(f.get("severity")) ? "HIGH" : "NORMAL", r.assigneeId()));
        decide(finding, client, "TASK", null, item.id());
        return get((UUID) f.get("run_id"));
    }

    @Transactional
    public RunDto dismiss(UUID finding, DismissRequest r) {
        Map<String, Object> f = open(finding);
        if (!mayDismiss(CurrentUser.require(), (String) f.get("severity"))) throw ApiException.forbidden("NOT_ALLOWED", "Only a partner or administrator can dismiss an urgent finding");
        decide(finding, (UUID) f.get("client_id"), "DISMISSED", r.reason().trim(), null);
        return get((UUID) f.get("run_id"));
    }

    private void decide(UUID finding, UUID client, String decision, String note, UUID item) {
        jdbc.update("update team_findings set decision=?, decision_note=?, decided_by=?, decided_at=now(), work_item_id=? where id=?", decision, note, CurrentUser.require().id(), item, finding);
        Map<String, Object> detail = new LinkedHashMap<>(Map.of("decision", decision));
        if (note != null) detail.put("reason", note);
        audit.record("AI_FINDING_DECIDED", "TEAM_FINDING", finding, client, detail);
    }

    private static Instant at(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    @RestController
    @RequestMapping("/api/v1/team")
    @PreAuthorize("hasAuthority('ACCOUNTING_READ') and hasAuthority('TAX_READ')")
    public static class Controller {

        private static final String WRITE = "hasAuthority('ACCOUNTING_READ') and hasAuthority('TAX_READ') and hasAuthority('WORK_WRITE')";
        private final TeamService service;

        public Controller(TeamService service) {
            this.service = service;
        }

        @GetMapping("/status")
        public TeamStatus status() {
            return service.status();
        }

        @GetMapping("/overview")
        public List<ClientSummary> overview() {
            return service.overview();
        }

        @GetMapping("/runs")
        public List<RunSummary> list(@RequestParam UUID clientId) {
            return service.list(clientId);
        }

        @GetMapping("/runs/{id}")
        public RunDto get(@PathVariable UUID id) {
            return service.get(id);
        }

        @PostMapping("/runs")
        @ResponseStatus(HttpStatus.ACCEPTED)
        @PreAuthorize(WRITE)
        public RunDto start(@Valid @RequestBody StartRequest r) {
            return service.start(r);
        }

        @PostMapping("/runs/all")
        @ResponseStatus(HttpStatus.ACCEPTED)
        @PreAuthorize(WRITE)
        public Map<String, Integer> startAll() {
            return service.startAll();
        }

        @PostMapping("/findings/{id}/task")
        @PreAuthorize(WRITE)
        public RunDto task(@PathVariable UUID id, @Valid @RequestBody TaskRequest r) {
            return service.task(id, r);
        }

        @PostMapping("/findings/{id}/dismiss")
        @PreAuthorize(WRITE)
        public RunDto dismiss(@PathVariable UUID id, @Valid @RequestBody DismissRequest r) {
            return service.dismiss(id, r);
        }
    }
}
