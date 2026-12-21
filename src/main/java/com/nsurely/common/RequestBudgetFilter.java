package com.nsurely.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.common.exception.ApiError;
import com.nsurely.common.exception.ApiErrorWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * NS-NFR-010: general rate limiting beside the sign-in limits of {@link RateLimitFilter}. Every caller has a budget of
 * requests per minute ({@code nsurely.rate-limit.requests-per-minute}) and a tighter one for changes (POST, PUT, PATCH,
 * DELETE; {@code nsurely.rate-limit.writes-per-minute}), so one runaway client or integration cannot starve the rest.
 * A signed-in caller is counted by user, whichever session or address it calls from; an anonymous one by client
 * address. It runs after Spring Security, so the user is already known. The public health probe is never limited;
 * 0 switches a budget off. Over budget the answer is 429 with {@code Retry-After}.
 */
@Component
@Order(0)
public class RequestBudgetFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;

    private final ObjectMapper mapper;
    private final int perMinute;
    private final int writesPerMinute;
    private final Map<String, Deque<Long>> hits = new ConcurrentHashMap<>();

    public RequestBudgetFilter(ObjectMapper mapper,
            @Value("${nsurely.rate-limit.requests-per-minute:600}") int perMinute,
            @Value("${nsurely.rate-limit.writes-per-minute:120}") int writesPerMinute) {
        this.mapper = mapper;
        this.perMinute = perMinute;
        this.writesPerMinute = writesPerMinute;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if ((perMinute <= 0 && writesPerMinute <= 0) || "/actuator/health".equals(path)) {
            chain.doFilter(request, response);
            return;
        }
        String caller = caller(request);
        boolean write = !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod().toUpperCase(Locale.ROOT));
        long wait = perMinute > 0 ? take("all|" + caller, perMinute) : 0;
        String what = "requests";
        if (wait == 0 && write && writesPerMinute > 0) {
            wait = take("write|" + caller, writesPerMinute);
            what = "changes";
        }
        if (wait > 0) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(wait));
            ApiErrorWriter.write(response, mapper, 429, ApiError.RATE_LIMITED, "Too many " + what
                    + " from this client. Please wait " + wait + " second(s) and try again.");
            return;
        }
        chain.doFilter(request, response);
    }

    private static String caller(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            return "user:" + auth.getName().toLowerCase(Locale.ROOT);
        }
        return "addr:" + request.getRemoteAddr();
    }

    /** Seconds until another call is allowed, or 0 when this one is within the budget (and counted). */
    private long take(String key, int limit) {
        long now = System.currentTimeMillis();
        long windowStart = now - WINDOW_MS;
        if (hits.size() > 20_000) {
            hits.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    return e.getValue().isEmpty() || e.getValue().peekLast() <= windowStart;
                }
            });
        }
        Deque<Long> times = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && times.peekFirst() <= windowStart) {
                times.pollFirst();
            }
            if (times.size() >= limit) {
                return Math.max(1, (times.peekFirst() + WINDOW_MS - now + 999) / 1000);
            }
            times.addLast(now);
            return 0;
        }
    }
}
