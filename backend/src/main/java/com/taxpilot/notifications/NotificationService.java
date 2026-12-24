package com.taxpilot.notifications;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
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
import com.taxpilot.common.Organisations;
import com.taxpilot.rules.RuleApprovedEvent;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** In-app notifications. Browser push (see {@link WebPushSender}) only signals that something new is waiting. */
@Service
public class NotificationService {

    public record NotificationDto(UUID id, String kind, String severity, String title, String body, String link,
                                  Instant createdAt, Instant readAt) {
    }

    public record Inbox(long unread, List<NotificationDto> items) {
    }

    /** Published inside the writing transaction; push messages go out only after it commits. */
    public record PushRequested(List<UUID> userIds) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final AuditService audit;
    private final ApplicationEventPublisher events;

    public NotificationService(JdbcTemplate jdbc, TenantContext tenants, AuditService audit, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.audit = audit;
        this.events = events;
    }

    /** Sends to users of the caller's own firm. The dedupe key stops the same message being sent twice. */
    @Transactional
    public void notify(List<UUID> users, String kind, String severity, String title, String body, String link, String dedupeKey) {
        List<UUID> sent = users.stream().filter(java.util.Objects::nonNull).distinct().filter(u -> jdbc.update("""
                insert into notifications (organisation_id, user_id, kind, severity, title, body, link, dedupe_key)
                select organisation_id, id, ?, ?, ?, ?, ?, ? from users where id = ? on conflict (user_id, dedupe_key) do nothing""",
                kind, severity, cut(title, 200), cut(body, 1000), link, dedupeKey, u) == 1).toList();
        if (!sent.isEmpty()) events.publishEvent(new PushRequested(sent));
    }

    /** Tells the client's reviewer that work waits for approval. The person who submitted it is skipped. */
    @Transactional
    public void approvalNeeded(UUID clientId, UUID submittedBy, String what, String link, String dedupeKey) {
        List<UUID> to = jdbc.queryForList("select reviewer_id from clients where id = ? and reviewer_id is not null", UUID.class, clientId)
                .stream().filter(u -> !u.equals(submittedBy)).toList();
        notify(to, "APPROVAL", "INFO", "Approval needed: " + what, null, link, dedupeKey);
    }

    private void toEveryone(String kind, String severity, String title, String body, String link, String dedupeKey) {
        List<UUID> users = jdbc.queryForList("""
                insert into notifications (organisation_id, user_id, kind, severity, title, body, link, dedupe_key)
                select u.organisation_id, u.id, ?, ?, ?, ?, ?, ? from users u join organisations o on o.id = u.organisation_id
                where u.active and o.status = 'ACTIVE' and u.client_id is null
                on conflict (user_id, dedupe_key) do nothing returning user_id""", UUID.class,
                kind, severity, cut(title, 200), cut(body, 1000), link, dedupeKey);
        if (!users.isEmpty()) events.publishEvent(new PushRequested(users));
    }

    /** An amendment reaches every firm's staff. First approvals of the starting rulebook are not announced. */
    @EventListener
    void onRuleApproved(RuleApprovedEvent e) {
        if (!e.amendment()) return;
        jdbc.query("""
                select r.name, v.effective_from, v.change_note, v.legal_reference from tax_rule_versions v
                join tax_rules r on r.id = v.rule_id where v.id = ?""", rs -> {
            String note = rs.getString("change_note");
            toEveryone("RULE_CHANGE", "WARNING", "Rule changed from " + rs.getDate("effective_from").toLocalDate().format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.ENGLISH)) + ": " + rs.getString("name"),
                    (note == null ? "" : note + ". ") + "Reference: " + rs.getString("legal_reference"),
                    "/tax-rules/" + e.ruleId(), "rule:" + e.versionId());
        }, e.versionId());
    }

    @Transactional(readOnly = true)
    public Inbox inbox(boolean unreadOnly) {
        UUID me = CurrentUser.require().id();
        List<NotificationDto> items = jdbc.query("select * from notifications where user_id = ? and (not ? or read_at is null) "
                + "order by created_at desc limit 100", (rs, i) -> new NotificationDto(rs.getObject("id", UUID.class),
                rs.getString("kind"), rs.getString("severity"), rs.getString("title"), rs.getString("body"), rs.getString("link"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("read_at") == null ? null : rs.getTimestamp("read_at").toInstant()), me, unreadOnly);
        return new Inbox(jdbc.queryForObject("select count(*) from notifications where user_id = ? and read_at is null", Long.class, me), items);
    }

    @Transactional
    public void markRead(UUID idOrNull) {
        UUID me = CurrentUser.require().id();
        if (idOrNull == null) jdbc.update("update notifications set read_at = now() where user_id = ? and read_at is null", me);
        else jdbc.update("update notifications set read_at = coalesce(read_at, now()) where user_id = ? and id = ?", me, idOrNull);
    }

    @Transactional
    public void subscribe(String endpoint) {
        WebPushSender.requireKnownService(endpoint);
        CurrentUser me = CurrentUser.require();
        tenants.asSystem(() -> jdbc.update("""
                insert into push_subscriptions (organisation_id, user_id, endpoint) values (?,?,?)
                on conflict (endpoint) do update set user_id = excluded.user_id, organisation_id = excluded.organisation_id""",
                me.organisationId(), me.id(), endpoint));
    }

    @Transactional
    public void unsubscribe(String endpoint) {
        jdbc.update("delete from push_subscriptions where user_id = ? and endpoint = ?", CurrentUser.require().id(), endpoint);
    }

    public void broadcast(BroadcastRequest r) {
        CurrentUser me = CurrentUser.require();
        tenants.asSystem(() -> {
            toEveryone("ANNOUNCEMENT", r.severity(), r.title().trim(), r.body(), null, "broadcast:" + UUID.randomUUID());
            audit.recordAs(me.id(), me.email(), "PLATFORM_BROADCAST", "ORGANISATION", Organisations.DEFAULT_ID, null,
                    java.util.Map.of("title", r.title().trim(), "severity", r.severity()));
            return null;
        });
    }

    private static String cut(String s, int max) {
        return s == null || s.isBlank() ? null : s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    public record BroadcastRequest(@NotBlank @Size(max = 200) String title, @Size(max = 1000) String body,
                                   @NotBlank @Pattern(regexp = "INFO|WARNING|URGENT") String severity) {
    }

    @RestController
    @RequestMapping("/api/v1")
    public static class Controller {

        public record Subscription(@NotBlank @Size(max = 1000) String endpoint) {
        }

        public record PushKey(String publicKey) {
        }

        private final NotificationService service;
        private final WebPushSender push;

        public Controller(NotificationService service, WebPushSender push) {
            this.service = service;
            this.push = push;
        }

        @GetMapping("/notifications")
        public Inbox inbox(@RequestParam(defaultValue = "false") boolean unread) {
            return service.inbox(unread);
        }

        @PostMapping("/notifications/{id}/read")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void read(@PathVariable UUID id) {
            service.markRead(id);
        }

        @PostMapping("/notifications/read-all")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void readAll() {
            service.markRead(null);
        }

        @GetMapping("/notifications/push-key")
        public PushKey key() {
            return new PushKey(push.publicKey());
        }

        @PostMapping("/notifications/push-subscriptions")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void subscribe(@Valid @RequestBody Subscription s) {
            service.subscribe(s.endpoint());
        }

        @PostMapping("/notifications/push-subscriptions/remove")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public void unsubscribe(@Valid @RequestBody Subscription s) {
            service.unsubscribe(s.endpoint());
        }

        @PostMapping("/platform/broadcast")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        @PreAuthorize("hasAuthority('PLATFORM_BROADCAST')")
        public void broadcast(@Valid @RequestBody BroadcastRequest r) {
            service.broadcast(r);
        }
    }
}
