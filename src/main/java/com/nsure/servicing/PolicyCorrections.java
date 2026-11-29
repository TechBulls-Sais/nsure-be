package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyLifeCover;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.portfolio.ReferenceNumbers;
import com.nsure.portfolio.WorkflowHistory;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import com.nsure.servicing.ServicingRecords.Endorsement;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL03-006: an erroneous policy transaction (an applied endorsement) is reversed by an approved corrective event,
 * never by editing it away. One person asks with a reason, someone else with approval authority approves; the
 * endorsement's change is undone from what it recorded it replaced, the premium adjustment it billed is billed back
 * (reconciled: original + reversal = 0), PolicyChanged is published so the downstream ledgers and reinsurance follow,
 * and the schedule is reissued. Issued documents and the endorsement itself stay on the record, marked reversed.
 */
@Service
public class PolicyCorrections {

    static final String PENDING = "PENDING_APPROVAL";
    static final String APPLIED = "APPLIED";
    static final String REJECTED = "REJECTED";
    static final String REVERSED = "REVERSED";
    /** The endorsement types whose effect can be undone exactly from what they recorded. */
    static final Set<String> REVERSIBLE = Set.of(ServicingService.PAYER, ServicingService.CONTACT,
            ServicingService.OWNERSHIP, ServicingService.SUM_ASSURED, ServicingService.FREQUENCY,
            ServicingService.ADD_LIFE, ServicingService.REMOVE_LIFE, ServicingService.RIDER,
            ServicingService.RIDER_REMOVAL, ServicingService.BENEFICIARY);

    @Entity(name = "PolicyCorrection")
    @Table(name = "pol_correction")
    public static class Correction {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "record_ref", nullable = false, length = 20)
        String ref;
        @Column(name = "policy_ref", nullable = false, length = 20)
        String policyRef;
        @Column(name = "endorsement_ref", nullable = false, length = 20)
        String endorsementRef;
        @Column(name = "endorsement_type", nullable = false, length = 30)
        String endorsementType;
        @Column(nullable = false, length = 500)
        String reason;
        @Column(nullable = false, length = 20)
        String status;
        @Column(name = "before_summary", length = 1000)
        String beforeSummary;
        @Column(name = "after_summary", length = 1000)
        String afterSummary;
        @Column(name = "requested_by", nullable = false, length = 100)
        String requestedBy;
        @Column(name = "requested_at", nullable = false)
        LocalDateTime requestedAt;
        @Column(name = "decided_by", length = 100)
        String decidedBy;
        @Column(name = "decided_at")
        LocalDateTime decidedAt;
        @Column(name = "decision_note", length = 500)
        String decisionNote;
        @Column(name = "original_adjustment", precision = 19, scale = 2)
        BigDecimal originalAdjustment;
        @Column(name = "reversal_adjustment", precision = 19, scale = 2)
        BigDecimal reversalAdjustment;
        @Column(name = "instalment_ref", length = 20)
        String instalmentRef;
        @Column(name = "reconciliation_note", length = 500)
        String reconciliationNote;
    }

    public record CorrectionView(String ref, String policyRef, String endorsementRef, String endorsementType,
            String reason, String status, String before, String after, String requestedBy, LocalDateTime requestedAt,
            String decidedBy, LocalDateTime decidedAt, String decisionNote, BigDecimal originalAdjustment,
            BigDecimal reversalAdjustment, BigDecimal net, String instalmentRef, String reconciliationNote) {
    }

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final Outbox outbox;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;
    private final WorkflowHistory history;
    private final PolicyWorkflow workflow;
    private final ObjectMapper mapper;
    private final com.nsure.collections.BillingService billing;
    private final InsuredParties parties;

    public PolicyCorrections(EntityManager em, PlatformSecurityContext security, Outbox outbox, ReferenceNumbers numbers,
            EvidenceChain audit, WorkflowHistory history, PolicyWorkflow workflow, ObjectMapper mapper,
            com.nsure.collections.BillingService billing, InsuredParties parties) {
        this.em = em;
        this.security = security;
        this.outbox = outbox;
        this.numbers = numbers;
        this.audit = audit;
        this.history = history;
        this.workflow = workflow;
        this.mapper = mapper;
        this.billing = billing;
        this.parties = parties;
    }

    @Transactional(readOnly = true)
    public List<CorrectionView> corrections(String status) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return em.createQuery("select c from PolicyCorrection c order by c.id desc", Correction.class).getResultList()
                .stream().filter(c -> status == null || status.isBlank() || status.equalsIgnoreCase(c.status))
                .map(PolicyCorrections::view).toList();
    }

    /** {endorsementRef, reason}: asks to reverse an applied endorsement made in error. Nothing changes until approved. */
    @Transactional
    public CorrectionView request(String policyRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_SERVICING");
        InsurancePolicy policy = workflow.policy(policyRef);
        String endorsementRef = text(body, "endorsementRef");
        if (endorsementRef == null) {
            throw new IllegalArgumentException("Name the endorsement made in error.");
        }
        Endorsement e = endorsement(endorsementRef);
        if (!e.policyRef.equals(policy.getRef())) {
            throw new NotFoundException("Endorsement " + endorsementRef + " is not on " + policyRef + ".");
        }
        reversible(policy, e);
        if (em.createQuery("select count(c) from PolicyCorrection c where c.endorsementRef = :ref and c.status = :s",
                Long.class).setParameter("ref", e.ref).setParameter("s", PENDING).getSingleResult() > 0) {
            throw new ConflictException(e.ref + " already has a correction waiting for approval.");
        }
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 10) {
            throw new IllegalArgumentException("Say what was wrong with the endorsement (at least 10 characters).");
        }
        Correction c = new Correction();
        c.ref = numbers.next("COR-", 6, () -> 0);
        c.policyRef = policy.getRef();
        c.endorsementRef = e.ref;
        c.endorsementType = e.type;
        c.reason = clip(reason, 500);
        c.status = PENDING;
        c.beforeSummary = clip(e.afterSummary, 1000);
        c.afterSummary = clip("Restores: " + e.beforeSummary + (e.newPremium != null && e.oldPremium != null
                && e.newPremium.compareTo(e.oldPremium) != 0 ? " · premium change of "
                + Money.text(e.newPremium.subtract(e.oldPremium)) + " undone" : ""), 1000);
        c.originalAdjustment = e.premiumAdjustment == null ? Money.of(BigDecimal.ZERO) : e.premiumAdjustment;
        c.requestedBy = user.getUsername();
        c.requestedAt = LocalDateTime.now();
        em.persist(c);
        audit.record(user.getUsername(), "Correction requested", "Policy", policy.getRef(), c.ref + " reverses " + e.ref
                + " (" + e.type + "): " + reason);
        return view(c);
    }

    /** {approve, note}: someone other than the requester approves (the reversal is applied) or rejects it. */
    @Transactional
    public CorrectionView decide(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("APPROVE_ENDORSEMENT");
        Correction c = em.createQuery("select c from PolicyCorrection c where c.ref = :ref", Correction.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Correction " + ref + " not found"));
        if (!PENDING.equals(c.status)) {
            throw new ConflictException(ref + " is already " + c.status.toLowerCase(Locale.ROOT) + ".");
        }
        if (user.getUsername().equalsIgnoreCase(c.requestedBy)) {
            throw new NoAuthorizationException("You asked for " + ref + ", so someone else must approve it.");
        }
        String note = text(body, "note");
        if (note == null || note.length() < 5) {
            throw new IllegalArgumentException("Give a note for the decision.");
        }
        c.decidedBy = user.getUsername();
        c.decidedAt = LocalDateTime.now();
        c.decisionNote = clip(note, 500);
        if (!body.path("approve").asBoolean(false)) {
            c.status = REJECTED;
            audit.record(user.getUsername(), "Correction rejected", "Policy", c.policyRef, ref + ": " + note);
            return view(c);
        }
        InsurancePolicy policy = workflow.policy(c.policyRef);
        em.lock(policy, LockModeType.PESSIMISTIC_WRITE);
        Endorsement e = endorsement(c.endorsementRef);
        reversible(policy, e);
        reverse(policy, e, c, user.getUsername());
        c.status = APPLIED;
        return view(c);
    }

    /** Refuses a reversal that cannot be exact: wrong state, not reversible, or a later change built on it. */
    private void reversible(InsurancePolicy policy, Endorsement e) {
        if (!ServicingService.APPLIED.equals(e.status)) {
            throw new ConflictException(e.ref + " is " + e.status.toLowerCase(Locale.ROOT).replace('_', ' ')
                    + "; only an applied endorsement is reversed.");
        }
        if (!PolicyWorkflow.IN_FORCE.contains(policy.getStatus())) {
            throw new IllegalArgumentException(policy.getRef() + " is " + policy.getStatus() + "; a correction is made"
                    + " on an in-force policy.");
        }
        if (!REVERSIBLE.contains(e.type)) {
            throw new IllegalArgumentException("A " + e.type.toLowerCase(Locale.ROOT).replace('_', ' ')
                    + " endorsement cannot be reversed exactly; correct it with a new endorsement.");
        }
        if (previous(e) == null) {
            throw new IllegalArgumentException(e.ref + " was applied before reversal data was kept; correct it with a"
                    + " new endorsement.");
        }
        List<String> later = em.createQuery("select e.ref from Endorsement e where e.policyRef = :ref and e.id > :id"
                        + " and e.status = :s order by e.id", String.class)
                .setParameter("ref", policy.getRef()).setParameter("id", e.id)
                .setParameter("s", ServicingService.APPLIED).getResultList();
        if (!later.isEmpty()) {
            throw new ConflictException("Later endorsements (" + String.join(", ", later) + ") were applied on top of "
                    + e.ref + "; reverse them first so nothing is undone twice.");
        }
    }

    private void reverse(InsurancePolicy policy, Endorsement e, Correction c, String actor) {
        JsonNode prev = previous(e);
        switch (e.type) {
            case ServicingService.PAYER -> policy.setPayer(textOrNull(prev, "payerName"),
                    textOrNull(prev, "payerRelationship"));
            case ServicingService.CONTACT -> {
                CustomerAccount holder = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                        CustomerAccount.class).setParameter("ref", policy.getCustomerRef()).getSingleResult();
                holder.setEmail(textOrNull(prev, "email"));
                holder.setPhone(textOrNull(prev, "phone"));
            }
            case ServicingService.OWNERSHIP -> {
                policy.setCustomerRef(textOrNull(prev, "customerRef"));
                policy.setCustomerName(textOrNull(prev, "customerName"));
            }
            case ServicingService.SUM_ASSURED -> {
                policy.setAmount(new BigDecimal(prev.path("sumAssured").asText()));
                policy.setTier(textOrNull(prev, "tier"));
            }
            case ServicingService.FREQUENCY -> policy.setPremiumFrequency(textOrNull(prev, "frequency"));
            case ServicingService.ADD_LIFE -> {
                PolicyLifeCover life = em.find(PolicyLifeCover.class, prev.path("addedLifeId").asLong());
                if (life != null && life.isActiveLife()) {
                    life.cease(e.effectiveDate, "Added in error; reversed by " + c.ref);
                    parties.ended(life, actor);
                }
            }
            case ServicingService.REMOVE_LIFE -> {
                PolicyLifeCover life = em.find(PolicyLifeCover.class, prev.path("ceasedLifeId").asLong());
                if (life != null && !life.isActiveLife()) {
                    life.reinstate();
                    parties.reopened(life, actor);
                }
            }
            case ServicingService.RIDER -> {
                PolicyRider rider = em.find(PolicyRider.class, prev.path("riderId").asLong());
                if (rider != null && rider.isActive()) {
                    rider.remove(e.effectiveDate, c.ref);
                }
            }
            case ServicingService.RIDER_REMOVAL -> {
                PolicyRider rider = em.find(PolicyRider.class, prev.path("riderId").asLong());
                if (rider != null && !rider.isActive()) {
                    rider.restore();
                }
            }
            default -> workflow.removeBeneficiary(policy.getRef(), prev.path("beneficiaryId").asLong(), actor);
        }
        BigDecimal oldPremium = policy.getPremium();
        BigDecimal premiumChange = e.newPremium != null && e.oldPremium != null
                ? e.newPremium.subtract(e.oldPremium) : BigDecimal.ZERO;
        if (premiumChange.signum() != 0) {
            policy.setPremium(Money.of(policy.getPremium().subtract(premiumChange).max(BigDecimal.ZERO)));
        }
        e.status = REVERSED;
        e.decisionNote = clip((e.decisionNote == null ? "" : e.decisionNote + " ") + "Reversed by " + c.ref + ".", 500);
        reconcile(policy, e, c, actor);
        history.record(WorkflowHistory.POLICY, policy.getRef(), policy.getCustomerName(), "Corrected",
                policy.getStatus(), policy.getStatus(), c.ref + " reverses " + e.ref + " (" + e.type + "): " + c.reason
                        + " · " + c.reconciliationNote, actor, e.effectiveDate);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy.getRef());
        data.put("customerName", policy.getCustomerName());
        data.put("product", policy.getProduct());
        data.put("endorsementRef", c.ref);
        data.put("endorsementType", "CORRECTION");
        data.put("reversesEndorsementRef", e.ref);
        data.put("reversesEndorsementType", e.type);
        data.put("effectiveDate", e.effectiveDate.toString());
        data.put("before", c.beforeSummary);
        data.put("after", c.afterSummary);
        data.put("oldPremium", oldPremium);
        data.put("newPremium", policy.getPremium());
        data.put("oldSumAssured", e.newSumAssured);
        data.put("newSumAssured", policy.getAmount());
        data.put("reversalAdjustment", c.reversalAdjustment);
        outbox.publish(Events.POLICY_CHANGED, policy.getRef(), data, actor);
        audit.record(actor, "Correction applied", "Policy", policy.getRef(), c.ref + " reversed " + e.ref + ": "
                + c.reconciliationNote);
    }

    /**
     * The financial side: the pro-rata adjustment the endorsement billed is billed back on the next instalment, so
     * the two net to nothing; when the policy has no instalment to bill, the amount is left for a refund or collection
     * and said so.
     */
    private void reconcile(InsurancePolicy policy, Endorsement e, Correction c, String actor) {
        BigDecimal original = e.premiumAdjustment == null ? Money.of(BigDecimal.ZERO) : e.premiumAdjustment;
        c.originalAdjustment = original;
        BigDecimal reversal = original.negate();
        if (reversal.signum() == 0) {
            c.reversalAdjustment = Money.of(BigDecimal.ZERO);
            c.reconciliationNote = "Nothing was billed for " + e.ref + ", so nothing is billed back; net "
                    + Money.text(BigDecimal.ZERO) + ".";
            return;
        }
        if (policy.getNextPremiumDue() == null || !PolicyWorkflow.IN_COVER.contains(policy.getStatus())) {
            c.reversalAdjustment = Money.of(BigDecimal.ZERO);
            c.reconciliationNote = "Billed " + Money.text(original) + " for " + e.ref + "; the policy has no instalment"
                    + " to bill it back on, so " + Money.text(reversal) + " is left for a manual "
                    + (reversal.signum() < 0 ? "refund" : "collection") + ".";
            return;
        }
        PolicyWorkflow.Period period = workflow.nextPeriod(policy);
        com.nsure.collections.Instalment instalment = billing.instalmentFor(policy, period.start(), period.end(),
                period.purpose(), actor);
        BigDecimal amount = reversal;
        BigDecimal outstanding = billing.outstandingFor(policy, period.start());
        if (amount.signum() < 0 && outstanding.add(amount).signum() < 0) {
            amount = outstanding.negate();
        }
        if (amount.signum() != 0) {
            billing.adjust(instalment.getRef(), amount, clip("Correction " + c.ref + " reverses " + e.ref
                    + ": the endorsement's premium adjustment billed back", 500), actor);
        }
        c.reversalAdjustment = Money.of(amount);
        c.instalmentRef = instalment.getRef();
        BigDecimal net = original.add(amount);
        c.reconciliationNote = clip("Billed " + Money.text(original) + " for " + e.ref + "; billed back "
                + Money.text(amount) + " on " + instalment.getRef() + "; net " + Money.text(net)
                + (net.signum() == 0 ? "." : " left for a manual refund (more than the instalment due)."), 500);
    }

    private JsonNode previous(Endorsement e) {
        try {
            JsonNode changes = mapper.readTree(e.changesJson);
            JsonNode prev = changes.get("previous");
            return prev == null || prev.isNull() ? null : prev;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return null;
        }
    }

    private Endorsement endorsement(String ref) {
        return em.createQuery("select e from Endorsement e where e.ref = :ref", Endorsement.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Endorsement " + ref + " not found"));
    }

    static CorrectionView view(Correction c) {
        BigDecimal net = c.originalAdjustment == null || c.reversalAdjustment == null || !APPLIED.equals(c.status)
                ? null : c.originalAdjustment.add(c.reversalAdjustment);
        return new CorrectionView(c.ref, c.policyRef, c.endorsementRef, c.endorsementType, c.reason, c.status,
                c.beforeSummary, c.afterSummary, c.requestedBy, c.requestedAt, c.decidedBy, c.decidedAt, c.decisionNote,
                c.originalAdjustment, c.reversalAdjustment, net, c.instalmentRef, c.reconciliationNote);
    }

    private static String textOrNull(JsonNode node, String field) {
        return node == null || !node.hasNonNull(field) ? null : node.get(field).asText();
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
