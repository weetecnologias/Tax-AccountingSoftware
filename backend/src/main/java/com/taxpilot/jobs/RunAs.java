package com.taxpilot.jobs;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import com.taxpilot.common.ApiException;
import com.taxpilot.security.TenantContext;
import com.taxpilot.security.TokenService;
import com.taxpilot.users.User;
import com.taxpilot.users.UserRepository;

/** Runs background work as the person who asked for it, with the permissions that person holds now. */
@Component
public class RunAs {

    private final UserRepository users;
    private final TenantContext tenants;

    public RunAs(UserRepository users, TenantContext tenants) {
        this.users = users;
        this.tenants = tenants;
    }

    public <T> T user(UUID id, Callable<T> work) throws Exception {
        record Who(User user, java.util.Set<String> permissions) {
        }
        Who who = tenants.asSystem(() -> users.findById(id).filter(User::isActive).map(u -> new Who(u, u.permissionCodes())).orElse(null));
        if (who == null) throw ApiException.forbidden("USER_INACTIVE", "The person who started this work can no longer sign in");
        // Never leaves this thread and is not a signed token, so it cannot be used to call the API.
        Jwt jwt = Jwt.withTokenValue("background-job").header("alg", "none").subject(id.toString()).issuedAt(Instant.now())
                .claim(TokenService.CLAIM_EMAIL, who.user().getEmail()).claim(TokenService.CLAIM_FIRM, who.user().getOrganisationId().toString()).build();
        var before = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(new SecurityContextImpl(new JwtAuthenticationToken(jwt, who.permissions().stream().map(SimpleGrantedAuthority::new).toList())));
        try {
            return work.call();
        } finally {
            SecurityContextHolder.setContext(before);
        }
    }
}
