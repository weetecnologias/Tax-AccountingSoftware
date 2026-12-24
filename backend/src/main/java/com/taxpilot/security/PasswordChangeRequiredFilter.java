package com.taxpilot.security;

import java.io.IOException;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Blocks every API call except a small allow-list until a user with a temporary password changes it, and until a user whose
 * firm requires two-step sign-in has set it up.
 */
public class PasswordChangeRequiredFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED = Set.of(
            "/api/v1/auth/me", "/api/v1/auth/change-password", "/api/v1/auth/logout", "/api/v1/auth/refresh");
    private static final Set<String> MFA_ALLOWED = Set.of("/api/v1/auth/mfa/begin", "/api/v1/auth/mfa/confirm", "/api/v1/auth/options");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt
                && Boolean.TRUE.equals(jwt.getToken().getClaimAsBoolean(TokenService.CLAIM_PASSWORD_CHANGE))
                && !ALLOWED.contains(request.getRequestURI())) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType("application/problem+json");
            response.getWriter().write("{\"status\":403,\"title\":\"Forbidden\",\"code\":\"PASSWORD_CHANGE_REQUIRED\","
                    + "\"detail\":\"You must change your temporary password before continuing\"}");
            return;
        }
        if (auth instanceof JwtAuthenticationToken jwt && Boolean.TRUE.equals(jwt.getToken().getClaimAsBoolean(TokenService.CLAIM_MFA_SETUP))
                && !ALLOWED.contains(request.getRequestURI()) && !MFA_ALLOWED.contains(request.getRequestURI())) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType("application/problem+json");
            response.getWriter().write("{\"status\":403,\"title\":\"Forbidden\",\"code\":\"MFA_SETUP_REQUIRED\","
                    + "\"detail\":\"Your firm requires two-step sign-in. Set it up to continue.\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
