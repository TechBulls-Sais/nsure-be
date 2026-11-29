package com.nsure.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.InvalidFieldException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.CoverEpisodes;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsuranceClaim;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PortfolioService;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-DAT-001 / NS-MIG-001: the external identifier cross-reference and staged legacy data loads.
 *
 * <p>Cross-reference: a source system's identifier for a customer, policy or other record maps to exactly one Nsure
 * reference ({@code ref_external_id}, unique per system, entity type and id), so a legacy number is looked up, never
 * re-keyed, and a Nsure number is never reused for another record.
 *
 * <p>Migration: a batch of legacy rows is staged and validated row by row (staging is the rehearsal: it reports how
 * many rows would load and how many are already mapped from an earlier run, and changes nothing live). A different
 * person commits it; the commit loads each valid row through the same service a user would (so every rule applies),
 * records the cross-reference, skips rows already mapped (a re-run loads nothing twice) and returns the
 * reconciliation: source rows = loaded + skipped + rejected.
 */
@Service
public class MigrationService {

    static final Set<String> ENTITY_TYPES = Set.of("CUSTOMER", "POLICY", "CLAIM", "INTERMEDIARY", "SCHEME", "MEMBER",
            "POLICY_BALANCE", "PREMIUM_SCHEDULE", "COVER_HISTORY", "BENEFIT_COUNTER");
    static final Set<String> LOADABLE = Set.of("CUSTOMER", "POLICY", "CLAIM", "SCHEME", "MEMBER", "POLICY_BALANCE",
            "PREMIUM_SCHEDULE", "COVER_HISTORY", "BENEFIT_COUNTER");
    /**
     * NS-MIG-001: the money field each batch type is reconciled on. The extract declares {control: {rowCount, total}};
     * the declared total must equal the sum over every row of the extract, and after the commit the total loaded must
     * equal the sum of the rows loaded (rows loaded + already present + rejected = the extract).
     */
    static final Map<String, String> CONTROL_FIELD = Map.of("POLICY", "premium", "CLAIM", "amount", "POLICY_BALANCE",
            "arrearsAmount+suspenseAmount", "PREMIUM_SCHEDULE", "amount", "MEMBER", "coverAmount", "BENEFIT_COUNTER",
            "usedAmount");
    private static final Set<String> INSTALMENT_STATUSES = Set.of("DUE", "PAID", "WAIVED");
    private static final Pattern LIFE_KEY = Pattern.compile("PRINCIPAL|LIFE-[0-9]{1,18}");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);
    private static final Set<String> POLICY_STATUSES = Set.of("Active", "Lapsed", "Cancelled", "Expired",
            "Pending Payment", "Grace", "Terminated");
    private static final Set<String> CLAIM_STATUSES = Set.of("Closed", "Notified", "Paid", "Approved", "Rejected",
            "Under Review");
    private static final Pattern SYSTEM = Pattern.compile("[A-Z0-9_-]{2,40}");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int MAX_ROWS = 5000;

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final PortfolioService portfolio;
    private final ObjectMapper mapper;
    private final EntityManager em;
    private final ReferenceNumbers references;
    private final CoverEpisodes episodes;
    private final com.nsure.group.GroupSchemeService schemes;
    private final com.nsure.group.MigratedMembers members;
    private final String currency;

    public MigrationService(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            PortfolioService portfolio, ObjectMapper mapper, EntityManager em, ReferenceNumbers references,
            CoverEpisodes episodes, com.nsure.group.GroupSchemeService schemes, com.nsure.group.MigratedMembers members,
            @org.springframework.beans.factory.annotation.Value("${nsure.insurer.currency:BWP}") String currency) {
        this.schemes = schemes;
        this.members = members;
        this.currency = currency;
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.portfolio = portfolio;
        this.mapper = mapper;
        this.em = em;
        this.references = references;
        this.episodes = episodes;
    }

    // ── external identifiers ──────────────────────────────────────────────────────────────────────

    /** By {system, externalId[, entityType]} (what does this legacy id map to) or by {entityRef} (all its ids). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> externalIds(String system, String externalId, String entityType, String entityRef) {
        user("MIGRATE_DATA", "READ_CUSTOMER");
        if (entityRef != null && !entityRef.isBlank()) {
            return rows(jdbc.queryForList("select * from ref_external_id where entity_ref = ? order by id",
                    entityRef.trim().toUpperCase(Locale.ROOT)));
        }
        if (system == null || externalId == null) {
            throw new IllegalArgumentException("Look up by system and externalId, or by entityRef.");
        }
        return rows(entityType == null || entityType.isBlank()
                ? jdbc.queryForList("select * from ref_external_id where source_system = ? and external_id = ?",
                        system.trim().toUpperCase(Locale.ROOT), externalId.trim())
                : jdbc.queryForList("select * from ref_external_id where source_system = ? and external_id = ? and"
                        + " entity_type = ?", system.trim().toUpperCase(Locale.ROOT), externalId.trim(),
                        entityType.trim().toUpperCase(Locale.ROOT)));
    }

    /** {system, entityType, externalId, entityRef}: maps one identifier by hand (e.g. a reinsurer's policy number). */
    @Transactional
    public Map<String, Object> mapExternalId(JsonNode body) {
        AppUser user = user("MIGRATE_DATA");
        String system = system(required(body, "system"));
        String type = entityType(required(body, "entityType"));
        String externalId = required(body, "externalId");
        String entityRef = required(body, "entityRef").toUpperCase(Locale.ROOT);
        requireEntity(type, entityRef);
        record(system, type, externalId, entityRef, "MANUAL", user.getUsername());
        audit.record(user.getUsername(), "External identifier mapped", "ExternalId", entityRef,
                system + " " + type + " " + externalId);
        return externalIds(system, externalId, type, null).get(0);
    }

    private void record(String system, String type, String externalId, String entityRef, String origin, String actor) {
        try {
            jdbc.update("insert into ref_external_id (source_system, entity_type, external_id, entity_ref, origin,"
                    + " recorded_by, recorded_at) values (?, ?, ?, ?, ?, ?, ?)", system, type, externalId, entityRef,
                    origin, actor, LocalDateTime.now());
        } catch (DuplicateKeyException taken) {
            String existing = jdbc.queryForObject("select entity_ref from ref_external_id where source_system = ? and"
                    + " entity_type = ? and external_id = ?", String.class, system, type, externalId);
            throw new ConflictException(system + " " + type.toLowerCase(Locale.ROOT) + " " + externalId
                    + " is already mapped to " + existing + ".");
        }
    }

    private String mapped(String system, String type, String externalId) {
        List<String> refs = jdbc.queryForList("select entity_ref from ref_external_id where source_system = ? and"
                + " entity_type = ? and external_id = ?", String.class, system, type, externalId);
        return refs.isEmpty() ? null : refs.get(0);
    }

    // ── migration batches ─────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> batches() {
        user("MIGRATE_DATA");
        return jdbc.queryForList("select * from mig_batch order by id desc").stream().map(MigrationService::batchView)
                .toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> batch(String ref) {
        user("MIGRATE_DATA");
        Map<String, Object> b = find(ref);
        Map<String, Object> v = batchView(b);
        v.put("rows", rows(jdbc.queryForList("select line_no, legacy_id, status, error, target_ref, amount, loaded_amount"
                + " from mig_row where batch_id = ? order by line_no", col(b, "id"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> rec = (Map<String, Object>) v.get("reconciliation");
        Map<String, Object> totals = controlTotals(b);
        rec.put("controlTotals", totals);
        if (rec.get("balanced") != null && totals.get("balanced") != null) {
            rec.put("balanced", Boolean.TRUE.equals(rec.get("balanced")) && Boolean.TRUE.equals(totals.get("balanced")));
        }
        return v;
    }

    /**
     * {entityType, sourceSystem, externalBatchId, rows:[…]}: stages and validates a batch without changing anything
     * live. CUSTOMER rows: {legacyId, name, email, phone, dateOfBirth?, poiType?, poiNumber?, partyKind?}. POLICY rows:
     * {legacyId, customerRef|customerLegacyId, product, sumAssured, premium, status?, inceptionDate?}. CLAIM rows:
     * {legacyId, policyRef|policyLegacyId, claimType, amount, status?, eventDate?, description?}. The same system
     * and batch id again returns the batch already staged.
     */
    @Transactional
    public Map<String, Object> stage(JsonNode body) {
        AppUser user = user("MIGRATE_DATA");
        String type = entityType(required(body, "entityType"));
        if (!LOADABLE.contains(type)) {
            throw new IllegalArgumentException("Loading " + type.toLowerCase(Locale.ROOT) + " records is not available"
                    + " yet: map their identifiers with /migration/external-ids. Loadable: " + String.join(", ", LOADABLE)
                    + ".");
        }
        String system = system(required(body, "sourceSystem"));
        String externalBatchId = required(body, "externalBatchId");
        List<String> existing = jdbc.queryForList("select record_ref from mig_batch where source_system = ? and"
                + " external_batch_id = ?", String.class, system, externalBatchId);
        if (!existing.isEmpty()) {
            return batch(existing.get(0));
        }
        JsonNode rows = body.path("rows");
        if (!rows.isArray() || rows.isEmpty()) {
            throw new InvalidFieldException("rows", "A batch needs at least one row.");
        }
        if (rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("A batch holds at most " + MAX_ROWS + " rows; split the file.");
        }
        String controlField = CONTROL_FIELD.get(type);
        JsonNode control = body.path("control");
        Integer declaredRows = control.hasNonNull("rowCount") ? control.get("rowCount").asInt() : null;
        BigDecimal declaredTotal = null;
        if (control.hasNonNull("total")) {
            if (controlField == null) {
                throw new InvalidFieldException("control.total", type.toLowerCase(Locale.ROOT)
                        + " batches carry no money field; declare only control.rowCount.");
            }
            declaredTotal = signedMoney(control.get("total").asText());
            if (declaredTotal == null) {
                throw new InvalidFieldException("control.total", "control.total must be an amount like 1250.00.");
            }
        }
        BigDecimal extractTotal = BigDecimal.ZERO.setScale(2);
        List<Object[]> staged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int valid = 0;
        int invalid = 0;
        int mapped = 0;
        int line = 0;
        for (JsonNode row : rows) {
            line++;
            String legacyId = row.path("legacyId").asText("").trim();
            String error = validate(type, system, row, legacyId, seen);
            String status;
            String target = null;
            if (error != null) {
                status = "INVALID";
                invalid++;
            } else {
                target = mapped(system, type, legacyId);
                status = target == null ? "VALID" : "ALREADY_MAPPED";
                if (target == null) {
                    valid++;
                } else {
                    mapped++;
                }
            }
            String payload;
            try {
                payload = mapper.writeValueAsString(row);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            BigDecimal amount = controlAmount(type, row);
            if (amount != null) {
                extractTotal = extractTotal.add(amount);
            }
            staged.add(new Object[] {line, legacyId.isEmpty() ? null : legacyId,
                    payload.length() > 2000 ? payload.substring(0, 2000) : payload, status, error, target, amount});
        }
        String hash = sha256(rows.toString());
        Integer count = jdbc.queryForObject("select count(*) from mig_batch", Integer.class);
        String ref = String.format("MIG-%05d", (count == null ? 0 : count) + 1);
        // A batch whose extract does not add up to its own control record is never loaded.
        boolean controlBreak = (declaredRows != null && declaredRows != rows.size())
                || (declaredTotal != null && declaredTotal.compareTo(extractTotal) != 0);
        jdbc.update("insert into mig_batch (record_ref, entity_type, source_system, external_batch_id, status, row_count,"
                        + " valid_count, invalid_count, already_mapped_count, content_hash, staged_by, staged_at,"
                        + " control_field, declared_row_count, declared_total, staged_total)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", ref, type, system, externalBatchId,
                controlBreak ? "CONTROL_BREAK" : "STAGED", rows.size(), valid, invalid, mapped, hash,
                user.getUsername(), LocalDateTime.now(), controlField, declaredRows, declaredTotal,
                controlField == null ? null : extractTotal);
        Long id = jdbc.queryForObject("select id from mig_batch where record_ref = ?", Long.class, ref);
        for (Object[] r : staged) {
            jdbc.update("insert into mig_row (batch_id, line_no, legacy_id, payload, status, error, target_ref, amount)"
                    + " values (?, ?, ?, ?, ?, ?, ?, ?)", id, r[0], r[1], r[2], r[3], r[4], r[5], r[6]);
        }
        audit.record(user.getUsername(), "Migration batch staged", "MigrationBatch", ref, system + " " + type + " "
                + externalBatchId + ": " + rows.size() + " rows, " + valid + " to load, " + mapped + " already mapped, "
                + invalid + " rejected" + (controlBreak ? "; CONTROL BREAK: the extract does not match its declared"
                + " control record" : ""));
        return batch(ref);
    }

    /** Commits a staged batch: a different person loads the valid rows and records their cross-references. */
    @Transactional
    public Map<String, Object> commit(String ref) {
        AppUser user = user("MIGRATE_DATA");
        Map<String, Object> b = find(ref);
        if ("CONTROL_BREAK".equals(col(b, "status"))) {
            throw new ConflictException(ref + " does not match its control record (row count or "
                    + col(b, "control_field") + " total), so it cannot be committed. Correct the extract and stage it"
                    + " again under a new batch id.");
        }
        if (!"STAGED".equals(col(b, "status"))) {
            throw new ConflictException(ref + " is already " + String.valueOf(col(b, "status")).toLowerCase(Locale.ROOT)
                    + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(b, "staged_by")))) {
            throw new NoAuthorizationException("You staged " + ref + ", so someone else must commit it.");
        }
        String system = (String) col(b, "source_system");
        String type = (String) col(b, "entity_type");
        int loaded = 0;
        int skipped = 0;
        BigDecimal loadedTotal = BigDecimal.ZERO.setScale(2);
        for (Map<String, Object> row : jdbc.queryForList("select id, legacy_id, payload, status from mig_row where"
                + " batch_id = ? and status in ('VALID', 'ALREADY_MAPPED') order by line_no", col(b, "id"))) {
            String legacyId = (String) col(row, "legacy_id");
            String already = mapped(system, type, legacyId);
            if (already != null) {
                jdbc.update("update mig_row set status = 'SKIPPED_EXISTING', target_ref = ? where id = ?", already,
                        col(row, "id"));
                skipped++;
                continue;
            }
            ObjectNode create;
            try {
                create = (ObjectNode) mapper.readTree((String) col(row, "payload"));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            create.remove("legacyId");
            BigDecimal[] landed = new BigDecimal[1];
            String target = switch (type) {
                case "POLICY" -> loadPolicy(system, create);
                case "CLAIM" -> loadClaim(system, create);
                case "POLICY_BALANCE" -> loadBalance(system, create, legacyId, ref, user.getUsername(), landed);
                case "PREMIUM_SCHEDULE" -> loadInstalment(system, create, ref, user.getUsername(), landed);
                case "COVER_HISTORY" -> loadCoverHistory(system, create, ref);
                case "BENEFIT_COUNTER" -> loadCounter(system, create, ref, user.getUsername(), landed);
                case "SCHEME" -> loadScheme(create, system, ref, user);
                case "MEMBER" -> loadMember(system, create, ref, user.getUsername(), landed);
                default -> {
                    user.validateHasPermissionTo("CREATE_CUSTOMER");
                    // A legacy identity number someone already holds is loaded and referred for duplicate review.
                    create.put("duplicateReason", "Migrated from " + system + " " + legacyId + " (" + ref + ")");
                    yield portfolio.createCustomer(create).id();
                }
            };
            record(system, type, legacyId, target, ref, user.getUsername());
            if (landed[0] == null && CONTROL_FIELD.containsKey(type)) {
                landed[0] = controlAmount(type, create);
            }
            jdbc.update("update mig_row set status = 'LOADED', target_ref = ?, loaded_amount = ? where id = ?", target,
                    landed[0], col(row, "id"));
            if (landed[0] != null) {
                loadedTotal = loadedTotal.add(landed[0]);
            }
            loaded++;
        }
        jdbc.update("update mig_batch set status = 'COMMITTED', loaded_count = ?, skipped_count = ?, committed_by = ?,"
                + " committed_at = ?, loaded_total = ? where record_ref = ?", loaded, skipped, user.getUsername(),
                LocalDateTime.now(), CONTROL_FIELD.containsKey(type) ? loadedTotal : null, ref);
        audit.record(user.getUsername(), "Migration batch committed", "MigrationBatch", ref, loaded + " loaded, "
                + skipped + " already present, " + col(b, "invalid_count") + " rejected");
        return batch(ref);
    }

    private String validate(String type, String system, JsonNode row, String legacyId, Set<String> seen) {
        String common = legacy(legacyId, seen);
        if (common != null) {
            return common;
        }
        return switch (type) {
            case "POLICY" -> validatePolicy(system, row);
            case "CLAIM" -> validateClaim(system, row);
            case "POLICY_BALANCE" -> validateBalance(system, row);
            case "PREMIUM_SCHEDULE" -> validateInstalment(system, row);
            case "COVER_HISTORY" -> validateCoverHistory(system, row);
            case "BENEFIT_COUNTER" -> validateCounter(system, row);
            case "SCHEME" -> validateScheme(row);
            case "MEMBER" -> validateMember(system, row);
            default -> validateCustomer(row);
        };
    }

    private static String legacy(String legacyId, Set<String> seen) {
        if (legacyId.isEmpty()) {
            return "legacyId is required";
        }
        if (legacyId.length() > 80) {
            return "legacyId is longer than 80 characters";
        }
        if (!seen.add(legacyId)) {
            return "legacyId " + legacyId + " appears more than once in the batch";
        }
        return null;
    }

    private static String validateCustomer(JsonNode row) {
        if (row.path("name").asText("").isBlank()) {
            return "name is required";
        }
        String dob = row.path("dateOfBirth").asText("").trim();
        if (!dob.isEmpty()) {
            try {
                if (LocalDate.parse(dob).isAfter(com.nsure.common.BusinessTime.today())) {
                    return "dateOfBirth is in the future";
                }
            } catch (java.time.format.DateTimeParseException e) {
                return "dateOfBirth must be yyyy-MM-dd";
            }
        }
        // The same fields a customer record needs when staff create one, so a row that stages also loads.
        String email = row.path("email").asText("").trim();
        if (email.isEmpty()) {
            return "email is required";
        }
        if (!EMAIL.matcher(email).matches()) {
            return "email is not a valid address";
        }
        if (row.path("phone").asText("").isBlank()) {
            return "phone is required";
        }
        String kind = row.path("partyKind").asText("").trim();
        if (!kind.isEmpty() && !kind.equalsIgnoreCase("PERSON") && !kind.equalsIgnoreCase("ORGANISATION")) {
            return "partyKind must be PERSON or ORGANISATION";
        }
        if ("ORGANISATION".equalsIgnoreCase(kind) && !dob.isEmpty()) {
            return "an organisation has no date of birth";
        }
        return null;
    }

    private String validatePolicy(String system, JsonNode row) {
        if (customerOf(system, row) == null) {
            return "customerRef or a mapped customerLegacyId is required";
        }
        if (row.path("product").asText("").isBlank()) {
            return "product is required";
        }
        if (money(row, "sumAssured") == null || money(row, "premium") == null) {
            return "sumAssured and premium are required amounts";
        }
        String status = row.path("status").asText("").trim();
        if (!status.isEmpty() && !POLICY_STATUSES.contains(status)) {
            return "status must be one of " + String.join(", ", POLICY_STATUSES);
        }
        return date(row, "inceptionDate");
    }

    private String validateClaim(String system, JsonNode row) {
        if (policyOf(system, row) == null) {
            return "policyRef or a mapped policyLegacyId is required";
        }
        if (row.path("claimType").asText("").isBlank()) {
            return "claimType is required";
        }
        if (money(row, "amount") == null) {
            return "amount is required";
        }
        String status = row.path("status").asText("").trim();
        if (!status.isEmpty() && !CLAIM_STATUSES.contains(status)) {
            return "status must be one of " + String.join(", ", CLAIM_STATUSES);
        }
        String dated = date(row, "eventDate");
        return dated;
    }

    private String loadPolicy(String system, ObjectNode row) {
        CustomerAccount customer = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                        CustomerAccount.class)
                .setParameter("ref", customerOf(system, row)).getSingleResult();
        InsurancePolicy policy = new InsurancePolicy();
        policy.setRef(references.next("POL-", 5, () -> references.highest("InsurancePolicy", "POL-")));
        policy.setCustomerRef(customer.getRef());
        policy.setCustomerName(customer.getName());
        policy.setProduct(row.path("product").asText().trim());
        policy.setAmount(money(row, "sumAssured"));
        policy.setPremium(money(row, "premium"));
        String status = row.path("status").asText("").trim();
        policy.setStatus(status.isEmpty() ? "Active" : status);
        LocalDate inception = row.path("inceptionDate").asText("").isBlank() ? com.nsure.common.BusinessTime.today()
                : LocalDate.parse(row.path("inceptionDate").asText().trim());
        policy.setCoverStartDate(inception);
        policy.setRecordDate(inception.format(DISPLAY));
        policy.setDisplayOrder(0);
        policy.setPremiumFrequency("MONTHLY");
        em.persist(policy);
        customer.setPolicyCount(customer.getPolicyCount() + 1);
        if (customer.getProduct() == null || customer.getProduct().isBlank()) {
            customer.setProduct(policy.getProduct());
        }
        if ("Active".equals(policy.getStatus()) || "Grace".equals(policy.getStatus())) {
            episodes.opened(policy, "Migrated opening cover");
        }
        return policy.getRef();
    }

    private String loadClaim(String system, ObjectNode row) {
        String policyRef = policyOf(system, row);
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref",
                InsurancePolicy.class).setParameter("ref", policyRef).getSingleResult();
        InsuranceClaim claim = new InsuranceClaim();
        claim.setRef(references.next("CLM-", 5, () -> references.highest("InsuranceClaim", "CLM-")));
        claim.setCustomerRef(policy.getCustomerRef());
        claim.setCustomerName(policy.getCustomerName());
        claim.setProduct(policy.getProduct());
        claim.setPolicyRef(policy.getRef());
        claim.setAmount(money(row, "amount"));
        claim.setPremium(BigDecimal.ZERO.setScale(2));
        String status = row.path("status").asText("").trim();
        claim.setStatus(status.isEmpty() ? "Closed" : status);
        claim.setClaimType(row.path("claimType").asText().trim());
        String description = row.path("description").asText("").trim();
        claim.setDescription(description.isEmpty() ? "Migrated claim" : description);
        String event = row.path("eventDate").asText("").trim();
        claim.setEventDate(event.isEmpty() ? com.nsure.common.BusinessTime.today().toString() : event);
        claim.setRecordDate(com.nsure.common.BusinessTime.today().format(DISPLAY));
        claim.setDisplayOrder(0);
        claim.setProcessingType("Migrated");
        claim.setLodgedAt(LocalDateTime.now().withNano(0));
        em.persist(claim);
        return claim.getRef();
    }

    // ── NS-MIG-001: opening balances, premium schedules, cover history, benefit counters, schemes and members ──

    private String validateBalance(String system, JsonNode row) {
        String policy = policyOf(system, row);
        if (policy == null) {
            return "policyRef or a mapped policyLegacyId is required";
        }
        if (row.path("paidToDate").asText("").isBlank()) {
            return "paidToDate is required";
        }
        String dated = date(row, "paidToDate");
        if (dated != null) {
            return dated;
        }
        for (String field : List.of("arrearsAmount", "suspenseAmount")) {
            if (!row.path(field).asText("").isBlank() && money(row, field) == null) {
                return field + " must be an amount of zero or more";
            }
        }
        Integer existing = jdbc.queryForObject("select count(*) from mig_opening_balance where policy_ref = ?",
                Integer.class, policy);
        return existing != null && existing > 0 ? "policy " + policy + " already has a migrated opening balance" : null;
    }

    private String validateInstalment(String system, JsonNode row) {
        String policy = policyOf(system, row);
        if (policy == null) {
            return "policyRef or a mapped policyLegacyId is required";
        }
        for (String field : List.of("periodStart", "periodEnd")) {
            if (row.path(field).asText("").isBlank()) {
                return field + " is required";
            }
            String dated = date(row, field);
            if (dated != null) {
                return dated;
            }
        }
        String due = date(row, "dueDate");
        if (due != null) {
            return due;
        }
        LocalDate start = LocalDate.parse(row.path("periodStart").asText().trim());
        if (LocalDate.parse(row.path("periodEnd").asText().trim()).isBefore(start)) {
            return "periodEnd is before periodStart";
        }
        if (money(row, "amount") == null) {
            return "amount is required";
        }
        String status = row.path("status").asText("DUE").trim().toUpperCase(Locale.ROOT);
        if (!INSTALMENT_STATUSES.contains(status)) {
            return "status must be one of " + String.join(", ", INSTALMENT_STATUSES);
        }
        Integer existing = jdbc.queryForObject("select count(*) from bil_instalment where policy_ref = ? and"
                + " period_start = ?", Integer.class, policy, java.sql.Date.valueOf(start));
        return existing != null && existing > 0 ? "policy " + policy + " already has an instalment from " + start : null;
    }

    private String validateCoverHistory(String system, JsonNode row) {
        if (policyOf(system, row) == null) {
            return "policyRef or a mapped policyLegacyId is required";
        }
        String cover = row.path("coverStatus").asText("").trim().toUpperCase(Locale.ROOT);
        if (!Set.of("IN_COVER", "NO_COVER").contains(cover)) {
            return "coverStatus must be IN_COVER or NO_COVER";
        }
        String contract = row.path("contractStatus").asText("").trim();
        if (contract.isEmpty() || contract.length() > 40) {
            return "contractStatus is required (up to 40 characters)";
        }
        if (row.path("startedOn").asText("").isBlank()) {
            return "startedOn is required";
        }
        String dated = date(row, "startedOn");
        if (dated == null) {
            dated = date(row, "endedOn");
        }
        if (dated != null) {
            return dated;
        }
        if (!row.path("endedOn").asText("").isBlank() && LocalDate.parse(row.path("endedOn").asText().trim())
                .isBefore(LocalDate.parse(row.path("startedOn").asText().trim()))) {
            return "endedOn is before startedOn";
        }
        if (row.path("benefitCode").asText("").length() > 40 || row.path("reason").asText("").length() > 200) {
            return "benefitCode is at most 40 characters and reason at most 200";
        }
        return null;
    }

    private String validateCounter(String system, JsonNode row) {
        if (policyOf(system, row) == null) {
            return "policyRef or a mapped policyLegacyId is required";
        }
        String life = row.path("lifeKey").asText("PRINCIPAL").trim().toUpperCase(Locale.ROOT);
        if (!LIFE_KEY.matcher(life.isEmpty() ? "PRINCIPAL" : life).matches()) {
            return "lifeKey must be PRINCIPAL or LIFE-<person id>";
        }
        BigDecimal used = money(row, "usedAmount");
        return used == null || used.signum() == 0 ? "usedAmount must be an amount above zero" : null;
    }

    private String validateScheme(JsonNode row) {
        for (String field : List.of("name", "sector", "inceptionDate", "renewalDate")) {
            if (row.path(field).asText("").isBlank()) {
                return field + " is required";
            }
        }
        String dated = date(row, "inceptionDate");
        if (dated == null) {
            dated = date(row, "renewalDate");
        }
        if (dated != null) {
            return dated;
        }
        if (!LocalDate.parse(row.path("renewalDate").asText().trim())
                .isAfter(LocalDate.parse(row.path("inceptionDate").asText().trim()))) {
            return "renewalDate must be after inceptionDate";
        }
        JsonNode categories = row.path("categories");
        if (!categories.isArray() || categories.isEmpty()) {
            return "categories: at least one benefit category is required";
        }
        for (JsonNode c : categories) {
            for (String field : List.of("code", "name", "benefitBasis", "ratePerMille", "freeCoverLimit")) {
                if (c.path(field).asText("").isBlank()) {
                    return "every category needs " + field;
                }
            }
        }
        Integer same = jdbc.queryForObject("select count(*) from ins_scheme where lower(name) = ?", Integer.class,
                row.path("name").asText().trim().toLowerCase(Locale.ROOT));
        return same != null && same > 0 ? "a scheme named " + row.path("name").asText().trim() + " already exists" : null;
    }

    private String validateMember(String system, JsonNode row) {
        String scheme = schemeOf(system, row);
        if (scheme == null) {
            return "schemeRef or a mapped schemeLegacyId is required";
        }
        for (String field : List.of("categoryCode", "memberKey", "firstName", "lastName", "dateOfBirth", "joinDate")) {
            if (row.path(field).asText("").isBlank()) {
                return field + " is required";
            }
        }
        if (row.path("memberKey").asText().trim().length() > 40) {
            return "memberKey is longer than 40 characters";
        }
        String dated = date(row, "dateOfBirth");
        if (dated == null) {
            dated = date(row, "joinDate");
        }
        if (dated != null) {
            return dated;
        }
        for (String field : List.of("salary", "coverAmount")) {
            if (!row.path(field).asText("").isBlank() && money(row, field) == null) {
                return field + " must be an amount of zero or more";
            }
        }
        return members.problem(scheme, row.path("categoryCode").asText().trim(), row.path("memberKey").asText().trim());
    }

    /** The row's amount on the batch's control field, or null when the type has none or the row gives none. */
    private static BigDecimal controlAmount(String type, JsonNode row) {
        return switch (type) {
            case "POLICY" -> money(row, "premium");
            case "CLAIM", "PREMIUM_SCHEDULE" -> money(row, "amount");
            case "MEMBER" -> money(row, "coverAmount");
            case "BENEFIT_COUNTER" -> money(row, "usedAmount");
            case "POLICY_BALANCE" -> {
                BigDecimal arrears = money(row, "arrearsAmount");
                BigDecimal suspense = money(row, "suspenseAmount");
                yield (arrears == null ? BigDecimal.ZERO.setScale(2) : arrears)
                        .add(suspense == null ? BigDecimal.ZERO.setScale(2) : suspense);
            }
            default -> null;
        };
    }

    private static BigDecimal signedMoney(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (!v.matches("-?\\d+(\\.\\d{1,2})?")) {
            return null;
        }
        return new BigDecimal(v).setScale(2, RoundingMode.HALF_UP);
    }

    /** Declared, extract and loaded totals and whether they balance, from the rows by outcome. */
    private Map<String, Object> controlTotals(Map<String, Object> b) {
        String field = (String) col(b, "control_field");
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", field);
        c.put("declaredRowCount", col(b, "declared_row_count"));
        c.put("sourceRowCount", col(b, "row_count"));
        if (col(b, "declared_row_count") != null) {
            c.put("rowCountMatches", ((Number) col(b, "declared_row_count")).intValue()
                    == ((Number) col(b, "row_count")).intValue());
        }
        if (field == null) {
            c.put("balanced", c.get("rowCountMatches"));
            return c;
        }
        Object id = col(b, "id");
        BigDecimal extract = sum("select sum(amount) from mig_row where batch_id = ?", id);
        BigDecimal rejected = sum("select sum(amount) from mig_row where batch_id = ? and status = 'INVALID'", id);
        BigDecimal skipped = sum("select sum(amount) from mig_row where batch_id = ? and status in ('SKIPPED_EXISTING',"
                + " 'ALREADY_MAPPED')", id);
        BigDecimal loadedRows = sum("select sum(amount) from mig_row where batch_id = ? and status = 'LOADED'", id);
        BigDecimal declared = (BigDecimal) col(b, "declared_total");
        c.put("declaredTotal", declared);
        c.put("extractTotal", extract);
        c.put("extractMatchesDeclared", declared == null ? null : declared.compareTo(extract) == 0);
        c.put("rejectedTotal", rejected);
        Object loaded = col(b, "loaded_total");
        if ("COMMITTED".equals(col(b, "status")) && loaded != null) {
            BigDecimal landed = (BigDecimal) loaded;
            c.put("loadedRowsTotal", loadedRows);
            c.put("skippedTotal", skipped);
            c.put("loadedTotal", landed);
            c.put("loadedDifference", landed.subtract(loadedRows));
            boolean adds = extract.compareTo(loadedRows.add(skipped).add(rejected)) == 0;
            c.put("balanced", adds && landed.compareTo(loadedRows) == 0
                    && !Boolean.FALSE.equals(c.get("extractMatchesDeclared"))
                    && !Boolean.FALSE.equals(c.get("rowCountMatches")));
        } else {
            BigDecimal wouldLoad = sum("select sum(amount) from mig_row where batch_id = ? and status = 'VALID'", id);
            c.put("wouldLoadTotal", wouldLoad);
            c.put("balanced", !Boolean.FALSE.equals(c.get("extractMatchesDeclared"))
                    && !Boolean.FALSE.equals(c.get("rowCountMatches")) ? null : false);
        }
        return c;
    }

    private BigDecimal sum(String sql, Object id) {
        BigDecimal v = jdbc.queryForObject(sql, BigDecimal.class, id);
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    private InsurancePolicy policyEntity(String ref) {
        return em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", ref).getSingleResult();
    }

    /** The legacy paid-to position: next premium due the day after paid-to, arrears and suspense kept as opened. */
    private String loadBalance(String system, ObjectNode row, String legacyId, String batchRef, String actor,
            BigDecimal[] landed) {
        InsurancePolicy policy = policyEntity(policyOf(system, row));
        LocalDate paidTo = LocalDate.parse(row.path("paidToDate").asText().trim());
        BigDecimal arrears = money(row, "arrearsAmount");
        BigDecimal suspense = money(row, "suspenseAmount");
        arrears = arrears == null ? BigDecimal.ZERO.setScale(2) : arrears;
        suspense = suspense == null ? BigDecimal.ZERO.setScale(2) : suspense;
        jdbc.update("insert into mig_opening_balance (policy_ref, paid_to_date, arrears_amount, suspense_amount,"
                + " batch_ref, legacy_id, loaded_by, loaded_at) values (?, ?, ?, ?, ?, ?, ?, ?)", policy.getRef(),
                java.sql.Date.valueOf(paidTo), arrears, suspense, batchRef, legacyId, actor, LocalDateTime.now());
        policy.setNextPremiumDue(paidTo.plusDays(1));
        landed[0] = arrears.add(suspense);
        return policy.getRef();
    }

    /** A historical or due instalment; a PAID one carries a MIGRATION allocation for its amount. */
    private String loadInstalment(String system, ObjectNode row, String batchRef, String actor, BigDecimal[] landed) {
        InsurancePolicy policy = policyEntity(policyOf(system, row));
        LocalDate start = LocalDate.parse(row.path("periodStart").asText().trim());
        LocalDate end = LocalDate.parse(row.path("periodEnd").asText().trim());
        LocalDate due = row.path("dueDate").asText("").isBlank() ? start
                : LocalDate.parse(row.path("dueDate").asText().trim());
        BigDecimal amount = money(row, "amount");
        String status = row.path("status").asText("DUE").trim().toUpperCase(Locale.ROOT);
        String ref = references.next("BIL-", 6, () -> 0L);
        jdbc.update("insert into bil_instalment (record_ref, policy_ref, customer_ref, period_start, period_end, due_date,"
                + " billed_amount, currency, purpose, status, row_version, created_by, created_at) values (?, ?, ?, ?, ?,"
                + " ?, ?, ?, 'MIGRATED', ?, 0, ?, ?)", ref, policy.getRef(), policy.getCustomerRef(),
                java.sql.Date.valueOf(start), java.sql.Date.valueOf(end), java.sql.Date.valueOf(due), amount, currency,
                status, actor, LocalDateTime.now());
        if ("PAID".equals(status)) {
            Long id = jdbc.queryForObject("select id from bil_instalment where record_ref = ?", Long.class, ref);
            jdbc.update("insert into bil_allocation (record_ref, instalment_id, policy_ref, source_type, source_ref, amount,"
                    + " allocated_by, allocated_at) values (?, ?, ?, 'MIGRATION', ?, ?, ?, ?)",
                    references.next("ALC-", 6, () -> 0L), id, policy.getRef(), batchRef, amount, actor,
                    LocalDateTime.now());
        }
        landed[0] = amount;
        return ref;
    }

    private String loadCoverHistory(String system, ObjectNode row, String batchRef) {
        String policy = policyOf(system, row);
        String reason = row.path("reason").asText("").trim();
        jdbc.update("insert into pol_cover_episode (policy_ref, life_ref, benefit_code, cover_status, contract_status,"
                + " started_on, ended_on, reason, recorded_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?)", policy,
                blankToNull(row.path("lifeRef").asText("")), blankToNull(row.path("benefitCode").asText("")),
                row.path("coverStatus").asText().trim().toUpperCase(Locale.ROOT), row.path("contractStatus").asText().trim(),
                java.sql.Date.valueOf(LocalDate.parse(row.path("startedOn").asText().trim())),
                row.path("endedOn").asText("").isBlank() ? null
                        : java.sql.Date.valueOf(LocalDate.parse(row.path("endedOn").asText().trim())),
                (reason.isEmpty() ? "Migrated cover history" : reason) + " (" + batchRef + ")", LocalDateTime.now());
        return policy;
    }

    /** Benefit already used in the legacy system counts against the policy's limits from now on. */
    private String loadCounter(String system, ObjectNode row, String batchRef, String actor, BigDecimal[] landed) {
        String policy = policyOf(system, row);
        String life = row.path("lifeKey").asText("").trim().toUpperCase(Locale.ROOT);
        BigDecimal used = money(row, "usedAmount");
        jdbc.update("insert into clm_limit_entry (policy_ref, life_key, claim_ref, entry, amount, created_by, created_at)"
                + " values (?, ?, ?, 'CONSUMED', ?, ?, ?)", policy, life.isEmpty() ? "PRINCIPAL" : life, batchRef, used,
                actor, LocalDateTime.now());
        landed[0] = used;
        return policy;
    }

    /** Set up through the scheme service (every rule applies), its categories added, then put in force as migrated. */
    private String loadScheme(ObjectNode row, String system, String batchRef, AppUser user) {
        ObjectNode setup = mapper.createObjectNode();
        for (String field : List.of("name", "sector", "inceptionDate", "renewalDate", "billingFrequency")) {
            if (row.hasNonNull(field)) {
                setup.set(field, row.get(field));
            }
        }
        String ref = schemes.createScheme(setup).scheme().ref();
        for (JsonNode category : row.path("categories")) {
            schemes.addCategory(ref, category);
        }
        com.nsure.portfolio.GroupScheme scheme = schemes.lockScheme(ref);
        scheme.activate(null, null, 0, "Migrated in force from " + system + " (" + batchRef + ")", user.getUsername());
        return ref;
    }

    private String loadMember(String system, ObjectNode row, String batchRef, String actor, BigDecimal[] landed) {
        com.nsure.group.MigratedMembers.Loaded member = members.load(schemeOf(system, row),
                row.path("categoryCode").asText().trim(), row.path("memberKey").asText().trim(),
                row.path("firstName").asText().trim(), row.path("lastName").asText().trim(),
                LocalDate.parse(row.path("dateOfBirth").asText().trim()), money(row, "salary"),
                LocalDate.parse(row.path("joinDate").asText().trim()), row.path("underwritten").asBoolean(true), system,
                batchRef, actor);
        // The cover the category formula gives is what landed; a legacy cover that differs shows as a break.
        landed[0] = member.acceptedCover();
        return "MEM-" + member.memberId();
    }

    private String schemeOf(String system, JsonNode row) {
        String ref = row.path("schemeRef").asText("").trim();
        if (!ref.isEmpty()) {
            Integer n = jdbc.queryForObject("select count(*) from ins_scheme where record_ref = ?", Integer.class, ref);
            return n != null && n > 0 ? ref : null;
        }
        String legacy = row.path("schemeLegacyId").asText("").trim();
        return legacy.isEmpty() ? null : mapped(system, "SCHEME", legacy);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    /** The Nsure customer a policy row names, or null when it names neither a reference nor a mapped legacy id. */
    private String customerOf(String system, JsonNode row) {
        String ref = row.path("customerRef").asText("").trim();
        if (!ref.isEmpty()) {
            Integer n = jdbc.queryForObject("select count(*) from ins_customer where record_ref = ?", Integer.class, ref);
            return n != null && n > 0 ? ref : null;
        }
        String legacy = row.path("customerLegacyId").asText("").trim();
        return legacy.isEmpty() ? null : mapped(system, "CUSTOMER", legacy);
    }

    private String policyOf(String system, JsonNode row) {
        String ref = row.path("policyRef").asText("").trim();
        if (!ref.isEmpty()) {
            Integer n = jdbc.queryForObject("select count(*) from ins_policy where record_ref = ?", Integer.class, ref);
            return n != null && n > 0 ? ref : null;
        }
        String legacy = row.path("policyLegacyId").asText("").trim();
        return legacy.isEmpty() ? null : mapped(system, "POLICY", legacy);
    }

    private static BigDecimal money(JsonNode row, String field) {
        String raw = row.path(field).asText("").trim();
        if (raw.isEmpty() || !raw.matches("\\d+(\\.\\d{1,2})?")) {
            return null;
        }
        BigDecimal amount = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
        return amount.signum() < 0 ? null : amount;
    }

    /** Null when the date is absent or valid; an error when it is present and not a date. */
    private static String date(JsonNode row, String field) {
        String raw = row.path(field).asText("").trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            LocalDate.parse(raw);
            return null;
        } catch (java.time.format.DateTimeParseException ex) {
            return field + " must be yyyy-MM-dd";
        }
    }

    private void requireEntity(String type, String ref) {
        String table = switch (type) {
            case "CUSTOMER" -> "ins_customer";
            case "POLICY" -> "ins_policy";
            case "CLAIM" -> "ins_claim";
            case "INTERMEDIARY" -> "dist_intermediary";
            case "SCHEME" -> "ins_scheme";
            default -> null;
        };
        if (table == null) {
            return;
        }
        Integer n = jdbc.queryForObject("select count(*) from " + table + " where record_ref = ?", Integer.class, ref);
        if (n == null || n == 0) {
            throw new NotFoundException(type.toLowerCase(Locale.ROOT) + " " + ref + " not found");
        }
    }

    private Map<String, Object> find(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from mig_batch where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Migration batch " + ref + " not found");
        }
        return rows.get(0);
    }

    private static Map<String, Object> batchView(Map<String, Object> b) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(b, "record_ref"));
        v.put("entityType", col(b, "entity_type"));
        v.put("sourceSystem", col(b, "source_system"));
        v.put("externalBatchId", col(b, "external_batch_id"));
        v.put("status", col(b, "status"));
        v.put("contentHash", col(b, "content_hash"));
        v.put("stagedBy", col(b, "staged_by"));
        v.put("committedBy", col(b, "committed_by"));
        Map<String, Object> rec = new LinkedHashMap<>();
        int rows = ((Number) col(b, "row_count")).intValue();
        int invalid = ((Number) col(b, "invalid_count")).intValue();
        rec.put("sourceRows", rows);
        rec.put("rejected", invalid);
        rec.put("wouldLoad", col(b, "valid_count"));
        rec.put("alreadyMapped", col(b, "already_mapped_count"));
        Object loaded = col(b, "loaded_count");
        Object skipped = col(b, "skipped_count");
        rec.put("loaded", loaded);
        rec.put("skipped", skipped);
        if (loaded != null && skipped != null) {
            int accounted = ((Number) loaded).intValue() + ((Number) skipped).intValue() + invalid;
            rec.put("balanced", accounted == rows);
        }
        v.put("reconciliation", rec);
        return v;
    }

    private static List<Map<String, Object>> rows(List<Map<String, Object>> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : raw) {
            Map<String, Object> m = new LinkedHashMap<>();
            r.forEach((k, v) -> m.put(camel(k), v instanceof java.sql.Timestamp t ? t.toLocalDateTime() : v));
            out.add(m);
        }
        return out;
    }

    private static String camel(String column) {
        String[] parts = column.toLowerCase(Locale.ROOT).split("_");
        StringBuilder key = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            key.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
        }
        return key.toString();
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String system(String value) {
        String s = value.trim().toUpperCase(Locale.ROOT);
        if (!SYSTEM.matcher(s).matches()) {
            throw new InvalidFieldException("system", "A source system code is 2–40 letters, digits, - or _.");
        }
        return s;
    }

    private static String entityType(String value) {
        String t = value.trim().toUpperCase(Locale.ROOT);
        if (!ENTITY_TYPES.contains(t)) {
            throw new InvalidFieldException("entityType", "entityType must be one of " + String.join(", ", ENTITY_TYPES)
                    + ".");
        }
        return t;
    }

    private AppUser user(String... anyOf) {
        AppUser user = security.authenticatedUser();
        for (String code : anyOf) {
            if (user.hasPermissionTo(code)) {
                return user;
            }
        }
        user.validateHasPermissionTo(anyOf[0]);
        return user;
    }

    private static String required(JsonNode body, String field) {
        String v = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if (v == null || v.isEmpty()) {
            throw new InvalidFieldException(field, field + " is required.");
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
