package com.taxpilot.documents;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
import org.springframework.web.bind.annotation.RestController;

import com.taxpilot.audit.AuditService;
import com.taxpilot.clients.ClientService;
import com.taxpilot.clients.EntityType;
import com.taxpilot.common.ApiException;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.settings.SettingsService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** The identity and constitution papers a firm collects from each client: a starting list per kind of entity, which the firm can extend. */
@Service
public class KycService {

    public enum Status { PENDING, RECEIVED, VERIFIED, NOT_APPLICABLE }

    public record Item(String item, String label, String help, boolean own, Status status, UUID documentId, String documentName, String note, LocalDate expiresOn, boolean expired, String updatedBy,
                       Instant updatedAt, String verifiedBy, Instant verifiedAt, long daysToExpiry) {
    }

    public record Checklist(List<Item> items, int done, int total, boolean complete) {
    }

    public record Change(@NotNull Status status, UUID documentId, @Size(max = 500) String note, LocalDate expiresOn) {
    }

    public record NewItem(@NotBlank @Size(max = 150) String label) {
    }

    private record Paper(String code, String label, String help) {
    }

    private static final Paper PAN = new Paper("PAN", "PAN card", null);
    private static final Paper ADDRESS = new Paper("ADDRESS", "Proof of address", "Utility bill, bank statement or rent agreement, not older than three months where possible");
    private static final Paper IDENTITY = new Paper("IDENTITY", "Photo identity", "Passport, voter card, driving licence, or Aadhaar with the first eight digits covered");
    private static final Paper LETTER = new Paper("ENGAGEMENT", "Signed engagement letter", null);
    private static final Paper AUTHORITY = new Paper("AUTHORITY", "Letter naming who may act for the entity", null);
    private static final Paper OWNERS = new Paper("OWNERS", "Declaration of who finally owns or controls it", null);

    private final JdbcTemplate jdbc;
    private final ClientService clients;
    private final SettingsService settings;
    private final AuditService audit;

    public KycService(JdbcTemplate jdbc, ClientService clients, SettingsService settings, AuditService audit) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.settings = settings;
        this.audit = audit;
    }

    static List<Paper> papers(EntityType type) {
        List<Paper> l = new ArrayList<>(List.of(PAN));
        switch (type) {
            case INDIVIDUAL -> l.addAll(List.of(IDENTITY, ADDRESS));
            case PROPRIETORSHIP -> l.addAll(List.of(IDENTITY, ADDRESS, new Paper("BUSINESS", "Proof of the business", "GST or Udyam registration, shop licence or trade licence")));
            case HUF -> l.addAll(List.of(new Paper("HUF_DEED", "HUF deed or declaration with members", null), new Paper("KARTA", "Identity and address of the karta", null), ADDRESS));
            case PARTNERSHIP_FIRM -> l.addAll(List.of(new Paper("DEED", "Partnership deed", null), new Paper("REGISTRATION", "Registration certificate of the firm", "Mark as not applicable if the firm is not registered"),
                    new Paper("PARTNERS", "Identity and address of partners", null), ADDRESS, AUTHORITY, OWNERS));
            case LLP -> l.addAll(List.of(new Paper("INCORPORATION", "Certificate of incorporation", null), new Paper("LLP_AGREEMENT", "LLP agreement", null),
                    new Paper("PARTNERS", "Identity and address of designated partners", null), ADDRESS, AUTHORITY, OWNERS));
            case PRIVATE_LIMITED, PUBLIC_LIMITED, ONE_PERSON_COMPANY -> l.addAll(List.of(new Paper("INCORPORATION", "Certificate of incorporation", null),
                    new Paper("MOA_AOA", "Memorandum and articles of association", null), new Paper("RESOLUTION", "Board resolution naming who may sign", null),
                    new Paper("DIRECTORS", "Identity, address and DIN of directors", null), ADDRESS, OWNERS));
            case TRUST -> l.addAll(List.of(new Paper("DEED", "Trust deed", null), new Paper("REGISTRATION", "Registration certificate", null), new Paper("TRUSTEES", "Identity and address of trustees", null), ADDRESS, AUTHORITY));
            case SOCIETY -> l.addAll(List.of(new Paper("BYELAWS", "Memorandum and bye-laws", null), new Paper("REGISTRATION", "Registration certificate", null),
                    new Paper("OFFICE_BEARERS", "List and identity of office bearers", null), ADDRESS, AUTHORITY));
            default -> l.addAll(List.of(new Paper("CONSTITUTION", "Paper that sets it up", "Agreement, order or notification"), new Paper("MEMBERS", "Identity of members or officers", null), ADDRESS, AUTHORITY));
        }
        l.add(LETTER);
        return l;
    }

    @Transactional(readOnly = true)
    public Checklist list(UUID clientId) {
        EntityType type = clients.find(clientId).getEntityType();
        Map<String, Map<String, Object>> saved = new LinkedHashMap<>();
        jdbc.queryForList("""
                select k.*, cur.id as current_document, cur.original_filename, u.full_name as updater, v.full_name as verifier
                from kyc_items k
                left join documents d on d.id = k.document_id
                left join documents cur on cur.group_id = d.group_id and cur.current_version
                join users u on u.id = k.updated_by
                left join users v on v.id = k.verified_by
                where k.client_id = ? order by k.updated_at, k.item""", clientId).forEach(r -> saved.put((String) r.get("item"), r));
        List<Item> items = new ArrayList<>();
        for (Paper p : papers(type)) items.add(item(p, false, saved.remove(p.code())));
        // Own items, and papers saved before the kind of entity was corrected.
        saved.forEach((code, r) -> items.add(item(new Paper(code, r.get("label") != null ? (String) r.get("label") : code.replace('_', ' ').toLowerCase(), null), true, r)));
        int total = (int) items.stream().filter(i -> i.status() != Status.NOT_APPLICABLE).count();
        int done = (int) items.stream().filter(i -> i.status() == Status.VERIFIED && !i.expired()).count();
        return new Checklist(items, done, total, done == total);
    }

    private static Item item(Paper p, boolean own, Map<String, Object> r) {
        if (r == null) return new Item(p.code(), p.label(), p.help(), own, Status.PENDING, null, null, null, null, false, null, null, null, null, 0);
        LocalDate expires = r.get("expires_on") == null ? null : ((java.sql.Date) r.get("expires_on")).toLocalDate();
        long days = expires == null ? 0 : java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), expires);
        return new Item(p.code(), p.label(), p.help(), own, Status.valueOf((String) r.get("status")), (UUID) r.get("current_document"), (String) r.get("original_filename"), (String) r.get("note"), expires,
                expires != null && days < 0, (String) r.get("updater"), instant(r.get("updated_at")), (String) r.get("verifier"), instant(r.get("verified_at")), days);
    }

    private static Instant instant(Object t) {
        return t == null ? null : ((java.sql.Timestamp) t).toInstant();
    }

    @Transactional
    public Checklist change(UUID clientId, String item, Change c) {
        CurrentUser me = CurrentUser.require();
        EntityType type = clients.findOpen(clientId).getEntityType();
        Map<String, Object> old = jdbc.queryForList("select * from kyc_items where client_id = ? and item = ? for update", clientId, item).stream().findFirst().orElse(null);
        if (old == null && papers(type).stream().noneMatch(p -> p.code().equals(item))) throw ApiException.notFound("Checklist item");
        String note = c.note() == null || c.note().isBlank() ? null : c.note().trim();
        UUID doc = c.documentId();
        if (doc != null && jdbc.queryForObject("select count(*) from documents where id = ? and client_id = ? and current_version and status not in ('REJECTED','ARCHIVED')", Integer.class, doc, clientId) == 0) {
            throw ApiException.field("documentId", "Choose the newest version of a document of this client that was not rejected or archived");
        }
        if ((c.status() == Status.RECEIVED || c.status() == Status.VERIFIED) && doc == null) throw ApiException.field("documentId", "Choose the document that was received");
        if (c.status() == Status.NOT_APPLICABLE && note == null) throw ApiException.field("note", "Say why this paper is not needed");
        if (c.status() == Status.VERIFIED) {
            if (!me.has("DOCUMENT_REVIEW")) throw ApiException.forbidden("NOT_ALLOWED", "Your role cannot verify identity papers");
            if (c.expiresOn() != null && c.expiresOn().isBefore(LocalDate.now())) throw ApiException.field("expiresOn", "This paper has expired. Ask the client for a valid one.");
            UUID uploader = jdbc.queryForObject("select uploaded_by from documents where id = ?", UUID.class, doc);
            settings.checkApprover(me.id(), "verify", uploader, old == null || !"RECEIVED".equals(old.get("status")) ? uploader : (UUID) old.get("updated_by"));
        }
        boolean verified = c.status() == Status.VERIFIED;
        jdbc.update("""
                insert into kyc_items (id, client_id, item, status, document_id, note, expires_on, updated_by, verified_by, verified_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, case when ? then now() end)
                on conflict (client_id, item) do update set status = excluded.status, document_id = excluded.document_id, note = excluded.note, expires_on = excluded.expires_on,
                  updated_by = excluded.updated_by, updated_at = now(), verified_by = excluded.verified_by, verified_at = excluded.verified_at""",
                UUID.randomUUID(), clientId, item, c.status().name(), doc, note, c.expiresOn(), me.id(), verified ? me.id() : null, verified);
        audit.record("KYC_" + c.status(), "CLIENT", clientId, clientId, Map.of("item", item, "from", old == null ? "PENDING" : old.get("status")));
        return list(clientId);
    }

    @Transactional
    public Checklist add(UUID clientId, String label) {
        clients.findOpen(clientId);
        String code = "OWN_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("insert into kyc_items (id, client_id, item, label, status, updated_by) values (?, ?, ?, ?, 'PENDING', ?)", UUID.randomUUID(), clientId, code, label.trim(), CurrentUser.require().id());
        audit.record("KYC_ITEM_ADDED", "CLIENT", clientId, clientId, Map.of("item", label.trim()));
        return list(clientId);
    }

    @Transactional
    public Checklist remove(UUID clientId, String item) {
        clients.findOpen(clientId);
        if (jdbc.update("delete from kyc_items where client_id = ? and item = ? and label is not null and status = 'PENDING'", clientId, item) == 0) {
            throw ApiException.conflict("CANNOT_REMOVE", "Only your own items that are still pending can be removed. Mark others as not applicable.");
        }
        audit.record("KYC_ITEM_REMOVED", "CLIENT", clientId, clientId, Map.of("item", item));
        return list(clientId);
    }

    @RestController
    @RequestMapping("/api/v1/clients/{clientId}/kyc")
    static class Controller {
        private final KycService service;

        Controller(KycService service) {
            this.service = service;
        }

        @GetMapping
        @PreAuthorize("hasAuthority('DOCUMENT_READ')")
        Checklist list(@PathVariable UUID clientId) {
            return service.list(clientId);
        }

        @PostMapping
        @PreAuthorize("hasAuthority('DOCUMENT_UPLOAD')")
        Checklist add(@PathVariable UUID clientId, @Valid @RequestBody NewItem r) {
            return service.add(clientId, r.label());
        }

        @PutMapping("/{item}")
        @PreAuthorize("hasAnyAuthority('DOCUMENT_UPLOAD','DOCUMENT_REVIEW')")
        Checklist change(@PathVariable UUID clientId, @PathVariable String item, @Valid @RequestBody Change r) {
            return service.change(clientId, item, r);
        }

        @DeleteMapping("/{item}")
        @PreAuthorize("hasAuthority('DOCUMENT_UPLOAD')")
        Checklist remove(@PathVariable UUID clientId, @PathVariable String item) {
            return service.remove(clientId, item);
        }
    }
}
