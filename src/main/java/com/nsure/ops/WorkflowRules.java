package com.nsure.ops;

import com.nsure.security.domain.AppUser;
import com.nsure.security.domain.PermissionCatalog;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH10-001: what a workflow definition says is enforced, not only stored.
 *
 * <ul>
 *   <li><b>Entry rule</b> ({@code entry_rule}): machine-checked conditions on the work item, e.g.
 *       {@code channel in PORTAL,PHONE,EMAIL,WALK_IN; category != FRAUD}. A service case that fails them is not
 *       opened (422); queue work from other modules that fails them is routed to a supervisor (ASSIGN_WORK) to triage
 *       instead of the team. The human description stays in {@code entry_criteria}.</li>
 *   <li><b>Roles</b>: when set, only holders of one of these permission codes see, take, are assigned or act on the
 *       workflow's items, on top of the module's own permission.</li>
 *   <li><b>Authority limit</b>: an item whose amount is above it goes only to holders of an escalation code
 *       ({@code escalation_roles}, by default ASSIGN_WORK), and the module action is refused for anyone else.</li>
 *   <li><b>Required evidence</b> ({@code evidence_types}): the document types that must be on file before the work is
 *       completed (a service case is not resolved without them). The description stays in
 *       {@code required_evidence}.</li>
 * </ul>
 */
@Service
public class WorkflowRules {

    /** Who triages work outside a definition's entry rule, and acts above its authority limit by default. */
    public static final String SUPERVISOR = "ASSIGN_WORK";

    private static final Pattern CLAUSE = Pattern.compile(
            "^\\s*([A-Za-z][A-Za-z0-9_]*)\\s*(not in|in|!=|<=|>=|=|<|>)\\s*(.+?)\\s*$", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbc;

    public WorkflowRules(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A definition's enforceable parts. Empty lists mean "no restriction". */
    public record Rule(String code, Integer version, String entryRule, List<String> roles, BigDecimal authorityLimit,
            List<String> escalationRoles, List<String> evidenceTypes) {

        static Rule none(String code) {
            return new Rule(code, null, null, List.of(), null, List.of(SUPERVISOR), List.of());
        }

        /** Above the authority limit (an item without an amount never is). */
        public boolean overLimit(BigDecimal amount) {
            return authorityLimit != null && amount != null && amount.compareTo(authorityLimit) > 0;
        }
    }

    /** The rule of one definition (no restriction when the definition does not exist). */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public Rule rule(String code) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from wf_definition where code = ?", code);
        return rows.isEmpty() ? Rule.none(code) : of(rows.get(0));
    }

    /** A rule from a wf_definition row (any column-name case). */
    public static Rule of(Map<String, Object> row) {
        Object limit = col(row, "authority_limit", "authorityLimit");
        Object version = col(row, "version_no", "versionNo");
        List<String> escalation = codes((String) col(row, "escalation_roles", "escalationRoles"));
        return new Rule(String.valueOf(col(row, "code", "code")), version instanceof Number n ? n.intValue() : null,
                blank((String) col(row, "entry_rule", "entryRule")), codes((String) col(row, "roles", "roles")),
                limit instanceof BigDecimal b ? b : limit instanceof Number n ? new BigDecimal(n.toString()) : null,
                escalation.isEmpty() ? List.of(SUPERVISOR) : escalation,
                codes((String) col(row, "evidence_types", "evidenceTypes")));
    }

    // ── entry rule ────────────────────────────────────────────────────────────────────────────────

    /** Checks a rule's syntax; returns the problem, or null when it parses. */
    public static String syntaxProblem(String entryRule) {
        if (entryRule == null || entryRule.isBlank()) {
            return null;
        }
        for (String clause : entryRule.split(";")) {
            if (clause.isBlank()) {
                continue;
            }
            if (!CLAUSE.matcher(clause).matches()) {
                return "'" + clause.trim() + "' is not a condition (field op value; ops =, !=, <, <=, >, >=, in, not in)";
            }
        }
        return null;
    }

    /** The clauses an item fails ("channel in PORTAL,PHONE (was FAX)"); empty when it meets the rule. */
    public static List<String> entryFailures(String entryRule, Map<String, Object> item) {
        List<String> out = new ArrayList<>();
        if (entryRule == null || entryRule.isBlank()) {
            return out;
        }
        for (String clause : entryRule.split(";")) {
            if (clause.isBlank()) {
                continue;
            }
            Matcher m = CLAUSE.matcher(clause);
            if (!m.matches()) {
                out.add(clause.trim() + " (not a condition)");
                continue;
            }
            String field = m.group(1);
            String op = m.group(2).toLowerCase(Locale.ROOT);
            String expected = m.group(3).trim();
            Object actual = value(item, field);
            if (!holds(actual, op, expected)) {
                out.add(field + " " + op + " " + expected + " (was " + (actual == null ? "empty" : actual) + ")");
            }
        }
        return out;
    }

    private static boolean holds(Object actual, String op, String expected) {
        String a = actual == null ? "" : String.valueOf(actual).trim();
        switch (op) {
            case "in", "not in" -> {
                boolean found = false;
                for (String v : expected.split(",")) {
                    if (v.trim().equalsIgnoreCase(a)) {
                        found = true;
                    }
                }
                return "in".equals(op) == found;
            }
            case "=" -> {
                return a.equalsIgnoreCase(expected);
            }
            case "!=" -> {
                return !a.equalsIgnoreCase(expected);
            }
            default -> {
                BigDecimal left;
                BigDecimal right;
                try {
                    left = new BigDecimal(a);
                    right = new BigDecimal(expected);
                } catch (NumberFormatException e) {
                    return false;
                }
                int c = left.compareTo(right);
                return switch (op) {
                    case "<" -> c < 0;
                    case "<=" -> c <= 0;
                    case ">" -> c > 0;
                    default -> c >= 0;
                };
            }
        }
    }

    // ── roles and authority ───────────────────────────────────────────────────────────────────────

    /**
     * Why {@code user} may not work an item of this definition with this amount (and entry outcome), or null when
     * they may. The module's own permission is checked separately.
     */
    public static String refusal(Rule rule, AppUser user, BigDecimal amount, boolean entryMet) {
        if (!rule.roles().isEmpty() && rule.roles().stream().noneMatch(code -> holds(user, code))) {
            return "Workflow " + rule.code() + " is worked by holders of " + String.join(" or ", rule.roles()) + ".";
        }
        if (rule.overLimit(amount) && rule.escalationRoles().stream().noneMatch(code -> holds(user, code))) {
            return "The amount " + amount.toPlainString() + " is above the " + rule.code() + " authority limit "
                    + rule.authorityLimit().toPlainString() + ": it needs " + String.join(" or ", rule.escalationRoles())
                    + ".";
        }
        if (!entryMet && !holds(user, SUPERVISOR)) {
            return "This item does not meet the " + rule.code() + " entry criteria, so a supervisor (" + SUPERVISOR
                    + ") triages it.";
        }
        return null;
    }

    private static boolean holds(AppUser user, String code) {
        return PermissionCatalog.isKnown(code) && user.hasPermissionTo(code);
    }

    // ── evidence ──────────────────────────────────────────────────────────────────────────────────

    /** The required evidence types not among those present (case-insensitive). */
    public static List<String> missingEvidence(Rule rule, Collection<String> present) {
        Set<String> have = new java.util.HashSet<>();
        present.forEach(p -> have.add(p == null ? "" : p.trim().toUpperCase(Locale.ROOT)));
        return rule.evidenceTypes().stream().filter(t -> !have.contains(t.toUpperCase(Locale.ROOT))).toList();
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    static List<String> codes(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String c : csv.split(",")) {
            if (!c.isBlank()) {
                out.add(c.trim());
            }
        }
        return out;
    }

    private static Object value(Map<String, Object> item, String field) {
        for (Map.Entry<String, Object> e : item.entrySet()) {
            if (e.getKey().equalsIgnoreCase(field) || e.getKey().replace("_", "").equalsIgnoreCase(field)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static Object col(Map<String, Object> row, String snake, String camel) {
        for (String k : List.of(snake, camel, snake.toUpperCase(Locale.ROOT))) {
            if (row.containsKey(k)) {
                return row.get(k);
            }
        }
        return null;
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
