package com.nsure.ops.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.controls.StaffAlertService;
import com.nsure.security.domain.AppUser;
import com.nsure.security.domain.PermissionCatalog;
import com.nsure.security.service.PlatformSecurityContext;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * NS-NFR-007: operational alerting. Each rule in {@code ops_alert_rule} measures one thing — failed job runs, blocked
 * daily-chain steps, failed backup/binlog/restore-drill runs, minutes since the last binlog shipment, finance events
 * left unposted, payment outcomes unknown — against a threshold. At or over it, an alert is opened for the owning team
 * and the holders of the rule's notify permission get a staff alert; nobody acknowledging it within the rule's
 * escalation time escalates it, once, to the holders of the escalation permission. When the measure falls back under
 * the threshold the alert resolves itself. Evaluated every {@code nsure.ops.alerts.check-ms} (5 minutes) and on demand.
 *
 * <p>Backup runs are reported by the ops/recovery scripts as small JSON status files in
 * {@code nsure.ops.backup-status-dir}; each is read once (renamed to {@code .ingested}). No paging or on-call tool is
 * connected: the staff alert is the notification, and an installation forwards it to its own paging service.
 */
@Service
public class OpsAlertService {

    private static final Logger LOG = LoggerFactory.getLogger(OpsAlertService.class);
    static final Set<String> KINDS = Set.of("BACKUP", "BINLOG", "RESTORE_DRILL");

    private final JdbcTemplate jdbc;
    private final StaffAlertService alerts;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;
    private final Path statusDir;

    public OpsAlertService(JdbcTemplate jdbc, StaffAlertService alerts, PlatformSecurityContext security,
            EvidenceChain audit, ObjectMapper mapper,
            @Value("${nsure.ops.backup-status-dir:data/backup-status}") String statusDir) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
        this.statusDir = Path.of(statusDir);
    }

    @Scheduled(fixedDelayString = "${nsure.ops.alerts.check-ms:300000}", initialDelayString = "${nsure.ops.alerts.check-ms:300000}")
    public void scheduled() {
        evaluate("system");
    }

    /** Runs the checks now (MANAGE_INTEGRATION): ingests backup reports, then evaluates every enabled rule. */
    public Map<String, Object> checkNow() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        evaluate(user.getUsername());
        return view();
    }

    /** Ingests backup reports, opens/updates/resolves alerts per rule, and escalates unacknowledged ones. */
    public synchronized List<String> evaluate(String actor) {
        ingestBackupReports();
        List<String> opened = new ArrayList<>();
        for (Map<String, Object> rule : jdbc.queryForList("select * from ops_alert_rule where enabled = ?", true)) {
            String code = (String) col(rule, "code");
            BigDecimal observed = measure(code);
            BigDecimal threshold = (BigDecimal) col(rule, "threshold");
            List<Map<String, Object>> live = jdbc.queryForList("select * from ops_alert where rule_code = ? and status in"
                    + " ('OPEN', 'ACKNOWLEDGED', 'ESCALATED') order by id desc", code);
            if (observed.compareTo(threshold) >= 0) {
                if (live.isEmpty()) {
                    opened.add(open(rule, observed, actor));
                } else {
                    jdbc.update("update ops_alert set observed = ? where id = ?", observed, col(live.get(0), "id"));
                }
            } else {
                for (Map<String, Object> alert : live) {
                    jdbc.update("update ops_alert set status = 'RESOLVED', resolved_at = ? where id = ?",
                            Timestamp.valueOf(LocalDateTime.now()), col(alert, "id"));
                }
            }
        }
        escalate();
        return opened;
    }

    /** The measured value of a rule now. */
    BigDecimal measure(String code) {
        LocalDateTime now = LocalDateTime.now();
        long value = switch (code) {
            case "FAILED_JOBS" -> count("select count(*) from ops_job_run where status = 'FAILED' and started_at > ?",
                    Timestamp.valueOf(now.minusHours(24)));
            case "BLOCKED_CHAIN" -> count("select count(distinct r.job_name) from ops_job_run r where r.as_of = ? and"
                    + " r.status in ('BLOCKED_DEPENDENCY', 'BLOCKED_INPUT') and not exists (select 1 from ops_job_run s"
                    + " where s.job_name = r.job_name and s.as_of = r.as_of and s.status = 'SUCCEEDED')",
                    java.sql.Date.valueOf(com.nsure.common.BusinessTime.today()));
            case "BACKUP_FAILED" -> count("select count(*) from ops_backup_run where status = 'FAILED' and finished_at > ?",
                    Timestamp.valueOf(now.minusHours(24)));
            case "BACKUP_STALE" -> {
                Timestamp last = jdbc.queryForObject("select max(finished_at) from ops_backup_run where kind = 'BINLOG'"
                        + " and status = 'SUCCEEDED'", Timestamp.class);
                // Never shipped counts as a day late, so a rule switched on before any shipment still fires.
                yield last == null ? 24 * 60 : java.time.Duration.between(last.toLocalDateTime(), now).toMinutes();
            }
            case "UNPOSTED_EVENTS" -> OpsPositions.unpostedOlderThan(jdbc, 60);
            case "PAYMENT_UNKNOWN" -> OpsPositions.paymentsUnknown(jdbc);
            default -> 0;
        };
        return BigDecimal.valueOf(value).setScale(2);
    }

    private String open(Map<String, Object> rule, BigDecimal observed, String actor) {
        String code = (String) col(rule, "code");
        String owner = (String) col(rule, "owner_team");
        String detail = col(rule, "description") + ": " + observed.stripTrailingZeros().toPlainString() + " "
                + col(rule, "unit") + " (threshold " + ((BigDecimal) col(rule, "threshold")).stripTrailingZeros()
                .toPlainString() + "). Owner: " + owner + "; escalates to " + col(rule, "escalate_permission")
                + " holders after " + col(rule, "escalate_after_minutes") + " minutes without acknowledgement.";
        jdbc.update("insert into ops_alert (rule_code, status, observed, detail, owner_team, raised_at) values (?, 'OPEN',"
                + " ?, ?, ?, ?)", code, observed, detail, owner, Timestamp.valueOf(LocalDateTime.now()));
        Long id = jdbc.queryForObject("select max(id) from ops_alert where rule_code = ?", Long.class, code);
        alerts.raise("OPS_" + code, (String) col(rule, "notify_permission"), "Operations alert: " + title(code),
                detail + " Acknowledge it under Operations → Jobs & alerts.", "ops-alert:" + id, actor);
        LOG.warn("ops_alert {} opened: {}", code, detail);
        return code;
    }

    private void escalate() {
        for (Map<String, Object> a : jdbc.queryForList("select a.id, a.rule_code, a.detail, a.raised_at,"
                + " r.escalate_after_minutes, r.escalate_permission from ops_alert a join ops_alert_rule r on r.code ="
                + " a.rule_code where a.status = 'OPEN'")) {
            LocalDateTime raised = ((Timestamp) col(a, "raised_at")).toLocalDateTime();
            int after = ((Number) col(a, "escalate_after_minutes")).intValue();
            if (raised.plusMinutes(after).isAfter(LocalDateTime.now())) {
                continue;
            }
            jdbc.update("update ops_alert set status = 'ESCALATED', escalated_at = ? where id = ? and status = 'OPEN'",
                    Timestamp.valueOf(LocalDateTime.now()), col(a, "id"));
            alerts.raise("OPS_ESCALATED", (String) col(a, "escalate_permission"), "Escalated: "
                    + title((String) col(a, "rule_code")) + " not acknowledged in " + after + " minutes",
                    (String) col(a, "detail"), "ops-alert-escalated:" + col(a, "id"), "system");
        }
    }

    private static String title(String code) {
        return switch (code) {
            case "FAILED_JOBS" -> "scheduled job failed";
            case "BLOCKED_CHAIN" -> "daily chain blocked";
            case "BACKUP_FAILED" -> "backup or restore drill failed";
            case "BACKUP_STALE" -> "binlog shipping is late (RPO at risk)";
            case "UNPOSTED_EVENTS" -> "finance events not posted";
            case "PAYMENT_UNKNOWN" -> "payment outcomes unknown";
            default -> code;
        };
    }

    // ── staff actions ────────────────────────────────────────────────────────────────────────────────

    /** Rules, live alerts and the last 50 alerts. */
    public Map<String, Object> view() {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Map<String, Object> r : camel(jdbc.queryForList("select * from ops_alert_rule order by code"))) {
            r.put("observed", measure((String) r.get("code")));
            rules.add(r);
        }
        out.put("rules", rules);
        out.put("alerts", camel(jdbc.queryForList("select * from ops_alert order by id desc")).stream().limit(50).toList());
        out.put("backups", camel(jdbc.queryForList("select * from ops_backup_run order by finished_at desc, id desc"))
                .stream().limit(20).toList());
        out.put("backupStatusDir", statusDir.toAbsolutePath().toString());
        return out;
    }

    /** {threshold?, ownerTeam?, notifyPermission?, escalateAfterMinutes?, escalatePermission?, enabled?, reason}. */
    public Map<String, Object> updateRule(String code, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_INTEGRATION");
        List<Map<String, Object>> found = jdbc.queryForList("select * from ops_alert_rule where code = ?", code);
        if (found.isEmpty()) {
            throw new NotFoundException("No alert rule " + code);
        }
        Map<String, Object> rule = found.get(0);
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 10) {
            throw new InvalidFieldException("reason", "Say why the rule changes (at least 10 characters).");
        }
        BigDecimal threshold = (BigDecimal) col(rule, "threshold");
        if (body.hasNonNull("threshold")) {
            try {
                threshold = new BigDecimal(body.get("threshold").asText().trim()).setScale(2, java.math.RoundingMode.HALF_UP);
            } catch (NumberFormatException e) {
                throw new InvalidFieldException("threshold", "threshold must be a number.");
            }
            if (threshold.signum() <= 0) {
                throw new InvalidFieldException("threshold", "threshold must be above zero.");
            }
        }
        String owner = text(body, "ownerTeam") == null ? (String) col(rule, "owner_team") : text(body, "ownerTeam");
        if (owner.length() > 100) {
            throw new InvalidFieldException("ownerTeam", "Keep the owner to 100 characters.");
        }
        String notify = permission(body, "notifyPermission", (String) col(rule, "notify_permission"));
        String escalateTo = permission(body, "escalatePermission", (String) col(rule, "escalate_permission"));
        int after = body.hasNonNull("escalateAfterMinutes") ? body.get("escalateAfterMinutes").asInt(-1)
                : ((Number) col(rule, "escalate_after_minutes")).intValue();
        if (after < 5 || after > 1440) {
            throw new InvalidFieldException("escalateAfterMinutes", "Escalate after 5 to 1440 minutes.");
        }
        boolean enabled = body.hasNonNull("enabled") ? body.get("enabled").asBoolean()
                : Boolean.TRUE.equals(col(rule, "enabled"));
        jdbc.update("update ops_alert_rule set threshold = ?, owner_team = ?, notify_permission = ?, escalate_after_minutes"
                + " = ?, escalate_permission = ?, enabled = ?, updated_by = ?, updated_at = ? where code = ?", threshold,
                owner, notify, after, escalateTo, enabled, user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), code);
        audit.record(user.getUsername(), "Alert rule changed", "AlertRule", code, "threshold " + threshold.toPlainString()
                + ", owner " + owner + ", notify " + notify + ", escalate to " + escalateTo + " after " + after
                + " min, " + (enabled ? "on" : "off") + ": " + reason);
        return camel(jdbc.queryForList("select * from ops_alert_rule where code = ?", code)).get(0);
    }

    /** Takes ownership of a live alert, which stops its escalation. Needs the rule's notify permission. */
    public Map<String, Object> acknowledge(Long id) {
        AppUser user = security.authenticatedUser();
        List<Map<String, Object>> found = jdbc.queryForList("select a.*, r.notify_permission from ops_alert a join"
                + " ops_alert_rule r on r.code = a.rule_code where a.id = ?", id);
        if (found.isEmpty()) {
            throw new NotFoundException("No alert " + id);
        }
        Map<String, Object> alert = found.get(0);
        if (!user.hasPermissionTo("MANAGE_INTEGRATION")) {
            user.validateHasPermissionTo((String) col(alert, "notify_permission"));
        }
        String status = (String) col(alert, "status");
        if (!Set.of("OPEN", "ESCALATED").contains(status)) {
            throw new ConflictException("Alert " + id + " is " + status.toLowerCase(Locale.ROOT) + ".");
        }
        jdbc.update("update ops_alert set status = 'ACKNOWLEDGED', acknowledged_by = ?, acknowledged_at = ? where id = ?",
                user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), id);
        audit.record(user.getUsername(), "Operations alert acknowledged", "OpsAlert", String.valueOf(id),
                (String) col(alert, "rule_code"));
        return camel(jdbc.queryForList("select * from ops_alert where id = ?", id)).get(0);
    }

    // ── backup reports ───────────────────────────────────────────────────────────────────────────────

    /**
     * Reads each {@code *.json} status file the backup, binlog-shipping and restore-drill scripts wrote:
     * {runRef, kind: BACKUP | BINLOG | RESTORE_DRILL, status: SUCCEEDED | FAILED, startedAt?, finishedAt, detail?,
     * sha256?}. A file that is not a valid report is renamed {@code .rejected} and logged, never ingested.
     */
    int ingestBackupReports() {
        if (!Files.isDirectory(statusDir)) {
            return 0;
        }
        int n = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(statusDir, "*.json")) {
            for (Path file : files) {
                String outcome = ".ingested";
                try {
                    JsonNode r = mapper.readTree(Files.readString(file));
                    String runRef = req(r, "runRef");
                    String kind = req(r, "kind").toUpperCase(Locale.ROOT);
                    String status = req(r, "status").toUpperCase(Locale.ROOT);
                    if (!KINDS.contains(kind) || !Set.of("SUCCEEDED", "FAILED").contains(status)) {
                        throw new IllegalArgumentException("kind or status not recognised");
                    }
                    Integer seen = jdbc.queryForObject("select count(*) from ops_backup_run where run_ref = ?",
                            Integer.class, runRef);
                    if (seen == null || seen == 0) {
                        String detail = r.path("detail").asText("");
                        jdbc.update("insert into ops_backup_run (run_ref, kind, status, started_at, finished_at, detail,"
                                + " sha256, source_file, recorded_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                runRef.length() > 80 ? runRef.substring(0, 80) : runRef, kind, status,
                                r.hasNonNull("startedAt") ? Timestamp.valueOf(time(r.get("startedAt").asText())) : null,
                                Timestamp.valueOf(time(req(r, "finishedAt"))),
                                detail.length() > 1000 ? detail.substring(0, 1000) : detail,
                                r.hasNonNull("sha256") ? r.get("sha256").asText() : null, file.getFileName().toString(),
                                Timestamp.valueOf(LocalDateTime.now()));
                        n++;
                    }
                } catch (RuntimeException | IOException bad) {
                    outcome = ".rejected";
                    LOG.warn("Backup status file {} not ingested: {}", file, bad.getMessage());
                }
                try {
                    Files.move(file, file.resolveSibling(file.getFileName() + outcome),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    LOG.warn("Could not rename {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Backup status directory {} not readable: {}", statusDir, e.getMessage());
        }
        return n;
    }

    private static LocalDateTime time(String iso) {
        try {
            return java.time.OffsetDateTime.parse(iso).atZoneSameInstant(java.time.ZoneId.systemDefault())
                    .toLocalDateTime();
        } catch (DateTimeParseException notOffset) {
            return LocalDateTime.parse(iso);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private static String permission(JsonNode body, String field, String current) {
        String code = text(body, field);
        if (code == null) {
            return current;
        }
        try {
            PermissionCatalog.require(code);
        } catch (RuntimeException unknown) {
            throw new InvalidFieldException(field, code + " is not a permission code.");
        }
        return code;
    }

    private static String req(JsonNode r, String field) {
        String v = r.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException(field + " missing");
        }
        return v;
    }

    private static String text(JsonNode body, String field) {
        return body == null || !body.hasNonNull(field) || body.get(field).asText().isBlank() ? null
                : body.get(field).asText().trim();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    static List<Map<String, Object>> camel(List<Map<String, Object>> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            Map<String, Object> m = new LinkedHashMap<>();
            r.forEach((k, v) -> {
                String[] parts = k.toLowerCase(Locale.ROOT).split("_");
                StringBuilder key = new StringBuilder(parts[0]);
                for (int i = 1; i < parts.length; i++) {
                    key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
                }
                m.put(key.toString(), v instanceof Timestamp t ? t.toLocalDateTime() : v);
            });
            out.add(m);
        }
        return out;
    }
}
