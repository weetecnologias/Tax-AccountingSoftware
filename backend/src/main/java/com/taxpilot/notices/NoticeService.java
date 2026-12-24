package com.taxpilot.notices;

import java.math.BigDecimal;
import java.time.LocalDate;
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
import com.taxpilot.notifications.NotificationService;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.settings.SettingsService;
import com.taxpilot.work.WorkService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** Department notices: received → reply drafted → approved → filed on the portal → closed, with a deadline on the calendar. */
@Service
public class NoticeService {

    public record NoticeRequest(@NotNull UUID clientId, @NotBlank @Pattern(regexp = "GST|INCOME_TAX|TDS") String tax, @NotBlank @Size(max = 60) String noticeType,
                                @NotBlank @Size(max = 100) String referenceNo, @Size(max = 40) String periodLabel, @NotNull LocalDate issuedOn, @NotNull LocalDate replyDue, String demand,
                                @NotBlank @Size(max = 500) String subject, UUID documentId, UUID assigneeId) {
    }

    public record Notice(UUID id, UUID clientId, String clientName, String tax, String noticeType, String referenceNo, String periodLabel, LocalDate issuedOn, LocalDate replyDue, String demand,
                         String subject, String status, String reply, String replyBy, String approvedBy, LocalDate repliedOn, String replyReference, UUID documentId, List<String> allowedActions) {
    }

    private static final String SELECT = "select n.*, c.display_name, r.full_name rn, a.full_name an from tax_notices n join clients c on c.id=n.client_id left join users r on r.id=n.reply_by left join users a on a.id=n.approved_by";

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final WorkService work;
    private final AuditService audit;
    private final SettingsService settings;
    private final NotificationService notifications;

    public NoticeService(JdbcTemplate jdbc, ClientService clients, WorkService work, AuditService audit, SettingsService settings, NotificationService notifications) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.work = work;
        this.audit = audit;
        this.settings = settings;
        this.notifications = notifications;
    }

    @Transactional
    public Notice create(NoticeRequest r) {
        clients.find(r.clientId());
        if (r.replyDue().isBefore(r.issuedOn())) throw ApiException.field("replyDue", "The reply date is before the issue date");
        BigDecimal demand = r.demand() == null || r.demand().isBlank() ? null : Money.parse(r.demand(), "demand");
        if (jdbc.queryForObject("select count(*) from tax_notices where client_id=? and reference_no=?", Long.class, r.clientId(), r.referenceNo().trim()) > 0) throw ApiException.field("referenceNo", "This notice is already recorded");
        if (r.documentId() != null && jdbc.queryForObject("select count(*) from documents where id=? and client_id=?", Long.class, r.documentId(), r.clientId()) == 0) throw ApiException.field("documentId", "Choose a document of this client");
        UUID task = work.createTask(new WorkService.TaskRequest(r.clientId(), "Reply to " + r.noticeType().trim() + " " + r.referenceNo().trim(), r.subject().trim(), r.replyDue(), "HIGH", r.assigneeId())).id();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into tax_notices (id, organisation_id, client_id, tax, notice_type, reference_no, period_label, issued_on, reply_due, demand, subject, document_id, work_item_id, created_by)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", id, Organisations.current(), r.clientId(), r.tax(), r.noticeType().trim(), r.referenceNo().trim(), r.periodLabel(), r.issuedOn(), r.replyDue(),
                demand, r.subject().trim(), r.documentId(), task, CurrentUser.require().id());
        audit.record("NOTICE_RECORDED", "TAX_NOTICE", id, r.clientId(), Map.of("reference", r.referenceNo().trim(), "due", r.replyDue().toString()));
        return get(id);
    }

    @Transactional
    public Notice draftReply(UUID id, String reply) {
        Notice n = lock(id, "OPEN", "REPLY_DRAFTED");
        if (reply == null || reply.isBlank()) throw ApiException.field("reply", "Write the reply");
        UUID me = CurrentUser.require().id();
        jdbc.update("update tax_notices set reply=?, reply_by=?, status='REPLY_DRAFTED', version=version+1 where id=?", reply.trim(), me, id);
        audit.record("NOTICE_REPLY_DRAFTED", "TAX_NOTICE", id, n.clientId(), Map.of("reference", n.referenceNo()));
        notifications.approvalNeeded(n.clientId(), me, "reply to notice " + n.referenceNo(), "/notices/" + id, "notice:" + id + ":" + java.time.Instant.now().getEpochSecond());
        return get(id);
    }

    @Transactional
    public Notice approve(UUID id) {
        Notice n = lock(id, "REPLY_DRAFTED");
        CurrentUser me = CurrentUser.require();
        boolean self = settings.checkApprover(me.id(), "approve", jdbc.queryForObject("select reply_by from tax_notices where id=?", UUID.class, id)).selfApproval();
        jdbc.update("update tax_notices set approved_by=?, status='REPLY_APPROVED', version=version+1 where id=?", me.id(), id);
        audit.record("NOTICE_REPLY_APPROVED", "TAX_NOTICE", id, n.clientId(), Map.of("reference", n.referenceNo(), "selfApproved", self));
        return get(id);
    }

    @Transactional
    public Notice replied(UUID id, LocalDate on, String reference) {
        Notice n = lock(id, "REPLY_APPROVED");
        if (on == null || on.isAfter(LocalDate.now()) || on.isBefore(n.issuedOn())) throw ApiException.field("filedOn", "Enter the date the reply was filed");
        if (reference == null || reference.isBlank()) throw ApiException.field("referenceNo", "Enter the acknowledgement number from the portal");
        jdbc.update("update tax_notices set replied_on=?, reply_reference=?, status='REPLIED', version=version+1 where id=?", on, reference.trim(), id);
        jdbc.update("update work_items set status='DONE', completed_on=?, completed_by=?, reference_no=?, version=version+1, updated_at=now() where id=(select work_item_id from tax_notices where id=?)",
                on, CurrentUser.require().id(), reference.trim(), id);
        audit.record("NOTICE_REPLIED", "TAX_NOTICE", id, n.clientId(), Map.of("reference", n.referenceNo(), "acknowledgement", reference.trim()));
        return get(id);
    }

    /** Back to drafting from an approved reply, or closing a notice after the department's order. */
    @Transactional
    public Notice move(UUID id, String to) {
        Notice n = "CLOSED".equals(to) ? lock(id, "REPLIED") : lock(id, "REPLY_APPROVED");
        if (!"CLOSED".equals(to) && !"REPLY_DRAFTED".equals(to)) throw ApiException.field("status", "Unknown step");
        jdbc.update("update tax_notices set status=?, approved_by=case when ?='REPLY_DRAFTED' then null else approved_by end, version=version+1 where id=?", to, to, id);
        audit.record("NOTICE_" + to, "TAX_NOTICE", id, n.clientId(), Map.of("reference", n.referenceNo()));
        return get(id);
    }

    @Transactional(readOnly = true)
    public List<Notice> list(UUID clientId, boolean openOnly) {
        return jdbc.query(SELECT + " where (?::uuid is null or n.client_id=?) and (not ? or n.status not in ('REPLIED','CLOSED')) order by n.reply_due", (rs, i) -> map(rs), clientId, clientId, openOnly);
    }

    @Transactional(readOnly = true)
    public Notice get(UUID id) {
        return jdbc.query(SELECT + " where n.id=?", (rs, i) -> map(rs), id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Notice"));
    }

    private Notice lock(UUID id, String... allowed) {
        jdbc.query("select 1 from tax_notices where id=? for update", rs -> { }, id);
        Notice n = get(id);
        if (!List.of(allowed).contains(n.status())) throw ApiException.conflict("INVALID_TRANSITION", "This step is not available now");
        return n;
    }

    private Notice map(java.sql.ResultSet rs) throws java.sql.SQLException {
        CurrentUser me = CurrentUser.require();
        String s = rs.getString("status");
        List<String> a = new java.util.ArrayList<>();
        boolean w = me.has("TAX_WRITE"), p = me.has("TAX_APPROVE");
        if (w && (s.equals("OPEN") || s.equals("REPLY_DRAFTED"))) a.add("DRAFT");
        if (p && s.equals("REPLY_DRAFTED") && (!me.id().equals(rs.getObject("reply_by", UUID.class)) || settings.allowSelfApproval())) a.add("APPROVE");
        if (s.equals("REPLY_APPROVED")) { if (w) a.add("RECORD_REPLY"); if (p) a.add("REDRAFT"); }
        if (w && s.equals("REPLIED")) a.add("CLOSE");
        BigDecimal d = rs.getBigDecimal("demand");
        return new Notice(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), rs.getString("display_name"), rs.getString("tax"), rs.getString("notice_type"), rs.getString("reference_no"),
                rs.getString("period_label"), rs.getObject("issued_on", LocalDate.class), rs.getObject("reply_due", LocalDate.class), d == null ? null : Money.str(d), rs.getString("subject"), s, rs.getString("reply"),
                rs.getString("rn"), rs.getString("an"), rs.getObject("replied_on", LocalDate.class), rs.getString("reply_reference"), rs.getObject("document_id", UUID.class), a);
    }

    @RestController
    @RequestMapping("/api/v1/notices")
    @PreAuthorize("hasAuthority('TAX_READ')")
    public static class Controller {

        public record Reply(@NotBlank @Size(max = 20000) String reply) {
        }

        public record Filed(@NotNull LocalDate filedOn, @NotBlank @Size(max = 100) String referenceNo) {
        }

        private final NoticeService service;

        public Controller(NoticeService service) {
            this.service = service;
        }

        @GetMapping
        public List<Notice> list(@RequestParam(required = false) UUID clientId, @RequestParam(defaultValue = "false") boolean open) {
            return service.list(clientId, open);
        }

        @GetMapping("/{id}")
        public Notice get(@PathVariable UUID id) {
            return service.get(id);
        }

        @PostMapping
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Notice create(@Valid @RequestBody NoticeRequest r) {
            return service.create(r);
        }

        @PostMapping("/{id}/reply")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Notice reply(@PathVariable UUID id, @Valid @RequestBody Reply r) {
            return service.draftReply(id, r.reply());
        }

        @PostMapping("/{id}/approve")
        @PreAuthorize("hasAuthority('TAX_APPROVE')")
        public Notice approve(@PathVariable UUID id) {
            return service.approve(id);
        }

        @PostMapping("/{id}/replied")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Notice replied(@PathVariable UUID id, @Valid @RequestBody Filed f) {
            return service.replied(id, f.filedOn(), f.referenceNo());
        }

        @PostMapping("/{id}/close")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Notice close(@PathVariable UUID id) {
            return service.move(id, "CLOSED");
        }

        @PostMapping("/{id}/redraft")
        @PreAuthorize("hasAuthority('TAX_APPROVE')")
        public Notice redraft(@PathVariable UUID id) {
            return service.move(id, "REPLY_DRAFTED");
        }
    }
}
