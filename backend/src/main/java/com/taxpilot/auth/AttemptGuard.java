package com.taxpilot.auth;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.taxpilot.audit.AuditService;
import com.taxpilot.common.ApiException;
import com.taxpilot.config.TaxpilotProperties;
import com.taxpilot.users.User;
import com.taxpilot.users.UserRepository;

/** Wrong passwords and codes given inside a session count towards the same lock as wrong sign-ins. */
@Component
public class AttemptGuard {

    private final UserRepository users;
    private final AuditService audit;
    private final TaxpilotProperties props;

    public AttemptGuard(UserRepository users, AuditService audit, TaxpilotProperties props) {
        this.users = users;
        this.audit = audit;
        this.props = props;
    }

    public static void requireUnlocked(User user) {
        if (user.isLocked(Instant.now())) throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "LOCKED", "Too many wrong attempts. Try again in a few minutes.");
    }

    /** In its own transaction, because the refused request itself is rolled back. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failed(UUID userId) {
        Instant now = Instant.now();
        User user = users.findById(userId).orElseThrow();
        user.registerFailedLogin(props.security().maxFailedLogins(), now.plus(props.security().lockoutDuration()));
        if (user.isLocked(now)) audit.recordAs(user.getId(), user.getEmail(), "ACCOUNT_LOCKED", "USER", user.getId(), null, Map.of("lockedUntil", user.getLockedUntil().toString()));
    }
}
