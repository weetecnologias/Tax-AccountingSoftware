package com.taxpilot.platform;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;
import com.taxpilot.users.PasswordPolicy;
import com.taxpilot.users.Role;
import com.taxpilot.users.RoleRepository;
import com.taxpilot.users.User;
import com.taxpilot.users.UserRepository;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Platform administration of CA firms. Shows counts and contact details only: a platform administrator never sees a
 * firm's client records, because those queries stay behind row-level security.
 */
@Service
public class FirmService {

    public record FirmDto(UUID id, String name, String status, boolean platform, String contactEmail, String contactPhone,
                          int maxUsers, int maxClients, long activeUsers, long clients, Instant lastLoginAt,
                          String suspendedReason, Instant createdAt) {
    }

    public record CreateFirmRequest(@NotBlank @Size(max = 200) String name,
                                    @NotBlank @Email @Size(max = 254) String contactEmail,
                                    @Size(max = 20) String contactPhone,
                                    @Min(1) @Max(10000) int maxUsers, @Min(1) @Max(100000) int maxClients,
                                    @NotBlank @Size(max = 200) String adminName,
                                    @NotBlank @Email @Size(max = 254) String adminEmail,
                                    @NotBlank String adminTemporaryPassword) {
    }

    public record UpdateFirmRequest(@NotBlank @Size(max = 200) String name,
                                    @NotBlank @Email @Size(max = 254) String contactEmail,
                                    @Size(max = 20) String contactPhone,
                                    @Min(1) @Max(10000) int maxUsers, @Min(1) @Max(100000) int maxClients) {
    }

    private static final String SELECT = """
            select o.*, (select count(*) from users u where u.organisation_id = o.id and u.active and u.client_id is null) active_users,
                   (select count(*) from clients c where c.organisation_id = o.id) client_count,
                   (select max(u.last_login_at) from users u where u.organisation_id = o.id) last_login
            from organisations o
            """;
    private static final RowMapper<FirmDto> ROW = (rs, i) -> new FirmDto(rs.getObject("id", UUID.class),
            rs.getString("name"), rs.getString("status"), rs.getBoolean("is_platform"), rs.getString("contact_email"),
            rs.getString("contact_phone"), rs.getInt("max_users"), rs.getInt("max_clients"), rs.getLong("active_users"),
            rs.getLong("client_count"),
            rs.getTimestamp("last_login") == null ? null : rs.getTimestamp("last_login").toInstant(),
            rs.getString("suspended_reason"), rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;
    private final TenantContext tenants;
    private final UserRepository users;
    private final RoleRepository roles;
    private final PasswordEncoder encoder;
    private final AuditService audit;

    public FirmService(JdbcTemplate jdbc, TenantContext tenants, UserRepository users, RoleRepository roles,
                       PasswordEncoder encoder, AuditService audit) {
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.users = users;
        this.roles = roles;
        this.encoder = encoder;
        this.audit = audit;
    }

    public List<FirmDto> list() {
        return tenants.asSystem(() -> jdbc.query(SELECT + " order by o.is_platform desc, lower(o.name)", ROW));
    }

    public FirmDto get(UUID id) {
        return tenants.asSystem(() -> load(id));
    }

    public FirmDto create(CreateFirmRequest r) {
        CurrentUser me = CurrentUser.require();
        String email = r.adminEmail().trim().toLowerCase();
        PasswordPolicy.check("adminTemporaryPassword", r.adminTemporaryPassword());
        return tenants.asSystem(() -> {
            if (users.findByEmailIgnoreCase(email).isPresent()) {
                throw new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "A user with this email already exists",
                        List.of(new ApiException.FieldError("adminEmail", "Email already in use")));
            }
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    insert into organisations (id, name, contact_email, contact_phone, max_users, max_clients)
                    values (?,?,?,?,?,?)""", id, r.name().trim(), r.contactEmail().trim(), blank(r.contactPhone()),
                    r.maxUsers(), r.maxClients());
            jdbc.update("insert into organisation_settings (organisation_id, display_name, email, phone) values (?,?,?,?)",
                    id, r.name().trim(), r.contactEmail().trim(), blank(r.contactPhone()));
            User admin = new User(id, email, r.adminName().trim(), encoder.encode(r.adminTemporaryPassword()));
            admin.replaceRoles(Set.of(roles.findByCodeAndSystemRoleTrue(Role.ADMIN).orElseThrow()));
            users.saveAndFlush(admin);
            record(me, "FIRM_CREATED", id, Map.of("name", r.name().trim(), "adminEmail", email));
            return load(id);
        });
    }

    public FirmDto update(UUID id, UpdateFirmRequest r) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            FirmDto before = load(id);
            jdbc.update("""
                    update organisations set name = ?, contact_email = ?, contact_phone = ?, max_users = ?, max_clients = ?,
                           updated_at = now() where id = ?""", r.name().trim(), r.contactEmail().trim(),
                    blank(r.contactPhone()), r.maxUsers(), r.maxClients(), id);
            Map<String, Object> changes = new LinkedHashMap<>();
            if (before.maxUsers() != r.maxUsers()) changes.put("maxUsers", r.maxUsers());
            if (before.maxClients() != r.maxClients()) changes.put("maxClients", r.maxClients());
            if (!before.name().equals(r.name().trim())) changes.put("name", r.name().trim());
            record(me, "FIRM_UPDATED", id, changes);
            return load(id);
        });
    }

    /** Suspension blocks every sign-in and ends open sessions at once; data is kept. */
    public FirmDto setStatus(UUID id, boolean active, String reason) {
        CurrentUser me = CurrentUser.require();
        return tenants.asSystem(() -> {
            FirmDto firm = load(id);
            if (firm.platform()) throw ApiException.badRequest("PLATFORM_FIRM", "The platform organisation cannot be suspended");
            if (!active && blank(reason) == null) throw ApiException.field("reason", "Enter a reason for the suspension");
            jdbc.update("update organisations set status = ?, suspended_reason = ?, updated_at = now() where id = ?",
                    active ? "ACTIVE" : "SUSPENDED", active ? null : reason.trim(), id);
            if (!active) {
                jdbc.update("""
                        update user_sessions set revoked_at = now() where revoked_at is null
                          and user_id in (select id from users where organisation_id = ?)""", id);
            }
            record(me, active ? "FIRM_REACTIVATED" : "FIRM_SUSPENDED", id, active ? Map.of() : Map.of("reason", reason.trim()));
            return load(id);
        });
    }

    /** Recovery for a firm whose administrator is locked out. */
    public void resetAdminPassword(UUID id, String email, String temporaryPassword) {
        CurrentUser me = CurrentUser.require();
        PasswordPolicy.check("temporaryPassword", temporaryPassword);
        tenants.asSystem(() -> {
            User admin = users.findByEmailIgnoreCase(email == null ? "" : email.trim())
                    .filter(u -> u.getOrganisationId().equals(id) && u.roleCodes().contains(Role.ADMIN))
                    .orElseThrow(() -> ApiException.field("email", "This firm has no administrator with that email"));
            admin.changePassword(encoder.encode(temporaryPassword), true);
            admin.setActive(true);
            admin.clearMfa(); // the phone may be lost too; the firm can require it again
            users.save(admin);
            jdbc.update("update user_sessions set revoked_at = now() where revoked_at is null and user_id = ?", admin.getId());
            record(me, "FIRM_ADMIN_PASSWORD_RESET", id, Map.of("email", admin.getEmail()));
            return null;
        });
    }

    private FirmDto load(UUID id) {
        return jdbc.query(SELECT + " where o.id = ?", ROW, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Firm"));
    }

    private void record(CurrentUser me, String action, UUID firm, Map<String, ?> details) {
        audit.recordAs(me.id(), me.email(), action, "FIRM", firm, null, details);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
