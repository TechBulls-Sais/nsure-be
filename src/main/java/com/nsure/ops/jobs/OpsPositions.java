package com.nsure.ops.jobs;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * NS-OPS-001 / NS-NFR-007: the installation-wide operational position the job dashboard and the alert rules read —
 * transactions not yet posted (subledger deliveries outstanding, posting exceptions, GL batches not accepted, payment
 * outcomes unknown) and approvals waiting for a second person, by kind. Counts only: no customer data.
 */
final class OpsPositions {

    private OpsPositions() {
    }

    /** {label, sql returning count} of every kind of work waiting for an approver. */
    private static final List<String[]> APPROVALS = List.of(
            new String[] {"Access changes (maker-checker)", "select count(*) from command_source where status = 'AWAITING_APPROVAL'"},
            new String[] {"Claim decisions", "select count(*) from ins_claim where status = 'Recommended'"},
            new String[] {"Endorsements", "select count(*) from pol_endorsement where status = 'PENDING_APPROVAL'"},
            new String[] {"Underwriting referrals", "select count(*) from uw_case where status = 'REFERRED'"},
            new String[] {"Manual journals", "select count(*) from fin_manual_journal where status = 'PENDING'"},
            new String[] {"Product versions", "select count(*) from ins_product_version where approval_status = 'PENDING_APPROVAL'"},
            new String[] {"Message templates", "select count(*) from com_template where status = 'DRAFT'"},
            new String[] {"Scheme lifecycle requests", "select count(*) from grp_scheme_event where status = 'PENDING'"},
            new String[] {"Reinsurance treaties", "select count(*) from ri_treaty where status = 'DRAFT'"},
            new String[] {"Care Cash events", "select count(*) from cc_event where status = 'ASSESSED'"},
            new String[] {"Contractual benefits", "select count(*) from pol_benefit_event where status = 'DUE'"},
            new String[] {"Quarantined uploads", "select count(*) from doc_quarantine where status = 'PENDING'"},
            new String[] {"Migration batches to commit", "select count(*) from mig_batch where status = 'STAGED'"});

    static Map<String, Object> pendingApprovals(JdbcTemplate jdbc) {
        List<Map<String, Object>> kinds = new ArrayList<>();
        long total = 0;
        for (String[] kind : APPROVALS) {
            Long n = count(jdbc, kind[1]);
            if (n == null) {
                continue;
            }
            total += n;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", kind[0]);
            row.put("count", n);
            kinds.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("byKind", kinds);
        return out;
    }

    static Map<String, Object> unposted(JdbcTemplate jdbc) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subledgerOutstanding", count(jdbc, "select count(*) from int_event_delivery where handler_name ="
                + " 'finance.subledger' and status in ('PENDING', 'FAILED')"));
        out.put("subledgerOldest", one(jdbc, "select min(e.occurred_at) from int_event_delivery d join int_outbox_event e"
                + " on e.id = d.outbox_event_id where d.handler_name = 'finance.subledger' and d.status in ('PENDING',"
                + " 'FAILED')"));
        out.put("deadLettered", count(jdbc, "select count(*) from int_event_delivery where dead_lettered_at is not null"
                + " and status <> 'DELIVERED'"));
        out.put("postingExceptions", count(jdbc, "select count(*) from fin_exception where status = 'OPEN'"));
        out.put("postingExceptionAmount", one(jdbc, "select coalesce(sum(amount), 0) from fin_exception where status = 'OPEN'"));
        out.put("glBatchesNotAccepted", count(jdbc, "select count(*) from fin_gl_batch where status in ('PREPARED',"
                + " 'SUBMITTED', 'REJECTED')"));
        out.put("paymentsUnknown", paymentsUnknown(jdbc));
        return out;
    }

    /** Finance events older than {@code minutes} not posted, plus open posting exceptions. */
    static long unpostedOlderThan(JdbcTemplate jdbc, long minutes) {
        Long late = jdbc.queryForObject("select count(*) from int_event_delivery d join int_outbox_event e on"
                + " e.id = d.outbox_event_id where d.handler_name = 'finance.subledger' and d.status in ('PENDING',"
                + " 'FAILED') and e.occurred_at < ?", Long.class,
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(minutes)));
        Long exceptions = count(jdbc, "select count(*) from fin_exception where status = 'OPEN'");
        return (late == null ? 0 : late) + (exceptions == null ? 0 : exceptions);
    }

    static long paymentsUnknown(JdbcTemplate jdbc) {
        Long callbacks = count(jdbc, "select count(*) from int_inbound_message where status = 'UNKNOWN'");
        Long payouts = count(jdbc, "select count(*) from pay_instruction where status = 'UNKNOWN'");
        return (callbacks == null ? 0 : callbacks) + (payouts == null ? 0 : payouts);
    }

    private static Long count(JdbcTemplate jdbc, String sql) {
        try {
            return jdbc.queryForObject(sql, Long.class);
        } catch (RuntimeException tableNotThere) {
            return null;
        }
    }

    private static Object one(JdbcTemplate jdbc, String sql) {
        try {
            Object v = jdbc.queryForObject(sql, Object.class);
            if (v instanceof java.sql.Timestamp t) {
                return t.toLocalDateTime();
            }
            return v instanceof BigDecimal b ? b.setScale(2, java.math.RoundingMode.HALF_UP) : v;
        } catch (RuntimeException tableNotThere) {
            return null;
        }
    }
}
