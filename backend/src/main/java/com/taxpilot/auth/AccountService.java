package com.taxpilot.auth;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.common.crypto.BlindIndex;
import com.taxpilot.common.crypto.FieldEncryptor;
import com.taxpilot.mail.MailService;
import com.taxpilot.security.CurrentUser;
import com.taxpilot.users.PasswordPolicy;
import com.taxpilot.users.User;
import com.taxpilot.users.UserRepository;

/** Second sign-in step (authenticator app) and self-service password reset by email. */
@Service
public class AccountService {

    public record MfaSetup(String secret, String otpauthUri) {
    }

    private final UserRepository users;
    private final UserSessionRepository sessions;
    private final PasswordEncoder passwords;
    private final AttemptGuard attempts;
    private final FieldEncryptor encryptor;
    private final AuditService audit;
    private final MailService mail;
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public AccountService(UserRepository users, UserSessionRepository sessions, PasswordEncoder passwords, FieldEncryptor encryptor,
                          AuditService audit, MailService mail, JdbcTemplate jdbc, AttemptGuard attempts) {
        this.users = users;
        this.sessions = sessions;
        this.passwords = passwords;
        this.attempts = attempts;
        this.encryptor = encryptor;
        this.audit = audit;
        this.mail = mail;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ second step

    @Transactional
    public MfaSetup beginMfa(String password) {
        User me = confirmed(password);
        if (me.isMfaEnabled()) throw ApiException.conflict("MFA_ON", "Two-step sign-in is already on. Turn it off first to use another device.");
        String secret = Totp.newSecret(random);
        me.setMfaPending(encryptor.encryptString(secret));
        String label = java.net.URLEncoder.encode("TaxPilot:" + me.getEmail(), java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
        return new MfaSetup(secret, "otpauth://totp/" + label + "?secret=" + secret + "&issuer=TaxPilot");
    }

    /** Turns the second step on once a code proves the app is set up. Returns the recovery codes, shown only this once. */
    @Transactional
    public List<String> confirmMfa(String code) {
        User me = me();
        if (me.getMfaPending() == null) throw ApiException.conflict("MFA_NOT_STARTED", "Start the set-up first");
        Long step = Totp.matchingStep(encryptor.decryptString(me.getMfaPending()), digits(code), Instant.now(), null);
        if (step == null) throw ApiException.field("code", "That code is not right. Check the time on your phone and try the next code.");
        List<String> codes = new ArrayList<>();
        String alphabet = "abcdefghjkmnpqrstuvwxyz23456789";
        for (int i = 0; i < 10; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 12; j++) sb.append(j == 6 ? "-" : "").append(alphabet.charAt(random.nextInt(alphabet.length())));
            codes.add(sb.toString());
        }
        me.enableMfa(step, String.join("\n", codes.stream().map(BlindIndex::sha256Hex).toList()));
        CurrentUser who = CurrentUser.require();
        if (who.sessionId() != null) sessions.revokeOthersForUser(me.getId(), who.sessionId(), Instant.now());
        audit.record("MFA_ENABLED", "USER", me.getId(), null, null);
        return codes;
    }

    @Transactional
    public void disableMfa(String password, String code) {
        User me = confirmed(password);
        if (!me.isMfaEnabled()) return;
        if (required(me)) throw ApiException.conflict("MFA_REQUIRED_BY_FIRM", "Your firm requires two-step sign-in for your role");
        if (!accept(me, code)) {
            attempts.failed(me.getId());
            throw ApiException.field("code", "That code is not right");
        }
        me.clearMfa();
        audit.record("MFA_DISABLED", "USER", me.getId(), null, null);
    }

    /** Checks an app code or a recovery code and uses it up. Runs inside the sign-in transaction. */
    boolean accept(User user, String code) {
        String given = code == null ? "" : code.trim().toLowerCase();
        if (given.replace(" ", "").matches("\\d{6}")) {
            Long step = Totp.matchingStep(encryptor.decryptString(user.getMfaSecret()), digits(given), Instant.now(), user.getMfaLastStep());
            if (step == null) return false;
            user.setMfaLastStep(step);
            return true;
        }
        if (!user.useRecoveryCode(BlindIndex.sha256Hex(given))) return false;
        audit.recordAs(user.getId(), user.getEmail(), "MFA_RECOVERY_CODE_USED", "USER", user.getId(), null, Map.of("left", user.recoveryCodesLeft()));
        return true;
    }

    /** Whether the firm's policy asks this user for the second step. Client logins are never forced. */
    @Transactional(readOnly = true)
    public boolean required(User user) {
        if (user.getClientId() != null) return false;
        String policy = jdbc.queryForList("select mfa_policy from organisation_settings where organisation_id = ?", String.class, user.getOrganisationId())
                .stream().findFirst().orElse("OPTIONAL");
        return "ALL".equals(policy) || "PRIVILEGED".equals(policy)
                && user.permissionCodes().stream().anyMatch(p -> p.equals("USER_WRITE") || p.endsWith("_APPROVE") || p.startsWith("PLATFORM_"));
    }

    @Transactional
    public void setEmailAlerts(boolean on) {
        if (on && !mail.enabled()) throw ApiException.badRequest("MAIL_OFF", "Email is not set up on this server");
        me().setEmailAlerts(on);
    }

    // ------------------------------------------------------------------ forgotten password

    /** Says nothing about whether the address is known. */
    @Transactional
    public void requestReset(String rawEmail) {
        if (!mail.enabled()) throw ApiException.badRequest("MAIL_OFF", "Password reset by email is not set up. Ask your administrator to reset it.");
        users.findByEmailIgnoreCase(rawEmail == null ? "" : rawEmail.trim()).filter(User::isActive).ifPresent(u -> {
            Integer recent = jdbc.queryForObject("select count(*) from password_resets where user_id = ? and created_at > now() - interval '1 hour'", Integer.class, u.getId());
            if (recent != null && recent >= 3) return; // no flooding somebody's mailbox
            byte[] raw = new byte[32];
            random.nextBytes(raw);
            String token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            jdbc.update("insert into password_resets (organisation_id, user_id, token_hash, expires_at) values (?,?,?, now() + interval '30 minutes')",
                    u.getOrganisationId(), u.getId(), BlindIndex.sha256Hex(token));
            // The token follows '#', so it is never sent to a server log or a referrer.
            mail.send(u.getOrganisationId(), u.getEmail(), "Reset your TaxPilot password", "Someone asked to reset the password for this address.\n\n"
                    + "Choose a new password within 30 minutes:\n" + mail.link("/reset-password#" + token)
                    + "\n\nIf this was not you, ignore this message. Your password has not changed.");
            audit.recordAs(u.getId(), u.getEmail(), "PASSWORD_RESET_REQUESTED", "USER", u.getId(), null, null);
        });
    }

    @Transactional
    public void reset(String token, String newPassword) {
        PasswordPolicy.check("newPassword", newPassword);
        UUID userId = jdbc.query("""
                update password_resets set used_at = now() where token_hash = ? and used_at is null and expires_at > now() returning user_id""",
                (rs, i) -> rs.getObject(1, UUID.class), BlindIndex.sha256Hex(token == null ? "" : token)).stream().findFirst()
                .orElseThrow(() -> ApiException.badRequest("RESET_LINK_INVALID", "This link has expired or was already used. Ask for a new one."));
        User user = users.findById(userId).filter(User::isActive)
                .orElseThrow(() -> ApiException.badRequest("RESET_LINK_INVALID", "This account cannot sign in. Ask your administrator."));
        user.changePassword(passwords.encode(newPassword), false);
        jdbc.update("update password_resets set used_at = now() where user_id = ? and used_at is null", userId);
        sessions.revokeAllForUser(userId, Instant.now());
        audit.recordAs(user.getId(), user.getEmail(), "PASSWORD_RESET_BY_EMAIL", "USER", user.getId(), null, null);
    }

    private User me() {
        return users.findById(CurrentUser.require().id()).orElseThrow(() -> ApiException.notFound("User"));
    }

    private User confirmed(String password) {
        User me = me();
        AttemptGuard.requireUnlocked(me);
        if (!passwords.matches(password == null ? "" : password, me.getPasswordHash())) {
            attempts.failed(me.getId());
            throw ApiException.field("password", "The password is not right");
        }
        return me;
    }

    private static String digits(String code) {
        return code == null ? "" : code.replace(" ", "");
    }
}
