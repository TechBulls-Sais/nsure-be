package com.nsure.credit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL05-004: the lender interface. A lender's own system sends balance and settlement files to the lender API,
 * authenticated by an API key issued to that lender (its secret is shown once and only its SHA-256 hash is kept); the
 * lender portal submits the same files for a signed-in lender user. Either way the file is processed by the system,
 * with no staff re-keying:
 *
 * <ul>
 *   <li>the file is checked whole first: type, reference, effective date (not in the future, not older than
 *       {@code nsure.credit.lender-file-max-age-days}), at least one record, the record count and control total it
 *       states, every record's own fields and dates, and no loan twice. A failing file is REJECTED with the reason and
 *       nothing is applied; it may be corrected and sent again under the same reference;</li>
 *   <li>a file already PROCESSED under the same lender, type and reference is not applied again: the same content
 *       returns the first receipt (replayed), different content is refused as a conflict;</li>
 *   <li>a processed file's rows are applied by the credit service exactly as a staff upload: balances once per row,
 *       stale or conflicting ones held as exceptions, settlements closing each loan once with at most one refund.</li>
 * </ul>
 */
@Service
public class LenderInterface {

    static final String BALANCE = "BALANCE";
    static final String SETTLEMENT = "SETTLEMENT";
    static final String PROCESSED = "PROCESSED";
    static final String REJECTED = "REJECTED";
    static final String API = "API";
    static final String PORTAL = "PORTAL";
    private static final int MAX_RECORDS = 5000;

    @Entity(name = "LenderApiKey")
    @Table(name = "crd_lender_api_key")
    public static class ApiKey {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "key_id", nullable = false, length = 40)
        String keyId;
        @Column(name = "lender_ref", nullable = false, length = 20)
        String lenderRef;
        @Column(name = "secret_sha256", nullable = false, length = 64)
        String secretSha256;
        @Column(length = 100)
        String label;
        @Column(nullable = false, length = 20)
        String status;
        @Column(name = "created_by", nullable = false, length = 100)
        String createdBy;
        @Column(name = "created_at", nullable = false)
        LocalDateTime createdAt;
        @Column(name = "revoked_by", length = 100)
        String revokedBy;
        @Column(name = "revoked_at")
        LocalDateTime revokedAt;
        @Column(name = "last_used_at")
        LocalDateTime lastUsedAt;
    }

    @Entity(name = "LenderFile")
    @Table(name = "crd_lender_file")
    public static class LenderFile {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "lender_ref", nullable = false, length = 20)
        String lenderRef;
        @Column(name = "file_type", nullable = false, length = 20)
        String fileType;
        @Column(name = "file_reference", nullable = false, length = 60)
        String fileReference;
        @Column(nullable = false, length = 20)
        String channel;
        @Column(name = "submitted_by", nullable = false, length = 100)
        String submittedBy;
        @Column(name = "received_at", nullable = false)
        LocalDateTime receivedAt;
        @Column(name = "effective_date")
        LocalDate effectiveDate;
        @Column(name = "record_count", nullable = false)
        int recordCount;
        @Column(name = "control_total", precision = 19, scale = 2)
        BigDecimal controlTotal;
        @Column(name = "payload_sha256", nullable = false, length = 64)
        String payloadSha256;
        @Column(nullable = false, length = 20)
        String status;
        @Column(name = "applied_rows", nullable = false)
        int applied;
        @Column(name = "duplicate_rows", nullable = false)
        int duplicates;
        @Column(name = "held_rows", nullable = false)
        int held;
        @Column(name = "unknown_rows", nullable = false)
        int unknown;
        @Column(name = "rejection_reason", length = 1000)
        String rejectionReason;
        @Column(name = "result_json", length = 4000)
        String resultJson;
    }

    /** A lender API call without a valid key: answered 401 with no detail of which part failed. */
    public static class LenderKeyRefused extends RuntimeException {
        public LenderKeyRefused(String message) {
            super(message);
        }
    }

    public record KeyView(String keyId, String lenderRef, String label, String status, String createdBy,
            LocalDateTime createdAt, String revokedBy, LocalDateTime revokedAt, LocalDateTime lastUsedAt) {
    }

    /** A newly issued key: {@code secret} is shown here once and never again. */
    public record IssuedKey(String keyId, String lenderRef, String secret, String label) {
    }

    /** The receipt for a lender file: what was checked, and each row's outcome. */
    public record Receipt(String ref, String lenderRef, String fileType, String fileReference, String channel,
            String submittedBy, LocalDateTime receivedAt, LocalDate effectiveDate, int recordCount,
            BigDecimal controlTotal, String status, int applied, int duplicates, int held, int unknown,
            String rejectionReason, JsonNode results, boolean replayed, String message) {
    }

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final CreditService credit;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();
    private final int maxAgeDays;

    public LenderInterface(EntityManager em, PlatformSecurityContext security, CreditService credit,
            ReferenceNumbers numbers, EvidenceChain audit, ObjectMapper mapper,
            @Value("${nsure.credit.lender-file-max-age-days:35}") int maxAgeDays) {
        this.em = em;
        this.security = security;
        this.credit = credit;
        this.numbers = numbers;
        this.audit = audit;
        this.mapper = mapper;
        this.maxAgeDays = maxAgeDays;
    }

    // ── API keys (staff) ───────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<KeyView> keys(String lenderRef) {
        staff("READ_CREDIT");
        return em.createQuery("select k from LenderApiKey k where k.lenderRef = :l order by k.id desc", ApiKey.class)
                .setParameter("l", lenderRef).getResultList().stream().map(LenderInterface::view).toList();
    }

    /** {label}: issues an API key to the lender's system. The secret is returned once; only its hash is stored. */
    @Transactional
    public IssuedKey issueKey(String lenderRef, JsonNode body) {
        AppUser user = staff("MANAGE_CREDIT_RULE");
        CreditRecords.Lender lender = activeLender(lenderRef);
        byte[] secretBytes = new byte[24];
        random.nextBytes(secretBytes);
        String secret = "nsl_" + HexFormat.of().formatHex(secretBytes);
        ApiKey k = new ApiKey();
        k.keyId = lender.ref.toLowerCase(Locale.ROOT) + "-" + HexFormat.of().formatHex(randomBytes(4));
        k.lenderRef = lender.ref;
        k.secretSha256 = sha256(secret);
        String label = body == null || !body.hasNonNull("label") ? null : body.get("label").asText().trim();
        k.label = label == null || label.isEmpty() ? "Lender system" : label.length() > 100 ? label.substring(0, 100)
                : label;
        k.status = "ACTIVE";
        k.createdBy = user.getUsername();
        k.createdAt = LocalDateTime.now();
        em.persist(k);
        audit.record(user.getUsername(), "Lender API key issued", "Lender", lender.ref, k.keyId + " (" + k.label + ")");
        return new IssuedKey(k.keyId, k.lenderRef, secret, k.label);
    }

    @Transactional
    public KeyView revokeKey(String keyId) {
        AppUser user = staff("MANAGE_CREDIT_RULE");
        ApiKey k = key(keyId).orElseThrow(() -> new NotFoundException("API key " + keyId + " not found"));
        if (!"ACTIVE".equals(k.status)) {
            throw new ConflictException(keyId + " is already revoked.");
        }
        k.status = "REVOKED";
        k.revokedBy = user.getUsername();
        k.revokedAt = LocalDateTime.now();
        audit.record(user.getUsername(), "Lender API key revoked", "Lender", k.lenderRef, keyId);
        return view(k);
    }

    /**
     * The lender a request's key belongs to: the key must exist, be ACTIVE, belong to an active lender and match
     * the secret (compared on the hash, in constant time). Anything else is 401 with no detail.
     */
    @Transactional
    public String authenticate(String keyId, String secret) {
        if (keyId == null || secret == null || keyId.isBlank() || secret.isBlank()) {
            throw new LenderKeyRefused("A lender API key (X-Lender-Key-Id and X-Lender-Key) is required.");
        }
        ApiKey k = key(keyId.trim()).orElse(null);
        boolean match = k != null && MessageDigest.isEqual(k.secretSha256.getBytes(StandardCharsets.US_ASCII),
                sha256(secret.trim()).getBytes(StandardCharsets.US_ASCII));
        if (!match || !"ACTIVE".equals(k.status)) {
            throw new LenderKeyRefused("The lender API key is not valid.");
        }
        CreditRecords.Lender lender = em.createQuery("select l from Lender l where l.ref = :ref",
                CreditRecords.Lender.class).setParameter("ref", k.lenderRef).getResultStream().findFirst().orElse(null);
        if (lender == null || !lender.active) {
            throw new LenderKeyRefused("The lender API key is not valid.");
        }
        k.lastUsedAt = LocalDateTime.now();
        return k.lenderRef;
    }

    // ── files ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * {fileType BALANCE|SETTLEMENT, fileReference, effectiveDate, recordCount, controlTotal, records: [...]}: a lender
     * file from {@code channel} (API or PORTAL). BALANCE records are {lenderLoanId, effectiveDate, balance} (control
     * total: the sum of the balances); SETTLEMENT records are {lenderLoanId, settlementReference, settlementDate,
     * settlementAmount} (control total: the sum of the settlement amounts).
     */
    @Transactional(noRollbackFor = {CreditManualResolutionException.class, ConflictException.class,
            IllegalArgumentException.class})
    public Receipt receive(String lenderRef, String channel, String submittedBy, JsonNode body) {
        activeLender(lenderRef);
        String type = text(body, "fileType");
        type = type == null ? null : type.toUpperCase(Locale.ROOT);
        String reference = text(body, "fileReference");
        if (type == null || !Set.of(BALANCE, SETTLEMENT).contains(type)) {
            throw new IllegalArgumentException("fileType must be BALANCE or SETTLEMENT.");
        }
        if (reference == null || reference.length() > 60) {
            throw new IllegalArgumentException("Give the file's reference (up to 60 characters).");
        }
        String payloadHash = sha256(body.toString());
        LenderFile processed = em.createQuery("select f from LenderFile f where f.lenderRef = :l and f.fileType = :t"
                        + " and f.fileReference = :r and f.status = :s", LenderFile.class)
                .setParameter("l", lenderRef).setParameter("t", type).setParameter("r", reference)
                .setParameter("s", PROCESSED).getResultStream().findFirst().orElse(null);
        if (processed != null) {
            if (processed.payloadSha256.equals(payloadHash)) {
                return receipt(processed, true);
            }
            throw new ConflictException("A different " + type.toLowerCase(Locale.ROOT) + " file was already processed"
                    + " under reference " + reference + " (" + processed.ref + "). Send corrections under a new"
                    + " reference.");
        }
        LenderFile f = new LenderFile();
        f.ref = numbers.next("LFL-", 6, () -> 0);
        f.lenderRef = lenderRef;
        f.fileType = type;
        f.fileReference = reference;
        f.channel = channel;
        f.submittedBy = submittedBy;
        f.receivedAt = LocalDateTime.now();
        f.payloadSha256 = payloadHash;
        JsonNode records = body.get("records");
        f.recordCount = records != null && records.isArray() ? records.size() : 0;
        String problem = check(type, body, records, f);
        if (problem != null) {
            f.status = REJECTED;
            f.rejectionReason = problem.length() > 1000 ? problem.substring(0, 1000) : problem;
            em.persist(f);
            audit.record(submittedBy, "Lender file rejected", "Lender", lenderRef, f.ref + " " + type + " " + reference
                    + ": " + f.rejectionReason);
            return receipt(f, false);
        }
        CreditViews.BatchResult result = BALANCE.equals(type)
                ? credit.applyBalanceRows(lenderRef, reference, records, submittedBy)
                : credit.applySettlementRows(lenderRef, reference, records, submittedBy);
        f.status = PROCESSED;
        f.applied = result.applied();
        f.duplicates = result.duplicates();
        f.held = result.conflicts();
        f.unknown = result.unknown();
        String json = mapper.valueToTree(result.results()).toString();
        f.resultJson = json.length() <= 4000 ? json : json.substring(0, 3990) + "…\"]";
        em.persist(f);
        audit.record(submittedBy, "Lender file processed", "Lender", lenderRef, f.ref + " " + type + " " + reference
                + " via " + channel + ": " + f.applied + " applied, " + f.duplicates + " duplicate, " + f.held
                + " held, " + f.unknown + " unknown");
        return receipt(f, false);
    }

    /** Every file received from lenders, newest first (staff), or one lender's (portal and API). */
    @Transactional(readOnly = true)
    public List<Receipt> files(String lenderRef) {
        return em.createQuery("select f from LenderFile f order by f.id desc", LenderFile.class).setMaxResults(500)
                .getResultStream().filter(f -> lenderRef == null || lenderRef.equals(f.lenderRef))
                .map(f -> receipt(f, false)).toList();
    }

    @Transactional(readOnly = true)
    public List<Receipt> staffFiles(String lenderRef) {
        staff("READ_CREDIT");
        return files(lenderRef == null || lenderRef.isBlank() ? null : lenderRef);
    }

    @Transactional(readOnly = true)
    public Receipt file(String lenderRef, String ref) {
        LenderFile f = em.createQuery("select f from LenderFile f where f.ref = :ref", LenderFile.class)
                .setParameter("ref", ref).getResultStream().findFirst().orElse(null);
        if (f == null || (lenderRef != null && !lenderRef.equals(f.lenderRef))) {
            throw new NotFoundException("Lender file " + ref + " not found");
        }
        return receipt(f, false);
    }

    /** The whole-file checks; the first problem found, or null. Nothing is applied when there is one. */
    private String check(String type, JsonNode body, JsonNode records, LenderFile f) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        String effective = text(body, "effectiveDate");
        if (effective == null) {
            return "The file needs its effectiveDate (the date its figures are as at).";
        }
        try {
            f.effectiveDate = LocalDate.parse(effective);
        } catch (DateTimeParseException ex) {
            return "effectiveDate must be a date like 2026-11-30.";
        }
        if (f.effectiveDate.isAfter(today)) {
            return "The file is dated " + f.effectiveDate + ", in the future.";
        }
        if (f.effectiveDate.isBefore(today.minusDays(maxAgeDays))) {
            return "The file is dated " + f.effectiveDate + ", more than " + maxAgeDays + " days ago; send a current"
                    + " file.";
        }
        if (records == null || !records.isArray() || records.isEmpty()) {
            return "The file has no records.";
        }
        if (records.size() > MAX_RECORDS) {
            return "The file has " + records.size() + " records; send at most " + MAX_RECORDS + " per file.";
        }
        if (!body.hasNonNull("recordCount") || body.get("recordCount").asInt(-1) != records.size()) {
            return "The file states " + (body.hasNonNull("recordCount") ? body.get("recordCount").asText() : "no")
                    + " records but carries " + records.size() + ".";
        }
        BigDecimal stated;
        try {
            stated = Money.of(new BigDecimal(body.path("controlTotal").asText()));
        } catch (NumberFormatException ex) {
            return "The file needs its controlTotal (the sum of the "
                    + (BALANCE.equals(type) ? "balances" : "settlement amounts") + ").";
        }
        f.controlTotal = stated;
        BigDecimal total = BigDecimal.ZERO;
        Set<String> loans = new HashSet<>();
        int line = 0;
        for (JsonNode r : records) {
            line++;
            String id = text(r, "lenderLoanId");
            if (id == null) {
                return "Record " + line + " has no lenderLoanId.";
            }
            if (!loans.add(id)) {
                return "Loan " + id + " appears more than once in the file (record " + line + ").";
            }
            String amountField = BALANCE.equals(type) ? "balance" : "settlementAmount";
            BigDecimal amount;
            try {
                amount = new BigDecimal(r.path(amountField).asText());
            } catch (NumberFormatException ex) {
                return "Record " + line + " (" + id + ") has no valid " + amountField + ".";
            }
            if (amount.signum() < 0) {
                return "Record " + line + " (" + id + ") has a negative " + amountField + ".";
            }
            total = total.add(amount);
            String dateField = BALANCE.equals(type) ? "effectiveDate" : "settlementDate";
            LocalDate date;
            try {
                date = LocalDate.parse(r.path(dateField).asText());
            } catch (DateTimeParseException ex) {
                return "Record " + line + " (" + id + ") has no valid " + dateField + ".";
            }
            if (date.isAfter(f.effectiveDate)) {
                return "Record " + line + " (" + id + ") is dated " + date + ", after the file's effective date "
                        + f.effectiveDate + ".";
            }
            if (SETTLEMENT.equals(type) && text(r, "settlementReference") == null) {
                return "Record " + line + " (" + id + ") has no settlementReference.";
            }
        }
        if (Money.of(total).compareTo(stated) != 0) {
            return "The records add up to " + Money.text(total) + " but the file's control total is "
                    + Money.text(stated) + ".";
        }
        return null;
    }

    private Receipt receipt(LenderFile f, boolean replayed) {
        JsonNode results = null;
        if (f.resultJson != null) {
            try {
                results = mapper.readTree(f.resultJson);
            } catch (com.fasterxml.jackson.core.JsonProcessingException truncated) {
                results = mapper.getNodeFactory().textNode(f.resultJson);
            }
        }
        String message = REJECTED.equals(f.status) ? "File " + f.fileReference + " rejected, nothing applied: "
                + f.rejectionReason : (replayed ? "Already processed as " + f.ref + ": nothing applied again. " : "")
                + f.applied + " applied, " + f.duplicates + " duplicate, " + f.held + " held, " + f.unknown + " unknown.";
        return new Receipt(f.ref, f.lenderRef, f.fileType, f.fileReference, f.channel, f.submittedBy, f.receivedAt,
                f.effectiveDate, f.recordCount, f.controlTotal, f.status, f.applied, f.duplicates, f.held, f.unknown,
                f.rejectionReason, results, replayed, message);
    }

    private CreditRecords.Lender activeLender(String ref) {
        CreditRecords.Lender lender = em.createQuery("select l from Lender l where l.ref = :ref",
                CreditRecords.Lender.class).setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Lender " + ref + " not found"));
        if (!lender.active) {
            throw new NoAuthorizationException("Lender " + ref + " is not active.");
        }
        return lender;
    }

    private java.util.Optional<ApiKey> key(String keyId) {
        return em.createQuery("select k from LenderApiKey k where k.keyId = :id", ApiKey.class)
                .setParameter("id", keyId).getResultStream().findFirst();
    }

    private AppUser staff(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    static KeyView view(ApiKey k) {
        return new KeyView(k.keyId, k.lenderRef, k.label, k.status, k.createdBy, k.createdAt, k.revokedBy, k.revokedAt,
                k.lastUsedAt);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }
}
