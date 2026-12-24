package com.taxpilot.security;

import java.io.IOException;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Fixed-window per-IP limit on every endpoint that checks a password, code or token.
 * Counted in PostgreSQL so that several servers share one limit; counted in memory when the database is not reachable.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    /** Matched the way requests are routed, so an encoded spelling of the same address counts too. */
    private static final List<PathPattern> LIMITED = Stream.of("login", "refresh", "forgot-password", "reset-password", "change-password", "mfa/begin", "mfa/confirm", "mfa/disable")
            .map(p -> PathPatternParser.defaultInstance.parse("/api/v1/auth/" + p)).toList();

    private final int limitPerMinute;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /** Adds one hit for the key in the given minute and returns the total. */
    public interface SharedCounter {
        int hit(String key, long minute);
    }

    private final SharedCounter shared;

    public RateLimitFilter(int limitPerMinute, SharedCounter shared) {
        this.shared = shared;
        this.limitPerMinute = limitPerMinute;
    }

    private record Window(long minute, AtomicInteger count) {
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        PathContainer path = ServletRequestPathUtils.parse(request).pathWithinApplication();
        String limited = "POST".equals(request.getMethod()) ? LIMITED.stream().filter(p -> p.matches(path)).map(PathPattern::getPatternString).findFirst().orElse(null) : null;
        if (limited == null) {
            chain.doFilter(request, response);
            return;
        }
        long minute = System.currentTimeMillis() / 60_000;
        String key = request.getRemoteAddr() + "|" + limited;
        if (count(key, minute) > limitPerMinute) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", "60");
            response.setContentType("application/problem+json");
            response.getWriter().write("{\"status\":429,\"title\":\"Too Many Requests\",\"code\":\"RATE_LIMITED\","
                    + "\"detail\":\"Too many attempts. Wait a minute and try again.\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private int count(String key, long minute) {
        try {
            return shared.hit(key, minute);
        } catch (RuntimeException e) {
            logger.warn("Shared rate limit unavailable, counting on this server only", e);
        }
        Window w = windows.compute(key, (k, existing) ->
                existing == null || existing.minute() != minute ? new Window(minute, new AtomicInteger()) : existing);
        if (windows.size() > 10_000) {
            windows.entrySet().removeIf(e -> e.getValue().minute() != minute);
        }
        return w.count().incrementAndGet();
    }
}
