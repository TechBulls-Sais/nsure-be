package com.nsure.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH03-002: discounts, fees and taxes on a premium, configured per product (and optionally plan) from a date,
 * proposed by one person and approved by another (rate-table permissions). Charges in force are applied by the
 * {@code premium-charges/1} formula after the risk premium, with every step and its rounding on the quote's trace.
 * The seeded charges (Whole of Life, Gold plan) are DEMO VALUES awaiting the insurer's pricing decision.
 */
@Service
public class PremiumCharges {

    static final Set<String> KINDS = Set.of("DISCOUNT", "FEE", "TAX");
    static final Set<String> METHODS = Set.of("PERCENT", "FIXED");
    public static final String FORMULA = "premium-charges/1";

    /** The premium after charges, the charges applied and the formula's steps; total == risk premium when none. */
    public record Applied(BigDecimal total, ArrayNode charges, CalculationFormulas.Result result) {

        public boolean any() {
            return !charges.isEmpty();
        }
    }

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public PremiumCharges(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    /** The approved charges in force for the product and plan on {@code day}, applied to {@code riskPremium}. */
    public Applied apply(String product, String plan, BigDecimal riskPremium, LocalDate day) {
        ArrayNode charges = CalculationFormulas.MAPPER.createArrayNode();
        for (Map<String, Object> c : jdbc.queryForList("select id, code, kind, method, charge_value from rating_charge"
                + " where product = ? and (plan is null or plan = ?) and status = 'APPROVED' and effective_from <= ?"
                + " and (effective_to is null or effective_to >= ?) order by id", product, plan == null ? "" : plan,
                day, day)) {
            charges.addObject().put("id", ((Number) c.get("id")).longValue()).put("code", String.valueOf(c.get("code")))
                    .put("kind", String.valueOf(c.get("kind"))).put("method", String.valueOf(c.get("method")))
                    .put("value", ((BigDecimal) c.get("charge_value")).stripTrailingZeros().toPlainString());
        }
        if (charges.isEmpty()) {
            return new Applied(riskPremium, charges, null);
        }
        CalculationFormulas.Result result = CalculationFormulas.run(FORMULA, inputs(riskPremium, charges));
        return new Applied(result.amount(), charges, result);
    }

    /** Replays the recorded charges on a risk premium (quote replay); the same charge values, not today's. */
    public static BigDecimal reapply(BigDecimal riskPremium, JsonNode recordedCharges) {
        if (recordedCharges == null || !recordedCharges.isArray() || recordedCharges.isEmpty()) {
            return riskPremium;
        }
        return CalculationFormulas.run(FORMULA, inputs(riskPremium, recordedCharges)).amount();
    }

    public static ObjectNode inputs(BigDecimal riskPremium, JsonNode charges) {
        ObjectNode in = CalculationFormulas.object();
        in.put("riskPremium", riskPremium.setScale(2, RoundingMode.HALF_UP).toPlainString());
        in.set("charges", charges.deepCopy());
        return in;
    }

    // ── configuration ────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("READ_RATE_TABLE");
        return jdbc.queryForList("select * from rating_charge order by product, plan, id desc").stream()
                .map(PremiumCharges::view).toList();
    }

    /** {code, label, product, plan?, kind, method, value, effectiveFrom?, note?}: proposed, not applied yet. */
    @Transactional
    public Map<String, Object> propose(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("CREATE_RATE_TABLE");
        String code = text(body, "code");
        if (code == null || !code.toUpperCase(Locale.ROOT).matches("[A-Z0-9_]{2,40}")) {
            throw new IllegalArgumentException("Give the charge a code of 2 to 40 letters, digits or underscores.");
        }
        String label = text(body, "label");
        if (label == null || label.length() > 150) {
            throw new IllegalArgumentException("Give the charge a label (up to 150 characters).");
        }
        String product = text(body, "product");
        Integer known = jdbc.queryForObject("select count(*) from ins_product where name = ?", Integer.class, product);
        if (product == null || known == null || known == 0) {
            throw new IllegalArgumentException("Unknown product " + product + ".");
        }
        String kind = upper(text(body, "kind"));
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("kind must be DISCOUNT, FEE or TAX.");
        }
        String method = upper(text(body, "method"));
        method = method == null ? "PERCENT" : method;
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("method must be PERCENT or FIXED.");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(text(body, "value")).setScale(4, RoundingMode.HALF_UP);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("value must be a number.");
        }
        if (value.signum() <= 0 || ("PERCENT".equals(method) && value.compareTo(BigDecimal.valueOf(100)) >= 0)) {
            throw new IllegalArgumentException("A charge is above zero, and a percentage below 100.");
        }
        LocalDate from;
        try {
            from = text(body, "effectiveFrom") == null ? com.nsure.common.BusinessTime.today()
                    : LocalDate.parse(text(body, "effectiveFrom"));
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("effectiveFrom must be a date like 2026-12-01.");
        }
        jdbc.update("insert into rating_charge (code, label, product, plan, kind, method, charge_value, effective_from,"
                + " status, note, proposed_by, proposed_at) values (?, ?, ?, ?, ?, ?, ?, ?, 'PROPOSED', ?, ?, ?)",
                code.toUpperCase(Locale.ROOT), label, product, text(body, "plan"), kind, method, value, from,
                text(body, "note"), user.getUsername(), LocalDateTime.now());
        Long id = jdbc.queryForObject("select max(id) from rating_charge", Long.class);
        return view(jdbc.queryForMap("select * from rating_charge where id = ?", id));
    }

    /** Someone other than the proposer approves; an earlier approved charge with the same code ends the day before. */
    @Transactional
    public Map<String, Object> approve(long id) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("PUBLISH_RATE_TABLE");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from rating_charge where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Charge " + id + " not found");
        }
        Map<String, Object> row = rows.get(0);
        if (!"PROPOSED".equals(row.get("status"))) {
            throw new ConflictException("Charge " + id + " is " + row.get("status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(row.get("proposed_by")))) {
            throw new NoAuthorizationException("You proposed this charge; someone else approves it.");
        }
        LocalDate from = ((java.sql.Date) row.get("effective_from")).toLocalDate();
        jdbc.update("update rating_charge set effective_to = ? where code = ? and product = ? and status = 'APPROVED'"
                + " and effective_to is null and id <> ?", from.minusDays(1), row.get("code"), row.get("product"), id);
        jdbc.update("update rating_charge set status = 'APPROVED', approved_by = ?, approved_at = ? where id = ?",
                user.getUsername(), LocalDateTime.now(), id);
        return view(jdbc.queryForMap("select * from rating_charge where id = ?", id));
    }

    private static Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("code", r.get("code"));
        m.put("label", r.get("label"));
        m.put("product", r.get("product"));
        m.put("plan", r.get("plan"));
        m.put("kind", r.get("kind"));
        m.put("method", r.get("method"));
        m.put("value", r.get("charge_value"));
        m.put("effectiveFrom", String.valueOf(r.get("effective_from")));
        m.put("effectiveTo", r.get("effective_to") == null ? null : String.valueOf(r.get("effective_to")));
        m.put("status", r.get("status"));
        m.put("note", r.get("note"));
        m.put("proposedBy", r.get("proposed_by"));
        m.put("approvedBy", r.get("approved_by"));
        return m;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }
}
