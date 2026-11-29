package com.nsure.platform;

import com.nsure.security.service.PlatformSecurityContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-DAT-002: one view of the effective-dated data and a check that no two versions of the same thing overlap. Each
 * dataset states its pattern — the business-date period (effective from / to, inclusive or exclusive end, or "until
 * the next version") and the recorded-at column that is never used to decide what applied — and the check lists any
 * overlapping pairs. The writes themselves refuse overlaps (agreements, rate versions, commission rules, posting
 * rules, product versions, group categories and member cover); this check proves the stored data agrees.
 */
@Service
public class VersionedDataCheck {

    /** {@code to} null: each version runs until the next one starts (only the same start date can clash). */
    private record Dataset(String name, String table, List<String> keys, String from, String to, boolean toInclusive,
            String filter, String recordedAt, String label) {
    }

    private static final List<Dataset> DATASETS = List.of(
            new Dataset("Commission agreements", "dist_agreement", List.of("intermediary_id"), "effective_from",
                    "effective_to", true, "{t}.status in ('ACTIVE', 'SUPERSEDED')", "created_at", "record_ref"),
            new Dataset("Commission rules", "dist_commission_rule", List.of("product", "intermediary_type"),
                    "effective_from", null, false, "1 = 1", "created_at", "id"),
            new Dataset("Rate table versions", "ins_rate_table_version", List.of("rate_table_id"), "valid_from",
                    "valid_to", false, "{t}.status in ('PUBLISHED', 'SUPERSEDED')", "approved_at", "version_no"),
            new Dataset("Posting rules", "fin_posting_rule", List.of("event_type", "product"), "effective_from", null,
                    false, "{t}.approval_status = 'APPROVED'", "updated_at", "version"),
            new Dataset("Product terms versions", "ins_product_version", List.of("product_name"), "effective_from",
                    null, false, "{t}.approval_status = 'APPROVED'", "recorded_at", "version_no"),
            new Dataset("Group category versions", "grp_category_version", List.of("category_id"), "effective_from",
                    "effective_to", true, "1 = 1", "created_at", "id"),
            new Dataset("Member cover periods", "grp_member_cover", List.of("member_id"), "valid_from", "valid_to",
                    true, "{t}.superseded_by is null", "created_at", "id"));

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public VersionedDataCheck(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> check() {
        security.authenticatedUser().validateHasPermissionTo("READ_REPORT");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Dataset d : DATASETS) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dataset", d.name());
            m.put("table", d.table());
            m.put("effectiveFrom", d.from());
            m.put("effectiveTo", d.to() == null ? "until the next version starts"
                    : d.to() + (d.toInclusive() ? " (last day, inclusive)" : " (first day of the next, exclusive)"));
            m.put("recordedAt", d.recordedAt());
            m.put("versions", jdbc.queryForObject("select count(*) from " + d.table() + " t where "
                    + d.filter().replace("{t}", "t"), Long.class));
            List<String> overlaps = jdbc.query(overlapSql(d) + " limit 20", (rs, n) -> d.name() + ": "
                    + rs.getString(1) + " overlaps " + rs.getString(2) + " (" + rs.getString(3) + ")");
            m.put("overlaps", overlaps);
            m.put("ok", overlaps.isEmpty());
            out.add(m);
        }
        return out;
    }

    static String overlapSql(Dataset d) {
        StringBuilder on = new StringBuilder("a.id < b.id");
        for (String k : d.keys()) {
            on.append(" and (a.").append(k).append(" = b.").append(k).append(" or (a.").append(k)
                    .append(" is null and b.").append(k).append(" is null))");
        }
        String where = d.filter().replace("{t}", "a") + " and " + d.filter().replace("{t}", "b");
        String clash;
        if (d.to() == null) {
            clash = "a." + d.from() + " = b." + d.from();
        } else if (d.toInclusive()) {
            String max = "DATE '9999-12-31'";
            clash = "a." + d.from() + " <= coalesce(b." + d.to() + ", " + max + ") and b." + d.from()
                    + " <= coalesce(a." + d.to() + ", " + max + ") and (a." + d.to() + " is null or a." + d.to()
                    + " >= a." + d.from() + ") and (b." + d.to() + " is null or b." + d.to() + " >= b." + d.from() + ")";
        } else {
            String max = "DATE '9999-12-31'";
            clash = "a." + d.from() + " < coalesce(b." + d.to() + ", " + max + ") and b." + d.from() + " < coalesce(a."
                    + d.to() + ", " + max + ") and (a." + d.to() + " is null or a." + d.to() + " > a." + d.from()
                    + ") and (b." + d.to() + " is null or b." + d.to() + " > b." + d.from() + ")";
        }
        return "select a." + d.label() + ", b." + d.label() + ", " + d.keys().stream().map(k -> "a." + k)
                .reduce((x, y) -> x + ", " + y).orElse("a.id") + " from " + d.table() + " a join " + d.table() + " b on "
                + on + " where " + where + " and " + clash;
    }
}
