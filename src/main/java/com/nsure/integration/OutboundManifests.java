package com.nsure.integration;

import com.nsure.common.exception.NotFoundException;
import com.nsure.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manifests for every outbound batch (NS-SH12-002): GL export batches, debit-order collection files, commission bank
 * files and governed data extracts each get a manifest — batch type, schema version, record count, control total and
 * SHA-256 over the canonical lines (reference and amount, in reference order). The first manifest of a batch is kept
 * in {@code int_batch_manifest}; every later reading recomputes it from the lines, so a batch whose lines changed
 * after it was produced shows as not verified. The lines are only read here: each module still owns its batch.
 */
@Service
public class OutboundManifests {

    /** One outbound batch type: the batch query (ref, count, total, produced) and the line query (ref, amount). */
    private record Kind(String type, String interfaceCode, String schema, String batches, String lines) {
    }

    private static final List<Kind> KINDS = List.of(
            new Kind("GL_EXPORT", "ERP_GL", "gl-export-1", "select record_ref, journal_count, debit_total, created_at"
                    + " from fin_gl_batch order by id desc", "select record_ref, amount from fin_journal where"
                    + " gl_batch_ref = ? order by record_ref"),
            new Kind("COLLECTION_FILE", "BANK_PAYMENTS", "debit-order-1", "select record_ref, instruction_count,"
                    + " total_amount, prepared_at from col_batch order by id desc", "select i.record_ref, i.amount from"
                    + " col_instruction i join col_batch b on b.id = i.batch_id where b.record_ref = ? order by"
                    + " i.record_ref"),
            new Kind("COMMISSION_BANK_FILE", "BANK_PAYMENTS", "commission-payment-1", "select record_ref,"
                    + " statement_count, total_amount, prepared_at from dist_payment_batch order by id desc",
                    "select record_ref, net_amount from dist_statement where batch_ref = ? order by record_ref"),
            new Kind("DATA_EXTRACT", "ACTUARIAL", null, "select record_ref, record_count, control_total, run_at"
                    + " from rpt_extract_run order by id desc", null));

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;

    public OutboundManifests(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    /** Every outbound batch's manifest, newest first per type; the first reading of a batch is kept. */
    @Transactional
    public List<Map<String, Object>> list(String type) {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Kind kind : KINDS) {
            if (type != null && !type.isBlank() && !kind.type().equalsIgnoreCase(type.trim())) {
                continue;
            }
            for (Map<String, Object> b : jdbc.queryForList(kind.batches() + " limit 200")) {
                out.add(manifest(kind, b));
            }
        }
        return out;
    }

    /** One batch's manifest by type and reference. */
    @Transactional
    public Map<String, Object> get(String type, String ref) {
        security.authenticatedUser().validateHasPermissionTo("READ_INTEGRATION");
        Kind kind = KINDS.stream().filter(k -> k.type().equalsIgnoreCase(type)).findFirst()
                .orElseThrow(() -> new NotFoundException("Outbound batch type " + type + " not found"));
        String where = kind.batches().replace(" order by id desc", " where record_ref = ?");
        Map<String, Object> b = jdbc.queryForList(where, ref).stream().findFirst()
                .orElseThrow(() -> new NotFoundException(type + " batch " + ref + " not found"));
        return manifest(kind, b);
    }

    private Map<String, Object> manifest(Kind kind, Map<String, Object> b) {
        List<Object> cols = new ArrayList<>(b.values());
        String ref = String.valueOf(cols.get(0));
        int count;
        BigDecimal total;
        String checksum;
        String schema = kind.schema();
        if (kind.lines() == null) {
            // An extract run carries its own checksum over its rows and its schema version.
            count = ((Number) cols.get(1)).intValue();
            total = (BigDecimal) cols.get(2);
            checksum = jdbc.queryForObject("select checksum from rpt_extract_run where record_ref = ?", String.class, ref);
            schema = jdbc.queryForObject("select schema_version from rpt_extract_run where record_ref = ?", String.class,
                    ref);
        } else {
            StringBuilder canonical = new StringBuilder(kind.type()).append('|').append(ref);
            List<Map<String, Object>> lines = jdbc.queryForList(kind.lines(), ref);
            BigDecimal sum = BigDecimal.ZERO;
            for (Map<String, Object> line : lines) {
                List<Object> l = new ArrayList<>(line.values());
                BigDecimal amount = l.get(1) == null ? BigDecimal.ZERO : (BigDecimal) l.get(1);
                sum = sum.add(amount);
                canonical.append('\n').append(l.get(0)).append(',').append(amount.setScale(2, RoundingMode.HALF_UP)
                        .toPlainString());
            }
            count = lines.size();
            total = sum.setScale(2, RoundingMode.HALF_UP);
            checksum = sha256(canonical.toString());
        }
        Map<String, Object> recorded = jdbc.queryForList("select * from int_batch_manifest where batch_type = ? and"
                + " batch_ref = ?", kind.type(), ref).stream().findFirst().orElse(null);
        if (recorded == null) {
            jdbc.update("insert into int_batch_manifest (batch_type, batch_ref, interface_code, schema_version,"
                    + " record_count, control_total, checksum, recorded_at) values (?, ?, ?, ?, ?, ?, ?, ?)",
                    kind.type(), ref, kind.interfaceCode(), schema, count, total, checksum, LocalDateTime.now());
        }
        String first = recorded == null ? checksum : String.valueOf(col(recorded, "checksum"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("batchType", kind.type());
        m.put("batchRef", ref);
        m.put("interfaceCode", kind.interfaceCode());
        m.put("schemaVersion", schema);
        m.put("recordCount", count);
        m.put("declaredCount", cols.get(1));
        m.put("controlTotal", total);
        m.put("declaredTotal", cols.get(2));
        m.put("checksum", checksum);
        m.put("producedAt", cols.get(3));
        // Verified: the lines still give the checksum first recorded, and the batch header agrees with its lines.
        boolean headerAgrees = ((Number) cols.get(1)).intValue() == count && cols.get(2) instanceof BigDecimal d
                && d.setScale(2, RoundingMode.HALF_UP).compareTo(total) == 0;
        m.put("verified", first.equals(checksum) && headerAgrees);
        m.put("firstRecordedChecksum", first);
        return m;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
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
