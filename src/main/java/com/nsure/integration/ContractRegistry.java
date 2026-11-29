package com.nsure.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
 * The versioned mapping and contract registry for interface payloads (NS-SH12-006, spec §11).
 *
 * <ul>
 *   <li>A contract is a numbered version of one payload: its direction (INBOUND / OUTBOUND), the interface it travels
 *       on, its fields (dotted paths, type, required), a mapping from the partner's field names to Nsure's, and a
 *       sample payload. Versions are never edited: a change is the next version, proposed by one person and approved
 *       by another; the version it replaces is kept as SUPERSEDED.</li>
 *   <li>Backward compatibility is checked when a version is proposed: no field may be removed, no type may change,
 *       an optional field may not become required, and a new field must be optional. A breaking change is refused
 *       (it is published as a new contract code beside the old one, never in place). The sample must satisfy the
 *       new version.</li>
 *   <li>Payloads are validated against the ACTIVE version where they cross the boundary: census batches and generic
 *       batch manifests (BatchGateway), signed payment callbacks (PaymentCallbacks) and the outbound partner webhook
 *       and bordereau envelopes (SimulatedOutboundFeeds). Contract tests replay every sample and every live producer
 *       against the registry.</li>
 * </ul>
 */
@Service
public class ContractRegistry {

    public static final String DRAFT = "DRAFT";
    public static final String ACTIVE = "ACTIVE";
    public static final String SUPERSEDED = "SUPERSEDED";

    static final Set<String> TYPES = Set.of("string", "number", "integer", "boolean", "date", "object", "array");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;

    public ContractRegistry(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
    }

    /** One field of a contract: a dotted path, its type and whether it must be present. */
    public record Field(String path, String type, boolean required) {
    }

    // ── reading ───────────────────────────────────────────────────────────────────────────────────

    /** Every contract version, newest first within each contract. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        user("READ_INTEGRATION");
        return jdbc.queryForList("select * from int_contract order by contract_code, version_no desc").stream()
                .map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String code) {
        user("READ_INTEGRATION");
        List<Map<String, Object>> versions = jdbc.queryForList("select * from int_contract where contract_code = ?"
                + " order by version_no desc", code).stream().map(this::view).toList();
        if (versions.isEmpty()) {
            throw new NotFoundException("Contract " + code + " not found");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", code);
        out.put("active", versions.stream().filter(v -> ACTIVE.equals(v.get("status"))).findFirst().orElse(null));
        out.put("versions", versions);
        return out;
    }

    /** The ACTIVE version number of a contract, or null when it has none (no check is then applied). */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public Integer activeVersion(String code) {
        return jdbc.query("select version_no from int_contract where contract_code = ? and status = ?",
                rs -> rs.next() ? rs.getInt(1) : null, code, ACTIVE);
    }

    // ── validation where payloads cross the boundary ─────────────────────────────────────────────

    /** {version?, payload}: checks a payload against a version (the ACTIVE one by default) and maps it. */
    @Transactional(readOnly = true)
    public Map<String, Object> validate(String code, JsonNode body) {
        user("READ_INTEGRATION");
        Integer version = body != null && body.hasNonNull("version") ? body.get("version").asInt() : activeVersion(code);
        Map<String, Object> row = row(code, version);
        JsonNode payload = body == null ? null : body.get("payload");
        List<String> errors = errors(fields(row), payload);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contract", code);
        out.put("version", version);
        out.put("valid", errors.isEmpty());
        out.put("errors", errors);
        out.put("mapped", errors.isEmpty() ? map(row, payload) : null);
        return out;
    }

    /**
     * The problems of a payload against the ACTIVE version of {@code code}; empty when it conforms or the contract has
     * no active version.
     */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public List<String> check(String code, JsonNode payload) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from int_contract where contract_code = ? and"
                + " status = ?", code, ACTIVE);
        return rows.isEmpty() ? List.of() : errors(fields(rows.get(0)), payload);
    }

    /** Refuses (400 INVALID_REQUEST) a payload that does not conform to the ACTIVE version of {@code code}. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public void require(String code, JsonNode payload) {
        List<String> errors = check(code, payload);
        if (!errors.isEmpty()) {
            String first = errors.get(0);
            String field = first.contains(":") ? first.substring(0, first.indexOf(':')) : code;
            throw new InvalidFieldException(field, "The payload does not match contract " + code + " v"
                    + activeVersion(code) + ": " + String.join("; ", errors));
        }
    }

    // ── versions: propose with a compatibility check, approve by someone else ────────────────────

    /**
     * {direction?, interfaceCode?, description, fields:[{path, type, required}], mapping?:{external: internal},
     * sample}: proposes the next version. The first version of a new contract needs direction and interfaceCode.
     */
    @Transactional
    public Map<String, Object> propose(String code, JsonNode body) {
        AppUser user = user("MANAGE_INTEGRATION");
        if (code == null || !code.matches("[a-z][a-z0-9.-]{2,59}")) {
            throw new InvalidFieldException("code", "A contract code is lower case, e.g. census.batch.");
        }
        Map<String, Object> current = jdbc.queryForList("select * from int_contract where contract_code = ? and status"
                + " = ?", code, ACTIVE).stream().findFirst().orElse(null);
        Integer drafts = jdbc.queryForObject("select count(*) from int_contract where contract_code = ? and status = ?",
                Integer.class, code, DRAFT);
        if (drafts != null && drafts > 0) {
            throw new ConflictException("Contract " + code + " already has a version waiting for approval.");
        }
        String direction = current != null ? (String) col(current, "direction")
                : upper(text(body, "direction"));
        if (!Set.of("INBOUND", "OUTBOUND").contains(String.valueOf(direction))) {
            throw new InvalidFieldException("direction", "direction must be INBOUND or OUTBOUND.");
        }
        String interfaceCode = current != null ? (String) col(current, "interface_code")
                : upper(text(body, "interfaceCode"));
        Integer known = jdbc.queryForObject("select count(*) from int_interface where code = ?", Integer.class,
                interfaceCode);
        if (known == null || known == 0) {
            throw new InvalidFieldException("interfaceCode", "Interface " + interfaceCode + " is not in the catalogue.");
        }
        List<Field> fields = parseFields(body.path("fields"));
        JsonNode sample = body.get("sample");
        if (sample == null || !sample.isObject()) {
            throw new InvalidFieldException("sample", "Give a sample payload; it is the contract's test fixture.");
        }
        List<String> sampleErrors = errors(fields, sample);
        if (!sampleErrors.isEmpty()) {
            throw new IllegalArgumentException("The sample does not satisfy the proposed version: "
                    + String.join("; ", sampleErrors));
        }
        List<String> breaks = current == null ? List.of() : breaks(fields((Map<String, Object>) current), fields);
        if (!breaks.isEmpty()) {
            throw new IllegalArgumentException("Not backward compatible with v" + col(current, "version_no") + ": "
                    + String.join("; ", breaks) + ". Publish a breaking change as a new contract code.");
        }
        JsonNode mapping = body.path("mapping");
        if (!mapping.isMissingNode() && !mapping.isNull() && !mapping.isObject()) {
            throw new InvalidFieldException("mapping", "mapping is an object {partnerField: nsureField}.");
        }
        Integer last = jdbc.queryForObject("select max(version_no) from int_contract where contract_code = ?",
                Integer.class, code);
        int version = last == null ? 1 : last + 1;
        String description = text(body, "description");
        jdbc.update("insert into int_contract (contract_code, version_no, direction, interface_code, description,"
                + " schema_json, mapping_json, sample_json, status, compatibility, proposed_by, proposed_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", code, version, direction, interfaceCode,
                description == null ? (current == null ? code : col(current, "description")) : clip(description, 300),
                json(Map.of("fields", fields)), mapping.isObject() ? json(mapping) : current == null ? null
                        : col(current, "mapping_json"), json(sample), DRAFT,
                current == null ? "First version" : "Backward compatible with v" + col(current, "version_no"),
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Interface contract proposed", "Contract", code + " v" + version,
                fields.size() + " field(s), " + direction + " on " + interfaceCode);
        return view(row(code, version));
    }

    /** A different person approves a proposed version; it becomes ACTIVE and the earlier one SUPERSEDED. */
    @Transactional
    public Map<String, Object> approve(String code, int version) {
        AppUser user = user("MANAGE_INTEGRATION");
        Map<String, Object> row = row(code, version);
        if (!DRAFT.equals(col(row, "status"))) {
            throw new ConflictException(code + " v" + version + " is " + col(row, "status") + ", not waiting for"
                    + " approval.");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(row, "proposed_by")))) {
            throw new NoAuthorizationException("You proposed " + code + " v" + version + "; someone else approves it.");
        }
        jdbc.update("update int_contract set status = ? where contract_code = ? and status = ?", SUPERSEDED, code,
                ACTIVE);
        jdbc.update("update int_contract set status = ?, approved_by = ?, approved_at = ?, effective_from = ? where"
                + " contract_code = ? and version_no = ?", ACTIVE, user.getUsername(), LocalDateTime.now(),
                com.nsure.common.BusinessTime.today(), code, version);
        audit.record(user.getUsername(), "Interface contract approved", "Contract", code + " v" + version,
                "Proposed by " + col(row, "proposed_by"));
        return view(row(code, version));
    }

    // ── rules ─────────────────────────────────────────────────────────────────────────────────────

    /** What a new field list breaks for consumers of the old one (empty when backward compatible). */
    static List<String> breaks(List<Field> before, List<Field> after) {
        Map<String, Field> next = new LinkedHashMap<>();
        after.forEach(f -> next.put(f.path(), f));
        Map<String, Field> previous = new LinkedHashMap<>();
        before.forEach(f -> previous.put(f.path(), f));
        List<String> out = new ArrayList<>();
        for (Field old : before) {
            Field now = next.get(old.path());
            if (now == null) {
                out.add(old.path() + " removed");
            } else {
                if (!now.type().equals(old.type())) {
                    out.add(old.path() + " changes type " + old.type() + " → " + now.type());
                }
                if (now.required() && !old.required()) {
                    out.add(old.path() + " becomes required");
                }
            }
        }
        for (Field added : after) {
            if (!previous.containsKey(added.path()) && added.required()) {
                out.add(added.path() + " is new and required (a new field must be optional)");
            }
        }
        return out;
    }

    /** The problems of a payload against a field list: "path: problem". */
    static List<String> errors(List<Field> fields, JsonNode payload) {
        List<String> out = new ArrayList<>();
        if (payload == null || !payload.isObject()) {
            out.add("payload: must be a JSON object");
            return out;
        }
        for (Field f : fields) {
            JsonNode value = at(payload, f.path());
            if (value == null || value.isNull() || value.isMissingNode()
                    || (value.isTextual() && value.asText().isBlank())) {
                if (f.required()) {
                    out.add(f.path() + ": required");
                }
                continue;
            }
            if (!conforms(value, f.type())) {
                out.add(f.path() + ": must be " + f.type());
            }
        }
        return out;
    }

    private static boolean conforms(JsonNode value, String type) {
        return switch (type) {
            case "string" -> value.isValueNode();
            case "number" -> value.isNumber() || (value.isTextual() && value.asText().trim().matches("-?\\d+(\\.\\d+)?"));
            case "integer" -> value.isIntegralNumber() || (value.isTextual() && value.asText().trim().matches("-?\\d+"));
            case "boolean" -> value.isBoolean() || (value.isTextual() && value.asText().matches("(?i)true|false"));
            case "date" -> {
                try {
                    LocalDate.parse(value.asText().trim().substring(0, Math.min(10, value.asText().trim().length())));
                    yield true;
                } catch (RuntimeException e) {
                    yield false;
                }
            }
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            default -> false;
        };
    }

    private static JsonNode at(JsonNode node, String path) {
        JsonNode cur = node;
        for (String part : path.split("\\.")) {
            if (cur == null || !cur.isObject()) {
                return null;
            }
            cur = cur.get(part);
        }
        return cur;
    }

    /** The payload with the partner's field names mapped to Nsure's (top-level fields not named keep theirs). */
    private Map<String, Object> map(Map<String, Object> row, JsonNode payload) {
        Map<String, Object> out = new LinkedHashMap<>();
        JsonNode mapping = read((String) col(row, "mapping_json"));
        payload.fields().forEachRemaining(e -> {
            String target = mapping != null && mapping.hasNonNull(e.getKey()) ? mapping.get(e.getKey()).asText()
                    : e.getKey();
            out.put(target, mapper.convertValue(e.getValue(), Object.class));
        });
        return out;
    }

    private List<Field> fields(Map<String, Object> row) {
        JsonNode schema = read((String) col(row, "schema_json"));
        return schema == null ? List.of() : parseFields(schema.path("fields"));
    }

    static List<Field> parseFields(JsonNode node) {
        if (!node.isArray() || node.isEmpty()) {
            throw new InvalidFieldException("fields", "List the contract's fields [{path, type, required}].");
        }
        List<Field> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (JsonNode f : node) {
            String path = f.path("path").asText("").trim();
            String type = f.path("type").asText("").trim().toLowerCase(Locale.ROOT);
            if (!path.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")) {
                throw new InvalidFieldException("fields", "Field path '" + path + "' is not a dotted name.");
            }
            if (!TYPES.contains(type)) {
                throw new InvalidFieldException("fields", "Field " + path + " has type '" + type + "'; use one of "
                        + String.join(", ", new java.util.TreeSet<>(TYPES)) + ".");
            }
            if (!seen.add(path)) {
                throw new InvalidFieldException("fields", "Field " + path + " is listed twice.");
            }
            out.add(new Field(path, type, f.path("required").asBoolean(false)));
        }
        return out;
    }

    private Map<String, Object> row(String code, Integer version) {
        if (version == null) {
            throw new NotFoundException("Contract " + code + " has no active version");
        }
        return jdbc.queryForList("select * from int_contract where contract_code = ? and version_no = ?", code, version)
                .stream().findFirst().orElseThrow(() -> new NotFoundException("Contract " + code + " v" + version
                        + " not found"));
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("code", col(row, "contract_code"));
        v.put("version", col(row, "version_no"));
        v.put("direction", col(row, "direction"));
        v.put("interfaceCode", col(row, "interface_code"));
        v.put("description", col(row, "description"));
        v.put("status", col(row, "status"));
        v.put("fields", fields(row));
        v.put("mapping", read((String) col(row, "mapping_json")));
        v.put("sample", read((String) col(row, "sample_json")));
        v.put("compatibility", col(row, "compatibility"));
        v.put("proposedBy", col(row, "proposed_by"));
        v.put("approvedBy", col(row, "approved_by"));
        v.put("effectiveFrom", col(row, "effective_from") == null ? null : String.valueOf(col(row, "effective_from")));
        return v;
    }

    private JsonNode read(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not valid JSON");
        }
    }

    /** The stored sample of the ACTIVE version, for contract tests and the workspace. */
    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    public ObjectNode sample(String code) {
        Integer version = activeVersion(code);
        JsonNode sample = read((String) col(row(code, version), "sample_json"));
        return sample instanceof ObjectNode o ? o : mapper.createObjectNode();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode body, String field) {
        return body != null && body.hasNonNull(field) && !body.get(field).asText().isBlank()
                ? body.get(field).asText().trim() : null;
    }

    private static String upper(String v) {
        return v == null ? null : v.toUpperCase(Locale.ROOT);
    }

    private static String clip(String v, int max) {
        return v.length() <= max ? v : v.substring(0, max);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }
}
