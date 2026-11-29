package com.nsure.platform;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.repository.AppUserRepository;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Extract templates and schedules (NS-SH13-006, NS-SH08-007, EXT-ACT, RFP-IFRS).
 *
 * <ul>
 *   <li><b>Templates are versioned data</b>, not code: each names its base dataset (POLICIES, PREMIUMS, CLAIMS,
 *       COMMISSIONS, REINSURANCE), its kind (VALUATION or REGULATORY), its columns or an aggregation (group by,
 *       count / sum measures), an optional filter, and the schema version its runs carry. A change is the next
 *       version, proposed by one person (MANAGE_METRIC) and approved by another (APPROVE_METRIC); runs name the
 *       template version they used. The regulatory templates seeded here are demo layouts, not a regulator's
 *       forms.</li>
 *   <li><b>Schedules</b> run a template on a frequency with an as-of rule (run date, previous month end, previous
 *       quarter end) and a period rule, as the schedule owner, whose permissions (and masking) apply at run time. A
 *       failed run keeps its reason and is retried at the next due time; nothing is sent anywhere (the actuarial
 *       exchange stays manual).</li>
 * </ul>
 */
@Service
public class ExtractTemplates {

    private static final Logger LOG = LoggerFactory.getLogger(ExtractTemplates.class);

    public static final String DRAFT = "DRAFT";
    public static final String APPROVED = "APPROVED";
    public static final String SUPERSEDED = "SUPERSEDED";

    /** The columns each base dataset produces, and the column its control total adds up. */
    static final Map<String, List<String>> BASE_COLUMNS = Map.of(
            "POLICIES", List.of("policyRef", "customerRef", "product", "plan", "status", "coverStart", "sumAssured",
                    "monthlyPremium", "premiumFrequency", "terminationReason", "productVersionId", "rateTableVersion",
                    "cohortYear", "durationMonths"),
            "PREMIUMS", List.of("policyRef", "periodStart", "periodEnd", "amount", "status", "method", "receiptRef"),
            "CLAIMS", List.of("claimRef", "policyRef", "product", "claimType", "eventDate", "status", "claimedAmount",
                    "paidAmount", "eventYear"),
            "COMMISSIONS", List.of("commissionRef", "policyRef", "product", "intermediaryRef", "lineKind",
                    "basisAmount", "ratePercent", "amount", "status", "receiptRef", "premiumDate"),
            "REINSURANCE", List.of("cessionRef", "treatyRef", "policyRef", "product", "sumAssured", "cededSum",
                    "grossPremium", "cededPremium", "cededShare", "eventDate", "reason"));

    static final Map<String, String> BASE_CONTROL = Map.of("POLICIES", "sumAssured", "PREMIUMS", "amount", "CLAIMS",
            "paidAmount", "COMMISSIONS", "amount", "REINSURANCE", "cededPremium");

    static final Set<String> FREQUENCIES = Set.of("DAILY", "WEEKLY", "MONTHLY", "QUARTERLY");
    static final Set<String> AS_OF_RULES = Set.of("RUN_DATE", "PREVIOUS_MONTH_END", "PREVIOUS_QUARTER_END");
    static final Set<String> PERIOD_RULES = Set.of("NONE", "PREVIOUS_MONTH", "PREVIOUS_QUARTER");

    /** One approved template version. */
    public record Template(String code, int version, String name, String kind, String baseType, String schemaVersion,
            JsonNode definition) {
    }

    /** Rows shaped by a template, with their control total. */
    public record Shaped(List<Map<String, Object>> rows, BigDecimal controlTotal) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;
    private final AppUserRepository users;
    private final ObjectProvider<PlatformService> platform;
    private final TransactionTemplate tx;

    public ExtractTemplates(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ObjectMapper mapper, AppUserRepository users, ObjectProvider<PlatformService> platform,
            TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
        this.users = users;
        this.platform = platform;
        this.tx = tx;
    }

    // ── templates ─────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        user("READ_REPORT");
        return jdbc.queryForList("select * from rpt_extract_template order by template_code, version_no desc").stream()
                .map(this::view).toList();
    }

    /** The approved version of a template (the base templates share their dataset's code, e.g. CLAIMS). */
    @Transactional(readOnly = true)
    public Template approved(String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from rpt_extract_template where template_code = ?"
                + " and status = ?", code, APPROVED);
        if (rows.isEmpty()) {
            throw new NotFoundException("Extract template " + code + " has no approved version");
        }
        Map<String, Object> r = rows.get(0);
        return new Template((String) col(r, "template_code"), ((Number) col(r, "version_no")).intValue(),
                (String) col(r, "name"), (String) col(r, "kind"), (String) col(r, "base_type"),
                (String) col(r, "schema_version"), read((String) col(r, "definition_json")));
    }

    /**
     * {name, kind VALUATION|REGULATORY, baseType, regulator?, definition: {columns?, filter?, groupBy?, measures?,
     * controlColumn?}, note}: the next version of a template, waiting for approval. Its schema version is the code and
     * version number, so a consumer of an earlier run knows which layout it holds.
     */
    @Transactional
    public Map<String, Object> propose(String code, JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        if (code == null || !code.matches("[A-Z][A-Z0-9_-]{2,39}")) {
            throw new InvalidFieldException("code", "A template code is upper case, e.g. REG-LIFE-INFORCE.");
        }
        Integer drafts = jdbc.queryForObject("select count(*) from rpt_extract_template where template_code = ? and"
                + " status = ?", Integer.class, code, DRAFT);
        if (drafts != null && drafts > 0) {
            throw new ConflictException("Template " + code + " already has a version waiting for approval.");
        }
        Map<String, Object> current = jdbc.queryForList("select * from rpt_extract_template where template_code = ?"
                + " and status = ?", code, APPROVED).stream().findFirst().orElse(null);
        String base = text(body, "baseType", current == null ? null : (String) col(current, "base_type"));
        base = base == null ? null : base.toUpperCase(Locale.ROOT);
        if (base == null || !BASE_COLUMNS.containsKey(base)) {
            throw new InvalidFieldException("baseType", "baseType must be one of " + String.join(", ",
                    new java.util.TreeSet<>(BASE_COLUMNS.keySet())) + ".");
        }
        if (current != null && !base.equals(col(current, "base_type"))) {
            throw new IllegalArgumentException("A template keeps its base dataset; publish a new template code.");
        }
        String kind = text(body, "kind", current == null ? "REGULATORY" : (String) col(current, "kind"))
                .toUpperCase(Locale.ROOT);
        if (!Set.of("VALUATION", "REGULATORY").contains(kind)) {
            throw new InvalidFieldException("kind", "kind must be VALUATION or REGULATORY.");
        }
        String name = text(body, "name", current == null ? null : (String) col(current, "name"));
        if (name == null || name.length() < 5) {
            throw new InvalidFieldException("name", "Name the template (at least 5 characters).");
        }
        JsonNode definition = body.path("definition");
        if (!definition.isObject()) {
            throw new InvalidFieldException("definition", "definition is an object {columns?, filter?, groupBy?,"
                    + " measures?, controlColumn?}.");
        }
        validate(base, definition);
        Integer last = jdbc.queryForObject("select max(version_no) from rpt_extract_template where template_code = ?",
                Integer.class, code);
        int version = last == null ? 1 : last + 1;
        String schema = code.toLowerCase(Locale.ROOT) + "-" + version;
        jdbc.update("insert into rpt_extract_template (template_code, version_no, name, kind, base_type, regulator,"
                + " schema_version, definition_json, status, change_note, proposed_by, proposed_at) values (?, ?, ?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?)", code, version, clip(name, 200), kind, base,
                text(body, "regulator", current == null ? null : (String) col(current, "regulator")), schema,
                json(definition), DRAFT, text(body, "note", null), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Extract template proposed", "ExtractTemplate", code + " v" + version,
                kind + " on " + base + " (schema " + schema + ")");
        return view(row(code, version));
    }

    /** A different person approves; the earlier approved version is superseded and later runs use this one. */
    @Transactional
    public Map<String, Object> approve(String code, int version) {
        AppUser user = user("APPROVE_METRIC");
        Map<String, Object> r = row(code, version);
        if (!DRAFT.equals(col(r, "status"))) {
            throw new ConflictException(code + " v" + version + " is " + col(r, "status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(r, "proposed_by")))) {
            throw new NoAuthorizationException("You proposed " + code + " v" + version + "; someone else approves it.");
        }
        jdbc.update("update rpt_extract_template set status = ? where template_code = ? and status = ?", SUPERSEDED,
                code, APPROVED);
        jdbc.update("update rpt_extract_template set status = ?, approved_by = ?, approved_at = ? where template_code"
                + " = ? and version_no = ?", APPROVED, user.getUsername(), LocalDateTime.now(), code, version);
        audit.record(user.getUsername(), "Extract template approved", "ExtractTemplate", code + " v" + version,
                "Proposed by " + col(r, "proposed_by"));
        return view(row(code, version));
    }

    private static void validate(String base, JsonNode d) {
        List<String> known = BASE_COLUMNS.get(base);
        for (String field : List.of("columns", "groupBy")) {
            for (JsonNode c : d.path(field)) {
                if (!known.contains(c.asText())) {
                    throw new InvalidFieldException("definition", field + ": " + c.asText() + " is not a " + base
                            + " column (" + String.join(", ", known) + ").");
                }
            }
        }
        d.path("filter").fieldNames().forEachRemaining(f -> {
            if (!known.contains(f)) {
                throw new InvalidFieldException("definition", "filter: " + f + " is not a " + base + " column.");
            }
        });
        if (d.has("controlColumn") && !known.contains(d.get("controlColumn").asText())) {
            throw new InvalidFieldException("definition", "controlColumn " + d.get("controlColumn").asText()
                    + " is not a " + base + " column.");
        }
        if (d.path("groupBy").size() > 0) {
            if (!d.path("measures").isArray() || d.path("measures").isEmpty()) {
                throw new InvalidFieldException("definition", "An aggregated template lists its measures.");
            }
            for (JsonNode m : d.path("measures")) {
                String op = m.path("op").asText("").toLowerCase(Locale.ROOT);
                if (!Set.of("count", "sum").contains(op) || m.path("name").asText("").isBlank()) {
                    throw new InvalidFieldException("definition", "A measure is {name, op count|sum, column?}.");
                }
                if ("sum".equals(op) && !known.contains(m.path("column").asText())) {
                    throw new InvalidFieldException("definition", "Measure " + m.path("name").asText() + " sums an"
                            + " unknown column.");
                }
            }
        }
    }

    /** The base rows shaped by the template: filtered, then projected or aggregated, with the control total. */
    Shaped shape(Template t, List<Map<String, Object>> base, BigDecimal baseTotal) {
        JsonNode d = t.definition() == null ? mapper.createObjectNode() : t.definition();
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map<String, Object> row : base) {
            boolean ok = true;
            var filters = d.path("filter").fields();
            while (filters.hasNext()) {
                var f = filters.next();
                Set<String> allowed = new java.util.HashSet<>();
                if (f.getValue().isArray()) {
                    f.getValue().forEach(v -> allowed.add(v.asText()));
                } else {
                    allowed.add(f.getValue().asText());
                }
                if (!allowed.contains(String.valueOf(row.get(f.getKey())))) {
                    ok = false;
                }
            }
            if (ok) {
                kept.add(row);
            }
        }
        String control = d.hasNonNull("controlColumn") ? d.get("controlColumn").asText() : BASE_CONTROL.get(t.baseType());
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> row : kept) {
            if ("PREMIUMS".equals(t.baseType()) && "REVERSED".equals(row.get("status")) && "amount".equals(control)) {
                continue;
            }
            total = total.add(decimal(row.get(control)));
        }
        if (d.path("groupBy").size() > 0) {
            Map<List<Object>, Map<String, Object>> groups = new LinkedHashMap<>();
            for (Map<String, Object> row : kept) {
                List<Object> key = new ArrayList<>();
                d.path("groupBy").forEach(g -> key.add(row.get(g.asText())));
                Map<String, Object> agg = groups.computeIfAbsent(key, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    int i = 0;
                    for (JsonNode g : d.path("groupBy")) {
                        m.put(g.asText(), k.get(i++));
                    }
                    for (JsonNode measure : d.path("measures")) {
                        m.put(measure.path("name").asText(), "count".equalsIgnoreCase(measure.path("op").asText())
                                ? (Object) 0L : BigDecimal.ZERO);
                    }
                    return m;
                });
                for (JsonNode measure : d.path("measures")) {
                    String name = measure.path("name").asText();
                    if ("count".equalsIgnoreCase(measure.path("op").asText())) {
                        agg.put(name, ((Long) agg.get(name)) + 1);
                    } else {
                        agg.put(name, ((BigDecimal) agg.get(name)).add(decimal(row.get(measure.path("column").asText()))));
                    }
                }
            }
            return new Shaped(new ArrayList<>(groups.values()), total);
        }
        if (d.path("columns").size() > 0) {
            List<Map<String, Object>> projected = new ArrayList<>();
            for (Map<String, Object> row : kept) {
                Map<String, Object> p = new LinkedHashMap<>();
                d.path("columns").forEach(c -> p.put(c.asText(), row.get(c.asText())));
                projected.add(p);
            }
            return new Shaped(projected, total);
        }
        return new Shaped(kept, d.path("filter").size() == 0 ? baseTotal : total);
    }

    // ── schedules ─────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> schedules() {
        user("READ_REPORT");
        return jdbc.queryForList("select * from rpt_extract_schedule order by id").stream().map(ExtractTemplates::schedule)
                .toList();
    }

    /**
     * {template, frequency DAILY|WEEKLY|MONTHLY|QUARTERLY, asOfRule RUN_DATE|PREVIOUS_MONTH_END|PREVIOUS_QUARTER_END,
     * periodRule? NONE|PREVIOUS_MONTH|PREVIOUS_QUARTER, firstRunOn?}: a schedule owned by the person who sets it up;
     * its runs use their permissions.
     */
    @Transactional
    public Map<String, Object> createSchedule(JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        String template = text(body, "template", null);
        if (template == null) {
            throw new InvalidFieldException("template", "Choose the extract template to schedule.");
        }
        approved(template.trim());
        String frequency = upper(text(body, "frequency", "MONTHLY"));
        String asOfRule = upper(text(body, "asOfRule", "PREVIOUS_MONTH_END"));
        String periodRule = upper(text(body, "periodRule", "NONE"));
        if (!FREQUENCIES.contains(frequency)) {
            throw new InvalidFieldException("frequency", "frequency must be DAILY, WEEKLY, MONTHLY or QUARTERLY.");
        }
        if (!AS_OF_RULES.contains(asOfRule)) {
            throw new InvalidFieldException("asOfRule", "asOfRule must be RUN_DATE, PREVIOUS_MONTH_END or"
                    + " PREVIOUS_QUARTER_END.");
        }
        if (!PERIOD_RULES.contains(periodRule)) {
            throw new InvalidFieldException("periodRule", "periodRule must be NONE, PREVIOUS_MONTH or PREVIOUS_QUARTER.");
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate first = text(body, "firstRunOn", null) == null ? today : LocalDate.parse(text(body, "firstRunOn", null));
        if (first.isBefore(today)) {
            throw new IllegalArgumentException("The first run cannot be in the past.");
        }
        jdbc.update("insert into rpt_extract_schedule (template_code, frequency, as_of_rule, period_rule, next_run_on,"
                + " enabled, owner, created_at) values (?, ?, ?, ?, ?, ?, ?, ?)", template.trim(), frequency, asOfRule,
                periodRule, first, true, user.getUsername(), LocalDateTime.now());
        Long id = jdbc.queryForObject("select max(id) from rpt_extract_schedule", Long.class);
        audit.record(user.getUsername(), "Extract schedule created", "ExtractSchedule", String.valueOf(id),
                template + " " + frequency + ", as of " + asOfRule + ", period " + periodRule + ", first run " + first);
        return schedule(find(id));
    }

    /** {enabled}: pauses or resumes a schedule. */
    @Transactional
    public Map<String, Object> setEnabled(long id, JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        find(id);
        boolean enabled = body != null && body.path("enabled").asBoolean(false);
        jdbc.update("update rpt_extract_schedule set enabled = ? where id = ?", enabled, id);
        audit.record(user.getUsername(), enabled ? "Extract schedule resumed" : "Extract schedule paused",
                "ExtractSchedule", String.valueOf(id), null);
        return schedule(find(id));
    }

    /** Runs a schedule now (as its owner), whatever its due date; the next due date is unchanged. */
    @Transactional
    public Map<String, Object> runNow(long id) {
        user("MANAGE_METRIC");
        Map<String, Object> s = find(id);
        return run(s, com.nsure.common.BusinessTime.today(), false);
    }

    /** Daily: runs every enabled schedule that is due, each in its own transaction. */
    @Scheduled(cron = "${nsure.reporting.extract-schedule-cron:0 40 2 * * *}")
    public int runDueSchedules() {
        LocalDate today = com.nsure.common.BusinessTime.today();
        int ran = 0;
        for (Long id : jdbc.queryForList("select id from rpt_extract_schedule where enabled = TRUE and next_run_on <= ?"
                + " order by id", Long.class, today)) {
            try {
                tx.executeWithoutResult(status -> run(find(id), today, true));
                ran++;
            } catch (RuntimeException ex) {
                LOG.warn("Scheduled extract {} failed: {}", id, ex.getMessage());
                tx.executeWithoutResult(status -> jdbc.update("update rpt_extract_schedule set last_error = ?,"
                        + " last_run_at = ? where id = ?", clip(String.valueOf(ex.getMessage()), 500),
                        LocalDateTime.now(), id));
            }
        }
        return ran;
    }

    private Map<String, Object> run(Map<String, Object> s, LocalDate runDate, boolean advance) {
        long id = ((Number) col(s, "id")).longValue();
        String ownerName = String.valueOf(col(s, "owner"));
        AppUser owner = users.findByUsername(ownerName).filter(AppUser::isEnabled)
                .orElseThrow(() -> new IllegalStateException("The schedule owner " + ownerName + " is no longer an"
                        + " enabled user; reassign the schedule."));
        LocalDate asOf = asOf(String.valueOf(col(s, "as_of_rule")), runDate);
        LocalDate[] period = period(String.valueOf(col(s, "period_rule")), runDate);
        var body = mapper.createObjectNode();
        body.put("template", String.valueOf(col(s, "template_code")));
        body.put("asOf", asOf.toString());
        if (period != null) {
            body.put("periodFrom", period[0].toString());
            body.put("periodTo", period[1].toString());
        }
        Map<String, Object> result = platform.getObject().produce(owner, body, id);
        LocalDate next = advance ? next(String.valueOf(col(s, "frequency")), runDate) : toDate(col(s, "next_run_on"));
        jdbc.update("update rpt_extract_schedule set last_run_ref = ?, last_run_at = ?, last_error = null, next_run_on = ?"
                + " where id = ?", result.get("ref"), LocalDateTime.now(), next, id);
        Map<String, Object> out = new LinkedHashMap<>(schedule(find(id)));
        out.put("run", Map.of("ref", result.get("ref"), "asOf", String.valueOf(result.get("asOf")), "recordCount",
                result.get("recordCount"), "schemaVersion", String.valueOf(result.get("schemaVersion"))));
        return out;
    }

    static LocalDate asOf(String rule, LocalDate runDate) {
        return switch (rule) {
            case "PREVIOUS_MONTH_END" -> YearMonth.from(runDate).minusMonths(1).atEndOfMonth();
            case "PREVIOUS_QUARTER_END" -> quarterStart(runDate).minusDays(1);
            default -> runDate;
        };
    }

    static LocalDate[] period(String rule, LocalDate runDate) {
        return switch (rule) {
            case "PREVIOUS_MONTH" -> new LocalDate[] {YearMonth.from(runDate).minusMonths(1).atDay(1),
                    YearMonth.from(runDate).minusMonths(1).atEndOfMonth()};
            case "PREVIOUS_QUARTER" -> new LocalDate[] {quarterStart(runDate).minusMonths(3),
                    quarterStart(runDate).minusDays(1)};
            default -> null;
        };
    }

    static LocalDate next(String frequency, LocalDate runDate) {
        return switch (frequency) {
            case "DAILY" -> runDate.plusDays(1);
            case "WEEKLY" -> runDate.plusWeeks(1);
            case "QUARTERLY" -> quarterStart(runDate).plusMonths(3);
            default -> YearMonth.from(runDate).plusMonths(1).atDay(1);
        };
    }

    private static LocalDate quarterStart(LocalDate d) {
        return LocalDate.of(d.getYear(), ((d.getMonthValue() - 1) / 3) * 3 + 1, 1);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> find(long id) {
        return jdbc.queryForList("select * from rpt_extract_schedule where id = ?", id).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Extract schedule " + id + " not found"));
    }

    private Map<String, Object> row(String code, int version) {
        return jdbc.queryForList("select * from rpt_extract_template where template_code = ? and version_no = ?", code,
                version).stream().findFirst().orElseThrow(() -> new NotFoundException("Extract template " + code + " v"
                        + version + " not found"));
    }

    private static Map<String, Object> schedule(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", col(r, "id"));
        v.put("template", col(r, "template_code"));
        v.put("frequency", col(r, "frequency"));
        v.put("asOfRule", col(r, "as_of_rule"));
        v.put("periodRule", col(r, "period_rule"));
        v.put("nextRunOn", String.valueOf(col(r, "next_run_on")));
        v.put("enabled", col(r, "enabled"));
        v.put("owner", col(r, "owner"));
        v.put("lastRunRef", col(r, "last_run_ref"));
        v.put("lastRunAt", col(r, "last_run_at") == null ? null : String.valueOf(col(r, "last_run_at")));
        v.put("lastError", col(r, "last_error"));
        return v;
    }

    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("code", col(r, "template_code"));
        v.put("version", col(r, "version_no"));
        v.put("name", col(r, "name"));
        v.put("kind", col(r, "kind"));
        v.put("baseType", col(r, "base_type"));
        v.put("regulator", col(r, "regulator"));
        v.put("schemaVersion", col(r, "schema_version"));
        v.put("definition", read((String) col(r, "definition_json")));
        v.put("status", col(r, "status"));
        v.put("changeNote", col(r, "change_note"));
        v.put("proposedBy", col(r, "proposed_by"));
        v.put("approvedBy", col(r, "approved_by"));
        return v;
    }

    private static LocalDate toDate(Object v) {
        return v instanceof java.sql.Date d ? d.toLocalDate() : v instanceof LocalDate l ? l : LocalDate.parse(
                String.valueOf(v));
    }

    private static BigDecimal decimal(Object v) {
        if (v instanceof BigDecimal b) {
            return b;
        }
        if (v instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        return BigDecimal.ZERO;
    }

    private JsonNode read(String json) {
        try {
            return json == null ? null : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String json(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("definition is not valid JSON");
        }
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode body, String field, String fallback) {
        return body != null && body.hasNonNull(field) && !body.get(field).asText().isBlank()
                ? body.get(field).asText().trim() : fallback;
    }

    private static String upper(String v) {
        return v == null ? null : v.toUpperCase(Locale.ROOT);
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }
}
