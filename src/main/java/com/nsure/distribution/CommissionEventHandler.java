package com.nsure.distribution;

import com.nsure.integration.DomainEvent;
import com.nsure.integration.DomainEventHandler;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Writes the commission ledger from events (SH06).
 *
 * <ul>
 *   <li><b>Accrual</b> (NS-SH06-003): a premium received accrues commission to the intermediary whose assignment was
 *       in force on the premium's date, at the rule in force then — the initial rate on the first premium, the renewal
 *       rate after — keeping the receipt, rule, agreement and a calculation trace. A premium that should have earned
 *       commission and did not (sold through an intermediary but never assigned, no rule, a product outside the
 *       agreement) opens a commission exception instead of disappearing.</li>
 *   <li><b>Clawback</b> (NS-SH06-005): a returned receipt takes back the commission that receipt earned
 *       (AT-SH06-01); a cancellation takes back every open accrual; a lapse within the agreement's clawback period
 *       (demo default 12 months) takes back the initial commission.</li>
 * </ul>
 * Each line carries its source event, so a redelivered event adds nothing.
 */
@Component
public class CommissionEventHandler implements DomainEventHandler {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final String ACTOR = "system";

    private final EntityManager em;
    private final Outbox outbox;
    private final int defaultClawbackMonths;
    private final CommissionCaps caps;

    public CommissionEventHandler(EntityManager em, Outbox outbox,
            @Value("${nsure.distribution.clawback-months:12}") int defaultClawbackMonths, CommissionCaps caps) {
        this.em = em;
        this.outbox = outbox;
        this.defaultClawbackMonths = defaultClawbackMonths;
        this.caps = caps;
    }

    @Override
    public String name() {
        return "distribution.commission";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(Events.PREMIUM_RECEIVED, Events.POLICY_CANCELLED, Events.PAYMENT_RETURNED,
                Events.POLICY_TERMINATED);
    }

    @Override
    public void handle(DomainEvent event) {
        switch (event.eventType()) {
            case Events.PREMIUM_RECEIVED -> accrue(event);
            case Events.POLICY_CANCELLED -> clawBack(event);
            case Events.PAYMENT_RETURNED -> returned(event);
            case Events.POLICY_TERMINATED -> {
                if ("LAPSE".equals(event.text("reason"))) {
                    lapsed(event);
                }
            }
            default -> {
            }
        }
    }

    // ── accrual ──────────────────────────────────────────────────────────────────────────────────

    private void accrue(DomainEvent event) {
        if (exists(event.eventId()) || !em.createQuery("select x.id from CommissionException x"
                        + " where x.sourceEventId = :id", Long.class)
                .setParameter("id", event.eventId()).setMaxResults(1).getResultList().isEmpty()) {
            return;
        }
        Premium premium = new Premium(event.eventId(), event.text("policyRef"), event.text("product"),
                event.amount("amount").setScale(2, RoundingMode.HALF_UP),
                event.flag("firstPremium") ? Commission.INITIAL : Commission.RENEWAL, event.text("receiptRef"),
                event.occurredAt().toLocalDate());
        Outcome outcome = accrue(premium, event.correlationId());
        if (outcome.problemCode() != null) {
            CommissionException exception = new CommissionException(premium.policyRef(), premium.product(),
                    outcome.intermediaryRef(), premium.eventId(), premium.amount(), premium.basis(),
                    premium.receiptRef(), premium.date(), outcome.problemCode(), outcome.problem());
            em.persist(exception);
            em.flush();
            exception.numbered();
        }
    }

    record Premium(String eventId, String policyRef, String product, BigDecimal amount, String basis,
            String receiptRef, LocalDate date) {
    }

    /** The line written, or why none was: {@code problemCode} null with no line means nothing was due (direct). */
    record Outcome(Commission line, String problemCode, String problem, String intermediaryRef) {
    }

    /** Accrues one premium; shared by the event and by retrying a commission exception. */
    Outcome accrue(Premium premium, String correlationId) {
        Optional<PolicyAssignment> assignment = em.createQuery("select a from PolicyAssignment a"
                        + " join fetch a.intermediary where a.policyRef = :ref order by a.effectiveFrom desc, a.id desc",
                        PolicyAssignment.class)
                .setParameter("ref", premium.policyRef())
                .getResultList()
                .stream()
                .filter(a -> a.inForceOn(premium.date()))
                .findFirst();
        if (assignment.isEmpty()) {
            String soldBy = soldThrough(premium.policyRef());
            return soldBy == null ? new Outcome(null, null, null, null)
                    : new Outcome(null, CommissionException.NO_ASSIGNMENT, "Sold through intermediary " + soldBy
                            + " but the policy was not assigned to any intermediary on " + premium.date(), soldBy);
        }
        Intermediary intermediary = assignment.get().getIntermediary();
        if (premium.product() == null) {
            return new Outcome(null, CommissionException.NO_RULE, "The premium names no product", intermediary.getRef());
        }
        Agreement agreement = activeAgreement(em, intermediary, premium.date()).orElse(null);
        if (agreement != null && !agreement.covers(premium.product())) {
            return new Outcome(null, CommissionException.NOT_IN_AGREEMENT, "Agreement " + agreement.getRef() + " v"
                    + agreement.getVersion() + " of " + intermediary.getName() + " does not cover " + premium.product(),
                    intermediary.getRef());
        }
        Outcome split = splitAccrual(premium, correlationId);
        if (split != null) {
            return split;
        }
        Optional<CommissionRule> rule = ruleFor(em, premium.product(), intermediary, agreement, premium.date());
        if (rule.isEmpty()) {
            return new Outcome(null, CommissionException.NO_RULE, "No commission rule for " + premium.product() + " and "
                    + intermediary.getType().toLowerCase() + "s in force on " + premium.date(), intermediary.getRef());
        }
        BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? rule.get().getInitialRatePercent()
                : rule.get().getRenewalRatePercent();
        Base base = base(premium, rule.get());
        List<UplineShare> overrides = overrides(intermediary, premium, HUNDRED);
        BigDecimal total = rate.add(overrides.stream().map(UplineShare::weightedRate).reduce(BigDecimal.ZERO, BigDecimal::add));
        if (total.compareTo(caps.max(premium.basis())) > 0) {
            return new Outcome(null, CommissionException.EXCEEDS_MAXIMUM, "Rate " + rate.toPlainString() + "% plus "
                    + overrides.size() + " override(s) is " + total.toPlainString() + "%, above the maximum permitted "
                    + caps.max(premium.basis()).toPlainString() + "% " + premium.basis().toLowerCase() + " total",
                    intermediary.getRef());
        }
        BigDecimal amount = base.amount().multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        String trace = rate.toPlainString() + "% " + premium.basis().toLowerCase() + " rate of rule #"
                + rule.get().getId() + " (" + premium.product() + ", " + intermediary.getType().toLowerCase()
                + (rule.get().getIntermediaryLevel() == null ? "" : ", " + rule.get().getIntermediaryLevel().toLowerCase()
                        + " level")
                + ", from " + rule.get().getEffectiveFrom() + ") × " + base.description() + " on " + premium.date()
                + (premium.receiptRef() == null ? "" : " (receipt " + premium.receiptRef() + ")")
                + (agreement == null ? "" : " under " + agreement.getRef() + " v" + agreement.getVersion())
                + " = " + com.nsure.common.InsurerCurrency.code() + " " + amount.toPlainString();
        Commission line = Commission.accrual(intermediary, premium.policyRef(), premium.product(), premium.eventId(),
                base.amount(), rate, amount)
                .traced(premium.receiptRef(), rule.get().getId(), premium.basis(), trace, premium.date(),
                        agreement == null ? null : agreement.getRef());
        em.persist(line);
        em.flush();
        line.numbered();
        publish(Events.COMMISSION_ACCRUED, line, amount, correlationId);
        payOverrides(overrides, premium, base, intermediary, correlationId, 0);
        return new Outcome(line, null, null, intermediary.getRef());
    }

    /** What the rate applies to: the collected premium, or for annualised initial commission a year's premium. */
    record Base(BigDecimal amount, String description) {
    }

    private Base base(Premium premium, CommissionRule rule) {
        String code = com.nsure.common.InsurerCurrency.code();
        if (CommissionRule.ANNUALISED.equals(rule.getPremiumBasis()) && Commission.INITIAL.equals(premium.basis())) {
            String frequency = em.createQuery("select p.premiumFrequency from InsurancePolicy p where p.ref = :ref",
                            String.class).setParameter("ref", premium.policyRef()).getResultStream().findFirst()
                    .orElse("MONTHLY");
            int perYear = switch (frequency == null ? "MONTHLY" : frequency.toUpperCase(java.util.Locale.ROOT)) {
                case "ANNUALLY", "ANNUAL", "YEARLY" -> 1;
                case "SEMI-ANNUALLY", "HALF-YEARLY", "SEMI_ANNUALLY" -> 2;
                case "QUARTERLY" -> 4;
                default -> 12;
            };
            BigDecimal annual = premium.amount().multiply(BigDecimal.valueOf(perYear)).setScale(2, RoundingMode.HALF_UP);
            return new Base(annual, "annualised premium " + code + " " + annual.toPlainString() + " (" + perYear
                    + " × collected " + premium.amount().toPlainString() + ", " + frequency.toLowerCase(java.util.Locale.ROOT)
                    + ")");
        }
        return new Base(premium.amount(), "collected premium " + code + " " + premium.amount().toPlainString());
    }

    /** NS-SH06-004: an approved override paid to an upline intermediary on a downline's premium. */
    record UplineShare(Intermediary upline, String ref, BigDecimal rate, BigDecimal sharePercent, int depth) {

        BigDecimal weightedRate() {
            return rate.multiply(sharePercent).divide(HUNDRED, 4, RoundingMode.HALF_UP);
        }
    }

    /** The approved overrides in force up {@code writer}'s hierarchy for this premium (at most five levels). */
    List<UplineShare> overrides(Intermediary writer, Premium premium, BigDecimal sharePercent) {
        List<UplineShare> out = new ArrayList<>();
        Intermediary up = writer.getParent();
        int depth = 1;
        java.util.Set<Long> seen = new java.util.HashSet<>();
        seen.add(writer.getId());
        while (up != null && depth <= 5 && seen.add(up.getId())) {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("select record_ref, rate_percent from dist_commission_override"
                            + " where intermediary_ref = ?1 and status = 'APPROVED' and (product is null or product = ?2)"
                            + " and basis in (?3, 'BOTH') and effective_from <= ?4 and (effective_to is null or"
                            + " effective_to >= ?4) order by product desc, effective_from desc")
                    .setParameter(1, up.getRef()).setParameter(2, premium.product() == null ? "" : premium.product())
                    .setParameter(3, premium.basis()).setParameter(4, premium.date())
                    .setMaxResults(1).getResultList();
            if (!rows.isEmpty()) {
                out.add(new UplineShare(up, String.valueOf(rows.get(0)[0]), new BigDecimal(rows.get(0)[1].toString()),
                        sharePercent, depth));
            }
            up = up.getParent();
            depth++;
        }
        return out;
    }

    private void payOverrides(List<UplineShare> overrides, Premium premium, Base base, Intermediary writer,
            String correlationId, int shareIndex) {
        for (UplineShare o : overrides) {
            BigDecimal amount = base.amount().multiply(o.weightedRate()).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            if (amount.signum() == 0) {
                continue;
            }
            String source = premium.eventId() + "#O" + shareIndex + "." + o.depth();
            if (exists(source)) {
                continue;
            }
            String trace = "Override " + o.ref() + ": " + o.rate().toPlainString() + "% to upline " + o.upline().getRef()
                    + " on " + writer.getRef() + "'s " + premium.basis().toLowerCase() + " business"
                    + (o.sharePercent().compareTo(HUNDRED) == 0 ? "" : " (" + o.sharePercent().toPlainString() + "% share)")
                    + " × " + base.description() + " = " + com.nsure.common.InsurerCurrency.code() + " "
                    + amount.toPlainString();
            Commission line = Commission.accrual(o.upline(), premium.policyRef(), premium.product(), source,
                    base.amount(), o.rate(), amount)
                    .traced(premium.receiptRef(), null, premium.basis(), trace, premium.date(), null);
            em.persist(line);
            em.flush();
            line.numbered();
            publish(Events.COMMISSION_ACCRUED, line, amount, correlationId);
        }
    }

    /** The intermediary code an AGENT or BROKER application named, for the policy issued from it. */
    private String soldThrough(String policyRef) {
        List<Object[]> rows = em.createQuery("select a.channel, a.intermediaryCode from InsurancePolicy p,"
                        + " InsuranceApplication a where p.ref = :ref and a.ref = p.applicationRef", Object[].class)
                .setParameter("ref", policyRef).getResultList();
        if (rows.isEmpty()) {
            return null;
        }
        Object channel = rows.get(0)[0];
        Object code = rows.get(0)[1];
        return code != null && !code.toString().isBlank() && ("AGENT".equals(channel) || "BROKER".equals(channel))
                ? code.toString() : null;
    }

    // ── clawbacks ────────────────────────────────────────────────────────────────────────────────

    /** AT-SH06-01: the returned receipt's own commission comes back, once. */
    private void returned(DomainEvent event) {
        String receiptRef = event.text("receiptRef");
        List<Commission> earned = receiptRef == null ? List.of() : em.createQuery("select c from Commission c"
                        + " join fetch c.intermediary where c.policyRef = :ref and c.kind = :accrual"
                        + " and c.receiptRef = :receipt"
                        + " and not exists (select r.id from Commission r where r.reverses = c)", Commission.class)
                .setParameter("ref", event.text("policyRef"))
                .setParameter("accrual", Commission.ACCRUAL)
                .setParameter("receipt", receiptRef)
                .getResultList();
        if (earned.isEmpty() && em.createQuery("select count(c) from Commission c where c.receiptRef = :receipt",
                Long.class).setParameter("receipt", receiptRef == null ? "" : receiptRef).getSingleResult() == 0) {
            // Commission accrued before receipts were recorded on lines: the latest open accrual on the policy.
            earned = em.createQuery("select c from Commission c join fetch c.intermediary where c.policyRef = :ref"
                            + " and c.kind = :accrual and c.receiptRef is null"
                            + " and not exists (select r.id from Commission r where r.reverses = c) order by c.id desc",
                            Commission.class)
                    .setParameter("ref", event.text("policyRef"))
                    .setParameter("accrual", Commission.ACCRUAL)
                    .setMaxResults(1)
                    .getResultList();
        }
        earned.forEach(original -> reverse(original, event));
    }

    private void clawBack(DomainEvent event) {
        open(event.text("policyRef")).forEach(original -> reverse(original, event));
    }

    /**
     * NS-SH06-005 lapse trigger: a policy that lapses within the clawback period of its first premium gives back the
     * initial commission (renewal commission is kept). The period is the agreement's, else the demo default.
     */
    private void lapsed(DomainEvent event) {
        LocalDate lapsedOn = date(event.text("terminatedOn"), event.occurredAt().toLocalDate());
        for (Commission original : open(event.text("policyRef"))) {
            if (!Commission.INITIAL.equals(original.getBasis())) {
                continue;
            }
            int months = defaultClawbackMonths;
            if (original.getAgreementRef() != null) {
                months = em.createQuery("select a.clawbackMonths from Agreement a where a.ref = :ref", Integer.class)
                        .setParameter("ref", original.getAgreementRef()).getResultStream().findFirst()
                        .orElse(defaultClawbackMonths);
            }
            LocalDate earnedOn = original.getPremiumDate() != null ? original.getPremiumDate()
                    : original.getCreatedAt().toLocalDate();
            if (!lapsedOn.isAfter(earnedOn.plusMonths(months))) {
                reverse(original, event);
            }
        }
    }

    private List<Commission> open(String policyRef) {
        return em.createQuery("select c from Commission c join fetch c.intermediary"
                        + " where c.policyRef = :ref and c.kind = :accrual"
                        + " and not exists (select r.id from Commission r where r.reverses = c) order by c.id asc",
                        Commission.class)
                .setParameter("ref", policyRef)
                .setParameter("accrual", Commission.ACCRUAL)
                .getResultList();
    }

    private void reverse(Commission original, DomainEvent event) {
        Commission line = Commission.clawback(original, event.eventId());
        if (exists(line.getSourceEventId())) {
            return;
        }
        em.persist(line);
        em.flush();
        line.numbered();
        publish(Events.COMMISSION_REVERSED, line, original.getAmount(), event.correlationId());
    }

    private void publish(String type, Commission line, BigDecimal amount, String correlationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("commissionRef", line.getRef());
        data.put("intermediaryRef", line.getIntermediary().getRef());
        data.put("policyRef", line.getPolicyRef());
        data.put("product", line.getProduct());
        data.put("amount", amount.toPlainString());
        if (line.getReceiptRef() != null) {
            data.put("receiptRef", line.getReceiptRef());
        }
        outbox.publish(type, line.getRef(), data, ACTOR, correlationId);
    }

    /**
     * NS-SH06-004: when the policy has a split in force, each share is its own accrual. Null when there is no split,
     * so the single assignee is paid as before.
     */
    private Outcome splitAccrual(Premium premium, String correlationId) {
        List<CommissionSplit> splits = em.createQuery("select s from CommissionSplit s where s.policyRef = :ref"
                        + " and s.effectiveFrom <= :day and (s.effectiveTo is null or s.effectiveTo >= :day) order by s.id",
                        CommissionSplit.class)
                .setParameter("ref", premium.policyRef()).setParameter("day", premium.date()).getResultList();
        if (splits.isEmpty()) {
            return null;
        }
        record Share(Intermediary intermediary, CommissionRule rule, BigDecimal percent) {
        }
        List<Share> shares = new ArrayList<>();
        for (CommissionSplit split : splits) {
            Intermediary payee = em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                    .setParameter("ref", split.getIntermediaryRef()).getResultStream().findFirst().orElse(null);
            if (payee == null) {
                return new Outcome(null, CommissionException.NO_ASSIGNMENT, "Split names unknown intermediary "
                        + split.getIntermediaryRef(), split.getIntermediaryRef());
            }
            Agreement agreement = activeAgreement(em, payee, premium.date()).orElse(null);
            if (agreement != null && !agreement.covers(premium.product())) {
                return new Outcome(null, CommissionException.NOT_IN_AGREEMENT, "Agreement " + agreement.getRef()
                        + " of " + payee.getName() + " does not cover " + premium.product(), payee.getRef());
            }
            Optional<CommissionRule> rule = ruleFor(em, premium.product(), payee, agreement, premium.date());
            if (rule.isEmpty()) {
                return new Outcome(null, CommissionException.NO_RULE, "No commission rule for " + premium.product()
                        + " and " + payee.getType().toLowerCase() + "s in force on " + premium.date(), payee.getRef());
            }
            shares.add(new Share(payee, rule.get(), split.getSharePercent()));
        }
        List<BigDecimal> portions = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        List<List<UplineShare>> ups = new ArrayList<>();
        for (Share share : shares) {
            BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? share.rule().getInitialRatePercent()
                    : share.rule().getRenewalRatePercent();
            BigDecimal full = premium.amount().multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            portions.add(full.multiply(share.percent()).divide(HUNDRED, 2, RoundingMode.HALF_UP));
            total = total.add(rate.multiply(share.percent()).divide(HUNDRED, 4, RoundingMode.HALF_UP));
            List<UplineShare> shareUps = overrides(share.intermediary(), premium, share.percent());
            ups.add(shareUps);
            total = total.add(shareUps.stream().map(UplineShare::weightedRate).reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        // NS-SH06-004: the shares' weighted rates plus every override must stay within the maximum permitted total.
        if (total.compareTo(caps.max(premium.basis())) > 0) {
            return new Outcome(null, CommissionException.EXCEEDS_MAXIMUM, "Split rates plus overrides total "
                    + total.stripTrailingZeros().toPlainString() + "%, above the maximum permitted "
                    + caps.max(premium.basis()).toPlainString() + "% " + premium.basis().toLowerCase() + " total",
                    shares.get(0).intermediary().getRef());
        }
        Commission first = null;
        for (int i = 0; i < shares.size(); i++) {
            Share share = shares.get(i);
            BigDecimal rate = Commission.INITIAL.equals(premium.basis()) ? share.rule().getInitialRatePercent()
                    : share.rule().getRenewalRatePercent();
            String source = i == 0 ? premium.eventId() : premium.eventId() + "#S" + i;
            String trace = share.percent().toPlainString() + "% split of " + rate.toPlainString() + "% "
                    + premium.basis().toLowerCase() + " rate × premium " + premium.amount().toPlainString();
            Commission line = Commission.accrual(share.intermediary(), premium.policyRef(), premium.product(), source,
                    premium.amount(), rate, portions.get(i))
                    .traced(premium.receiptRef(), share.rule().getId(), premium.basis(), trace, premium.date(), null);
            em.persist(line);
            em.flush();
            line.numbered();
            publish(Events.COMMISSION_ACCRUED, line, portions.get(i), correlationId);
            payOverrides(ups.get(i), premium, new Base(premium.amount(), "collected premium "
                    + com.nsure.common.InsurerCurrency.code() + " " + premium.amount().toPlainString()),
                    share.intermediary(), correlationId, i);
            if (first == null) {
                first = line;
            }
        }
        return new Outcome(first, null, null, first.getIntermediary().getRef());
    }

    private boolean exists(String sourceEventId) {
        return !em.createQuery("select c.id from Commission c where c.sourceEventId = :source", Long.class)
                .setParameter("source", sourceEventId)
                .setMaxResults(1)
                .getResultList()
                .isEmpty();
    }

    /**
     * NS-SH06-002: the rule that prices this intermediary's business on {@code day}: among the rules in force for the
     * product and intermediary type, those whose level and agreement (when they name one) match, the most specific
     * first (agreement, then level), then the latest effective date.
     */
    static Optional<CommissionRule> ruleFor(EntityManager em, String product, Intermediary intermediary,
            Agreement agreement, LocalDate day) {
        List<CommissionRule> candidates = em.createQuery("select r from CommissionRule r where r.product = :product"
                        + " and r.intermediaryType = :type and r.effectiveFrom <= :day order by r.effectiveFrom desc",
                        CommissionRule.class)
                .setParameter("product", product).setParameter("type", intermediary.getType()).setParameter("day", day)
                .getResultList();
        return candidates.stream().filter(r -> r.appliesTo(intermediary, agreement))
                .max(java.util.Comparator.comparingInt(CommissionRule::specificity)
                        .thenComparing(CommissionRule::getEffectiveFrom));
    }

    static Optional<CommissionRule> ruleInForce(EntityManager em, String product, String type, LocalDate day) {
        return em.createQuery("select r from CommissionRule r where r.product = :product and r.intermediaryType = :type"
                        + " and r.intermediaryLevel is null and r.agreementRef is null"
                        + " and r.effectiveFrom <= :day order by r.effectiveFrom desc", CommissionRule.class)
                .setParameter("product", product)
                .setParameter("type", type)
                .setParameter("day", day)
                .setMaxResults(1)
                .getResultStream()
                .findFirst();
    }

    /**
     * The agreement version that applied on {@code day} (NS-DAT-002): the latest approved version whose period holds
     * the day. A version superseded later still applies to the days before its successor started.
     */
    static Optional<Agreement> activeAgreement(EntityManager em, Intermediary intermediary, LocalDate day) {
        return em.createQuery("select a from Agreement a where a.intermediary = :i and a.status in :statuses"
                        + " and a.effectiveFrom <= :day and (a.effectiveTo is null or a.effectiveTo >= :day)"
                        + " order by a.version desc", Agreement.class)
                .setParameter("i", intermediary)
                .setParameter("statuses", java.util.List.of(Agreement.ACTIVE, Agreement.SUPERSEDED))
                .setParameter("day", day)
                .setMaxResults(1).getResultStream().findFirst();
    }

    private static LocalDate date(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank() || "null".equals(raw)) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            return fallback;
        }
    }
}
