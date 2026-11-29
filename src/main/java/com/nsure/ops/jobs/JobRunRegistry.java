package com.nsure.ops.jobs;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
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
 * {@code nsure.jobs.stale-lock-minutes} is taken over (the run that held it died);</li>
 * <li>each run of a cron job, of a slow fixed-delay job (15 minutes or more apart) and every manual run is recorded
 * with its run id, business date, trigger, owner, start, end, duration and outcome; fast polling loops (outbox,
 * message dispatch) are recorded only when they fail or are skipped, so the register stays readable;</li>
 * <li>a step of the daily chain ({@code ops_job_chain}) runs only after each of its predecessors succeeded on the
 * same business date, and a step that needs posted input only once no finance event from before its input cut-off is
 * still unposted. Otherwise the run is recorded as BLOCKED_DEPENDENCY or BLOCKED_INPUT and does nothing. When a
 * predecessor later succeeds (for example, restarted by hand), the steps it blocked today run straight after it
 * (trigger CHAIN) (with {@code nsure.jobs.chain.enforce}, on by default);</li>
 * <li>the counts, control total, input cut-off and checkpoints a job reports through {@link JobContext} are kept on
 * the run, and a checkpoint survives a failed run so the restart resumes after it.</li>
 * </ul>
 * A failed run is never hidden: the exception is recorded and re-thrown to the scheduler's error handler.
 */
@Aspect
@Component
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
public class JobRunRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(JobRunRegistry.class);
    private static final long SLOW_MS = 15 * 60 * 1000L;
    /** [requestedBy, reason, trigger (MANUAL | CHAIN), overrideDependencies ("true" or null)]. */
    static final ThreadLocal<String[]> MANUAL = new ThreadLocal<>();
    static final String BLOCKED_DEPENDENCY = "BLOCKED_DEPENDENCY";
    static final String BLOCKED_INPUT = "BLOCKED_INPUT";

    private final JdbcTemplate jdbc;
    private final JobOwners owners;
    private final boolean enabled;
    private final boolean enforceChain;
    private final int staleLockMinutes;
    private final String node;
    private final org.springframework.core.env.Environment env;
    private final org.springframework.transaction.support.TransactionTemplate own;
    private final org.springframework.context.ApplicationContext context;

    public JobRunRegistry(JdbcTemplate jdbc, JobOwners owners, org.springframework.core.env.Environment env,
            org.springframework.transaction.PlatformTransactionManager transactions,
            org.springframework.context.ApplicationContext context,
            @Value("${nsure.jobs.registry.enabled:true}") boolean enabled,
            @Value("${nsure.jobs.chain.enforce:true}") boolean enforceChain,
            @Value("${nsure.jobs.stale-lock-minutes:120}") int staleLockMinutes) {
        this.jdbc = jdbc;
        this.env = env;
        this.context = context;
        // Registry rows are written in their own transaction: a job that fails and rolls back keeps its FAILED row.
        this.own = new org.springframework.transaction.support.TransactionTemplate(transactions);
        this.own.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.owners = owners;
        this.enabled = enabled;
        this.enforceChain = enforceChain;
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

    /** A chain step's configuration. */
    record Step(String job, String chain, int stepNo, List<String> dependsOn, String cutoffTime,
            boolean requiresPostedInput, String description) {
    }

    // Servlet filters are left out: proxying a filter class breaks its own initialisation.
    @Around("@annotation(org.springframework.scheduling.annotation.Scheduled) && !within(jakarta.servlet.Filter+)")
    public Object around(ProceedingJoinPoint point) throws Throwable {
        Method method = ((MethodSignature) point.getSignature()).getMethod();
        Scheduled scheduled = org.springframework.core.annotation.AnnotationUtils.findAnnotation(method, Scheduled.class);
        if (!enabled || scheduled == null || JobContext.CURRENT.get() != null) {
            // Not registered, or a job calling another scheduled method inside its own run.
            return point.proceed();
        }
        String job = jobName(method);
        String[] manual = MANUAL.get();
        boolean recordEveryRun = manual != null || !scheduled.cron().isBlank() || slow(scheduled);
        String runRef = "JOB-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase();
        LocalDateTime started = LocalDateTime.now();
        LocalDate asOf = com.nsure.common.BusinessTime.today();
        Step step = enforceChain ? step(job) : null;
        LocalDateTime cutoff = step == null ? null : cutoff(asOf, step.cutoffTime());
        boolean override = manual != null && manual.length > 3 && "true".equals(manual[3]);
        if (step != null) {
            String blocked = blockedBy(step, asOf, cutoff);
            if (blocked != null && !override) {
                Run outcome = new Run(runRef, job, manual, started, blocked.startsWith("input:") ? BLOCKED_INPUT
                        : BLOCKED_DEPENDENCY, 0L, blocked.substring(blocked.indexOf(':') + 1), step, cutoff, null);
                insert(outcome);
                LOG.warn("Job {} blocked: {}", job, outcome.error);
                return null;
            }
        }
        if (!lock(job, runRef, started)) {
            insert(new Run(runRef, job, manual, started, "SKIPPED_OVERLAP", 0L,
                    "Another run of " + job + " still holds the lock.", step, cutoff, null));
            LOG.warn("Job {} skipped: a previous run is still in progress", job);
            return null;
        }
        Map<String, Object> resumeFrom = checkpointOf(job, asOf);
        JobContext.Run counters = new JobContext.Run(job, runRef, asOf, cutoff,
                resumeFrom == null ? null : (String) col(resumeFrom, "checkpoint_key"), this::saveCheckpoint);
        if (resumeFrom != null) {
            // The day's totals carry on from the committed chunks of the failed run.
            counters.processed = ((Number) col(resumeFrom, "records_processed")).longValue();
            counters.total = (java.math.BigDecimal) col(resumeFrom, "control_total");
        }
        JobContext.CURRENT.set(counters);
        long t0 = System.nanoTime();
        boolean succeeded = false;
        try {
            Object result = point.proceed();
            succeeded = true;
            if (recordEveryRun || counters.lastCheckpoint != null || counters.resumeAfter != null) {
                insert(new Run(runRef, job, manual, started, "SUCCEEDED", (System.nanoTime() - t0) / 1_000_000,
                        override ? "Run with dependencies overridden: " + manual[1] : null, step, cutoff, counters));
            }
            clearCheckpoint(job, asOf);
            return result;
        } catch (Throwable failure) {
            String message = failure.getClass().getSimpleName() + (failure.getMessage() == null ? ""
                    : ": " + failure.getMessage());
            insert(new Run(runRef, job, manual, started, "FAILED", (System.nanoTime() - t0) / 1_000_000,
                    message.length() > 1000 ? message.substring(0, 997) + "..." : message, step, cutoff, counters));
            throw failure;
        } finally {
            JobContext.CURRENT.remove();
            unlock(job, runRef);
            if (succeeded && enforceChain) {
                releaseBlockedSuccessors(job, asOf);
            }
        }
    }

    // ── the daily chain ──────────────────────────────────────────────────────────────────────────────

    /** The chain step of a job, or null when the job is not in a chain (or the table is not there yet). */
    Step step(String job) {
        try {
            return jdbc.query("select * from ops_job_chain where job_name = ?", (rs, n) -> new Step(
                    rs.getString("job_name"), rs.getString("chain_name"), rs.getInt("step_no"),
                    split(rs.getString("depends_on")), rs.getString("cutoff_time"),
                    rs.getBoolean("requires_posted_input"), rs.getString("description")), job)
                    .stream().findFirst().orElse(null);
        } catch (RuntimeException schemaNotReady) {
            return null;
        }
    }

    List<Step> chain() {
        try {
            return jdbc.query("select * from ops_job_chain order by chain_name, step_no", (rs, n) -> new Step(
                    rs.getString("job_name"), rs.getString("chain_name"), rs.getInt("step_no"),
                    split(rs.getString("depends_on")), rs.getString("cutoff_time"),
                    rs.getBoolean("requires_posted_input"), rs.getString("description")));
        } catch (RuntimeException schemaNotReady) {
            return List.of();
        }
    }

    boolean chainEnforced() {
        return enforceChain;
    }

    /** The business date's cut-off time as a server-clock moment. */
    static LocalDateTime cutoff(LocalDate asOf, String time) {
        java.time.LocalTime at = java.time.LocalTime.parse(time == null || time.isBlank() ? "00:00" : time.trim());
        return asOf.atTime(at).atZone(com.nsure.common.BusinessTime.zone())
                .withZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime();
    }

    /** "dependency:…" or "input:…" naming why the step may not run now, else null. */
    String blockedBy(Step step, LocalDate asOf, LocalDateTime cutoff) {
        for (String predecessor : step.dependsOn()) {
            Long ok = jdbc.queryForObject("select count(*) from ops_job_run where job_name = ? and as_of = ?"
                    + " and status = 'SUCCEEDED'", Long.class, predecessor, java.sql.Date.valueOf(asOf));
            if (ok == null || ok == 0) {
                return "dependency:Waiting for " + predecessor + " (no successful run on " + asOf + ").";
            }
        }
        if (step.requiresPostedInput()) {
            long unposted = unpostedBefore(cutoff);
            if (unposted > 0) {
                return "input:" + unposted + " finance event(s) from before the " + cutoff.withNano(0)
                        + " cut-off are not posted to the subledger yet.";
            }
        }
        return null;
    }

    /** Finance events recorded before the cut-off whose subledger posting has not been delivered. */
    long unpostedBefore(LocalDateTime cutoff) {
        Long n = jdbc.queryForObject("select count(*) from int_event_delivery d join int_outbox_event e on"
                + " e.id = d.outbox_event_id where d.handler_name = 'finance.subledger' and d.status in ('PENDING',"
                + " 'FAILED') and e.occurred_at < ?", Long.class, Timestamp.valueOf(cutoff));
        return n == null ? 0 : n;
    }

    /** After {@code job} succeeded: runs each step it blocked today that is no longer blocked. */
    private void releaseBlockedSuccessors(String job, LocalDate asOf) {
        for (Step next : chain()) {
            if (!next.dependsOn().contains(job)) {
                continue;
            }
            Long blocked = jdbc.queryForObject("select count(*) from ops_job_run where job_name = ? and as_of = ?"
                    + " and status in ('BLOCKED_DEPENDENCY', 'BLOCKED_INPUT')", Long.class, next.job(),
                    java.sql.Date.valueOf(asOf));
            Long done = jdbc.queryForObject("select count(*) from ops_job_run where job_name = ? and as_of = ?"
                    + " and status = 'SUCCEEDED'", Long.class, next.job(), java.sql.Date.valueOf(asOf));
            if (blocked == null || blocked == 0 || (done != null && done > 0)
                    || blockedBy(next, asOf, cutoff(asOf, next.cutoffTime())) != null) {
                continue;
            }
            String[] outer = MANUAL.get();
            try {
                MANUAL.set(new String[] {outer == null ? "system" : outer[0], "Released by " + job + " succeeding",
                        "CHAIN", null});
                context.getBean(JobService.class).invoke(next.job());
            } catch (RuntimeException e) {
                LOG.warn("Chain step {} released by {} failed: {}", next.job(), job, e.getMessage());
            } finally {
                if (outer == null) {
                    MANUAL.remove();
                } else {
                    MANUAL.set(outer);
                }
            }
        }
    }

    private static List<String> split(String csv) {
        return csv == null || csv.isBlank() ? List.of()
                : java.util.Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    // ── checkpoints ──────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> checkpointOf(String job, LocalDate asOf) {
        try {
            return jdbc.queryForList("select * from ops_job_checkpoint where job_name = ? and as_of = ?", job,
                    java.sql.Date.valueOf(asOf)).stream().findFirst().orElse(null);
        } catch (RuntimeException schemaNotReady) {
            return null;
        }
    }

    private void saveCheckpoint(JobContext.Run run) {
        int n = update("update ops_job_checkpoint set run_ref = ?, checkpoint_key = ?, records_processed = ?,"
                + " control_total = ?, updated_at = ? where job_name = ? and as_of = ?", run.runRef, run.lastCheckpoint,
                run.processed, run.total, Timestamp.valueOf(LocalDateTime.now()), run.job, java.sql.Date.valueOf(run.asOf));
        if (n == 0) {
            update("insert into ops_job_checkpoint (job_name, as_of, run_ref, checkpoint_key, records_processed,"
                    + " control_total, updated_at) values (?, ?, ?, ?, ?, ?, ?)", run.job, java.sql.Date.valueOf(run.asOf),
                    run.runRef, run.lastCheckpoint, run.processed, run.total, Timestamp.valueOf(LocalDateTime.now()));
        }
    }

    private void clearCheckpoint(String job, LocalDate asOf) {
        try {
            update("delete from ops_job_checkpoint where job_name = ? and as_of = ?", job, java.sql.Date.valueOf(asOf));
        } catch (RuntimeException schemaNotReady) {
            // nothing to clear
        }
    }

    // ── lock and register ────────────────────────────────────────────────────────────────────────────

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
            // A stale lock is taken over by the next run after nsure.jobs.stale-lock-minutes.
        }
    }

    /** One register row. */
    private record Run(String runRef, String job, String[] manual, LocalDateTime started, String status, long ms,
            String error, Step step, LocalDateTime cutoff, JobContext.Run counters) {
    }

    private void insert(Run r) {
        String[] manual = r.manual();
        JobContext.Run c = r.counters();
        try {
            update("insert into ops_job_run (run_ref, job_name, owner, run_trigger, as_of, started_at, finished_at,"
                            + " duration_ms, status, error_message, requested_by, reason, node, chain_name, input_cutoff,"
                            + " records_read, records_processed, records_failed, control_total, resumed_after,"
                            + " last_checkpoint) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    r.runRef(), r.job(), owners.ownerOf(r.job()), manual == null ? "SCHEDULE"
                            : manual.length > 2 && manual[2] != null ? manual[2] : "MANUAL",
                    java.sql.Date.valueOf(com.nsure.common.BusinessTime.today()), Timestamp.valueOf(r.started()),
                    Timestamp.valueOf(LocalDateTime.now()), r.ms(), r.status(), r.error(),
                    manual == null ? null : manual[0], manual == null ? null : manual[1], node,
                    r.step() == null ? null : r.step().chain(), r.cutoff() == null ? null : Timestamp.valueOf(r.cutoff()),
                    c == null ? null : c.read, c == null ? null : c.processed, c == null ? null : c.failed,
                    c == null ? null : c.total, c == null ? null : c.resumeAfter, c == null ? null : c.lastCheckpoint);
        } catch (RuntimeException e) {
            LOG.warn("Could not record run {} of {}: {}", r.runRef(), r.job(), e.getMessage());
        }
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(java.util.Locale.ROOT));
    }

    /** For the dashboard: the configured owner map. */
    Map<String, String> owners() {
        return owners.all();
    }
}
