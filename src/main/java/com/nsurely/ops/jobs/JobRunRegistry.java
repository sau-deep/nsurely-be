package com.nsurely.ops.jobs;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * NS-OPS-001: the job-run registry. Every {@code @Scheduled} method runs through here:
 * <ul>
 * <li>a lock row per job ({@code ops_job_lock}) means a second run of the same job, on this node or another, is
 * recorded as SKIPPED_OVERLAP instead of running alongside the first; a lock older than
 * {@code nsurely.jobs.stale-lock-minutes} is taken over (the run that held it died);</li>
 * <li>each run of a cron job, of a slow fixed-delay job (15 minutes or more apart) and every manual run is recorded
 * with its run id, business date, trigger, owner, start, end, duration and outcome; fast polling loops (outbox,
 * message dispatch) are recorded only when they fail or are skipped, so the register stays readable.</li>
 * </ul>
 * A failed run is never hidden: the exception is recorded and re-thrown to the scheduler's error handler.
 */
@Aspect
@Component
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
public class JobRunRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(JobRunRegistry.class);
    private static final long SLOW_MS = 15 * 60 * 1000L;
    static final ThreadLocal<String[]> MANUAL = new ThreadLocal<>();

    private final JdbcTemplate jdbc;
    private final JobOwners owners;
    private final boolean enabled;
    private final int staleLockMinutes;
    private final String node;
    private final org.springframework.core.env.Environment env;
    private final org.springframework.transaction.support.TransactionTemplate own;

    public JobRunRegistry(JdbcTemplate jdbc, JobOwners owners, org.springframework.core.env.Environment env,
            org.springframework.transaction.PlatformTransactionManager transactions,
            @Value("${nsurely.jobs.registry.enabled:true}") boolean enabled,
            @Value("${nsurely.jobs.stale-lock-minutes:120}") int staleLockMinutes) {
        this.jdbc = jdbc;
        this.env = env;
        // Registry rows are written in their own transaction: a job that fails and rolls back keeps its FAILED row.
        this.own = new org.springframework.transaction.support.TransactionTemplate(transactions);
        this.own.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.owners = owners;
        this.enabled = enabled;
        this.staleLockMinutes = staleLockMinutes;
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        this.node = host;
    }

    static String jobName(Method method) {
        return method.getDeclaringClass().getSimpleName() + "." + method.getName();
    }

    // Servlet filters are left out: proxying a filter class breaks its own initialisation.
    @Around("@annotation(org.springframework.scheduling.annotation.Scheduled) && !within(jakarta.servlet.Filter+)")
    public Object around(ProceedingJoinPoint point) throws Throwable {
        Method method = ((MethodSignature) point.getSignature()).getMethod();
        Scheduled scheduled = org.springframework.core.annotation.AnnotationUtils.findAnnotation(method, Scheduled.class);
        if (!enabled || scheduled == null) {
            return point.proceed();
        }
        String job = jobName(method);
        String[] manual = MANUAL.get();
        boolean recordEveryRun = manual != null || !scheduled.cron().isBlank() || slow(scheduled);
        String runRef = "JOB-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase();
        LocalDateTime started = LocalDateTime.now();
        if (!lock(job, runRef, started)) {
            insert(runRef, job, manual, started, "SKIPPED_OVERLAP", 0L, "Another run of " + job + " still holds the lock.");
            LOG.warn("Job {} skipped: a previous run is still in progress", job);
            return null;
        }
        long t0 = System.nanoTime();
        try {
            Object result = point.proceed();
            if (recordEveryRun) {
                insert(runRef, job, manual, started, "SUCCEEDED", (System.nanoTime() - t0) / 1_000_000, null);
            }
            return result;
        } catch (Throwable failure) {
            String message = failure.getClass().getSimpleName() + (failure.getMessage() == null ? ""
                    : ": " + failure.getMessage());
            insert(runRef, job, manual, started, "FAILED", (System.nanoTime() - t0) / 1_000_000,
                    message.length() > 1000 ? message.substring(0, 997) + "..." : message);
            throw failure;
        } finally {
            unlock(job, runRef);
        }
    }

    private boolean slow(Scheduled s) {
        long delay = s.fixedDelay() > 0 ? s.fixedDelay() : s.fixedRate();
        String text = !s.fixedDelayString().isBlank() ? s.fixedDelayString() : s.fixedRateString();
        if (delay <= 0 && !text.isBlank()) {
            try {
                delay = Long.parseLong(env.resolvePlaceholders(text).trim());
            } catch (NumberFormatException notMillis) {
                delay = java.time.Duration.parse(env.resolvePlaceholders(text).trim()).toMillis();
            }
        }
        if (delay <= 0) {
            return false;
        }
        return delay >= SLOW_MS;
    }

    private int update(String sql, Object... args) {
        Integer n = own.execute(status -> jdbc.update(sql, args));
        return n == null ? 0 : n;
    }

    private boolean lock(String job, String runRef, LocalDateTime now) {
        try {
            update("insert into ops_job_lock (job_name, run_ref, locked_at) values (?, ?, ?)", job, runRef,
                    Timestamp.valueOf(now));
            return true;
        } catch (DuplicateKeyException held) {
            int taken = update("update ops_job_lock set run_ref = ?, locked_at = ? where job_name = ?"
                    + " and locked_at < ?", runRef, Timestamp.valueOf(now), job,
                    Timestamp.valueOf(now.minusMinutes(staleLockMinutes)));
            return taken == 1;
        } catch (RuntimeException schemaNotReady) {
            // Before the registry tables exist (first start), jobs still run.
            return true;
        }
    }

    private void unlock(String job, String runRef) {
        try {
            update("delete from ops_job_lock where job_name = ? and run_ref = ?", job, runRef);
        } catch (RuntimeException ignored) {
            // A stale lock is taken over by the next run after nsurely.jobs.stale-lock-minutes.
        }
    }

    private void insert(String runRef, String job, String[] manual, LocalDateTime started, String status, long ms,
            String error) {
        try {
            update("insert into ops_job_run (run_ref, job_name, owner, run_trigger, as_of, started_at, finished_at,"
                            + " duration_ms, status, error_message, requested_by, reason, node)"
                            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    runRef, job, owners.ownerOf(job), manual == null ? "SCHEDULE" : "MANUAL",
                    java.sql.Date.valueOf(com.nsurely.common.BusinessTime.today()), Timestamp.valueOf(started),
                    Timestamp.valueOf(LocalDateTime.now()), ms, status, error, manual == null ? null : manual[0],
                    manual == null ? null : manual[1], node);
        } catch (RuntimeException e) {
            LOG.warn("Could not record run {} of {}: {}", runRef, job, e.getMessage());
        }
    }

    /** For the dashboard: the configured owner map. */
    Map<String, String> owners() {
        return owners.all();
    }
}
