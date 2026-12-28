package com.nsurely.common;

import com.nsurely.common.exception.PreconditionRequiredException;
import com.nsurely.common.exception.StaleVersionException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.ApplicationContext;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.support.RequestContextUtils;

/**
 * Optimistic concurrency for people (NS-TXN-001): a client sends the version it read in {@code If-Match}; a command
 * on a record that has moved on since is refused with 409 {@code STALE_VERSION} and a refresh path, so nobody
 * overwrites another operator's accepted change. Without the header the command runs against the current record
 * (API clients and older screens), still protected from concurrent transactions by the row version.
 *
 * <p>Some commands must always say which version they act on (spec §10: claim approval and issue). For those,
 * {@link #require} refuses a request without {@code If-Match} with 428 {@code PRECONDITION_REQUIRED} while
 * {@code nsurely.api.require-expected-version} is on (the default), and {@link #requireIdempotencyKey} does the same
 * for {@code Idempotency-Key}.
 */
public final class ExpectedVersion {

    public static final String HEADER = "If-Match";
    public static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    public static final String REQUIRED_PROPERTY = "nsurely.api.require-expected-version";

    private ExpectedVersion() {
    }

    /** Refuses the command when the caller's {@code If-Match} names another version of {@code what}. */
    public static void check(String what, long current) {
        HttpServletRequest request = request();
        if (request == null) {
            return;
        }
        String header = request.getHeader(HEADER);
        if (header == null || header.isBlank() || "*".equals(header.trim())) {
            return;
        }
        long expected;
        try {
            expected = Long.parseLong(header.trim().replace("W/", "").replace("\"", ""));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("If-Match must be the version number of the record you read.");
        }
        if (expected != current) {
            throw new StaleVersionException(what + " was changed by someone else since you opened it. Refresh to see"
                    + " the latest and try again.");
        }
    }

    /**
     * As {@link #check}, and the request must carry {@code If-Match} with the version of {@code what} it read (a
     * wildcard does not count). Calls made outside a web request (schedules, provider callbacks) are not affected.
     */
    public static void require(String what, long current) {
        HttpServletRequest request = request();
        if (request != null && required(request)) {
            String header = request.getHeader(HEADER);
            if (header == null || header.isBlank() || "*".equals(header.trim())) {
                throw new PreconditionRequiredException(HEADER, "Send If-Match with the version of " + what
                        + " you read (" + current + " now), so a change made since cannot be overwritten.");
            }
        }
        check(what, current);
    }

    /** Refuses a web request without {@code Idempotency-Key} while expected versions are required. */
    public static void requireIdempotencyKey(String key, String command) {
        HttpServletRequest request = request();
        if (request != null && required(request) && (key == null || key.isBlank())) {
            throw new PreconditionRequiredException(IDEMPOTENCY_HEADER, "Send an Idempotency-Key with " + command
                    + ", so a repeated request cannot do it twice.");
        }
    }

    /** Whether this web request falls under the mandatory §10 command contracts (false outside a web request). */
    public static boolean contractsEnforced() {
        HttpServletRequest request = request();
        return request != null && required(request);
    }

    private static boolean required(HttpServletRequest request) {
        ApplicationContext context = RequestContextUtils.findWebApplicationContext(request);
        return context == null || context.getEnvironment().getProperty(REQUIRED_PROPERTY, Boolean.class, true);
    }

    private static HttpServletRequest request() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest() : null;
    }
}
