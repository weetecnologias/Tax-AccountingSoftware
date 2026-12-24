package com.taxpilot.portal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.Organisations;
import com.taxpilot.documents.DocumentService;
import com.taxpilot.documents.DocumentType;
import com.taxpilot.filings.FilingService;
import com.taxpilot.notifications.NotificationService;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;
import com.taxpilot.users.UserService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Logins for the firm's clients: they answer document requests and confirm returns, and see nothing else. */
@Service
public class PortalService {

    public record Login(UUID id, String email, String fullName, boolean active, Instant lastLoginAt) {
    }

    public record DocRequest(UUID id, UUID clientId, String title, String details, String documentType, LocalDate dueOn, String status, String clientNote, String reviewNote, int files, Instant createdAt) {
    }

    public record SharedReturn(UUID filingId, String type, String gstin, LocalDate periodStart, LocalDate periodEnd, String status, LocalDate filedOn, String referenceNo, Instant sharedAt, String decision,
                               String comment, Instant decidedAt) {
    }

    public record OwnDocument(UUID id, String filename, String documentType, String status, Instant uploadedAt, String reviewComment) {
    }

    public record Overview(List<Login> logins, List<DocRequest> requests, List<SharedReturn> returns) {
    }

    public record DueDate(String title, LocalDate dueDate) {
    }

    public record Home(String clientName, String firmName, List<DocRequest> requests, List<SharedReturn> returns, List<OwnDocument> documents, List<DueDate> dueDates) {
    }

    private static final Logger log = LoggerFactory.getLogger(PortalService.class);

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final UserService users;
    private final DocumentService documents;
    private final FilingService filings;
    private final NotificationService notifications;
    private final AuditService audit;
    private final TenantContext tenants;

    public PortalService(JdbcTemplate jdbc, ClientService clients, UserService users, DocumentService documents, FilingService filings, NotificationService notifications, AuditService audit, TenantContext tenants) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.users = users;
        this.documents = documents;
        this.filings = filings;
        this.notifications = notifications;
        this.audit = audit;
        this.tenants = tenants;
    }

    // ------------------------------------------------------------ firm side

    @Transactional(readOnly = true)
    public Overview overview(UUID clientId) {
        clients.find(clientId);
        return new Overview(jdbc.query("select id, email, full_name, active, last_login_at from users where client_id=? order by full_name", (rs, i) -> new Login(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getBoolean(4), rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), clientId), requests(clientId), shares(clientId, false));
    }

    @Transactional
    public Overview addLogin(UUID clientId, String email, String name, String password) {
        clients.findOpen(clientId);
        users.createPortalUser(clientId, email, name, password);
        return overview(clientId);
    }

    @Transactional
    public Overview setLogin(UUID clientId, UUID userId, Boolean active, String password) {
        requireLogin(clientId, userId);
        if (active != null) users.setPortalUserActive(userId, active);
        if (password != null) users.resetPassword(userId, password);
        return overview(clientId);
    }

    private void requireLogin(UUID clientId, UUID userId) {
        if (jdbc.queryForObject("select count(*) from users where id=? and client_id=?", Long.class, userId, clientId) == 0) throw ApiException.notFound("Client login");
    }

    @Transactional
    public Overview request(UUID clientId, String title, String details, DocumentType type, LocalDate dueOn) {
        clients.findOpen(clientId);
        if (dueOn != null && dueOn.isBefore(LocalDate.now())) throw ApiException.field("dueOn", "Choose a date from today onwards");
        UUID id = UUID.randomUUID();
        jdbc.update("insert into document_requests (id, organisation_id, client_id, title, details, document_type, due_on, created_by) values (?,?,?,?,?,?,?,?)", id, Organisations.current(), clientId, title.trim(),
                blank(details), type.name(), dueOn, CurrentUser.require().id());
        audit.record("DOCUMENT_REQUESTED", "DOCUMENT_REQUEST", id, clientId, Map.of("title", title.trim()));
        notifications.notify(logins(clientId), "DOCUMENT_REQUEST", "INFO", "Document needed: " + title.trim(), blank(details), "/portal", "docreq:" + id);
        return overview(clientId);
    }

    /** Accepts what the client sent, or asks again with a reason. */
    @Transactional
    public Overview review(UUID requestId, boolean accept, String note) {
        Map<String, Object> r = jdbc.queryForList("select * from document_requests where id=? for update", requestId).stream().findFirst().orElseThrow(() -> ApiException.notFound("Document request"));
        if (!accept && blank(note) == null) throw ApiException.field("note", "Tell the client what is missing");
        if ("CLOSED".equals(r.get("status"))) throw ApiException.conflict("CLOSED", "This request is already closed");
        UUID client = (UUID) r.get("client_id");
        jdbc.update("update document_requests set status=?, review_note=?, closed_at=case when ? then now() end where id=?", accept ? "CLOSED" : "OPEN", blank(note), accept, requestId);
        audit.record(accept ? "DOCUMENT_REQUEST_CLOSED" : "DOCUMENT_REQUEST_REOPENED", "DOCUMENT_REQUEST", requestId, client, Map.of("title", r.get("title")));
        if (!accept) notifications.notify(logins(client), "DOCUMENT_REQUEST", "WARNING", "Please send again: " + r.get("title"), note.trim(), "/portal", null);
        return overview(client);
    }

    @Transactional
    public Overview share(UUID filingId) {
        FilingService.FilingDto f = filings.get(filingId);
        if (!f.status().equals("APPROVED") && !f.status().equals("FILED")) throw ApiException.conflict("NOT_APPROVED", "Approve the return before sharing it with the client");
        List<UUID> to = logins(f.clientId());
        if (to.isEmpty()) throw ApiException.conflict("NO_LOGIN", "This client has no active portal login yet. Add one on the client's page.");
        jdbc.update("""
                insert into filing_shares (filing_id, organisation_id, client_id, shared_by) values (?,?,?,?)
                on conflict (filing_id) do update set shared_by=excluded.shared_by, shared_at=now(), decision=null, comment=null, decided_by=null, decided_at=null""", filingId, Organisations.current(), f.clientId(),
                CurrentUser.require().id());
        audit.record("RETURN_SHARED", "TAX_FILING", filingId, f.clientId(), Map.of("type", f.type()));
        notifications.notify(to, "RETURN_SHARED", "INFO", "Please check: " + f.type().replace('_', ' ') + " for the period to " + f.periodEnd(), null, "/portal", null);
        return overview(f.clientId());
    }

    private List<UUID> logins(UUID clientId) {
        return jdbc.queryForList("select id from users where client_id=? and active", UUID.class, clientId);
    }

    private List<UUID> staff(UUID clientId, UUID alsoTo) {
        List<UUID> to = new java.util.ArrayList<>(jdbc.queryForList("select accountant_id from clients where id=? and accountant_id is not null", UUID.class, clientId));
        if (alsoTo != null) to.add(alsoTo);
        return to;
    }

    private List<DocRequest> requests(UUID clientId) {
        return jdbc.query("select r.*, (select count(*) from documents d where d.request_id=r.id) files from document_requests r where r.client_id=? order by (r.status='CLOSED'), r.due_on nulls last, r.created_at desc limit 200",
                (rs, i) -> new DocRequest(rs.getObject("id", UUID.class), rs.getObject("client_id", UUID.class), rs.getString("title"), rs.getString("details"), rs.getString("document_type"), rs.getObject("due_on", LocalDate.class),
                        rs.getString("status"), rs.getString("client_note"), rs.getString("review_note"), rs.getInt("files"), rs.getTimestamp("created_at").toInstant()), clientId);
    }

    /** A return that was reopened after sharing disappears from the portal until it is approved and shared again. */
    private List<SharedReturn> shares(UUID clientId, boolean portal) {
        return jdbc.query("""
                select f.*, g.gstin, s.shared_at, s.decision, s.comment, s.decided_at from filing_shares s join tax_filings f on f.id=s.filing_id left join gst_registrations g on g.id=f.gst_registration_id
                where s.client_id=? and (not ? or f.status in ('APPROVED','FILED')) order by f.period_end desc limit 200""", (rs, i) -> new SharedReturn(rs.getObject("id", UUID.class), rs.getString("filing_type"), rs.getString("gstin"),
                rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class), rs.getString("status"), rs.getObject("filed_on", LocalDate.class), rs.getString("reference_no"),
                rs.getTimestamp("shared_at").toInstant(), rs.getString("decision"), rs.getString("comment"), rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant()), clientId, portal);
    }

    // ------------------------------------------------------------ client side: the client always comes from the login

    private UUID myClient() {
        return jdbc.queryForList("select client_id from users where id=? and active and client_id is not null", UUID.class, CurrentUser.require().id()).stream().findFirst()
                .orElseThrow(() -> ApiException.forbidden("NOT_A_CLIENT_LOGIN", "This page is for client logins"));
    }

    @Transactional(readOnly = true)
    public Home home() {
        UUID client = myClient();
        Map<String, Object> n = jdbc.queryForMap("select c.display_name, o.name from clients c join organisations o on o.id=c.organisation_id where c.id=?", client);
        return new Home((String) n.get("display_name"), (String) n.get("name"), requests(client), shares(client, true),
                jdbc.query("select d.* from documents d join users u on u.id=d.uploaded_by where d.client_id=? and u.client_id=d.client_id order by d.uploaded_at desc limit 200", (rs, i) -> new OwnDocument(rs.getObject("id", UUID.class),
                        rs.getString("original_filename"), rs.getString("document_type"), rs.getString("status"), rs.getTimestamp("uploaded_at").toInstant(), rs.getString("review_comment")), client),
                jdbc.query("select title, due_date from work_items where client_id=? and kind='COMPLIANCE' and status in ('PENDING','IN_PROGRESS','REVIEW') and due_date between current_date and current_date + 60 order by due_date limit 20",
                        (rs, i) -> new DueDate(rs.getString(1), rs.getObject(2, LocalDate.class)), client));
    }

    @Transactional
    public Home upload(UUID requestId, DocumentType type, String note, MultipartFile file) {
        UUID client = myClient();
        Map<String, Object> r = null;
        if (requestId != null) {
            r = jdbc.queryForList("select * from document_requests where id=? and client_id=? for update", requestId, client).stream().findFirst().orElseThrow(() -> ApiException.notFound("Document request"));
            if ("CLOSED".equals(r.get("status"))) throw ApiException.conflict("CLOSED", "This request is already closed");
            type = DocumentType.valueOf((String) r.get("document_type"));
        }
        DocumentService.DocumentDto d = documents.upload(client, type, null, file);
        if (r != null) {
            jdbc.update("update documents set request_id=? where id=?", requestId, d.id());
            jdbc.update("update document_requests set status='SUBMITTED', submitted_at=now(), client_note=coalesce(?, client_note) where id=?", blank(note), requestId);
        }
        notifications.notify(staff(client, r == null ? null : (UUID) r.get("created_by")), "CLIENT_UPLOAD", "INFO", d.clientName() + " sent " + d.originalFilename(), blank(note), "/clients/" + client + "?tab=portal", null);
        return home();
    }

    @Transactional
    public DocumentService.DownloadedFile download(UUID documentId) {
        if (jdbc.queryForObject("select count(*) from documents d join users u on u.id=d.uploaded_by where d.id=? and d.client_id=? and u.client_id=d.client_id", Long.class, documentId, myClient()) == 0) {
            throw ApiException.notFound("Document");
        }
        return documents.download(documentId);
    }

    private SharedReturn mine(UUID filingId) {
        return shares(myClient(), true).stream().filter(s -> s.filingId().equals(filingId)).findFirst().orElseThrow(() -> ApiException.notFound("Return"));
    }

    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> returnPdf(UUID filingId) {
        mine(filingId);
        return filings.export(filingId, "PDF");
    }

    @Transactional
    public Home decide(UUID filingId, boolean confirm, String comment) {
        SharedReturn s = mine(filingId);
        if (!confirm && blank(comment) == null) throw ApiException.field("comment", "Write your question");
        if (s.status().equals("FILED") && confirm) throw ApiException.conflict("FILED", "This return is already filed");
        CurrentUser me = CurrentUser.require();
        jdbc.update("update filing_shares set decision=?, comment=?, decided_by=?, decided_at=now() where filing_id=?", confirm ? "CONFIRMED" : "QUERY", blank(comment), me.id(), filingId);
        UUID client = myClient(), sharedBy = jdbc.queryForObject("select shared_by from filing_shares where filing_id=?", UUID.class, filingId);
        audit.record(confirm ? "RETURN_CONFIRMED_BY_CLIENT" : "RETURN_QUERIED_BY_CLIENT", "TAX_FILING", filingId, client, Map.of("type", s.type()));
        String name = jdbc.queryForObject("select display_name from clients where id=?", String.class, client);
        notifications.notify(staff(client, sharedBy), "CLIENT_DECISION", confirm ? "INFO" : "WARNING", name + (confirm ? " confirmed " : " has a question about ") + s.type().replace('_', ' ') + " to " + s.periodEnd(), blank(comment),
                "/returns/" + filingId, null);
        return home();
    }

    /** One reminder a day while a request is overdue or due within two days. */
    @Scheduled(cron = "0 30 9 * * *", zone = "Asia/Kolkata")
    public void remind() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        for (UUID firm : tenants.asSystem(() -> jdbc.queryForList("select id from organisations where status='ACTIVE'", UUID.class))) {
            try {
                tenants.inFirm(firm, () -> {
                    jdbc.query("select id, client_id, title, due_on from document_requests where status='OPEN' and due_on <= ?", (rs, i) -> new Object[]{rs.getObject(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)}, today.plusDays(2))
                            .forEach(r -> notifications.notify(logins((UUID) r[1]), "DOCUMENT_REQUEST", "WARNING", "Reminder: " + r[2] + " is due on " + r[3], null, "/portal", "docreq:" + r[0] + ":" + today));
                    return null;
                });
            } catch (RuntimeException e) {
                log.error("Document reminders failed for firm {}", firm, e);
            }
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @RestController
    @RequestMapping("/api/v1/client-access")
    public static class StaffController {

        public record LoginRequest(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(max = 150) String fullName, @NotBlank String temporaryPassword) {
        }

        public record LoginUpdate(Boolean active, String temporaryPassword) {
        }

        public record NewRequest(@NotBlank @Size(max = 200) String title, @Size(max = 1000) String details, @NotNull DocumentType documentType, LocalDate dueOn) {
        }

        public record Review(boolean accept, @Size(max = 1000) String note) {
        }

        private final PortalService service;

        public StaffController(PortalService service) {
            this.service = service;
        }

        @GetMapping("/{clientId}")
        @PreAuthorize("hasAuthority('CLIENT_READ')")
        public Overview overview(@PathVariable UUID clientId) {
            return service.overview(clientId);
        }

        @PostMapping("/{clientId}/logins")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('CLIENT_WRITE')")
        public Overview addLogin(@PathVariable UUID clientId, @Valid @RequestBody LoginRequest r) {
            return service.addLogin(clientId, r.email(), r.fullName(), r.temporaryPassword());
        }

        @PostMapping("/{clientId}/logins/{userId}")
        @PreAuthorize("hasAuthority('CLIENT_WRITE')")
        public Overview updateLogin(@PathVariable UUID clientId, @PathVariable UUID userId, @Valid @RequestBody LoginUpdate r) {
            return service.setLogin(clientId, userId, r.active(), r.temporaryPassword());
        }

        @PostMapping("/{clientId}/requests")
        @ResponseStatus(HttpStatus.CREATED)
        @PreAuthorize("hasAuthority('DOCUMENT_UPLOAD')")
        public Overview request(@PathVariable UUID clientId, @Valid @RequestBody NewRequest r) {
            return service.request(clientId, r.title(), r.details(), r.documentType(), r.dueOn());
        }

        @PostMapping("/requests/{id}/review")
        @PreAuthorize("hasAuthority('DOCUMENT_UPLOAD')")
        public Overview review(@PathVariable UUID id, @Valid @RequestBody Review r) {
            return service.review(id, r.accept(), r.note());
        }

        @PostMapping("/returns/{filingId}/share")
        @PreAuthorize("hasAuthority('TAX_WRITE')")
        public Overview share(@PathVariable UUID filingId) {
            return service.share(filingId);
        }
    }

    @RestController
    @RequestMapping("/api/v1/portal")
    @PreAuthorize("hasAuthority('PORTAL_ACCESS')")
    public static class ClientController {

        public record Decision(boolean confirm, @Size(max = 1000) String comment) {
        }

        private final PortalService service;

        public ClientController(PortalService service) {
            this.service = service;
        }

        @GetMapping
        public Home home() {
            return service.home();
        }

        @PostMapping("/documents")
        @ResponseStatus(HttpStatus.CREATED)
        public Home upload(@RequestParam(required = false) UUID requestId, @RequestParam(required = false) DocumentType documentType, @RequestParam(required = false) String note, @RequestPart("file") MultipartFile file) {
            return service.upload(requestId, documentType, note, file);
        }

        @GetMapping("/documents/{id}/download")
        public ResponseEntity<byte[]> download(@PathVariable UUID id) {
            DocumentService.DownloadedFile f = service.download(id);
            return FilingService.file(f.filename(), f.contentType(), f.data());
        }

        @GetMapping("/returns/{id}/pdf")
        public ResponseEntity<byte[]> pdf(@PathVariable UUID id) {
            return service.returnPdf(id);
        }

        @PostMapping("/returns/{id}/decision")
        public Home decide(@PathVariable UUID id, @Valid @RequestBody Decision d) {
            return service.decide(id, d.confirm(), d.comment());
        }
    }
}
