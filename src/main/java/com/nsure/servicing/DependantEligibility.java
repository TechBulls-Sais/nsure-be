package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.PolicyLifeCover;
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
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL04-005: the student, disability, stillbirth and extended-family eligibility rules a product supplies. A rule is
 * proposed and applies only once someone else approves it; a product without an approved rule of a type gives no such
 * eligibility. They are applied in the age reviews (a child past the review age continues only on an approved student
 * or disability basis, with its evidence, to the date the rule allows) and in additions (an extended-family member or
 * a stillborn child is added only as the product's rule allows).
 */
@Service
public class DependantEligibility {

    public static final String STUDENT = "STUDENT";
    public static final String DISABILITY = "DISABILITY";
    public static final String STILLBIRTH = "STILLBIRTH";
    public static final String EXTENDED_FAMILY = "EXTENDED_FAMILY";
    static final List<String> TYPES = List.of(STUDENT, DISABILITY, STILLBIRTH, EXTENDED_FAMILY);
    /** Relationships that are not the core family (main life, spouse, child). */
    static final Set<String> CORE = Set.of("main insured", "self", "spouse", "child");

    static final String PROPOSED = "PROPOSED";
    static final String APPROVED = "APPROVED";
    static final String REJECTED = "REJECTED";
    static final String RETIRED = "RETIRED";

    @Entity(name = "DependantEligibilityRule")
    @Table(name = "prod_dependant_eligibility")
    public static class Rule {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(nullable = false, length = 60)
        String product;
        @Column(name = "rule_type", nullable = false, length = 30)
        String ruleType;
        @Column(length = 300)
        String relationships;
        @Column(name = "max_age")
        Integer maxAge;
        @Column(name = "max_count")
        Integer maxCount;
        @Column(name = "min_gestation_weeks")
        Integer minGestationWeeks;
        @Column(name = "benefit_percent", precision = 7, scale = 2)
        BigDecimal benefitPercent;
        @Column(name = "evidence_required", length = 300)
        String evidenceRequired;
        @Column(name = "evidence_validity_months")
        Integer evidenceValidityMonths;
        @Column(length = 500)
        String description;
        @Column(nullable = false, length = 20)
        String status;
        @Column(name = "proposed_by", nullable = false, length = 100)
        String proposedBy;
        @Column(name = "proposed_at", nullable = false)
        LocalDateTime proposedAt;
        @Column(name = "decided_by", length = 100)
        String decidedBy;
        @Column(name = "decided_at")
        LocalDateTime decidedAt;
        @Column(name = "decision_note", length = 500)
        String decisionNote;

        boolean covers(String relationship) {
            return relationships == null || relationships.isBlank() || Arrays.stream(relationships.split(","))
                    .anyMatch(r -> r.trim().equalsIgnoreCase(relationship == null ? "" : relationship.trim()));
        }
    }

    public record RuleView(Long id, String product, String ruleType, List<String> relationships, Integer maxAge,
            Integer maxCount, Integer minGestationWeeks, BigDecimal benefitPercent, String evidenceRequired,
            Integer evidenceValidityMonths, String description, String status, String proposedBy,
            LocalDateTime proposedAt, String decidedBy, LocalDateTime decidedAt, String decisionNote) {
    }

    /** How a life continues on an approved basis: until when (null is the product's cessation age) and why. */
    public record Continuation(String basis, LocalDate until, String evidence) {
    }

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public DependantEligibility(EntityManager em, PlatformSecurityContext security, EvidenceChain audit) {
        this.em = em;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<RuleView> rules(String product) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return em.createQuery("select r from DependantEligibilityRule r order by r.product, r.ruleType, r.id desc",
                        Rule.class).getResultList().stream()
                .filter(r -> product == null || product.isBlank() || product.equals(r.product))
                .map(DependantEligibility::view).toList();
    }

    /** The product's approved rules, for the servicing view. */
    @Transactional(readOnly = true)
    public List<RuleView> approvedRules(String product) {
        return em.createQuery("select r from DependantEligibilityRule r where r.product = :p and r.status = :s"
                        + " order by r.ruleType", Rule.class)
                .setParameter("p", product).setParameter("s", APPROVED).getResultList().stream()
                .map(DependantEligibility::view).toList();
    }

    /**
     * {product, ruleType, relationships?, maxAge?, maxCount?, minGestationWeeks?, benefitPercent?, evidenceRequired,
     * evidenceValidityMonths?, description}: proposes a rule; it applies once a second person approves it.
     */
    @Transactional
    public RuleView propose(JsonNode body) {
        AppUser user = user();
        Rule r = new Rule();
        r.product = text(body, "product", 60, true);
        if (em.createQuery("select count(p) from InsuranceProduct p where p.name = :name", Long.class)
                .setParameter("name", r.product).getSingleResult() == 0) {
            throw new IllegalArgumentException(r.product + " is not a product.");
        }
        r.ruleType = text(body, "ruleType", 30, true).toUpperCase(Locale.ROOT);
        if (!TYPES.contains(r.ruleType)) {
            throw new IllegalArgumentException("ruleType must be one of " + String.join(", ", TYPES) + ".");
        }
        r.relationships = text(body, "relationships", 300, false);
        r.maxAge = integer(body, "maxAge");
        r.maxCount = integer(body, "maxCount");
        r.minGestationWeeks = integer(body, "minGestationWeeks");
        r.benefitPercent = body.hasNonNull("benefitPercent") && !body.get("benefitPercent").asText().isBlank()
                ? new BigDecimal(body.get("benefitPercent").asText().trim()).setScale(2, RoundingMode.HALF_UP) : null;
        r.evidenceRequired = text(body, "evidenceRequired", 300, true);
        r.evidenceValidityMonths = integer(body, "evidenceValidityMonths");
        r.description = text(body, "description", 500, true);
        switch (r.ruleType) {
            case STUDENT -> {
                if (r.maxAge == null || r.maxAge < 1 || r.maxAge > 40) {
                    throw new IllegalArgumentException("A student rule needs the age cover may continue to (1–40).");
                }
                if (r.evidenceValidityMonths == null || r.evidenceValidityMonths < 1) {
                    throw new IllegalArgumentException("A student rule needs how many months the enrolment evidence holds.");
                }
            }
            case STILLBIRTH -> {
                if (r.minGestationWeeks == null || r.minGestationWeeks < 12 || r.minGestationWeeks > 42) {
                    throw new IllegalArgumentException("A stillbirth rule needs the minimum weeks of pregnancy (12–42).");
                }
                if (r.benefitPercent == null || r.benefitPercent.signum() <= 0
                        || r.benefitPercent.compareTo(BigDecimal.valueOf(100)) > 0) {
                    throw new IllegalArgumentException("A stillbirth rule needs the percent of the child benefit (1–100).");
                }
            }
            case EXTENDED_FAMILY -> {
                if (r.relationships == null || r.maxAge == null || r.maxCount == null || r.maxCount < 1) {
                    throw new IllegalArgumentException("An extended-family rule needs its relationships, the oldest"
                            + " entry age and how many may be covered.");
                }
            }
            default -> {
                if (r.maxAge != null && (r.maxAge < 1 || r.maxAge > 120)) {
                    throw new IllegalArgumentException("The age must be 1–120.");
                }
            }
        }
        r.status = PROPOSED;
        r.proposedBy = user.getUsername();
        r.proposedAt = LocalDateTime.now();
        em.persist(r);
        em.flush();
        audit.record(user.getUsername(), "Eligibility rule proposed", "Product", r.product, r.ruleType + ": "
                + r.description);
        return view(r);
    }

    /** {approve, note}: someone other than the proposer approves (replacing the type's earlier rule) or rejects. */
    @Transactional
    public RuleView decide(Long id, JsonNode body) {
        AppUser user = user();
        Rule r = em.find(Rule.class, id);
        if (r == null) {
            throw new NotFoundException("Eligibility rule " + id + " not found");
        }
        if (!PROPOSED.equals(r.status)) {
            throw new ConflictException("This rule is already " + r.status.toLowerCase(Locale.ROOT) + ".");
        }
        if (user.getUsername().equalsIgnoreCase(r.proposedBy)) {
            throw new NoAuthorizationException("You proposed this rule, so someone else must approve it.");
        }
        String note = text(body, "note", 500, true);
        boolean approve = body.path("approve").asBoolean(false);
        if (approve) {
            for (Rule earlier : em.createQuery("select r from DependantEligibilityRule r where r.product = :p and"
                    + " r.ruleType = :t and r.status = :s", Rule.class).setParameter("p", r.product)
                    .setParameter("t", r.ruleType).setParameter("s", APPROVED).getResultList()) {
                earlier.status = RETIRED;
            }
        }
        r.status = approve ? APPROVED : REJECTED;
        r.decidedBy = user.getUsername();
        r.decidedAt = LocalDateTime.now();
        r.decisionNote = note;
        audit.record(user.getUsername(), "Eligibility rule " + r.status.toLowerCase(Locale.ROOT), "Product", r.product,
                r.ruleType + ": " + note);
        return view(r);
    }

    public Optional<Rule> approved(String product, String type) {
        return em.createQuery("select r from DependantEligibilityRule r where r.product = :p and r.ruleType = :t"
                        + " and r.status = :s order by r.id desc", Rule.class)
                .setParameter("p", product).setParameter("t", type).setParameter("s", APPROVED).setMaxResults(1)
                .getResultStream().findFirst();
    }

    /** What the child age review tells the reviewer: the bases this product approves, or that it approves none. */
    public String reviewNote(String product, int reviewAge) {
        List<String> bases = new java.util.ArrayList<>();
        approved(product, STUDENT).ifPresent(r -> bases.add("as a student to " + r.maxAge + " (" + r.evidenceRequired
                + ")"));
        approved(product, DISABILITY).ifPresent(r -> bases.add("on permanent disability"
                + (r.maxAge == null ? "" : " to " + r.maxAge) + " (" + r.evidenceRequired + ")"));
        return "Reaches " + reviewAge + ": " + (bases.isEmpty()
                ? product + " supplies no student or disability continuation, so cover ceases."
                : "cover may continue " + String.join(" or ", bases) + "; otherwise it ceases.");
    }

    /**
     * NS-IL04-005: a child continued past the review age on {@code basis}. Refused when the product supplies no
     * approved rule of that basis, the life's relationship is outside it, or no evidence is given.
     */
    public Continuation continuation(String product, PolicyLifeCover life, String basis, String evidence) {
        String type = basis == null ? null : basis.trim().toUpperCase(Locale.ROOT);
        if (!STUDENT.equals(type) && !DISABILITY.equals(type)) {
            throw new IllegalArgumentException("To continue cover, choose the approved basis: STUDENT or DISABILITY.");
        }
        Rule rule = approved(product, type).orElseThrow(() -> new IllegalArgumentException(product + " supplies no"
                + " approved " + type.toLowerCase(Locale.ROOT) + " continuation, so this life cannot continue on it."));
        if (!rule.covers(life.getLifeType())) {
            throw new IllegalArgumentException("The " + type.toLowerCase(Locale.ROOT) + " rule of " + product
                    + " applies to " + rule.relationships + ", not " + life.getLifeType() + ".");
        }
        if (evidence == null || evidence.trim().length() < 5) {
            throw new IllegalArgumentException("Record the evidence seen: " + rule.evidenceRequired + ".");
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate until = rule.maxAge == null || life.getDateOfBirth() == null ? null
                : life.getDateOfBirth().plusYears(rule.maxAge);
        if (until != null && !until.isAfter(today)) {
            throw new IllegalArgumentException(life.getFullName() + " is past the " + type.toLowerCase(Locale.ROOT)
                    + " age limit of " + rule.maxAge + ".");
        }
        if (STUDENT.equals(type) && rule.evidenceValidityMonths != null) {
            LocalDate confirmBy = today.plusMonths(rule.evidenceValidityMonths);
            until = until == null || confirmBy.isBefore(until) ? confirmBy : until;
        }
        return new Continuation(type, until, evidence.trim().length() > 300 ? evidence.trim().substring(0, 300)
                : evidence.trim());
    }

    /**
     * NS-IL04-005 additions: an extended-family member is added only within the product's approved rule
     * (relationships, oldest entry age, how many); a product without one supplies no extended-family cover.
     */
    public void checkExtendedFamily(String product, String relationship, LocalDate dateOfBirth, LocalDate on,
            long extendedAlready) {
        if (relationship == null || CORE.contains(relationship.trim().toLowerCase(Locale.ROOT))) {
            return;
        }
        Rule rule = approved(product, EXTENDED_FAMILY).orElseThrow(() -> new IllegalArgumentException(product
                + " supplies no extended-family cover, so a " + relationship + " cannot be added."));
        if (!rule.covers(relationship)) {
            throw new IllegalArgumentException(product + " covers extended family as " + rule.relationships + ", not "
                    + relationship + ".");
        }
        int age = Period.between(dateOfBirth, on).getYears();
        if (rule.maxAge != null && age > rule.maxAge) {
            throw new IllegalArgumentException("An extended-family member is added up to age " + rule.maxAge + "; "
                    + relationship + " is " + age + ".");
        }
        if (rule.maxCount != null && extendedAlready >= rule.maxCount) {
            throw new IllegalArgumentException(product + " covers at most " + rule.maxCount
                    + " extended-family members; the policy already has " + extendedAlready + ".");
        }
    }

    static boolean isExtended(String relationship) {
        return relationship != null && !CORE.contains(relationship.trim().toLowerCase(Locale.ROOT));
    }

    /** NS-IL04-005: a stillborn child is added only under the product's approved rule, at its share of the cover. */
    public Rule stillbirth(String product, String relationship, Integer gestationWeeks, String evidence) {
        Rule rule = approved(product, STILLBIRTH).orElseThrow(() -> new IllegalArgumentException(product
                + " supplies no stillbirth cover."));
        if (!rule.covers(relationship)) {
            throw new IllegalArgumentException("The stillbirth rule of " + product + " applies to " + rule.relationships
                    + ".");
        }
        if (gestationWeeks == null || gestationWeeks < rule.minGestationWeeks) {
            throw new IllegalArgumentException("Stillbirth cover needs at least " + rule.minGestationWeeks
                    + " weeks of pregnancy.");
        }
        if (evidence == null || evidence.trim().length() < 5) {
            throw new IllegalArgumentException("Record the evidence seen: " + rule.evidenceRequired + ".");
        }
        return rule;
    }

    static RuleView view(Rule r) {
        return new RuleView(r.id, r.product, r.ruleType, r.relationships == null || r.relationships.isBlank() ? List.of()
                : Arrays.stream(r.relationships.split(",")).map(String::trim).toList(), r.maxAge, r.maxCount,
                r.minGestationWeeks, r.benefitPercent, r.evidenceRequired, r.evidenceValidityMonths, r.description,
                r.status, r.proposedBy, r.proposedAt, r.decidedBy, r.decidedAt, r.decisionNote);
    }

    private AppUser user() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_BENEFIT_RULE");
        return user;
    }

    private static Integer integer(JsonNode body, String field) {
        return body.hasNonNull(field) && !body.get(field).asText().isBlank() ? body.get(field).asInt() : null;
    }

    private static String text(JsonNode body, String field, int max, boolean required) {
        String value = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if (value == null || value.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("Enter " + field + ".");
            }
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
