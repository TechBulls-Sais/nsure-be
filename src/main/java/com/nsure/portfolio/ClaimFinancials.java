package com.nsure.portfolio;

import com.nsure.common.Money;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claim money that is not yet paid (SH05): the case reserve, the per-life and policy benefit limits, the evidence
 * checklist and related claims on the same policy.
 */
@Component
public class ClaimFinancials {

    /** Benefit limits and their use for one claim's covered life and policy. */
    public record Limits(String lifeKey, BigDecimal lifeLimit, BigDecimal lifeUsed, BigDecimal policyLimit,
            BigDecimal policyUsed) {

        BigDecimal lifeRemaining() {
            return lifeLimit.subtract(lifeUsed);
        }

        BigDecimal policyRemaining() {
            return policyLimit.subtract(policyUsed);
        }
    }

    /** Claims on the same policy within this many days of each other, for the same life, may be one event. */
    static final int DUPLICATE_WINDOW_DAYS = 7;

    private final EntityManager em;
    private final Outbox outbox;

    /** PACK-FUN / RFP-ENDOW: accident uplift, additional life cover and savings value on a claim. */
    @org.springframework.beans.factory.annotation.Autowired
    private ProductOptions productOptions;

    /** The parts of what a claim pays beyond the cover claimed (accident uplift, additional life, savings value). */
    public ProductOptions.ClaimParts claimParts(InsuranceClaim claim, InsurancePolicy policy) {
        BigDecimal base = claim.getAmount() == null ? BigDecimal.ZERO : claim.getAmount();
        if (productOptions == null) {
            return new ProductOptions.ClaimParts(base, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null);
        }
        boolean main = claim.getCoveredLifeId() == null;
        if (!main) {
            PolicyLifeCover life = em.find(PolicyLifeCover.class, claim.getCoveredLifeId());
            main = life != null && life.isMainInsured();
        }
        // The base is the cover of the life claimed on the event date (the claim amount before any extras).
        BigDecimal cover = claim.getCoveredLifeId() == null ? sumAssuredOn(policy, date(claim.getEventDate()))
                : lives(policy).stream().filter(l -> l.getId().equals(claim.getCoveredLifeId())).findFirst()
                        .map(PolicyLifeCover::getCoverAmount).filter(a -> a != null && a.signum() > 0)
                        .orElse(sumAssuredOn(policy, date(claim.getEventDate())));
        return productOptions.claimParts(policy, claim.getClaimType(), claim.getCoveredLifeId(), main,
                cover == null ? base : cover);
    }

    /** The waiting period for an accident claim where the product covers accidents from day one, else null. */
    public Integer accidentWaitingDays(InsurancePolicy policy, String claimType) {
        return productOptions == null ? null : productOptions.accidentWaitingDays(policy.getProduct(), claimType);
    }

    public ClaimFinancials(EntityManager em, Outbox outbox) {
        this.em = em;
        this.outbox = outbox;
    }

    // ── reserve ──────────────────────────────────────────────────────────────────────────────────

    /** Moves the case reserve to {@code balance}, recording why (NS-SH05-003). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(InsuranceClaim claim, BigDecimal balance, String reason, String actor) {
        BigDecimal before = claim.getReserveAmount() == null ? BigDecimal.ZERO : claim.getReserveAmount();
        BigDecimal after = balance.setScale(2, java.math.RoundingMode.HALF_UP);
        if (before.compareTo(after) == 0) {
            return;
        }
        claim.setReserveAmount(after);
        em.persist(new ClaimLedgers.ReserveMovement(claim.getRef(), after.subtract(before), after, reason,
                actor == null ? WorkflowHistory.SYSTEM : actor));
    }

    public List<ClaimLedgers.ReserveMovement> movements(String claimRef) {
        return em.createQuery("select m from ClaimReserveMovement m where m.claimRef = :ref order by m.id",
                ClaimLedgers.ReserveMovement.class).setParameter("ref", claimRef).getResultList();
    }

    // ── limits ───────────────────────────────────────────────────────────────────────────────────

    public Limits limits(InsuranceClaim claim, InsurancePolicy policy) {
        String lifeKey = lifeKey(claim);
        Long lifeId = lifeId(claim);
        BigDecimal lifeLimit = policy.getAmount();
        BigDecimal livesTotal = BigDecimal.ZERO;
        for (PolicyLifeCover life : lives(policy)) {
            livesTotal = livesTotal.add(life.getCoverAmount() == null ? BigDecimal.ZERO : life.getCoverAmount());
            if (life.getId().equals(lifeId) && life.getCoverAmount() != null && life.getCoverAmount().signum() > 0) {
                lifeLimit = life.getCoverAmount();
            }
        }
        BigDecimal policyLimit = policy.getAmount().max(livesTotal);
        if (claim.getClaimType() != null) {
            // PACK-FUN / RFP-ENDOW: the accident uplift and additional life cover raise this claim's limits by as much.
            BigDecimal extra = claimParts(claim, policy).extra();
            lifeLimit = lifeLimit.add(extra);
            policyLimit = policyLimit.add(extra);
        }
        return new Limits(lifeKey, lifeLimit, used(policy.getRef(), lifeKey), policyLimit, used(policy.getRef(), null));
    }

    /**
     * Reserves {@code amount} against the claim's life and policy limits (NS-SH05-005, AT-SH05-02). The policy row
     * is locked first, so two approvals on one policy run one after the other and cannot both use the same room.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveLimit(InsuranceClaim claim, InsurancePolicy policy, BigDecimal amount, String actor) {
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        Limits limits = limits(claim, policy);
        if (amount.compareTo(limits.lifeRemaining()) > 0) {
            throw new IllegalArgumentException("A payout of " + Money.display(amount) + " is more than the "
                    + Money.display(limits.lifeRemaining()) + " left of " + nameOf(claim) + "'s benefit limit.");
        }
        if (amount.compareTo(limits.policyRemaining()) > 0) {
            throw new IllegalArgumentException("A payout of " + Money.display(amount) + " is more than the "
                    + Money.display(limits.policyRemaining()) + " left of policy " + policy.getRef() + "'s limit.");
        }
        em.persist(new ClaimLedgers.LimitEntry(policy.getRef(), limits.lifeKey(), claim.getRef(),
                ClaimLedgers.LimitEntry.RESERVED, amount, actor == null ? WorkflowHistory.SYSTEM : actor));
    }

    /** What the claim still holds reserved against its limits (reserved minus released). */
    public BigDecimal reservedLimit(String claimRef) {
        BigDecimal reserved = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claimRef)) {
            reserved = ClaimLedgers.LimitEntry.RESERVED.equals(e.getEntry()) ? reserved.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.RELEASED.equals(e.getEntry()) ? reserved.subtract(e.getAmount()) : reserved;
        }
        return reserved;
    }

    /** Gives back a reservation that will not be paid (an approval set aside on reopening, NS-SH05-005). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseLimit(InsuranceClaim claim, String actor) {
        BigDecimal reserved = reservedLimit(claim.getRef());
        if (reserved.signum() > 0) {
            em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                    ClaimLedgers.LimitEntry.RELEASED, reserved, actor == null ? WorkflowHistory.SYSTEM : actor));
        }
    }

    /** The settled payout uses the limit for good: the reservation is released and the paid amount consumed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void consume(InsuranceClaim claim, String actor) {
        BigDecimal reserved = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claim.getRef())) {
            reserved = ClaimLedgers.LimitEntry.RESERVED.equals(e.getEntry()) ? reserved.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.RELEASED.equals(e.getEntry()) ? reserved.subtract(e.getAmount()) : reserved;
        }
        String who = actor == null ? WorkflowHistory.SYSTEM : actor;
        if (reserved.signum() > 0) {
            em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                    ClaimLedgers.LimitEntry.RELEASED, reserved, who));
        }
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.CONSUMED, claim.getPayoutAmount(), who));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("claimRef", claim.getRef());
        data.put("policyRef", claim.getPolicyRef());
        data.put("lifeKey", lifeKey(claim));
        data.put("amount", claim.getPayoutAmount().toPlainString());
        outbox.publish(Events.BENEFIT_LIMIT_CONSUMED, claim.getPolicyRef(), data, who);
    }

    /**
     * A settled payout came back (§09, NS-SH05-005): the consumption is reversed by a corrective entry that names the
     * returned instruction, and the amount is reserved again, because the benefit is still owed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reverseConsumption(InsuranceClaim claim, String instructionRef, String actor) {
        String who = actor == null ? WorkflowHistory.SYSTEM : actor;
        BigDecimal consumed = BigDecimal.ZERO;
        for (ClaimLedgers.LimitEntry e : entries(claim.getRef())) {
            consumed = ClaimLedgers.LimitEntry.CONSUMED.equals(e.getEntry()) ? consumed.add(e.getAmount())
                    : ClaimLedgers.LimitEntry.REVERSED.equals(e.getEntry()) ? consumed.subtract(e.getAmount()) : consumed;
        }
        if (consumed.signum() <= 0) {
            return;
        }
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.REVERSED, consumed, who));
        em.persist(new ClaimLedgers.LimitEntry(claim.getPolicyRef(), lifeKey(claim), claim.getRef(),
                ClaimLedgers.LimitEntry.RESERVED, consumed, who));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("claimRef", claim.getRef());
        data.put("policyRef", claim.getPolicyRef());
        data.put("lifeKey", lifeKey(claim));
        data.put("amount", consumed.negate().toPlainString());
        data.put("reversalOf", instructionRef);
        outbox.publish(Events.BENEFIT_LIMIT_CONSUMED, claim.getPolicyRef(), data, who);
    }

    // ── the benefit calculation (NS-SH03-004, NS-SH05-002) ───────────────────────────────────────

    /** One step of a claim's benefit calculation: a signed amount and why. */
    public record CalcLine(String label, BigDecimal amount, String reason) {
    }

    /**
     * What a claim is eligible for, separate from the decision on it: the sum assured in force on the event date,
     * less deductions (premiums that fell due on or before the event and were unpaid), capped by what is left of the
     * life and policy limits. {@code exclusions} are the underwriting terms on the policy the approver must consider.
     */
    public record Calculation(LocalDate eventDate, BigDecimal sumAssured, String sumAssuredBasis, List<CalcLine> lines,
            BigDecimal deductions, BigDecimal eligible, BigDecimal limitRemaining, BigDecimal mostPayable,
            String exclusions, String version) {
    }

    /** Version of the claim calculation rules; stored with every decision's trace. */
    static final String CALCULATION_VERSION = "claim-calc-1 (demo default: outstanding premium deducted, D06/D07)";

    public Calculation calculation(InsuranceClaim claim, InsurancePolicy policy) {
        LocalDate event = date(claim.getEventDate());
        List<CalcLine> lines = new ArrayList<>();
        BigDecimal sumAssured = claim.getAmount() == null ? BigDecimal.ZERO : claim.getAmount();
        String basis = claim.getCoveredLifeId() != null ? "Cover of " + nameOf(claim) + " on the policy"
                : "Sum assured in force on " + event;
        ProductOptions.ClaimParts parts = claimParts(claim, policy);
        if (parts.basis() != null && parts.extra().signum() > 0) {
            basis = basis + " (" + parts.basis() + ")";
        }
        lines.add(new CalcLine("Sum assured on the event date", sumAssured, basis));
        BigDecimal deductions = BigDecimal.ZERO;
        if (event != null && policy.getNextPremiumDue() != null && !policy.getNextPremiumDue().isAfter(event)
                && policy.getPremium() != null && policy.getPremium().signum() > 0) {
            int months = switch (policy.getPremiumFrequency() == null ? "Monthly" : policy.getPremiumFrequency()) {
                case "Annually", "Annual", "Yearly" -> 12;
                case "Quarterly" -> 3;
                case "Semi-annually", "Half-yearly" -> 6;
                default -> 1;
            };
            int unpaid = 0;
            LocalDate due = policy.getNextPremiumDue();
            while (!due.isAfter(event) && unpaid < 24) {
                unpaid++;
                due = due.plusMonths(months);
            }
            deductions = policy.getPremium().multiply(BigDecimal.valueOf(unpaid));
            lines.add(new CalcLine("Outstanding premium", deductions.negate(), unpaid + " premium(s) of "
                    + Money.display(policy.getPremium()) + " due from " + policy.getNextPremiumDue()
                    + " on or before the event and unpaid (deducted: demo rule)"));
        }
        BigDecimal eligible = sumAssured.subtract(deductions).max(BigDecimal.ZERO).setScale(2, java.math.RoundingMode.HALF_UP);
        lines.add(new CalcLine("Eligible amount", eligible, "Sum assured less deductions"));
        Limits limits = limits(claim, policy);
        BigDecimal held = reservedLimit(claim.getRef());
        BigDecimal remaining = limits.lifeRemaining().min(limits.policyRemaining()).add(held);
        BigDecimal most = eligible.min(remaining.max(BigDecimal.ZERO));
        if (most.compareTo(eligible) < 0) {
            lines.add(new CalcLine("Limit cap", most.subtract(eligible), "Only " + Money.display(remaining)
                    + " is left of the life and policy benefit limits"));
        }
        String exclusions = policy.getUwTerms() == null || policy.getUwTerms().isBlank() ? null : policy.getUwTerms();
        return new Calculation(event, sumAssured, basis, lines, deductions, eligible, remaining, most, exclusions,
                CALCULATION_VERSION);
    }

    /**
     * The sum assured in force on the event date (NS-SH05-002): the policy's amount as it stands, unless an applied
     * endorsement changed it after the event, in which case the earliest such change's previous amount applies.
     */
    public BigDecimal sumAssuredOn(InsurancePolicy policy, LocalDate event) {
        if (event == null) {
            return policy.getAmount();
        }
        @SuppressWarnings("unchecked")
        List<BigDecimal> before = em.createNativeQuery("select old_sum_assured from pol_endorsement where policy_ref = ?1"
                        + " and applied_at is not null and old_sum_assured is not null and new_sum_assured is not null"
                        + " and effective_date > ?2 order by effective_date, id")
                .setParameter(1, policy.getRef()).setParameter(2, event).setMaxResults(1).getResultList();
        return before.isEmpty() || before.get(0) == null ? policy.getAmount()
                : new BigDecimal(before.get(0).toString());
    }

    /** Limit entries of a claim, oldest first, for its ledger view. */
    public List<ClaimLedgers.LimitEntry> limitEntries(String claimRef) {
        return entries(claimRef);
    }

    // ── evidence and related claims ──────────────────────────────────────────────────────────────

    /** The claim type's evidence checklist, each item marked received when a current document of that type is on file. */
    public List<PortfolioViews.EvidenceItem> evidence(InsuranceClaim claim) {
        List<String> received = claim.getId() == null ? List.of() : em.createQuery(
                        "select d.documentType from ClaimDocument d where d.claimId = :id and d.status <> 'SUPERSEDED'",
                        String.class)
                .setParameter("id", claim.getId()).getResultList();
        List<PortfolioViews.EvidenceItem> items = new ArrayList<>();
        for (ClaimLedgers.EvidenceRequirement r : em.createQuery("select r from ClaimEvidenceRequirement r"
                        + " where r.claimType = :type and (r.product is null or r.product = :product)"
                        + " order by r.displayOrder", ClaimLedgers.EvidenceRequirement.class)
                .setParameter("type", claim.getClaimType()).setParameter("product", claim.getProduct())
                .getResultList()) {
            items.add(new PortfolioViews.EvidenceItem(r.getDocumentType(), r.isMandatory(),
                    received.contains(r.getDocumentType())));
        }
        return items;
    }

    public List<String> missingMandatory(InsuranceClaim claim) {
        return evidence(claim).stream().filter(i -> i.mandatory() && !i.received())
                .map(PortfolioViews.EvidenceItem::documentType).toList();
    }

    /** Other claims on the policy; one for the same life within a week of this event may be the same event. */
    public List<PortfolioViews.RelatedClaim> related(InsuranceClaim claim) {
        if (claim.getPolicyRef() == null) {
            return List.of();
        }
        LocalDate event = date(claim.getEventDate());
        List<PortfolioViews.RelatedClaim> related = new ArrayList<>();
        for (InsuranceClaim other : em.createQuery("select c from InsuranceClaim c where c.policyRef = :policy"
                        + " and c.ref <> :ref order by c.id", InsuranceClaim.class)
                .setParameter("policy", claim.getPolicyRef()).setParameter("ref", claim.getRef()).getResultList()) {
            LocalDate otherEvent = date(other.getEventDate());
            boolean sameLife = lifeKey(other).equals(lifeKey(claim));
            boolean close = event != null && otherEvent != null
                    && Math.abs(ChronoUnit.DAYS.between(event, otherEvent)) <= DUPLICATE_WINDOW_DAYS;
            ClaimLedgers.Link link = link(claim.getRef(), other.getRef());
            // A person's link decides: same event stays flagged, a confirmed separate benefit is not a duplicate.
            boolean possible = link == null ? sameLife && close : ClaimLedgers.Link.SAME_EVENT.equals(link.getType());
            related.add(new PortfolioViews.RelatedClaim(other.getRef(), other.getStatus(), other.getEventDate(),
                    nameOf(other), other.getClaimType(), possible, link == null ? null : link.getType(),
                    link == null ? null : link.getNote(), link == null ? null : link.getLinkedBy()));
        }
        return related;
    }

    // ── list views: the same evidence and related-claim answers for many claims in a fixed number of queries ──

    /** What {@link #evidence(InsuranceClaim, ListContext)} and {@link #related(InsuranceClaim, ListContext)} read. */
    public record ListContext(Map<Long, List<String>> received, List<ClaimLedgers.EvidenceRequirement> requirements,
            Map<String, List<InsuranceClaim>> claimsByPolicy, Map<String, ClaimLedgers.Link> links,
            Map<String, String> lifeKeys) {
    }

    /** Loads, in four queries whatever the number of claims, what the evidence and related views of these need. */
    public ListContext listContext(List<InsuranceClaim> claims) {
        List<Long> ids = claims.stream().map(InsuranceClaim::getId).filter(java.util.Objects::nonNull).toList();
        Map<Long, List<String>> received = new java.util.HashMap<>();
        if (!ids.isEmpty()) {
            for (Object[] row : em.createQuery("select d.claimId, d.documentType from ClaimDocument d"
                            + " where d.claimId in :ids and d.status <> 'SUPERSEDED'", Object[].class)
                    .setParameter("ids", ids).getResultList()) {
                received.computeIfAbsent((Long) row[0], k -> new ArrayList<>()).add((String) row[1]);
            }
        }
        List<ClaimLedgers.EvidenceRequirement> requirements = em.createQuery("select r from ClaimEvidenceRequirement r"
                + " order by r.displayOrder, r.id", ClaimLedgers.EvidenceRequirement.class).getResultList();
        List<String> policies = claims.stream().map(InsuranceClaim::getPolicyRef).filter(java.util.Objects::nonNull)
                .distinct().toList();
        Map<String, List<InsuranceClaim>> byPolicy = new java.util.HashMap<>();
        Map<String, ClaimLedgers.Link> links = new java.util.HashMap<>();
        if (!policies.isEmpty()) {
            for (InsuranceClaim c : em.createQuery("select c from InsuranceClaim c where c.policyRef in :policies"
                    + " order by c.id", InsuranceClaim.class).setParameter("policies", policies).getResultList()) {
                byPolicy.computeIfAbsent(c.getPolicyRef(), k -> new ArrayList<>()).add(c);
            }
            List<String> refs = byPolicy.values().stream().flatMap(List::stream).map(InsuranceClaim::getRef).toList();
            // Ascending id, so the latest link for a pair is the one kept (as link() picks the highest id).
            for (ClaimLedgers.Link l : em.createQuery("select l from ClaimLink l where l.claimRef in :refs"
                    + " and l.relatedRef in :refs order by l.id", ClaimLedgers.Link.class)
                    .setParameter("refs", refs).getResultList()) {
                links.put(pair(l.getClaimRef(), l.getRelatedRef()), l);
            }
        }
        return new ListContext(received, requirements, byPolicy, links, lifeKeys(byPolicy));
    }

    /** {@link #lifeKey} of every claim given, keyed by claim reference, in at most two queries. */
    private Map<String, String> lifeKeys(Map<String, List<InsuranceClaim>> byPolicy) {
        List<InsuranceClaim> all = byPolicy.values().stream().flatMap(List::stream).toList();
        Map<String, Long> mainLife = new java.util.HashMap<>();
        List<String> unnamed = all.stream().filter(c -> c.getCoveredLifeId() == null).map(InsuranceClaim::getPolicyRef)
                .distinct().toList();
        if (!unnamed.isEmpty()) {
            for (Object[] row : em.createQuery("select l.policy.ref, l.id from PolicyLifeCover l where l.policy.ref in :refs"
                    + " and l.relationship.selfRelationship = true order by l.id", Object[].class)
                    .setParameter("refs", unnamed).getResultList()) {
                mainLife.putIfAbsent((String) row[0], (Long) row[1]);
            }
        }
        Map<Long, Long> person = new java.util.HashMap<>();
        List<Long> lives = java.util.stream.Stream.concat(
                all.stream().map(InsuranceClaim::getCoveredLifeId), mainLife.values().stream())
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (!lives.isEmpty()) {
            for (PolicyLifeCover row : em.createQuery("select l from PolicyLifeCover l where l.id in :ids",
                    PolicyLifeCover.class).setParameter("ids", lives).getResultList()) {
                person.put(row.getId(), row.getPersonId());
            }
        }
        Map<String, String> keys = new java.util.HashMap<>();
        for (InsuranceClaim c : all) {
            Long life = c.getCoveredLifeId() != null ? c.getCoveredLifeId() : mainLife.get(c.getPolicyRef());
            keys.put(c.getRef(), life == null ? "PRINCIPAL" : "LIFE-" + person.getOrDefault(life, life));
        }
        return keys;
    }

    /** {@link #evidence(InsuranceClaim)} answered from a {@link ListContext}. */
    public List<PortfolioViews.EvidenceItem> evidence(InsuranceClaim claim, ListContext context) {
        List<String> received = claim.getId() == null ? List.of() : context.received().getOrDefault(claim.getId(), List.of());
        List<PortfolioViews.EvidenceItem> items = new ArrayList<>();
        for (ClaimLedgers.EvidenceRequirement r : context.requirements()) {
            // As the query: claim type equal (never null) and the product unset or equal.
            if (claim.getClaimType() == null || !claim.getClaimType().equals(r.getClaimType())
                    || (r.getProduct() != null && !r.getProduct().equals(claim.getProduct()))) {
                continue;
            }
            items.add(new PortfolioViews.EvidenceItem(r.getDocumentType(), r.isMandatory(),
                    received.contains(r.getDocumentType())));
        }
        return items;
    }

    /** {@link #related(InsuranceClaim)} answered from a {@link ListContext}. */
    public List<PortfolioViews.RelatedClaim> related(InsuranceClaim claim, ListContext context) {
        if (claim.getPolicyRef() == null) {
            return List.of();
        }
        LocalDate event = date(claim.getEventDate());
        List<PortfolioViews.RelatedClaim> related = new ArrayList<>();
        for (InsuranceClaim other : context.claimsByPolicy().getOrDefault(claim.getPolicyRef(), List.of())) {
            if (other.getRef().equals(claim.getRef())) {
                continue;
            }
            LocalDate otherEvent = date(other.getEventDate());
            boolean sameLife = context.lifeKeys().get(other.getRef()).equals(context.lifeKeys().get(claim.getRef()));
            boolean close = event != null && otherEvent != null
                    && Math.abs(ChronoUnit.DAYS.between(event, otherEvent)) <= DUPLICATE_WINDOW_DAYS;
            ClaimLedgers.Link link = context.links().get(pair(claim.getRef(), other.getRef()));
            boolean possible = link == null ? sameLife && close : ClaimLedgers.Link.SAME_EVENT.equals(link.getType());
            related.add(new PortfolioViews.RelatedClaim(other.getRef(), other.getStatus(), other.getEventDate(),
                    nameOf(other), other.getClaimType(), possible, link == null ? null : link.getType(),
                    link == null ? null : link.getNote(), link == null ? null : link.getLinkedBy()));
        }
        return related;
    }

    private static String pair(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    /** The link between two claims, whichever way it was recorded. */
    ClaimLedgers.Link link(String claimRef, String otherRef) {
        return em.createQuery("select l from ClaimLink l where (l.claimRef = :a and l.relatedRef = :b)"
                        + " or (l.claimRef = :b and l.relatedRef = :a) order by l.id desc", ClaimLedgers.Link.class)
                .setParameter("a", claimRef).setParameter("b", otherRef).setMaxResults(1).getResultStream()
                .findFirst().orElse(null);
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    List<PolicyLifeCover> lives(InsurancePolicy policy) {
        return em.createQuery("select l from PolicyLifeCover l where l.policy = :policy order by l.displayOrder",
                PolicyLifeCover.class).setParameter("policy", policy).getResultList();
    }

    /**
     * The person a claim is for, keyed by person rather than by how the claim named them (NS-IL04-004, NS-SH05-005):
     * a claim that names no life is for the main insured, which is the same counter as a claim naming them. Only a
     * policy with no covered-life rows uses "PRINCIPAL".
     */
    String lifeKey(InsuranceClaim claim) {
        Long life = lifeId(claim);
        if (life == null) {
            return "PRINCIPAL";
        }
        // NS-IL04-004, AT-IL04-02: a person removed and added again continues their first row's counter, so
        // re-enrolment never resets what they have already used.
        PolicyLifeCover row = em.find(PolicyLifeCover.class, life);
        return "LIFE-" + (row == null ? life : row.getPersonId());
    }

    /** The covered-life row a claim is for: the one it names, else the policy's main insured life, if any. */
    private Long lifeId(InsuranceClaim claim) {
        if (claim.getCoveredLifeId() != null || claim.getPolicyRef() == null) {
            return claim.getCoveredLifeId();
        }
        return em.createQuery("select l.id from PolicyLifeCover l where l.policy.ref = :ref"
                        + " and l.relationship.selfRelationship = true order by l.id", Long.class)
                .setParameter("ref", claim.getPolicyRef()).setMaxResults(1).getResultStream().findFirst().orElse(null);
    }

    private static String nameOf(InsuranceClaim claim) {
        return claim.getCoveredLifeName() == null ? claim.getCustomerName() : claim.getCoveredLifeName();
    }

    private List<ClaimLedgers.LimitEntry> entries(String claimRef) {
        return em.createQuery("select e from ClaimLimitEntry e where e.claimRef = :ref order by e.id",
                ClaimLedgers.LimitEntry.class).setParameter("ref", claimRef).getResultList();
    }

    private BigDecimal used(String policyRef, String lifeKey) {
        BigDecimal total = BigDecimal.ZERO;
        for (Object[] row : em.createQuery("select e.entry, sum(e.amount) from ClaimLimitEntry e"
                        + " where e.policyRef = :policy and (:life is null or e.lifeKey = :life) group by e.entry",
                        Object[].class)
                .setParameter("policy", policyRef).setParameter("life", lifeKey).getResultList()) {
            BigDecimal sum = (BigDecimal) row[1];
            total = ClaimLedgers.LimitEntry.RELEASED.equals(row[0]) || ClaimLedgers.LimitEntry.REVERSED.equals(row[0])
                    ? total.subtract(sum) : total.add(sum);
        }
        return total;
    }

    private static LocalDate date(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDate.parse(value.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }
}
