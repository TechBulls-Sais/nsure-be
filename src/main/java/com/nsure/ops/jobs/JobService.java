package com.nsure.ops.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * NS-OPS-001: the job catalogue and its dashboard — every scheduled job with its schedule, owner, last run and
 * outcome, today's runs and failures (the end-of-day / month-end view) — and an authorised, reasoned manual run that
 * restarts a failed job through the same registry, lock and audit as a scheduled one.
 */
@Service
public class JobService {

    record Job(String name, Object bean, Method method, String schedule) {
    }

    private final ApplicationContext context;
    private final Environment env;
    private final JdbcTemplate jdbc;
    private final JobOwners owners;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Map<String, Job> jobs = new TreeMap<>();
    private final JobRunRegistry registry;

    public JobService(ApplicationContext context, Environment env, JdbcTemplate jdbc, JobOwners owners,
            PlatformSecurityContext security, EvidenceChain audit, JobRunRegistry registry) {
        this.registry = registry;
        this.context = context;
        this.env = env;
        this.jdbc = jdbc;
        this.owners = owners;
        this.security = security;
        this.audit = audit;
    }

    @EventListener(ContextRefreshedEvent.class)
    void catalogue() {
        jobs.clear();
        for (String name : context.getBeanDefinitionNames()) {
            Object bean;
            try {
                if (!context.isSingleton(name)) {
                    continue;
                }
                bean = context.getBean(name);
            } catch (RuntimeException notReady) {
                continue;
            }
            for (Method m : org.springframework.util.ClassUtils.getUserClass(AopUtils.getTargetClass(bean)).getDeclaredMethods()) {
                Scheduled s = m.getAnnotation(Scheduled.class);
                if (s == null) {
                    continue;
                }
                String schedule = !s.cron().isBlank() ? "cron " + env.resolvePlaceholders(s.cron())
                        : "every " + (s.fixedDelay() > 0 ? s.fixedDelay()
                                : env.resolvePlaceholders(s.fixedDelayString().isBlank() ? s.fixedRateString()
                                        : s.fixedDelayString())) + " ms";
                jobs.put(JobRunRegistry.jobName(m), new Job(JobRunRegistry.jobName(m), bean, m, schedule));
            }
        }
    }

    /** Every job: schedule, owner, last run and its outcome, failures in the last 24 hours. */
    public Map<String, Object> dashboard() {
        reader();
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<Map<String, Object>> rows = new ArrayList<>();
        int failing = 0;
        for (Job job : jobs.values()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("job", job.name());
            v.put("schedule", job.schedule());
            v.put("owner", owners.ownerOf(job.name()));
            List<Map<String, Object>> last = query("select run_ref, status, started_at, duration_ms,"
                    + " error_message, run_trigger, records_processed, control_total from ops_job_run where job_name = ?"
                    + " order by started_at desc, id desc",
                    job.name()).stream().limit(1).toList();
            v.put("lastRun", last.isEmpty() ? null : last.get(0));
            Long failures = jdbc.queryForObject("select count(*) from ops_job_run where job_name = ? and status = 'FAILED'"
                    + " and as_of = ?", Long.class, job.name(), java.sql.Date.valueOf(today));
            v.put("failuresToday", failures);
            if (!last.isEmpty() && "FAILED".equals(last.get(0).get("status"))) {
                failing++;
            }
            rows.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", today);
        out.put("jobs", rows);
        out.put("jobsFailing", failing);
        out.put("runsToday", jdbc.queryForObject("select count(*) from ops_job_run where as_of = ?", Long.class,
                java.sql.Date.valueOf(today)));
        out.put("chainEnforced", registry.chainEnforced());
        out.put("chain", chainToday(today));
        out.put("unposted", OpsPositions.unposted(jdbc));
        out.put("pendingApprovals", OpsPositions.pendingApprovals(jdbc));
        return out;
    }

    /** Each daily-chain step today: its predecessors, input cut-off, latest run with counts, and whether it may run. */
    private List<Map<String, Object>> chainToday(LocalDate today) {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (JobRunRegistry.Step step : registry.chain()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("chain", step.chain());
            v.put("step", step.stepNo());
            v.put("job", step.job());
            v.put("description", step.description());
            v.put("dependsOn", step.dependsOn());
            java.time.LocalDateTime cutoff = JobRunRegistry.cutoff(today, step.cutoffTime());
            v.put("inputCutoff", cutoff);
            v.put("requiresPostedInput", step.requiresPostedInput());
            v.put("schedule", jobs.containsKey(step.job()) ? jobs.get(step.job()).schedule() : null);
            List<Map<String, Object>> latest = query("select run_ref, status, run_trigger, started_at, duration_ms,"
                    + " records_read, records_processed, records_failed, control_total, resumed_after, last_checkpoint,"
                    + " error_message from ops_job_run where job_name = ? and as_of = ? order by started_at desc, id desc",
                    step.job(), java.sql.Date.valueOf(today)).stream().limit(1).toList();
            v.put("todayRun", latest.isEmpty() ? null : latest.get(0));
            String blocked = registry.blockedBy(step, today, cutoff);
            v.put("readyToRun", blocked == null);
            v.put("waitingFor", blocked == null ? null : blocked.substring(blocked.indexOf(':') + 1));
            List<Map<String, Object>> checkpoint = query("select checkpoint_key, records_processed, control_total,"
                    + " updated_at from ops_job_checkpoint where job_name = ? and as_of = ?", step.job(),
                    java.sql.Date.valueOf(today));
            v.put("checkpoint", checkpoint.isEmpty() ? null : checkpoint.get(0));
            steps.add(v);
        }
        return steps;
    }

    /** The run history, newest first, optionally of one job. */
    public List<Map<String, Object>> runs(String job, int limit) {
        reader();
        int n = Math.max(1, Math.min(limit, 500));
        return job == null || job.isBlank()
                ? query("select * from ops_job_run order by started_at desc, id desc").stream().limit(n).toList()
                : query("select * from ops_job_run where job_name = ? order by started_at desc, id desc",
                        job.trim()).stream().limit(n).toList();
    }

    /**
     * {reason, overrideDependencies?}: runs a job now (restart after a failure), recorded as a MANUAL run under the
     * same lock. A daily-chain step whose predecessors have not succeeded today is refused (409) unless
     * overrideDependencies is true; the override and its reason are on the run.
     */
    public Map<String, Object> runNow(String name, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        Job job = jobs.get(name);
        if (job == null) {
            throw new NotFoundException("No scheduled job " + name);
        }
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        if (reason.length() < 10) {
            throw new IllegalArgumentException("Give the reason for running " + name + " now (at least 10 characters).");
        }
        boolean override = body.path("overrideDependencies").asBoolean(false);
        if (!override && registry.chainEnforced()) {
            JobRunRegistry.Step step = registry.step(name);
            LocalDate today = com.nsure.common.BusinessTime.today();
            String blocked = step == null ? null : registry.blockedBy(step, today,
                    JobRunRegistry.cutoff(today, step.cutoffTime()));
            if (blocked != null) {
                throw new com.nsure.common.exception.ConflictException(blocked.substring(blocked.indexOf(':') + 1)
                        + " Run the predecessor first, or override the dependency with a reason.");
            }
        }
        audit.record(user.getUsername(), override ? "Job run requested (dependencies overridden)" : "Job run requested",
                "Job", name, reason);
        JobRunRegistry.MANUAL.set(new String[] {user.getUsername(), reason.length() > 500 ? reason.substring(0, 500)
                : reason, "MANUAL", override ? "true" : null});
        try {
            call(job);
        } finally {
            JobRunRegistry.MANUAL.remove();
        }
        return runs(name, 1).stream().findFirst().orElseGet(Map::of);
    }

    /** Runs a catalogued job through its proxy (the registry records it under the trigger already set). */
    void invoke(String name) {
        Job job = jobs.get(name);
        if (job != null) {
            call(job);
        }
    }

    private void call(Job job) {
        try {
            Method m = job.method();
            Method callable = AopUtils.selectInvocableMethod(m, job.bean().getClass());
            callable.setAccessible(true);
            callable.invoke(job.bean());
        } catch (InvocationTargetException failed) {
            // Recorded as FAILED by the registry; the caller sees the latest run.
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not run " + job.name(), e);
        }
    }

    /** Rows with camelCase keys, whatever case the database reports its column labels in. */
    private List<Map<String, Object>> query(String sql, Object... args) {
        return jdbc.query(sql, (rs, n) -> {
            java.sql.ResultSetMetaData meta = rs.getMetaData();
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                String[] parts = meta.getColumnLabel(i).toLowerCase(java.util.Locale.ROOT).split("_");
                StringBuilder key = new StringBuilder(parts[0]);
                for (int p = 1; p < parts.length; p++) {
                    key.append(Character.toUpperCase(parts[p].charAt(0))).append(parts[p].substring(1));
                }
                Object v = rs.getObject(i);
                if (v instanceof java.sql.Timestamp t) {
                    v = t.toLocalDateTime();
                } else if (v instanceof java.sql.Date d) {
                    v = d.toLocalDate();
                }
                m.put(key.toString(), v);
            }
            return m;
        }, args);
    }

    private void reader() {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
    }
}
