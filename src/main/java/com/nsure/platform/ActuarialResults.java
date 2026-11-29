package com.nsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH08-007 / FR-126–135: approved actuarial and valuation results come back into Nsure through a controlled
 * interface, never typed into a report. A result set names the governed extract it was valued from, its valuation
 * date and basis, and its lines (product × measure × amount) with a declared control total; the total and the
 * extract are checked on submission, and the set counts only once a different person approves it. Nothing is posted
 * to the subledger automatically: Finance journals approved results under its own maker-checker.
 */
@Service
public class ActuarialResults {

    static final Set<String> RESULT_TYPES = Set.of("RESERVES", "IBNR", "UNEARNED_PREMIUM", "IFRS17_CSM",
            "IFRS17_RA", "IFRS17_BEL", "EXPERIENCE_STUDY");
    /**
     * RFP-IFRS: the event each result type posts its movements under; Finance's approved posting rule for that event
     * type decides the accounts. Experience studies are information only and never post.
     */
    static final Map<String, String> POSTING_EVENTS = Map.of("RESERVES", "ActuarialReservesMovement", "IBNR",
            "ActuarialIbnrMovement", "UNEARNED_PREMIUM", "ActuarialUnearnedPremiumMovement", "IFRS17_CSM",
            "ActuarialIfrs17CsmMovement", "IFRS17_RA", "ActuarialIfrs17RaMovement", "IFRS17_BEL",
            "ActuarialIfrs17BelMovement");

    /** Publishes the movements; the subledger posts them asynchronously through the outbox. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.nsure.integration.Outbox outbox;

    static final String SUBMITTED = "SUBMITTED";
    static final String APPROVED = "APPROVED";
    static final String REJECTED = "REJECTED";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public ActuarialResults(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        user("READ_REPORT");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select * from act_result_import order by id desc")) {
            out.add(view(row));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String ref) {
        user("READ_REPORT");
        return view(find(ref));
    }

    /**
     * {extractRef, resultType, valuationDate, basis, controlTotal, lines:[{product, measure, amount}]}: a result set
     * from the actuarial model, waiting for approval.
     */
    @Transactional
    public Map<String, Object> submit(JsonNode body) {
        AppUser user = user("MANAGE_METRIC");
        String extractRef = text(body, "extractRef", true);
        Integer extract = jdbc.queryForObject("select count(*) from rpt_extract_run where record_ref = ?", Integer.class,
                extractRef);
        if (extract == null || extract == 0) {
            throw new NotFoundException("Extract " + extractRef + " not found: results must name the extract they were"
                    + " valued from.");
        }
        String type = text(body, "resultType", true).toUpperCase(Locale.ROOT);
        if (!RESULT_TYPES.contains(type)) {
            throw new IllegalArgumentException("resultType must be one of " + String.join(", ", RESULT_TYPES) + ".");
        }
        LocalDate valuation;
        try {
            valuation = LocalDate.parse(text(body, "valuationDate", true));
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.nsure.common.exception.InvalidFieldException("valuationDate", "valuationDate must be yyyy-MM-dd.");
        }
        if (valuation.isAfter(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The valuation date cannot be in the future.");
        }
        String basis = text(body, "basis", true);
        if (basis.length() < 10 || basis.length() > 300) {
            throw new IllegalArgumentException("Describe the valuation basis and model version (10–300 characters).");
        }
        JsonNode lines = body.path("lines");
        if (!lines.isArray() || lines.isEmpty()) {
            throw new IllegalArgumentException("A result set needs at least one line {product, measure, amount}.");
        }
        BigDecimal total = BigDecimal.ZERO;
        List<Object[]> rows = new ArrayList<>();
        StringBuilder canonical = new StringBuilder(extractRef + "|" + type + "|" + valuation);
        for (JsonNode line : lines) {
            String product = line.path("product").asText("").trim();
            String measure = line.path("measure").asText("").trim().toUpperCase(Locale.ROOT);
            if (product.isEmpty() || measure.isEmpty() || !line.hasNonNull("amount")) {
                throw new IllegalArgumentException("Each line needs product, measure and amount.");
            }
            BigDecimal amount;
            try {
                amount = Money.of(new BigDecimal(line.get("amount").asText()));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Line amount '" + line.get("amount").asText() + "' is not a number.");
            }
            total = total.add(amount);
            rows.add(new Object[] {product, measure, amount});
            canonical.append('|').append(product).append(':').append(measure).append(':').append(amount.toPlainString());
        }
        total = Money.of(total);
        BigDecimal declared;
        try {
            declared = Money.of(new BigDecimal(text(body, "controlTotal", true)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("controlTotal is not a number.");
        }
        if (declared.compareTo(total) != 0) {
            throw new IllegalArgumentException("The lines total " + total.toPlainString() + " but the control total is "
                    + declared.toPlainString() + ": the file is incomplete or altered.");
        }
        String checksum = sha256(canonical.toString());
        Integer dup = jdbc.queryForObject("select count(*) from act_result_import where checksum = ? and status <> ?",
                Integer.class, checksum, REJECTED);
        if (dup != null && dup > 0) {
            throw new ConflictException("These results were already submitted.");
        }
        Integer count = jdbc.queryForObject("select count(*) from act_result_import", Integer.class);
        String ref = String.format("ACR-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into act_result_import (record_ref, extract_ref, result_type, valuation_date, basis, line_count,"
                        + " control_total, checksum, status, submitted_by, submitted_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, extractRef, type, valuation, basis, rows.size(), total, checksum, SUBMITTED, user.getUsername(),
                LocalDateTime.now());
        Long id = jdbc.queryForObject("select id from act_result_import where record_ref = ?", Long.class, ref);
        for (Object[] r : rows) {
            jdbc.update("insert into act_result_line (import_id, product, measure, amount) values (?, ?, ?, ?)", id, r[0],
                    r[1], r[2]);
        }
        audit.record(user.getUsername(), "Actuarial results submitted", "ActuarialResult", ref, type + " at " + valuation
                + " from " + extractRef + ": " + rows.size() + " line(s), total " + total.toPlainString());
        return view(find(ref));
    }

    /** {approve, note}: decided by someone other than the submitter. */
    @Transactional
    public Map<String, Object> decide(String ref, JsonNode body) {
        AppUser user = user("APPROVE_METRIC");
        Map<String, Object> row = find(ref);
        if (!SUBMITTED.equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(col(row, "status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(row, "submitted_by")))) {
            throw new NoAuthorizationException("You submitted " + ref + ", so someone else must approve it.");
        }
        String note = text(body, "note", true);
        boolean approve = body.path("approve").asBoolean(false);
        jdbc.update("update act_result_import set status = ?, decided_by = ?, decided_at = ?, decision_note = ? where"
                + " record_ref = ?", approve ? APPROVED : REJECTED, user.getUsername(), LocalDateTime.now(), note, ref);
        audit.record(user.getUsername(), approve ? "Actuarial results approved" : "Actuarial results rejected",
                "ActuarialResult", ref, note);
        return view(find(ref));
    }

    /**
     * {note}: turns an approved result set into journals (RFP-IFRS, EXT-ACT). Each line's movement since the result set
     * of the same type last posted (a line no longer reported moves to zero) is published as the result type's posting
     * event, and the subledger journals it with Finance's approved posting rule in force on the day — or raises a
     * financial exception when there is none. A set is posted once, by someone holding MANAGE_FINANCE who neither
     * submitted nor approved it.
     */
    @Transactional
    public Map<String, Object> post(String ref, JsonNode body) {
        AppUser user = user("MANAGE_FINANCE");
        Map<String, Object> row = find(ref);
        if (!APPROVED.equals(col(row, "status"))) {
            throw new ConflictException(ref + " is " + String.valueOf(col(row, "status")).toLowerCase(Locale.ROOT)
                    + "; only approved results are posted.");
        }
        if (col(row, "posted_at") != null) {
            throw new ConflictException(ref + " was already posted by " + col(row, "posted_by") + ".");
        }
        String type = String.valueOf(col(row, "result_type"));
        String eventType = POSTING_EVENTS.get(type);
        if (eventType == null) {
            throw new IllegalArgumentException(type + " results are information only and are not posted.");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(row, "submitted_by")))
                || user.getUsername().equalsIgnoreCase(String.valueOf(col(row, "decided_by")))) {
            throw new NoAuthorizationException("You submitted or approved " + ref + "; someone else in Finance posts it.");
        }
        String note = text(body, "note", false);
        Map<String, Object> previous = jdbc.queryForList("select * from act_result_import where result_type = ? and"
                + " status = ? and posted_at is not null and record_ref <> ? order by posted_at desc, id desc", type,
                APPROVED, ref).stream().findFirst().orElse(null);
        Map<String, BigDecimal> before = new LinkedHashMap<>();
        if (previous != null) {
            for (Map<String, Object> l : jdbc.queryForList("select product, measure, amount from act_result_line where"
                    + " import_id = ?", col(previous, "id"))) {
                before.merge(col(l, "product") + "|" + col(l, "measure"), (BigDecimal) col(l, "amount"),
                        BigDecimal::add);
            }
        }
        Map<String, BigDecimal> now = new LinkedHashMap<>();
        for (Map<String, Object> l : jdbc.queryForList("select product, measure, amount from act_result_line where"
                + " import_id = ? order by id", col(row, "id"))) {
            now.merge(col(l, "product") + "|" + col(l, "measure"), (BigDecimal) col(l, "amount"), BigDecimal::add);
        }
        java.util.Set<String> keys = new java.util.LinkedHashSet<>(now.keySet());
        keys.addAll(before.keySet());
        int events = 0;
        BigDecimal net = BigDecimal.ZERO;
        for (String key : keys) {
            BigDecimal movement = Money.of(now.getOrDefault(key, BigDecimal.ZERO)
                    .subtract(before.getOrDefault(key, BigDecimal.ZERO)));
            if (movement.signum() == 0) {
                continue;
            }
            String[] parts = key.split("\\|", 2);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("resultRef", ref);
            data.put("resultType", type);
            data.put("product", parts[0]);
            data.put("measure", parts[1]);
            data.put("amount", movement.toPlainString());
            data.put("valuationDate", String.valueOf(col(row, "valuation_date")));
            data.put("previousRef", previous == null ? null : col(previous, "record_ref"));
            outbox.publish(eventType, ref, data, user.getUsername());
            events++;
            net = net.add(movement);
        }
        jdbc.update("update act_result_import set posted_by = ?, posted_at = ?, posting_note = ?, posted_events = ?,"
                + " posted_from_ref = ? where record_ref = ?", user.getUsername(), LocalDateTime.now(), note, events,
                previous == null ? null : col(previous, "record_ref"), ref);
        audit.record(user.getUsername(), "Actuarial results posted", "ActuarialResult", ref, events + " movement(s)"
                + " under " + eventType + ", net " + Money.of(net).toPlainString()
                + (previous == null ? " (first posting of " + type + ")" : " since " + col(previous, "record_ref"))
                + (note == null ? "" : ": " + note));
        return view(find(ref));
    }

    private Map<String, Object> find(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from act_result_import where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Actuarial result set " + ref + " not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(row, "record_ref"));
        v.put("extractRef", col(row, "extract_ref"));
        v.put("resultType", col(row, "result_type"));
        v.put("valuationDate", String.valueOf(col(row, "valuation_date")));
        v.put("basis", col(row, "basis"));
        v.put("lineCount", col(row, "line_count"));
        v.put("controlTotal", col(row, "control_total"));
        v.put("checksum", col(row, "checksum"));
        v.put("status", col(row, "status"));
        v.put("submittedBy", col(row, "submitted_by"));
        v.put("decidedBy", col(row, "decided_by"));
        v.put("decisionNote", col(row, "decision_note"));
        v.put("postingEvent", POSTING_EVENTS.get(String.valueOf(col(row, "result_type"))));
        v.put("postedBy", col(row, "posted_by"));
        v.put("postedAt", col(row, "posted_at") == null ? null : String.valueOf(col(row, "posted_at")));
        v.put("postedEvents", col(row, "posted_events"));
        v.put("postedFromRef", col(row, "posted_from_ref"));
        v.put("journals", jdbc.query("select record_ref, event_type, amount, period_code, status from fin_journal where"
                + " source_ref = ? order by id", (rs, n) -> {
                    Map<String, Object> j = new LinkedHashMap<>();
                    j.put("ref", rs.getString(1));
                    j.put("eventType", rs.getString(2));
                    j.put("amount", rs.getBigDecimal(3));
                    j.put("period", rs.getString(4));
                    j.put("status", rs.getString(5));
                    return j;
                }, col(row, "record_ref")));
        v.put("exceptions", jdbc.queryForObject("select count(*) from fin_exception where source_ref = ? and"
                + " status = 'OPEN'", Integer.class, col(row, "record_ref")));
        Object id = col(row, "id");
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> l : jdbc.queryForList("select product, measure, amount from act_result_line where"
                + " import_id = ? order by id", id)) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("product", col(l, "product"));
            line.put("measure", col(l, "measure"));
            line.put("amount", col(l, "amount"));
            lines.add(line);
        }
        v.put("lines", lines);
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String text(JsonNode body, String field, boolean required) {
        String v = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if ((v == null || v.isEmpty()) && required) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
