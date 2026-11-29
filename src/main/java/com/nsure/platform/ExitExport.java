package com.nsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.deployment.InsurerDeploymentProperties;
import com.nsure.portfolio.DocumentFiles;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-NFR-009: the insurer exit export. One ZIP holds, for a scope (all business, or named products):
 * <ul>
 * <li><b>records</b> — customers, policies, beneficiaries, cover episodes, instalments, claims, schemes and members;</li>
 * <li><b>relationships</b> — policy↔customer, claim↔policy, policy↔intermediary, party relationships, scheme↔member
 * and the legacy/external identifier cross-reference;</li>
 * <li><b>documents</b> — every current document of record in scope (claim, policy, identity, case), decrypted, with an
 * index giving the hash recorded when it was filed and the hash of the exported bytes;</li>
 * <li><b>configuration</b> — products and versions, rate tables, templates, wordings, interfaces, feature flags,
 * operational controls, roles and their permissions (never passwords or secrets);</li>
 * <li><b>audit</b> — the audit evidence chain;</li>
 * <li>{@code manifest.json} — every file with its SHA-256 and size, and {@code reconciliation.json} — source counts and
 * money control totals against what was written (re-read from the files), and document hash checks.</li>
 * </ul>
 * Only EXPORT_INSURER_DATA (Super Admin) may take it, with a reason; each run is registered and is audit evidence.
 * The package is built in memory, which suits an installation of demo size; a full production exit runs the same
 * export per product scope.
 */
@Service
public class ExitExport {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final DocumentFiles files;
    private final InsurerDeploymentProperties insurer;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .configure(SerializationFeature.INDENT_OUTPUT, true);

    public ExitExport(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit, DocumentFiles files,
            InsurerDeploymentProperties insurer) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.files = files;
        this.insurer = insurer;
    }

    /** The package: its bytes, register reference, SHA-256 and the reconciliation summary. */
    public record Package(String ref, byte[] zip, String sha256, boolean reconciled, Map<String, Object> reconciliation) {
    }

    /** One file of the package: path, bytes, rows (for CSV). */
    private record Entry(String path, byte[] bytes, Integer rows) {
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> runs() {
        security.authenticatedUser().validateHasPermissionTo("EXPORT_INSURER_DATA");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select * from ops_exit_export order by id desc")) {
            Map<String, Object> v = new LinkedHashMap<>();
            r.forEach((k, value) -> v.put(camel(k), value instanceof Timestamp t ? t.toLocalDateTime() : value));
            out.add(v);
        }
        return out;
    }

    /** {reason, products?: [..], includeDocuments? (true), includeAudit? (true)}. */
    @Transactional
    public Package export(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("EXPORT_INSURER_DATA");
        String reason = body == null || !body.hasNonNull("reason") ? "" : body.get("reason").asText().trim();
        if (reason.length() < 10) {
            throw new InvalidFieldException("reason", "Say why the exit export is taken (at least 10 characters).");
        }
        if (reason.length() > 500) {
            throw new InvalidFieldException("reason", "Keep the reason to 500 characters.");
        }
        Set<String> products = new LinkedHashSet<>();
        body.path("products").forEach(p -> {
            if (!p.asText("").isBlank()) {
                products.add(p.asText().trim());
            }
        });
        boolean withDocuments = body.path("includeDocuments").asBoolean(true);
        boolean withAudit = body.path("includeAudit").asBoolean(true);
        boolean withGroup = products.isEmpty();

        // ── scope ─────────────────────────────────────────────────────────────────────────────────────
        List<Map<String, Object>> policies = filter(jdbc.queryForList("select * from ins_policy order by record_ref"),
                p -> products.isEmpty() || products.contains(String.valueOf(col(p, "product"))));
        Set<String> policyRefs = refs(policies, "record_ref");
        Set<Object> policyIds = new HashSet<>();
        policies.forEach(p -> policyIds.add(((Number) col(p, "id")).longValue()));
        Set<String> customerRefs = refs(policies, "customer_ref");
        List<Map<String, Object>> claims = filter(jdbc.queryForList("select * from ins_claim order by record_ref"),
                c -> policyRefs.contains(String.valueOf(col(c, "policy_ref")))
                        || (products.isEmpty() && col(c, "policy_ref") == null));
        Set<Object> claimIds = new HashSet<>();
        claims.forEach(c -> claimIds.add(((Number) col(c, "id")).longValue()));
        if (products.isEmpty()) {
            customerRefs.addAll(refs(jdbc.queryForList("select record_ref from ins_customer"), "record_ref"));
        }
        List<Map<String, Object>> customers = filter(jdbc.queryForList("select * from ins_customer order by record_ref"),
                c -> customerRefs.contains(String.valueOf(col(c, "record_ref"))));
        Set<Object> customerIds = new HashSet<>();
        customers.forEach(c -> customerIds.add(((Number) col(c, "id")).longValue()));

        List<Entry> entries = new ArrayList<>();
        Map<String, Object> reconciliation = new LinkedHashMap<>();
        List<Map<String, Object>> recordChecks = new ArrayList<>();
        // ── records ───────────────────────────────────────────────────────────────────────────────────
        csv(entries, recordChecks, "records/customers.csv", customers, null);
        csv(entries, recordChecks, "records/policies.csv", policies, "premium");
        csv(entries, recordChecks, "records/policy_beneficiaries.csv", filter(jdbc.queryForList(
                "select * from ins_policy_beneficiary order by id"), r -> policyIds.contains(num(col(r, "policy_id")))), null);
        csv(entries, recordChecks, "records/cover_episodes.csv", filter(jdbc.queryForList(
                "select * from pol_cover_episode order by id"), r -> policyRefs.contains(String.valueOf(col(r, "policy_ref")))), null);
        csv(entries, recordChecks, "records/instalments.csv", filter(jdbc.queryForList(
                "select * from bil_instalment order by id"), r -> policyRefs.contains(String.valueOf(col(r, "policy_ref")))),
                "billed_amount");
        csv(entries, recordChecks, "records/claims.csv", claims, "amount");
        if (withGroup) {
            csv(entries, recordChecks, "records/schemes.csv", jdbc.queryForList("select * from ins_scheme order by record_ref"),
                    null);
            csv(entries, recordChecks, "records/scheme_members.csv", jdbc.queryForList("select * from grp_member order by id"),
                    "accepted_cover");
        }
        // ── relationships ─────────────────────────────────────────────────────────────────────────────
        csv(entries, recordChecks, "relationships/policy_customer.csv", project(policies, "record_ref", "customer_ref",
                "product", "status"), null);
        csv(entries, recordChecks, "relationships/claim_policy.csv", project(claims, "record_ref", "policy_ref",
                "customer_ref", "status"), null);
        csv(entries, recordChecks, "relationships/policy_intermediary.csv", filter(jdbc.queryForList(
                "select * from dist_policy_assignment order by id"), r -> policyRefs.contains(String.valueOf(col(r, "policy_ref")))),
                null);
        csv(entries, recordChecks, "relationships/party_relationships.csv", filter(jdbc.queryForList(
                "select * from pty_relationship order by id"), r -> customerRefs.contains(String.valueOf(col(r, "party_ref")))),
                null);
        Set<String> inScope = new HashSet<>(policyRefs);
        inScope.addAll(customerRefs);
        inScope.addAll(refs(claims, "record_ref"));
        csv(entries, recordChecks, "relationships/external_ids.csv", filter(jdbc.queryForList(
                "select * from ref_external_id order by id"), r -> withGroup || inScope.contains(String.valueOf(col(r,
                "entity_ref")))), null);
        if (withGroup) {
            csv(entries, recordChecks, "relationships/scheme_members.csv", jdbc.queryForList("select s.record_ref as"
                    + " scheme_ref, m.id as member_id, m.member_key, m.member_status from grp_member m join ins_scheme s on"
                    + " s.id = m.scheme_id order by m.id"), null);
        }
        // ── configuration ─────────────────────────────────────────────────────────────────────────────
        for (String[] c : new String[][] {
                {"configuration/products.csv", "select * from ins_product order by id"},
                {"configuration/product_versions.csv", "select * from ins_product_version order by id"},
                {"configuration/rate_table_versions.csv", "select * from ins_rate_table_version order by id"},
                {"configuration/message_templates.csv", "select * from com_template order by id"},
                {"configuration/document_templates.csv", "select * from doc_template order by id"},
                {"configuration/wordings.csv", "select * from doc_wording order by id"},
                {"configuration/interfaces.csv", "select * from int_interface order by code"},
                {"configuration/feature_flags.csv", "select * from ops_feature_flag order by flag_key"},
                {"configuration/operational_controls.csv", "select * from operational_control order by control_key"},
                {"configuration/roles_permissions.csv", "select r.name as role_name, p.code as permission_code from"
                        + " app_role r join app_role_permission rp on rp.role_id = r.id join app_permission p on p.id ="
                        + " rp.permission_id order by r.name, p.code"},
                {"configuration/job_chain.csv", "select * from ops_job_chain order by chain_name, step_no"},
                {"configuration/alert_rules.csv", "select * from ops_alert_rule order by code"}}) {
            List<Map<String, Object>> rows;
            try {
                rows = jdbc.queryForList(c[1]);
            } catch (RuntimeException tableNotThere) {
                continue;
            }
            csv(entries, recordChecks, c[0], rows, null);
        }
        // ── audit ─────────────────────────────────────────────────────────────────────────────────────
        if (withAudit) {
            csv(entries, recordChecks, "audit/audit_evidence.csv", jdbc.queryForList(
                    "select * from audit_evidence order by sequence_no, id"), null);
        }
        // ── documents ─────────────────────────────────────────────────────────────────────────────────
        List<Map<String, Object>> documentIndex = new ArrayList<>();
        int documents = 0;
        int documentProblems = 0;
        if (withDocuments) {
            for (Object[] d : new Object[][] {
                    {"claim", "select d.*, c.record_ref as owner_ref from ins_claim_document d join ins_claim c on c.id ="
                            + " d.claim_id where coalesce(d.status, 'CURRENT') <> 'DISPOSED' order by d.id", claimIds, "claim_id"},
                    {"policy", "select d.*, p.record_ref as owner_ref from ins_policy_document d join ins_policy p on p.id ="
                            + " d.policy_id where coalesce(d.status, 'CURRENT') <> 'DISPOSED' order by d.id", policyIds, "policy_id"},
                    {"identity", "select d.*, d.customer_ref as owner_ref from pty_identity_document d where"
                            + " coalesce(d.status, 'CURRENT') <> 'DISPOSED' order by d.id", customerRefs, "customer_ref"},
                    {"case", "select d.*, d.case_ref as owner_ref from svc_case_document d order by d.id", null, null}}) {
                @SuppressWarnings("unchecked")
                Set<Object> owners = (Set<Object>) d[2];
                for (Map<String, Object> doc : jdbc.queryForList((String) d[1])) {
                    if (owners != null) {
                        Object key = col(doc, (String) d[3]);
                        Object probe = key instanceof Number n ? (Object) n.longValue() : String.valueOf(key);
                        if (!owners.contains(probe)) {
                            continue;
                        }
                    } else if (!products.isEmpty()) {
                        continue;
                    }
                    Map<String, Object> idx = new LinkedHashMap<>();
                    String name = String.valueOf(col(doc, "file_name")).replaceAll("[^A-Za-z0-9._-]", "_");
                    String path = "documents/" + d[0] + "/" + col(doc, "id") + "-" + name;
                    idx.put("kind", d[0]);
                    idx.put("documentId", col(doc, "id"));
                    idx.put("ownerRef", col(doc, "owner_ref"));
                    idx.put("documentType", col(doc, "document_type"));
                    idx.put("path", path);
                    idx.put("recordedSha256", col(doc, "sha256"));
                    try {
                        byte[] bytes = ((ByteArrayResource) files.read((String) col(doc, "storage_path"),
                                d[0] + " document " + col(doc, "id"))).getByteArray();
                        String hash = sha256(bytes);
                        idx.put("exportedSha256", hash);
                        boolean matches = col(doc, "sha256") == null || hash.equalsIgnoreCase(String.valueOf(col(doc, "sha256")));
                        idx.put("verified", matches);
                        if (!matches) {
                            documentProblems++;
                        }
                        entries.add(new Entry(path, bytes, null));
                        documents++;
                    } catch (RuntimeException missing) {
                        idx.put("exportedSha256", null);
                        idx.put("verified", false);
                        idx.put("problem", missing.getMessage());
                        documentProblems++;
                    }
                    documentIndex.add(idx);
                }
            }
            entries.add(new Entry("documents/index.json", bytes(documentIndex), documentIndex.size()));
        }
        // ── reconciliation and manifest ──────────────────────────────────────────────────────────────
        boolean recordsBalance = recordChecks.stream().allMatch(c -> Boolean.TRUE.equals(c.get("balanced")));
        reconciliation.put("scope", products.isEmpty() ? "ALL" : String.join(", ", products));
        reconciliation.put("records", recordChecks);
        reconciliation.put("documentsInScope", documentIndex.size());
        reconciliation.put("documentsExported", documents);
        reconciliation.put("documentsWithProblems", documentProblems);
        reconciliation.put("documentProblems", documentIndex.stream().filter(i -> !Boolean.TRUE.equals(i.get("verified")))
                .toList());
        boolean reconciled = recordsBalance && documentProblems == 0;
        reconciliation.put("reconciled", reconciled);
        entries.add(new Entry("reconciliation.json", bytes(reconciliation), null));

        Integer count = jdbc.queryForObject("select count(*) from ops_exit_export", Integer.class);
        String ref = String.format("EXIT-%05d", (count == null ? 0 : count) + 1);
        List<Map<String, Object>> manifestFiles = new ArrayList<>();
        long recordCount = 0;
        for (Entry e : entries) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("path", e.path());
            f.put("bytes", e.bytes().length);
            f.put("sha256", sha256(e.bytes()));
            if (e.rows() != null) {
                f.put("rows", e.rows());
                if (e.path().startsWith("records/")) {
                    recordCount += e.rows();
                }
            }
            manifestFiles.add(f);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("exportRef", ref);
        manifest.put("insurer", insurer.code());
        manifest.put("environment", insurer.environment());
        manifest.put("generatedAt", LocalDateTime.now().withNano(0).toString());
        manifest.put("generatedBy", user.getUsername());
        manifest.put("reason", reason);
        manifest.put("scope", reconciliation.get("scope"));
        manifest.put("reconciled", reconciled);
        manifest.put("hashAlgorithm", "SHA-256");
        manifest.put("files", manifestFiles);
        entries.add(new Entry("manifest.json", bytes(manifest), null));

        byte[] zip = zip(entries);
        String packageHash = sha256(zip);
        jdbc.update("insert into ops_exit_export (record_ref, scope, file_count, record_count, document_count, package_sha256,"
                + " reconciled, reason, run_by, run_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", ref,
                String.valueOf(reconciliation.get("scope")), entries.size(), recordCount, documents, packageHash, reconciled,
                reason, user.getUsername(), Timestamp.valueOf(LocalDateTime.now()));
        audit.record(user.getUsername(), "Insurer exit export taken", "ExitExport", ref, "scope " + reconciliation.get("scope")
                + ", " + entries.size() + " files, " + documents + " documents, package SHA-256 " + packageHash
                + (reconciled ? ", reconciled" : ", NOT reconciled") + ": " + reason);
        return new Package(ref, zip, packageHash, reconciled, reconciliation);
    }

    // ── CSV, written then read back for the reconciliation ───────────────────────────────────────────

    private void csv(List<Entry> entries, List<Map<String, Object>> checks, String path, List<Map<String, Object>> rows,
            String moneyColumn) {
        StringBuilder out = new StringBuilder();
        List<String> columns = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
        out.append(String.join(",", columns.stream().map(c -> cell(c.toLowerCase(Locale.ROOT))).toList())).append("\r\n");
        BigDecimal sourceTotal = BigDecimal.ZERO.setScale(2);
        for (Map<String, Object> row : rows) {
            List<String> cells = new ArrayList<>();
            for (String c : columns) {
                Object v = row.get(c);
                cells.add(cell(v instanceof Timestamp t ? t.toLocalDateTime().toString()
                        : v instanceof BigDecimal d ? d.toPlainString() : v == null ? "" : v.toString()));
            }
            out.append(String.join(",", cells)).append("\r\n");
            if (moneyColumn != null && col(row, moneyColumn) != null) {
                sourceTotal = sourceTotal.add(new BigDecimal(col(row, moneyColumn).toString()));
            }
        }
        byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
        entries.add(new Entry(path, bytes, rows.size()));
        // Read the written file back: its row count and money total must equal the source's.
        List<List<String>> parsed = parse(new String(bytes, StandardCharsets.UTF_8));
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("file", path);
        check.put("sourceRows", rows.size());
        check.put("exportedRows", Math.max(0, parsed.size() - 1));
        boolean balanced = rows.size() == Math.max(0, parsed.size() - 1);
        if (moneyColumn != null) {
            BigDecimal exported = BigDecimal.ZERO.setScale(2);
            int index = parsed.isEmpty() ? -1 : parsed.get(0).indexOf(moneyColumn);
            for (int i = 1; i < parsed.size() && index >= 0; i++) {
                String v = parsed.get(i).get(index);
                if (!v.isEmpty()) {
                    exported = exported.add(new BigDecimal(v));
                }
            }
            check.put("controlColumn", moneyColumn);
            check.put("sourceTotal", sourceTotal.setScale(2, RoundingMode.HALF_UP));
            check.put("exportedTotal", exported.setScale(2, RoundingMode.HALF_UP));
            balanced = balanced && sourceTotal.compareTo(exported) == 0;
        }
        check.put("balanced", balanced);
        checks.add(check);
    }

    private static String cell(String v) {
        return v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")
                ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    /** RFC 4180 reading of the file just written. */
    static List<List<String>> parse(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (ch == '"') {
                    quoted = false;
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
                i++;
            } else {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private byte[] bytes(Object value) {
        try {
            return json.writeValueAsBytes(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] zip(List<Entry> entries) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            for (Entry e : entries) {
                zip.putNextEntry(new ZipEntry(e.path()));
                zip.write(e.bytes());
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return buffer.toByteArray();
    }

    private static List<Map<String, Object>> filter(List<Map<String, Object>> rows, Predicate<Map<String, Object>> keep) {
        return rows.stream().filter(keep).toList();
    }

    private static List<Map<String, Object>> project(List<Map<String, Object>> rows, String... columns) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String c : columns) {
                m.put(c, col(r, c));
            }
            out.add(m);
        }
        return out;
    }

    private static Set<String> refs(List<Map<String, Object>> rows, String column) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            Object v = col(r, column);
            if (v != null) {
                out.add(v.toString());
            }
        }
        return out;
    }

    private static Object num(Object v) {
        return v instanceof Number n ? n.longValue() : v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String camel(String column) {
        String[] parts = column.toLowerCase(Locale.ROOT).split("_");
        StringBuilder key = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return key.toString();
    }
}
