package com.taxpilot.users;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.taxpilot.audit.AuditService;
import com.taxpilot.auth.UserSessionRepository;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.PageResponse;
import com.taxpilot.common.Organisations;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.security.TenantContext;
import com.taxpilot.users.UserDtos.CreateRoleRequest;
import com.taxpilot.users.UserDtos.CreateUserRequest;
import com.taxpilot.users.UserDtos.RoleDto;
import com.taxpilot.users.UserDtos.UpdateRoleRequest;
import com.taxpilot.users.UserDtos.UpdateUserRequest;
import com.taxpilot.users.UserDtos.UserDto;

@Service
public class UserService {

    private static final String PORTAL_ROLE = "CLIENT_PORTAL";

    private final UserRepository users;
    private final RoleRepository roles;
    private final PermissionRepository permissions;
    private final UserSessionRepository sessions;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final TenantContext tenants;
    private final JdbcTemplate jdbc;

    public UserService(UserRepository users, RoleRepository roles, PermissionRepository permissions,
                       UserSessionRepository sessions, PasswordEncoder encoder, AuditService audit, TenantContext tenants,
                       JdbcTemplate jdbc) {
        this.tenants = tenants;
        this.jdbc = jdbc;
        this.users = users;
        this.roles = roles;
        this.permissions = permissions;
        this.sessions = sessions;
        this.encoder = encoder;
        this.audit = audit;
    }

    // ---- users ----

    @Transactional(readOnly = true)
    public PageResponse<UserDto> list(String q, Boolean active, Pageable pageable) {
        String term = q == null || q.isBlank() ? null : q.trim();
        return PageResponse.of(users.search(term, active, pageable), UserDto::of);
    }

    @Transactional(readOnly = true)
    public UserDto get(UUID id) {
        return UserDto.of(find(id));
    }

    @Transactional(readOnly = true)
    public User find(UUID id) {
        return users.findById(id).orElseThrow(() -> ApiException.notFound("User"));
    }

    @Transactional
    public UserDto create(CreateUserRequest req) {
        String email = freeEmail(req.email());
        PasswordPolicy.check("temporaryPassword", req.temporaryPassword());
        checkUserLimit();
        User user = new User(email, req.fullName().trim(), encoder.encode(req.temporaryPassword()));
        user.replaceRoles(resolveRoles(req.roles()));
        users.save(user);
        audit.record("USER_CREATED", "USER", user.getId(), null,
                Map.of("email", email, "roles", user.roleCodes()));
        return UserDto.of(user);
    }

    /** A login for the client itself. It holds only the portal role and does not count towards the firm's user limit. */
    @Transactional
    public void createPortalUser(UUID clientId, String rawEmail, String fullName, String temporaryPassword) {
        String email = freeEmail(rawEmail);
        PasswordPolicy.check("temporaryPassword", temporaryPassword);
        User user = User.forClient(clientId, email, fullName.trim(), encoder.encode(temporaryPassword));
        user.replaceRoles(Set.of(roles.findByCode(PORTAL_ROLE).orElseThrow()));
        users.saveAndFlush(user);
        audit.record("CLIENT_LOGIN_CREATED", "USER", user.getId(), clientId, Map.of("email", email));
    }

    @Transactional
    public void setPortalUserActive(UUID id, boolean active) {
        User user = find(id);
        if (user.getClientId() == null) throw ApiException.notFound("Client login");
        user.setActive(active);
        if (!active) sessions.revokeAllForUser(id, Instant.now());
        users.saveAndFlush(user);
        audit.record(active ? "CLIENT_LOGIN_ENABLED" : "CLIENT_LOGIN_DISABLED", "USER", id, user.getClientId(), Map.of("email", user.getEmail()));
    }

    private String freeEmail(String raw) {
        String email = raw.trim().toLowerCase();
        // Emails are unique across all firms because they identify the sign-in.
        if (tenants.asSystem(() -> users.findByEmailIgnoreCase(email).isPresent())) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "EMAIL_TAKEN",
                    "A user with this email already exists",
                    List.of(new ApiException.FieldError("email", "Email already in use")));
        }
        return email;
    }

    @Transactional
    public UserDto update(UUID id, UpdateUserRequest req) {
        User user = find(id);
        if (user.getClientId() != null) throw ApiException.badRequest("CLIENT_LOGIN", "Manage this login from the client's page");
        checkVersion(user.getVersion(), req.version());
        CurrentUser me = CurrentUser.require();
        Set<Role> newRoles = resolveRoles(req.roles());
        boolean self = me.id().equals(id);
        if (self && !req.active()) {
            throw ApiException.badRequest("SELF_DEACTIVATION", "You cannot deactivate your own account");
        }
        if (self && user.roleCodes().contains(Role.ADMIN)
                && newRoles.stream().noneMatch(r -> r.getCode().equals(Role.ADMIN))) {
            throw ApiException.badRequest("SELF_ADMIN_REMOVAL", "You cannot remove your own administrator role");
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        if (!user.getFullName().equals(req.fullName().trim())) changes.put("fullName", req.fullName().trim());
        if (user.isActive() != req.active()) changes.put("active", req.active());
        Set<String> newCodes = new HashSet<>();
        newRoles.forEach(r -> newCodes.add(r.getCode()));
        if (!user.roleCodes().equals(newCodes)) changes.put("roles", newCodes);

        user.setFullName(req.fullName().trim());
        if (req.active() && !user.isActive()) checkUserLimit();
        user.setActive(req.active());
        user.replaceRoles(newRoles);
        if (!req.active()) {
            sessions.revokeAllForUser(id, Instant.now());
        }
        users.save(user);
        if (!changes.isEmpty()) {
            audit.record(req.active() ? "USER_UPDATED" : "USER_DEACTIVATED", "USER", id, null, changes);
        }
        return UserDto.of(user);
    }

    @Transactional
    public void resetMfa(UUID id) {
        if (CurrentUser.require().id().equals(id)) throw ApiException.badRequest("SELF_MFA_RESET", "Turn off your own two-step sign-in under My account");
        User user = find(id);
        user.clearMfa();
        sessions.revokeAllForUser(id, Instant.now());
        audit.record("USER_MFA_RESET", "USER", id, null, null);
    }

    @Transactional
    public void resetPassword(UUID id, String temporaryPassword) {
        User user = find(id);
        PasswordPolicy.check("temporaryPassword", temporaryPassword);
        user.changePassword(encoder.encode(temporaryPassword), true);
        sessions.revokeAllForUser(id, Instant.now());
        audit.record("USER_PASSWORD_RESET", "USER", id, null, null);
    }

    /** Users holding a given permission, for assignment pickers (e.g. reviewers need CLIENT_APPROVE). */
    @Transactional(readOnly = true)
    public List<UserDtos.UserRef> activeUsersWith(String permission) {
        return users.findAll().stream()
                .filter(u -> u.isActive() && u.getClientId() == null && (permission == null || u.permissionCodes().contains(permission)))
                .sorted((a, b) -> a.getFullName().compareToIgnoreCase(b.getFullName()))
                .map(UserDtos.UserRef::of)
                .toList();
    }

    // ---- roles ----

    @Transactional(readOnly = true)
    public List<RoleDto> roles() {
        boolean platform = isPlatformFirm();
        return roles.findAll().stream().filter(r -> (platform || !r.isPlatformOnly()) && !r.getCode().equals(PORTAL_ROLE))
                .sorted((a, b) -> Boolean.compare(b.isSystemRole(), a.isSystemRole()) != 0
                        ? Boolean.compare(b.isSystemRole(), a.isSystemRole())
                        : a.getCode().compareTo(b.getCode()))
                .map(RoleDto::of).toList();
    }

    @Transactional(readOnly = true)
    public List<UserDtos.PermissionDto> permissions() {
        boolean platform = isPlatformFirm();
        return permissions.findAll().stream()
                .filter(p -> (platform || !p.getModule().equals(Permission.PLATFORM_MODULE)) && !p.getModule().equals("portal"))
                .sorted((a, b) -> (a.getModule() + a.getCode()).compareTo(b.getModule() + b.getCode()))
                .map(UserDtos.PermissionDto::of).toList();
    }

    @Transactional
    public RoleDto createRole(CreateRoleRequest req) {
        if (roles.existsByCode(req.code())) {
            throw ApiException.conflict("ROLE_EXISTS", "A role with this code already exists");
        }
        Role role = new Role(req.code(), req.name().trim(), req.description());
        role.replacePermissions(resolvePermissions(req.permissions()));
        roles.save(role);
        audit.record("ROLE_CREATED", "ROLE", role.getId(), null,
                Map.of("code", role.getCode(), "permissions", req.permissions()));
        return RoleDto.of(role);
    }

    @Transactional
    public RoleDto updateRole(UUID id, UpdateRoleRequest req) {
        Role role = roles.findById(id).orElseThrow(() -> ApiException.notFound("Role"));
        if (role.isSystemRole()) {
            throw ApiException.badRequest("SYSTEM_ROLE", "Built-in roles are shared by all firms and cannot be changed. "
                    + "Create your own role instead.");
        }
        checkVersion(role.getVersion(), req.version());
        Set<Permission> perms = resolvePermissions(req.permissions());
        role.setName(req.name().trim());
        role.setDescription(req.description());
        role.replacePermissions(perms);
        roles.save(role);
        audit.record("ROLE_UPDATED", "ROLE", id, null, Map.of("code", role.getCode(), "permissions",
                req.permissions()));
        return RoleDto.of(role);
    }

    private Set<Role> resolveRoles(Set<String> codes) {
        Set<Role> result = new HashSet<>();
        for (String code : codes) {
            Role role = roles.findByCode(code).orElseThrow(() -> ApiException.field("roles", "Unknown role " + code));
            if (role.getCode().equals(PORTAL_ROLE)) throw ApiException.field("roles", "Client logins are added from the client's page");
            if (role.isPlatformOnly() && !CurrentUser.require().has("PLATFORM_FIRMS")) {
                throw ApiException.field("roles", "Unknown role " + code);
            }
            result.add(role);
        }
        return result;
    }

    private Set<Permission> resolvePermissions(Set<String> codes) {
        List<Permission> found = permissions.findByCodeIn(codes);
        if (found.size() != codes.size() || found.stream().anyMatch(p -> p.getModule().equals("portal"))) {
            throw ApiException.field("permissions", "One or more permissions are unknown");
        }
        if (found.stream().anyMatch(p -> p.getModule().equals(Permission.PLATFORM_MODULE))
                && !CurrentUser.require().has("PLATFORM_FIRMS")) {
            throw ApiException.field("permissions", "One or more permissions are unknown");
        }
        return new HashSet<>(found);
    }

    private boolean isPlatformFirm() {
        return Boolean.TRUE.equals(jdbc.queryForObject("select is_platform from organisations where id = ?", Boolean.class,
                Organisations.current()));
    }

    private void checkUserLimit() {
        Boolean full = jdbc.queryForObject("""
                select (select count(*) from users u where u.organisation_id = o.id and u.active and u.client_id is null) >= o.max_users
                from organisations o where o.id = ?""", Boolean.class, Organisations.current());
        if (Boolean.TRUE.equals(full)) {
            throw ApiException.conflict("USER_LIMIT", "Your firm has reached its user limit. Ask the platform "
                    + "administrator to raise it, or deactivate a user.");
        }
    }

    static void checkVersion(long current, long supplied) {
        if (current != supplied) {
            throw ApiException.conflict("STALE_VERSION", "This record was changed by someone else. Reload and try again.");
        }
    }
}
