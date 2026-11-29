package com.nsure.deployment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * NS-REL-001: controlled feature configuration. A flag ({@code ops_feature_flag}) is on or off and, when on, may be
 * limited to named products and/or roles. The backend refuses a flagged action outside its scope ({@link #require}),
 * and {@code GET /me/features} tells the workspace and portal what to hide for the signed-in user. A change needs
 * MANAGE_CONFIG and a reason, is audit evidence and is part of the release manifest.
 *
 * <p>A portal customer holds no desk role, so a role limit applies to staff only: customers are governed by the
 * product limit.
 */
@Service
public class FeatureFlags {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public FeatureFlags(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    record Flag(String key, String description, boolean enabled, Set<String> products, Set<String> roles) {
    }

    private Flag flag(String key) {
        return jdbc.query("select * from ops_feature_flag where flag_key = ?", (rs, n) -> new Flag(
                rs.getString("flag_key"), rs.getString("description"), rs.getBoolean("enabled"),
                set(rs.getString("products")), set(rs.getString("roles"))), key).stream().findFirst().orElse(null);
    }

    private List<Flag> flags() {
        return jdbc.query("select * from ops_feature_flag order by flag_key", (rs, n) -> new Flag(
                rs.getString("flag_key"), rs.getString("description"), rs.getBoolean("enabled"),
                set(rs.getString("products")), set(rs.getString("roles"))));
    }

    /** Whether {@code user} may use the feature for {@code product} (null product: any). An unknown flag is on. */
    public boolean isOn(String key, String product, AppUser user) {
        Flag f = flag(key);
        if (f == null) {
            return true;
        }
        if (!f.enabled()) {
            return false;
        }
        if (product != null && !f.products().isEmpty() && f.products().stream()
                .noneMatch(p -> p.equalsIgnoreCase(product.trim()))) {
            return false;
        }
        return f.roles().isEmpty() || user.isPortalCustomer() || roleNames(user).stream()
                .anyMatch(r -> f.roles().stream().anyMatch(r::equalsIgnoreCase));
    }

    /** Refuses (403) a flagged action the signed-in user may not use for this product. */
    public void require(String key, String product) {
        AppUser user = security.authenticatedUser();
        if (!isOn(key, product, user)) {
            throw new NoAuthorizationException("This feature (" + key + ") is not available"
                    + (product == null || product.isBlank() ? "" : " for " + product) + " on this installation.");
        }
    }

    /** For the signed-in user: each flag's state and, when limited, the products it covers. */
    public Map<String, Object> mine() {
        AppUser user = security.authenticatedUser();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Flag f : flags()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("enabled", isOn(f.key(), null, user));
            v.put("products", f.products().isEmpty() ? null : List.copyOf(f.products()));
            out.put(f.key(), v);
        }
        return Map.of("flags", out);
    }

    /** Every flag with its scope and who changed it last. */
    public List<Map<String, Object>> list() {
        security.authenticatedUser().validateHasPermissionTo("READ_CONFIG");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select * from ops_feature_flag order by flag_key")) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("key", col(r, "flag_key"));
            v.put("description", col(r, "description"));
            v.put("enabled", col(r, "enabled"));
            v.put("products", set((String) col(r, "products")));
            v.put("roles", set((String) col(r, "roles")));
            v.put("version", col(r, "row_version"));
            v.put("updatedBy", col(r, "updated_by"));
            Object at = col(r, "updated_at");
            v.put("updatedAt", at instanceof Timestamp t ? t.toLocalDateTime() : at);
            out.add(v);
        }
        return out;
    }

    /** For the release manifest: each flag's configuration. */
    List<Map<String, Object>> manifest() {
        return flags().stream().map(f -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("key", f.key());
            v.put("enabled", f.enabled());
            v.put("products", String.join(",", f.products()));
            v.put("roles", String.join(",", f.roles()));
            return v;
        }).collect(Collectors.toList());
    }

    /** {enabled, products?: [..], roles?: [..], reason}: changes a flag (MANAGE_CONFIG). Products and roles must exist. */
    public Map<String, Object> update(String key, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_CONFIG");
        Flag current = flag(key);
        if (current == null) {
            throw new NotFoundException("No feature flag " + key);
        }
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        if (reason.length() < 10) {
            throw new InvalidFieldException("reason", "Say why the feature changes (at least 10 characters).");
        }
        boolean enabled = body.hasNonNull("enabled") ? body.get("enabled").asBoolean() : current.enabled();
        Set<String> products = body.has("products") ? list(body.get("products")) : current.products();
        Set<String> roles = body.has("roles") ? list(body.get("roles")) : current.roles();
        for (String p : products) {
            Integer n = jdbc.queryForObject("select count(*) from ins_product where name = ?", Integer.class, p);
            if (n == null || n == 0) {
                throw new InvalidFieldException("products", "No product named " + p + ".");
            }
        }
        for (String r : roles) {
            Integer n = jdbc.queryForObject("select count(*) from app_role where name = ?", Integer.class, r);
            if (n == null || n == 0) {
                throw new InvalidFieldException("roles", "No role named " + r + ".");
            }
        }
        jdbc.update("update ops_feature_flag set enabled = ?, products = ?, roles = ?, row_version = row_version + 1,"
                + " updated_by = ?, updated_at = ? where flag_key = ?", enabled,
                products.isEmpty() ? null : String.join(",", products), roles.isEmpty() ? null : String.join(",", roles),
                user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), key);
        audit.record(user.getUsername(), "Feature flag changed", "FeatureFlag", key, (enabled ? "on" : "off")
                + (products.isEmpty() ? "" : ", products " + products) + (roles.isEmpty() ? "" : ", roles " + roles)
                + ": " + reason);
        return list().stream().filter(v -> key.equals(v.get("key"))).findFirst().orElseThrow();
    }

    private static Set<String> list(JsonNode node) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) {
                    if (v.contains(",")) {
                        throw new InvalidFieldException("products", "Names may not contain commas.");
                    }
                    out.add(v);
                }
            });
        }
        return out;
    }

    private static Set<String> set(String csv) {
        return csv == null || csv.isBlank() ? Set.of() : Arrays.stream(csv.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private static List<String> roleNames(AppUser user) {
        if (user.getRoles() == null) {
            return List.of();
        }
        return user.getRoles().stream().filter(r -> !r.isDisabled()).map(r -> r.getName()).toList();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }
}
