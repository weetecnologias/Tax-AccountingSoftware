package com.taxpilot.users;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import com.taxpilot.common.BaseEntity;
import com.taxpilot.common.Organisations;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

@Entity
@Table(name = "users")
public class User extends BaseEntity {

    @Column(name = "organisation_id", nullable = false)
    private UUID organisationId = Organisations.current();

    /** Set only for client portal logins. */
    @Column(name = "client_id", updatable = false)
    private UUID clientId;

    @Column(nullable = false)
    private String email;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(nullable = false)
    private boolean active = true;

    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword = true;

    @Column(name = "failed_login_count", nullable = false)
    private int failedLoginCount;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @Column(name = "password_changed_at")
    private Instant passwordChangedAt;

    @Column(name = "mfa_secret_encrypted")
    private byte[] mfaSecret;

    @Column(name = "mfa_pending_encrypted")
    private byte[] mfaPending;

    @Column(name = "mfa_enabled_at")
    private Instant mfaEnabledAt;

    @Column(name = "mfa_last_step")
    private Long mfaLastStep;

    /** SHA-256 of each unused recovery code, one per line. The codes are random, so a plain hash is enough. */
    @Column(name = "mfa_recovery_hashes")
    private String mfaRecoveryHashes;

    @Column(name = "email_alerts", nullable = false)
    private boolean emailAlerts;

    @Version
    private long version;

    @ManyToMany(fetch = FetchType.EAGER)
    @JoinTable(name = "user_roles",
            joinColumns = @JoinColumn(name = "user_id"),
            inverseJoinColumns = @JoinColumn(name = "role_id"))
    private Set<Role> roles = new HashSet<>();

    protected User() {
    }

    public User(String email, String fullName, String passwordHash) {
        this.email = email;
        this.fullName = fullName;
        this.passwordHash = passwordHash;
    }

    public User(UUID organisationId, String email, String fullName, String passwordHash) {
        this(email, fullName, passwordHash);
        this.organisationId = organisationId;
    }

    public static User forClient(UUID clientId, String email, String fullName, String passwordHash) {
        User u = new User(email, fullName, passwordHash);
        u.clientId = clientId;
        return u;
    }

    public UUID getClientId() { return clientId; }

    public Set<String> permissionCodes() {
        Set<String> codes = new TreeSet<>();
        roles.forEach(r -> r.getPermissions().forEach(p -> codes.add(p.getCode())));
        return codes;
    }

    public Set<String> roleCodes() {
        Set<String> codes = new TreeSet<>();
        roles.forEach(r -> codes.add(r.getCode()));
        return codes;
    }

    public boolean isLocked(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    public void registerFailedLogin(int maxFailures, Instant lockUntil) {
        failedLoginCount++;
        if (failedLoginCount >= maxFailures) {
            lockedUntil = lockUntil;
            failedLoginCount = 0;
        }
    }

    public void registerSuccessfulLogin(Instant now) {
        failedLoginCount = 0;
        lockedUntil = null;
        lastLoginAt = now;
    }

    public void changePassword(String newHash, boolean forceChangeAtNextLogin) {
        this.passwordHash = newHash;
        this.mustChangePassword = forceChangeAtNextLogin;
        this.passwordChangedAt = Instant.now();
        this.failedLoginCount = 0;
        this.lockedUntil = null;
    }

    public boolean isMfaEnabled() { return mfaEnabledAt != null; }
    public byte[] getMfaSecret() { return mfaSecret; }
    public byte[] getMfaPending() { return mfaPending; }
    public Long getMfaLastStep() { return mfaLastStep; }
    public void setMfaLastStep(Long step) { this.mfaLastStep = step; }
    public void setMfaPending(byte[] sealed) { this.mfaPending = sealed; }
    public boolean isEmailAlerts() { return emailAlerts; }
    public void setEmailAlerts(boolean on) { this.emailAlerts = on; }

    public void enableMfa(long step, String recoveryHashes) {
        mfaSecret = mfaPending;
        mfaPending = null;
        mfaEnabledAt = Instant.now();
        mfaLastStep = step;
        mfaRecoveryHashes = recoveryHashes;
    }

    public void clearMfa() {
        mfaSecret = null;
        mfaPending = null;
        mfaEnabledAt = null;
        mfaLastStep = null;
        mfaRecoveryHashes = null;
    }

    public boolean useRecoveryCode(String hash) {
        if (mfaRecoveryHashes == null) return false;
        java.util.List<String> left = new java.util.ArrayList<>(mfaRecoveryHashes.lines().toList());
        if (!left.remove(hash)) return false;
        mfaRecoveryHashes = String.join("\n", left);
        return true;
    }

    public int recoveryCodesLeft() {
        return mfaRecoveryHashes == null ? 0 : (int) mfaRecoveryHashes.lines().count();
    }

    public UUID getOrganisationId() { return organisationId; }
    public String getEmail() { return email; }
    public String getFullName() { return fullName; }
    public String getPasswordHash() { return passwordHash; }
    public boolean isActive() { return active; }
    public boolean isMustChangePassword() { return mustChangePassword; }
    public int getFailedLoginCount() { return failedLoginCount; }
    public Instant getLockedUntil() { return lockedUntil; }
    public Instant getLastLoginAt() { return lastLoginAt; }
    public long getVersion() { return version; }
    public Set<Role> getRoles() { return roles; }

    public void setFullName(String fullName) { this.fullName = fullName; }
    public void setActive(boolean active) { this.active = active; }

    public void replaceRoles(Set<Role> newRoles) {
        roles.clear();
        roles.addAll(newRoles);
    }
}
