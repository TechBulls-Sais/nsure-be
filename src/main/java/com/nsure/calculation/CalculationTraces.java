package com.nsure.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH03-005: the immutable calculation trace of a booked amount — claim benefits, Care Cash benefits, premium
 * prorations, refunds and premium charges — with the formula id and version, the canonical inputs and their hash, every
 * step with its rounding, the result, the amount actually booked and the service version. Rows are written once and
 * never updated. A replay runs the same formula version on the stored inputs and must reproduce the recorded result.
 */
@Service
public class CalculationTraces {

    /** The calculation service's own version, stamped on every trace. */
    public static final String SERVICE_VERSION = "nsure-calc/2026.11";
    public static final Set<String> DOMAINS = Set.of("CLAIM", "CARE_CASH", "PRORATION", "REFUND", "PREMIUM", "BILLING");
    static final List<String> READERS = List.of("READ_RATE_TABLE", "READ_CLAIM", "READ_FINANCE", "READ_POLICY");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public CalculationTraces(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    /**
     * Runs {@code formulaKey} on {@code inputs} and keeps the trace, in the caller's transaction. {@code booked} is the
     * amount actually booked when it differs from the formula's result (a partial approval), else null.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Object> record(String domain, String sourceRef, String formulaKey, ObjectNode inputs,
            String booked, String actor) {
        CalculationFormulas.Formula formula = CalculationFormulas.formula(formulaKey);
        CalculationFormulas.Result result = formula.body().apply(inputs);
        String canonical = CalculationFormulas.canonical(inputs);
        String ref = nextRef();
        jdbc.update("insert into calc_trace (record_ref, domain, source_ref, formula_id, formula_version,"
                + " formula_fingerprint, input_hash, inputs_json, steps_json, result, booked, rounding, service_version,"
                + " created_by, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", ref, domain,
                cut(sourceRef, 40), formula.id(), formula.version(), formula.fingerprint(),
                CalculationFormulas.sha256(canonical), cut(canonical, 4000), cut(result.stepsJson().toString(), 4000),
                result.result(), booked, cut(result.rounding(), 200), SERVICE_VERSION, actor == null ? "system" : actor,
                LocalDateTime.now());
        return trace(ref);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String domain, String sourceRef) {
        reader();
        StringBuilder sql = new StringBuilder("select record_ref from calc_trace where 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (domain != null && !domain.isBlank()) {
            sql.append(" and domain = ?");
            args.add(domain.trim().toUpperCase(Locale.ROOT));
        }
        if (sourceRef != null && !sourceRef.isBlank()) {
            sql.append(" and (source_ref = ? or source_ref like ?)");
            args.add(sourceRef.trim());
            args.add(sourceRef.trim() + "/%");
        }
        sql.append(" order by id desc");
        return jdbc.queryForList(sql.toString(), String.class, args.toArray()).stream().limit(200).map(this::trace)
                .toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> view(String ref) {
        reader();
        return trace(ref);
    }

    /** Re-runs the trace's own formula version on its stored inputs: the result must match the one recorded. */
    @Transactional(readOnly = true)
    public Map<String, Object> replay(String ref) {
        reader();
        Map<String, Object> trace = trace(ref);
        String key = trace.get("formulaId") + "/" + trace.get("formulaVersion");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ref", trace.get("ref"));
        out.put("domain", trace.get("domain"));
        out.put("sourceRef", trace.get("sourceRef"));
        out.put("formula", key);
        out.put("recorded", trace.get("result"));
        out.put("booked", trace.get("booked"));
        if (!CalculationFormulas.supports(key)) {
            out.put("replayed", null);
            out.put("reproduced", false);
            out.put("note", "Formula " + key + " is no longer supported by this service version.");
            return out;
        }
        CalculationFormulas.Formula formula = CalculationFormulas.formula(key);
        JsonNode inputs = (JsonNode) trace.get("inputs");
        String hash = CalculationFormulas.sha256(CalculationFormulas.canonical(inputs));
        CalculationFormulas.Result result = formula.body().apply(inputs);
        boolean sameInputs = hash.equals(trace.get("inputHash"));
        boolean sameFormula = formula.fingerprint().equals(trace.get("formulaFingerprint"));
        boolean same = new java.math.BigDecimal(result.result()).compareTo(new java.math.BigDecimal(
                String.valueOf(trace.get("result")))) == 0;
        out.put("replayed", result.result());
        out.put("steps", result.steps());
        out.put("inputHashMatches", sameInputs);
        out.put("formulaFingerprintMatches", sameFormula);
        out.put("reproduced", same && sameInputs && sameFormula);
        out.put("note", same && sameInputs && sameFormula ? "Re-run under " + key + " on the stored inputs reproduces "
                + result.result() + "." : "The replay differs: investigate before relying on the booked amount.");
        return out;
    }

    private Map<String, Object> trace(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from calc_trace where record_ref = ?",
                ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Calculation trace " + ref + " not found");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", r.get("record_ref"));
        m.put("domain", r.get("domain"));
        m.put("sourceRef", r.get("source_ref"));
        m.put("formulaId", r.get("formula_id"));
        m.put("formulaVersion", r.get("formula_version"));
        m.put("formulaFingerprint", r.get("formula_fingerprint"));
        m.put("inputHash", r.get("input_hash"));
        m.put("inputs", read(String.valueOf(r.get("inputs_json"))));
        m.put("steps", read(String.valueOf(r.get("steps_json"))));
        m.put("result", r.get("result"));
        m.put("booked", r.get("booked"));
        m.put("rounding", r.get("rounding"));
        m.put("serviceVersion", r.get("service_version"));
        m.put("createdBy", r.get("created_by"));
        m.put("createdAt", String.valueOf(r.get("created_at")));
        return m;
    }

    private void reader() {
        AppUser user = security.authenticatedUser();
        for (String code : READERS) {
            if (user.hasPermissionTo(code)) {
                return;
            }
        }
        user.validateHasPermissionTo(READERS.get(0));
    }

    private String nextRef() {
        Integer n = jdbc.queryForObject("select count(*) from calc_trace", Integer.class);
        int next = (n == null ? 0 : n) + 1;
        String ref;
        do {
            ref = String.format("CTR-%06d", next++);
        } while (jdbc.queryForObject("select count(*) from calc_trace where record_ref = ?", Integer.class, ref) > 0);
        return ref;
    }

    private static JsonNode read(String json) {
        try {
            return CalculationFormulas.MAPPER.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return CalculationFormulas.MAPPER.createObjectNode();
        }
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
