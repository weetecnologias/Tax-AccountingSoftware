package com.taxpilot.jobs;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;

import jakarta.annotation.PreDestroy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Background work kept in PostgreSQL. Several servers can share the queue: a job is claimed with SKIP LOCKED, a job whose
 * server died is picked up again after its lock runs out, failures are retried with growing pauses, and a job that keeps
 * failing stops as FAILED for a person to look at.
 */
@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final int PARALLEL = 2;
    private static final String LOCK = "interval '10 minutes'";

    public record JobDto(UUID id, UUID clientId, String type, String title, String status, int attempts, int maxAttempts, Instant runAt,
                         String progress, JsonNode result, String lastError, String createdBy, Instant createdAt, Instant finishedAt) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final AuditService audit;
    private final JsonMapper json;
    private final Map<String, JobHandler> handlers;
    private final Semaphore slots = new Semaphore(PARALLEL);
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();

    public JobService(JdbcTemplate jdbc, TenantContext tenants, AuditService audit, JsonMapper json, List<JobHandler> handlers) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.audit = audit;
        this.json = json;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
    }

    /** Joins the caller's transaction: if that rolls back, the job never existed. */
    @Transactional
    public UUID enqueue(UUID organisationId, UUID clientId, UUID createdBy, String type, String title, Map<String, ?> payload, int maxAttempts) {
        if (!handlers.containsKey(type)) throw new IllegalArgumentException("Unknown job type " + type);
        UUID id = UUID.randomUUID();
        jdbc.update("insert into jobs (id, organisation_id, client_id, type, title, payload, max_attempts, created_by) values (?,?,?,?,?,?::jsonb,?,?)",
                id, organisationId, clientId, type, title.length() > 200 ? title.substring(0, 200) : title, json.writeValueAsString(payload), maxAttempts, createdBy);
        return id;
    }

    @Scheduled(fixedDelayString = "${taxpilot.jobs.poll-ms:2000}")
    void poll() {
        while (slots.tryAcquire()) {
            JobHandler.Job job;
            try {
                job = claim();
            } catch (RuntimeException e) {
                slots.release();
                log.warn("The job queue could not be read: {}", e.toString());
                return;
            }
            if (job == null) {
                slots.release();
                return;
            }
            worker.submit(() -> {
                try {
                    execute(job);
                } catch (RuntimeException e) {
                    log.error("Job {} could not be recorded", job.id(), e);
                } finally {
                    slots.release();
                }
            });
        }
    }

    private JobHandler.Job claim() {
        return tenants.asSystem(() -> jdbc.query("""
                update jobs set status = 'RUNNING', attempts = attempts + 1, locked_until = now() + %s where id = (
                    select id from jobs where (status = 'QUEUED' and run_at <= now()) or (status = 'RUNNING' and locked_until < now())
                    order by run_at for update skip locked limit 1)
                returning id, organisation_id, client_id, created_by, payload, attempts""".formatted(LOCK), (rs, i) -> {
            UUID id = rs.getObject("id", UUID.class);
            return new JobHandler.Job(id, rs.getObject("organisation_id", UUID.class), rs.getObject("client_id", UUID.class),
                    rs.getObject("created_by", UUID.class), json.readTree(rs.getString("payload")), rs.getInt("attempts"),
                    text -> tenants.asSystem(() -> jdbc.update("update jobs set progress = left(?, 200), locked_until = now() + " + LOCK + " where id = ?", text, id)));
        }).stream().findFirst().orElse(null));
    }

    private void execute(JobHandler.Job job) {
        String type = tenants.asSystem(() -> jdbc.queryForObject("select type from jobs where id = ?", String.class, job.id()));
        JobHandler handler = handlers.get(type);
        try {
            if (handler == null) throw ApiException.badRequest("UNKNOWN_JOB", "This server does not know this kind of job");
            Map<String, ?> result = handler.run(job);
            tenants.asSystem(() -> jdbc.update("update jobs set status='DONE', finished_at=now(), locked_until=null, last_error=null, result=?::jsonb"
                    + (handler.clearPayload() ? ", payload='{}'" : "") + " where id=?", result == null ? null : json.writeValueAsString(result), job.id()));
        } catch (Exception e) {
            boolean permanent = e instanceof ApiException;
            String message = permanent ? e.getMessage() : e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            log.warn("Job {} ({}) failed on attempt {}: {}", job.id(), type, job.attempt(), message);
            // 30 s, 1 min, 2 min, 4 min … between attempts
            tenants.asSystem(() -> jdbc.update("""
                    update jobs set last_error = left(?, 500), locked_until = null,
                        status = case when ? or attempts >= max_attempts then 'FAILED' else 'QUEUED' end,
                        finished_at = case when ? or attempts >= max_attempts then now() end,
                        run_at = now() + interval '15 seconds' * power(2, attempts) where id = ?""", message, permanent, permanent, job.id()));
        }
    }

    @Transactional(readOnly = true)
    public List<JobDto> list(String status) {
        return jdbc.query(SELECT + " where (?::text is null or j.status = ?) and j.organisation_id = ? order by j.created_at desc limit 200", ROW(),
                status, status, Organisations.current());
    }

    /** The person who started a job may follow it; administrators see all of the firm's jobs. */
    @Transactional(readOnly = true)
    public JobDto get(UUID id) {
        CurrentUser me = CurrentUser.require();
        return jdbc.query(SELECT + " where j.id = ? and (j.created_by = ? or ?)", ROW(), id, me.id(), me.has("SETTINGS_WRITE")).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Job"));
    }

    @Transactional
    public JobDto retry(UUID id) {
        JobDto job = get(id);
        if (!"FAILED".equals(job.status())) throw ApiException.conflict("INVALID_TRANSITION", "Only a failed job can be tried again");
        jdbc.update("update jobs set status='QUEUED', attempts=0, run_at=now(), finished_at=null, last_error=null where id=?", id);
        audit.record("JOB_RETRIED", "JOB", id, job.clientId(), Map.of("type", job.type()));
        return get(id);
    }

    /** Finished jobs are history only; failed ones stay until someone deals with them. */
    @Scheduled(cron = "0 15 3 * * *", zone = "Asia/Kolkata")
    void tidy() {
        tenants.asSystem(() -> {
            jdbc.update("delete from jobs where status = 'DONE' and finished_at < now() - interval '30 days'");
            jdbc.update("delete from rate_limits where minute < extract(epoch from now()) / 60 - 60");
            jdbc.update("delete from password_resets where expires_at < now() - interval '7 days'");
            return null;
        });
    }

    @PreDestroy
    void stop() {
        worker.shutdown();
    }

    private static final String SELECT = "select j.*, u.full_name from jobs j left join users u on u.id = j.created_by";

    private RowMapper<JobDto> ROW() {
        return (rs, i) -> new JobDto(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), rs.getString("type"), rs.getString("title"),
                rs.getString("status"), rs.getInt("attempts"), rs.getInt("max_attempts"), rs.getTimestamp("run_at").toInstant(), rs.getString("progress"),
                rs.getString("result") == null ? null : json.readTree(rs.getString("result")), rs.getString("last_error"), rs.getString("full_name"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());
    }

    @RestController
    @RequestMapping("/api/v1/jobs")
    @PreAuthorize("!hasAuthority('PORTAL_ACCESS')")
    public static class Controller {
        private final JobService service;

        public Controller(JobService service) {
            this.service = service;
        }

        @GetMapping
        @PreAuthorize("hasAuthority('SETTINGS_WRITE')")
        public List<JobDto> list(String status) {
            return service.list(status);
        }

        @GetMapping("/{id}")
        public JobDto get(@PathVariable UUID id) {
            return service.get(id);
        }

        @PostMapping("/{id}/retry")
        @ResponseStatus(HttpStatus.OK)
        @PreAuthorize("hasAuthority('SETTINGS_WRITE')")
        public JobDto retry(@PathVariable UUID id) {
            return service.retry(id);
        }
    }
}
