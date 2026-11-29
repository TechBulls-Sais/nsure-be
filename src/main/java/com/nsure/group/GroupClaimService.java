package com.nsure.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.GroupScheme;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The group claim register: a claim is notified against the member's cover episode on the event date, decided by
 * someone other than the person who notified it, and then paid (lump sums) or paid monthly with periodic reviews until
 * it ceases (income benefits). Only cover accepted on the event date is claimable; cover still pending underwriting
 * is not (AT-GL03-01). Assessment rules and payment execution stay with the insurer's claims process.
 */
@Service
public class GroupClaimService {

    static final Set<String> BENEFITS = Set.of("GLA", "LUMP_SUM_DISABILITY", "CRITICAL_ILLNESS", "FAMILY",
            "INCOME_PROTECTION");
    /** Months to the next income-benefit review when the decision gives no date (the default benefit terms). */
    static final int DEFAULT_REVIEW_MONTHS = 12;

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final GroupRecords records;
    private final BenefitRules rules;
    private final IncomeBenefits income;

    public GroupClaimService(EntityManager em, PlatformSecurityContext security, GroupRecords records,
            BenefitRules rules, IncomeBenefits income) {
        this.em = em;
        this.security = security;
        this.records = records;
        this.rules = rules;
        this.income = income;
    }

    @Transactional(readOnly = true)
    public List<GroupViews.ClaimView> claims(String schemeRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        GroupScheme scheme = records.scheme(schemeRef);
        return em.createQuery("select c from GroupClaim c join fetch c.member where c.scheme = :s order by c.id desc",
                        GroupClaim.class)
                .setParameter("s", scheme).getResultList().stream().map(this::view).toList();
    }

    /** {memberKey, benefitType, eventDate, amount, note?}: notifies a claim on the episode covering the event date. */
    @Transactional
    public GroupViews.ClaimView notify(String schemeRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("CREATE_CLAIM");
        GroupScheme scheme = records.lockedScheme(schemeRef);
        String key = GroupRecords.requiredText(body, "memberKey", "Member key", 40);
        String benefit = GroupRecords.requiredText(body, "benefitType", "Benefit", 30).toUpperCase(Locale.ROOT);
        if (!BENEFITS.contains(benefit)) {
            throw new IllegalArgumentException("Benefit must be one of " + BENEFITS.stream().sorted().toList());
        }
        List<String> provided = em.createQuery("select b.benefitType from SchemeBenefit b where b.schemeRef = :ref",
                String.class).setParameter("ref", schemeRef).getResultList();
        if (!(provided.isEmpty() ? List.of("GLA") : provided).contains(benefit)) {
            throw new IllegalArgumentException("Scheme " + schemeRef + " does not provide " + benefit + ".");
        }
        LocalDate event = GroupRecords.date(body, "eventDate", "Event date");
        if (event.isAfter(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The event date cannot be in the future.");
        }
        BigDecimal amount = GroupRecords.money(GroupRecords.decimal(body, "amount", "Amount"), "Amount", false);
        String note = GroupRecords.text(body, "note");
        if (note != null && note.length() > 500) {
            throw new IllegalArgumentException("Note must be at most 500 characters");
        }
        List<SchemeMember> episodes = em.createQuery("select m from SchemeMember m where m.scheme = :s"
                        + " and m.memberKey = :key order by m.joinDate desc", SchemeMember.class)
                .setParameter("s", scheme).setParameter("key", key).getResultList();
        SchemeMember member = episodes.stream().filter(m -> m.coveredOn(event)).findFirst().orElse(null);
        // PACK-GLA: life cover continues after the member left while a disability or income benefit is paid, where
        // the scheme's CONTINUE_DURING_DISABILITY term says so.
        boolean continued = false;
        if (member == null && "GLA".equals(benefit)) {
            member = episodes.stream().filter(m -> continuedDuringDisability(m, event)).findFirst().orElse(null);
            continued = member != null;
        }
        if (member == null) {
            throw new IllegalArgumentException("Member " + key + " had no cover on scheme " + schemeRef + " on " + event
                    + ".");
        }
        // AT-GL03-01: a lump sum is limited to the cover accepted on the episode; pending cover is not claimable.
        if ("GLA".equals(benefit) && amount.compareTo(member.getAcceptedCover()) > 0) {
            throw new IllegalArgumentException("The claim of " + amount.toPlainString() + " exceeds the cover in force of "
                    + member.getAcceptedCover().toPlainString() + "; cover pending underwriting is not claimable.");
        }
        GroupClaim existing = em.createQuery("select c from GroupClaim c where c.member = :m and c.benefitType = :b"
                        + " and c.eventDate = :d and c.status <> :declined", GroupClaim.class)
                .setParameter("m", member).setParameter("b", benefit).setParameter("d", event)
                .setParameter("declined", GroupClaim.DECLINED).getResultStream().findFirst().orElse(null);
        if (existing != null) {
            throw new ConflictException("This event is already claimed as " + existing.getRef() + ".");
        }
        GroupClaim claim = new GroupClaim(records.nextRef(GroupClaim.class, "GCL-", 5), member, benefit, event, amount,
                note, user.getUsername());
        benefitTerms(claim, member, benefit, event, amount, body);
        if (continued) {
            claim.continuity();
        }
        em.persist(claim);
        return view(claim);
    }

    /**
     * {action, amount?, note, nextReviewDate?, paymentReference?}. APPROVE (APPROVE_CLAIM, not the notifier),
     * DECLINE (ASSESS_CLAIM), PAY a lump sum (SETTLE_CLAIM), REVIEW or CEASE an income benefit in payment
     * (ASSESS_CLAIM).
     */
    @Transactional
    public GroupViews.ClaimView decide(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        GroupClaim claim = em.createQuery("select c from GroupClaim c where c.ref = :ref", GroupClaim.class)
                .setParameter("ref", ref).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Claim " + ref + " not found"));
        String action = GroupRecords.requiredText(body, "action", "Action", 20).toUpperCase(Locale.ROOT);
        String note = GroupRecords.text(body, "note");
        if (note != null && note.length() > 500) {
            throw new IllegalArgumentException("Note must be at most 500 characters");
        }
        boolean income = "INCOME_PROTECTION".equals(claim.getBenefitType());
        switch (action) {
            case "APPROVE" -> {
                user.validateHasPermissionTo("APPROVE_CLAIM");
                expect(claim, GroupClaim.NOTIFIED);
                if (user.getUsername().equalsIgnoreCase(claim.getNotifiedBy())) {
                    throw new NoAuthorizationException("You notified " + ref + ", so someone else must decide it.");
                }
                BigDecimal amount = GroupRecords.decimal(body, "amount", "Amount");
                amount = amount == null ? claim.getClaimedAmount() : GroupRecords.money(amount, "Amount", false);
                if (amount.compareTo(claim.getClaimedAmount()) > 0) {
                    throw new IllegalArgumentException("The approved amount cannot exceed the "
                            + claim.getClaimedAmount().toPlainString() + " claimed.");
                }
                Map<String, String> terms = terms(claim);
                approvalRules(claim, terms, body);
                claim.approve(amount, income, income ? reviewDate(body, com.nsure.common.BusinessTime.today(), months(terms, "REVIEW_MONTHS"))
                        : null, note, user.getUsername());
                if (income) {
                    startIncome(claim, amount, body);
                }
            }
            case "DECLINE" -> {
                user.validateHasPermissionTo("ASSESS_CLAIM");
                expect(claim, GroupClaim.NOTIFIED);
                claim.decline(reason(note, "declining"), user.getUsername());
            }
            case "PAY" -> {
                user.validateHasPermissionTo("SETTLE_CLAIM");
                expect(claim, GroupClaim.APPROVED);
                claim.paid(GroupRecords.requiredText(body, "paymentReference", "Payment reference", 80),
                        user.getUsername());
                accelerate(claim, user.getUsername());
                // The paid benefit posts to the subledger (posting rule GroupClaimPaid, changeset 153).
                Map<String, Object> paid = new java.util.LinkedHashMap<>();
                paid.put("schemeRef", claim.getScheme().getRef());
                paid.put("claimRef", claim.getRef());
                paid.put("memberKey", claim.getMember().getMemberKey());
                paid.put("benefit", claim.getBenefitType());
                paid.put("paymentReference", claim.getPaymentReference());
                paid.put("amount", claim.getApprovedAmount().toPlainString());
                if (claim.getSupportAmount() != null) {
                    // PACK-FAM: the funeral support part goes to its own payee (SUPPORT_BENEFICIARY).
                    BigDecimal support = claim.getSupportAmount().min(claim.getApprovedAmount());
                    paid.put("supportAmount", support.toPlainString());
                    paid.put("supportPayee", claim.getSupportPayee());
                    paid.put("benefitAmount", claim.getApprovedAmount().subtract(support).toPlainString());
                }
                records.publish(com.nsure.integration.Events.GROUP_CLAIM_PAID, claim.getRef(), paid, user.getUsername());
            }
            case "REVIEW" -> {
                user.validateHasPermissionTo("ASSESS_CLAIM");
                expect(claim, GroupClaim.IN_PAYMENT);
                if (claim.getCessationDate() != null && !com.nsure.common.BusinessTime.today().isBefore(claim.getCessationDate())) {
                    throw new IllegalArgumentException("The income benefit reached its cessation date ("
                            + claim.getCessationDate() + "); cease it.");
                }
                LocalDate from = claim.getNextReviewDate() == null ? com.nsure.common.BusinessTime.today() : claim.getNextReviewDate();
                String outcome = reason(note, "the review outcome");
                LocalDate next = reviewDate(body, from, months(terms(claim), "REVIEW_MONTHS"));
                if (review(claim, body, outcome, user.getUsername())) {
                    claim.reviewed(next, outcome, user.getUsername());
                    if (income) {
                        this.income.extend(claim, next);
                    }
                }
            }
            case "CEASE" -> {
                user.validateHasPermissionTo("ASSESS_CLAIM");
                expect(claim, GroupClaim.IN_PAYMENT);
                cease(claim, body, reason(note, "ceasing the income benefit"), user.getUsername());
            }
            case "PAY_INSTALMENTS" -> {
                user.validateHasPermissionTo("SETTLE_CLAIM");
                expect(claim, GroupClaim.IN_PAYMENT);
                payInstalments(claim, GroupRecords.requiredText(body, "paymentReference", "Payment reference", 60),
                        user.getUsername());
            }
            case "RECOVER" -> {
                user.validateHasPermissionTo("SETTLE_CLAIM");
                recover(claim, body, user.getUsername());
            }
            case "REINSTATE" -> {
                user.validateHasPermissionTo("ASSESS_CLAIM");
                reinstate(claim, reason(note, "the reinstatement"), user.getUsername());
            }
            default -> throw new IllegalArgumentException("Action must be APPROVE, DECLINE, PAY, PAY_INSTALMENTS, REVIEW,"
                    + " CEASE, RECOVER or REINSTATE");
        }
        return view(claim);
    }

    private static LocalDate reviewDate(JsonNode body, LocalDate from, Integer months) {
        String text = GroupRecords.text(body, "nextReviewDate");
        if (text == null) {
            return from.plusMonths(months == null ? DEFAULT_REVIEW_MONTHS : months);
        }
        LocalDate date = GroupRecords.parseDate(text);
        if (date == null || !date.isAfter(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The next review date must be a future date in the format yyyy-MM-dd");
        }
        return date;
    }

    // ── benefit-pack rules (NS-GL02-004/005, AT-GL02-03, section 08) ───────────────────────────────

    private Map<String, String> terms(GroupClaim c) {
        return rules.resolved(c.getScheme().getRef(), c.getMember().getCategory().getCode(), c.getBenefitType(),
                c.getEventDate());
    }

    private static Integer months(Map<String, String> terms, String parameter) {
        String v = terms.get(parameter);
        return v == null ? null : new BigDecimal(v).intValue();
    }

    private static BigDecimal number(Map<String, String> terms, String parameter) {
        String v = terms.get(parameter);
        return v == null ? null : new BigDecimal(v);
    }

    /**
     * Applies the benefit's resolved terms at notification: the category must have the benefit, an event inside the
     * category's waiting period is only claimable as an accident, and the amount must fit the benefit's limit (life
     * cover; disability and CI sums assured less earlier payments, partial at the partial percentage; CI related
     * conditions and the cap per condition; family limits per life, spouses, child age and stillbirth; income
     * protection's percentage of salary with its deferred period, cessation and escalation).
     */
    private void benefitTerms(GroupClaim claim, SchemeMember member, String benefit, LocalDate event, BigDecimal amount,
            JsonNode body) {
        String schemeRef = member.getScheme().getRef();
        String category = member.getCategory().getCode();
        if (!rules.included(schemeRef, category, benefit, event)) {
            throw new IllegalArgumentException("Category " + category + " does not have " + BenefitRules.label(benefit)
                    + " under scheme " + schemeRef + ".");
        }
        boolean accident = body.path("accident").asBoolean(false);
        Integer waiting = member.getCategory().getWaitingDays();
        if (waiting != null && !accident && event.isBefore(member.getJoinDate().plusDays(waiting))) {
            throw new IllegalArgumentException("The event falls in category " + category + "'s " + waiting + "-day waiting"
                    + " period (to " + member.getJoinDate().plusDays(waiting).minusDays(1) + "); only an accident is covered.");
        }
        Map<String, String> terms = rules.resolved(schemeRef, category, benefit, event);
        String life = null;
        String lifeName = GroupRecords.text(body, "lifeName");
        String conditionGroup = null;
        boolean partial = body.path("partial").asBoolean(false);
        Integer gestation = GroupRecords.integer(body, "gestationWeeks", "Gestation");
        Integer childAge = GroupRecords.integer(body, "childAge", "Child's age");
        BigDecimal limit;
        CiCondition ciCondition = null;
        BigDecimal support = null;
        String supportPayee = null;
        String[] incomeBasis = null;
        BigDecimal[] incomeAmounts = null;
        LocalDate firstPayment = null;
        LocalDate cessation = null;
        BigDecimal escalation = null;
        switch (benefit) {
            case "LUMP_SUM_DISABILITY" -> {
                BigDecimal sumAssured = sumAssured(member, benefit);
                BigDecimal paid = "YES".equals(terms.get("PARTIAL_REDUCES_COVER")) ? admitted(member, benefit, null)
                        : BigDecimal.ZERO;
                limit = sumAssured.subtract(paid).max(BigDecimal.ZERO);
                if (partial) {
                    limit = limit.min(sumAssured.multiply(number(terms, "PARTIAL_PERCENT"))
                            .divide(BigDecimal.valueOf(100), 2, java.math.RoundingMode.HALF_UP));
                }
            }
            case "CRITICAL_ILLNESS" -> {
                // PACK-CI: the condition must be in the member's condition set, on the condition-set version in force.
                CiCondition condition = condition(body, terms);
                ciCondition = condition;
                conditionGroup = condition.getRelatedGroup();
                BigDecimal sumAssured = sumAssured(member, benefit);
                BigDecimal cap = sumAssured.multiply(number(terms, "CAP_PER_CONDITION_PERCENT"))
                        .divide(BigDecimal.valueOf(100), 2, java.math.RoundingMode.HALF_UP);
                // Related conditions share one payment: an earlier related claim (e.g. an early-stage cancer paid at
                // 25%) leaves only the balance of the group's payment for this one.
                BigDecimal already = admitted(member, benefit, conditionGroup);
                BigDecimal payout = cap.multiply(condition.getPayoutPercent())
                        .divide(BigDecimal.valueOf(100), 2, java.math.RoundingMode.HALF_UP);
                limit = payout.min(cap.subtract(already));
                if (limit.signum() <= 0) {
                    throw new IllegalArgumentException("A related " + conditionGroup.toLowerCase(Locale.ROOT)
                            + " condition has already been paid; related conditions share one payment.");
                }
                if ("YES".equals(terms.get("ACCELERATES_GLA"))) {
                    limit = limit.min(member.getAcceptedCover());
                }
            }
            case "FAMILY" -> {
                life = GroupRecords.text(body, "life") == null ? "MEMBER"
                        : GroupRecords.text(body, "life").toUpperCase(Locale.ROOT);
                limit = switch (life) {
                    case "MEMBER" -> number(terms, "MEMBER_AMOUNT");
                    case "SPOUSE" -> number(terms, "SPOUSE_AMOUNT");
                    case "CHILD", "STILLBIRTH" -> number(terms, "CHILD_AMOUNT");
                    default -> throw new IllegalArgumentException("life must be MEMBER, SPOUSE, CHILD or STILLBIRTH");
                };
                if ("SPOUSE".equals(life)) {
                    if (lifeName == null) {
                        throw new IllegalArgumentException("Give the spouse's name (lifeName) for a spouse claim.");
                    }
                    long spouses = em.createQuery("select count(distinct c.lifeName) from GroupClaim c where c.member = :m"
                            + " and c.lifeInsured = 'SPOUSE' and c.status <> :declined and lower(c.lifeName) <> :n", Long.class)
                            .setParameter("m", member).setParameter("declined", GroupClaim.DECLINED)
                            .setParameter("n", lifeName.toLowerCase(Locale.ROOT)).getSingleResult();
                    if (spouses >= months(terms, "MAX_SPOUSES")) {
                        throw new IllegalArgumentException("The family benefit covers up to " + terms.get("MAX_SPOUSES")
                                + " spouse(s); " + spouses + " already claimed.");
                    }
                }
                if ("CHILD".equals(life) && (childAge == null || childAge > months(terms, "CHILD_MAX_AGE"))) {
                    throw new IllegalArgumentException("Children are covered to age " + terms.get("CHILD_MAX_AGE")
                            + "; give the child's age (childAge).");
                }
                if ("STILLBIRTH".equals(life) && (gestation == null || gestation < months(terms, "STILLBIRTH_WEEKS"))) {
                    throw new IllegalArgumentException("A stillbirth is covered from week " + terms.get("STILLBIRTH_WEEKS")
                            + " of pregnancy; give the weeks (gestationWeeks).");
                }
                // PACK-FAM, LIMIT_BASIS: PER_LIFE caps each life's benefit over all its events (earlier claims on the
                // same life use it up); PER_EVENT gives every event the full benefit.
                if ("PER_LIFE".equals(terms.get("LIMIT_BASIS"))) {
                    limit = limit.subtract(claimedOnLife(member, life, lifeName)).max(BigDecimal.ZERO);
                }
                // The funeral support is paid on top of the life's benefit (section 08), per event, to the
                // SUPPORT_BENEFICIARY: the member, or the estate (always the estate when the member is the life).
                support = number(terms, "FUNERAL_SUPPORT");
                supportPayee = "MEMBER".equals(life) ? "ESTATE"
                        : terms.get("SUPPORT_BENEFICIARY") == null ? "MEMBER" : terms.get("SUPPORT_BENEFICIARY");
                limit = limit.add(support);
            }
            case "INCOME_PROTECTION" -> {
                // PACK-IP: earnings on the scheme's EARNINGS_DEFINITION (BASIC is the salary on record; PENSIONABLE or
                // TOTAL earnings are given with the claim), times the income percentage, a month. Without any earnings
                // the income limit is left to the assessor.
                String definition = terms.get("EARNINGS_DEFINITION") == null ? "BASIC" : terms.get("EARNINGS_DEFINITION");
                BigDecimal earnings = GroupRecords.decimal(body, "earnings", "Earnings");
                if (earnings != null) {
                    earnings = GroupRecords.money(earnings, "Earnings", false);
                } else if ("BASIC".equals(definition)) {
                    earnings = member.getSalary();
                } else {
                    throw new IllegalArgumentException("The scheme's earnings definition is " + definition
                            + ": give the member's annual " + definition.toLowerCase(Locale.ROOT)
                            + " earnings before disability (earnings).");
                }
                BigDecimal full = earnings == null ? amount : earnings.multiply(number(terms, "INCOME_PERCENT"))
                        .divide(BigDecimal.valueOf(1200), 2, java.math.RoundingMode.HALF_UP);
                // Partial income: earnings while partially back at work reduce the benefit in proportion
                // (PROPORTIONATE), or end it (NONE).
                BigDecimal current = GroupRecords.decimal(body, "currentEarnings", "Current earnings");
                current = current == null ? null : GroupRecords.money(current, "Current earnings", true);
                BigDecimal factor = partialFactor(terms, earnings, current);
                limit = full.multiply(factor).setScale(2, java.math.RoundingMode.HALF_UP);
                incomeBasis = new String[] {definition};
                incomeAmounts = new BigDecimal[] {earnings, current, full, factor};
                firstPayment = event.plusMonths(months(terms, "DEFERRED_MONTHS"));
                cessation = "TIP".equals(terms.get("VARIANT")) ? firstPayment.plusMonths(months(terms, "TIP_MONTHS"))
                        : member.getDateOfBirth().plusYears(months(terms, "RETIREMENT_AGE"));
                escalation = number(terms, "ESCALATION_PERCENT");
                Integer backdating = months(terms, "BACKDATING_MONTHS");
                if (backdating != null && firstPayment.plusMonths(backdating).isBefore(com.nsure.common.BusinessTime.today())) {
                    firstPayment = com.nsure.common.BusinessTime.today().minusMonths(backdating);
                }
            }
            default -> limit = member.getAcceptedCover();
        }
        limit = limit.setScale(2, java.math.RoundingMode.HALF_UP);
        if (amount.compareTo(limit) > 0) {
            throw new IllegalArgumentException("The claim of " + amount.toPlainString() + " exceeds the "
                    + BenefitRules.label(benefit).toLowerCase(Locale.ROOT) + " limit of " + limit.toPlainString()
                    + (partial ? " for a partial disability" : "") + " under the terms in force on " + event + ".");
        }
        claim.details(life, lifeName, conditionGroup, partial, accident, gestation, childAge, limit, firstPayment, cessation,
                escalation);
        if (ciCondition != null) {
            claim.condition(ciCondition.getCode(), ciCondition.getSetVersion());
        }
        if (support != null) {
            claim.support(support.setScale(2, java.math.RoundingMode.HALF_UP), supportPayee);
        }
        if (incomeBasis != null) {
            claim.income(incomeBasis[0], incomeAmounts[0], incomeAmounts[1], incomeAmounts[2], incomeAmounts[3]);
        }
    }

    /**
     * Approval rules: a critical illness needs the survival period met; a disability its assessment period; a death
     * claim every item of the scheme's DEATH_EVIDENCE confirmed as received (PACK-GLA).
     */
    private static void approvalRules(GroupClaim claim, Map<String, String> terms, JsonNode body) {
        if ("GLA".equals(claim.getBenefitType()) && terms.get("DEATH_EVIDENCE") != null) {
            List<String> required = java.util.Arrays.stream(terms.get("DEATH_EVIDENCE").split("[,;]"))
                    .map(String::trim).filter(x -> !x.isEmpty()).toList();
            java.util.Set<String> received = new java.util.HashSet<>();
            JsonNode given = body.get("evidenceReceived");
            if (given != null && given.isArray()) {
                given.forEach(n -> received.add(n.asText("").trim().toLowerCase(Locale.ROOT)));
            }
            List<String> missing = required.stream().filter(r -> !received.contains(r.toLowerCase(Locale.ROOT))).toList();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("The scheme's death evidence is not all received: "
                        + String.join(", ", missing) + ". Confirm each item (evidenceReceived) before approving.");
            }
            claim.evidence(String.join(", ", required));
        }
        if ("CRITICAL_ILLNESS".equals(claim.getBenefitType())) {
            int days = months(terms, "SURVIVAL_DAYS");
            LocalDate survival = GroupRecords.text(body, "survivalConfirmedOn") == null ? null
                    : GroupRecords.date(body, "survivalConfirmedOn", "Survival confirmed on");
            LocalDate earliest = claim.getEventDate().plusDays(days);
            if (survival == null || survival.isBefore(earliest) || survival.isAfter(com.nsure.common.BusinessTime.today())) {
                throw new IllegalArgumentException("A critical-illness claim is approved once survival for " + days
                        + " days after diagnosis is confirmed (on or after " + earliest + "): give survivalConfirmedOn.");
            }
            claim.survivalConfirmed(survival);
        }
        if ("LUMP_SUM_DISABILITY".equals(claim.getBenefitType())) {
            LocalDate assessed = claim.getEventDate().plusMonths(months(terms, "ASSESSMENT_MONTHS"));
            if (assessed.isAfter(com.nsure.common.BusinessTime.today())) {
                throw new IllegalArgumentException("The disability assessment period runs to " + assessed
                        + "; it can be approved after that.");
            }
        }
    }

    /** A paid critical illness that accelerates the life cover reduces it by the amount paid. */
    private void accelerate(GroupClaim claim, String actor) {
        if (!"CRITICAL_ILLNESS".equals(claim.getBenefitType()) || !"YES".equals(terms(claim).get("ACCELERATES_GLA"))) {
            return;
        }
        SchemeMember m = claim.getMember();
        BigDecimal before = m.getAcceptedCover();
        BigDecimal amount = claim.getApprovedAmount().min(before);
        m.accelerate(amount);
        claim.accelerated(amount);
        records.memberChanged(new MemberChange(m, "ACCELERATION", com.nsure.common.BusinessTime.today(), m.getSalary(), before, claim.getRef(),
                "Life cover reduced by critical-illness payment " + claim.getRef(), actor));
        records.refreshTotals(m.getScheme());
    }

    /**
     * Reinstates life cover an accelerated critical-illness payment reduced (AT-GL02-03): refused until the insurer's
     * reinstatement rule is configured; under AFTER_12_MONTHS, from twelve months after the payment.
     */
    private void reinstate(GroupClaim claim, String note, String actor) {
        if (!"CRITICAL_ILLNESS".equals(claim.getBenefitType()) || claim.getAcceleratedAmount() == null
                || claim.getAcceleratedAmount().signum() <= 0) {
            throw new IllegalArgumentException(claim.getRef() + " did not accelerate any life cover.");
        }
        if (claim.getReinstatedOn() != null) {
            throw new ConflictException(claim.getRef() + " was already reinstated on " + claim.getReinstatedOn() + ".");
        }
        String rule = terms(claim).get("REINSTATEMENT_RULE");
        if (rule == null || "NOT_CONFIGURED".equals(rule)) {
            throw new IllegalArgumentException("No approved reinstatement rule is configured for critical illness, so the"
                    + " accelerated cover cannot be reinstated.");
        }
        LocalDate paid = claim.getUpdatedAt().toLocalDate();
        if ("AFTER_12_MONTHS".equals(rule) && paid.plusMonths(12).isAfter(com.nsure.common.BusinessTime.today())) {
            throw new IllegalArgumentException("Under the reinstatement rule cover is reinstated from " + paid.plusMonths(12)
                    + ".");
        }
        SchemeMember m = claim.getMember();
        BigDecimal before = m.getAcceptedCover();
        m.reinstate(claim.getAcceleratedAmount());
        claim.reinstated(com.nsure.common.BusinessTime.today(), note, actor);
        records.memberChanged(new MemberChange(m, "REINSTATEMENT", com.nsure.common.BusinessTime.today(), m.getSalary(), before, claim.getRef(),
                "Accelerated cover reinstated: " + note, actor));
        records.refreshTotals(m.getScheme());
    }

    // ── PACK-GLA: cover continued during disability ──────────────────────────────────────────────

    /**
     * Whether a member episode that ended before the event still gives life cover on it: the member left while an
     * income or disability benefit that started before leaving was in payment, the benefit was still being paid on
     * the event date, and the scheme's GLA term CONTINUE_DURING_DISABILITY is YES.
     */
    private boolean continuedDuringDisability(SchemeMember m, LocalDate event) {
        if (m.getExitDate() == null || !event.isAfter(m.getExitDate()) || event.isBefore(m.getJoinDate())
                || !"YES".equals(rules.resolved(m.getScheme().getRef(), m.getCategory().getCode(), "GLA", m.getExitDate())
                        .get("CONTINUE_DURING_DISABILITY"))) {
            return false;
        }
        return em.createQuery("select c from GroupClaim c where c.member = :m and c.benefitType in :types"
                        + " and c.status in :paying and c.eventDate <= :exit", GroupClaim.class)
                .setParameter("m", m).setParameter("types", List.of("INCOME_PROTECTION", "LUMP_SUM_DISABILITY"))
                .setParameter("paying", Set.of(GroupClaim.IN_PAYMENT, GroupClaim.CEASED))
                .setParameter("exit", m.getExitDate()).getResultList().stream()
                .anyMatch(c -> GroupClaim.IN_PAYMENT.equals(c.getStatus())
                        || c.getCeasedFrom() != null && event.isBefore(c.getCeasedFrom()));
    }

    // ── PACK-CI: the condition catalogue ─────────────────────────────────────────────────────────

    /** The catalogue condition claimed, checked against the condition set and version in the member's terms. */
    private CiCondition condition(JsonNode body, Map<String, String> terms) {
        String code = GroupRecords.requiredText(body, "conditionCode", "Condition", 40).toUpperCase(Locale.ROOT);
        String version = terms.get("CONDITION_SET_VERSION");
        String set = terms.get("CONDITION_SET") == null ? "CORE" : terms.get("CONDITION_SET");
        CiCondition c = em.createQuery("select c from CiCondition c where c.setVersion = :v and c.code = :code",
                        CiCondition.class).setParameter("v", version).setParameter("code", code).getResultStream()
                .findFirst().orElseThrow(() -> new IllegalArgumentException(code + " is not a condition in the "
                        + "critical-illness catalogue version " + version + "."));
        if (!c.inSet(set)) {
            throw new IllegalArgumentException(c.getName() + " is covered from the " + c.getMinSet() + " condition set;"
                    + " this member's cover is on the " + set + " set (" + version + ").");
        }
        return c;
    }

    /** PACK-CI: the condition catalogue of a version (default the product's), optionally only one set's conditions. */
    @Transactional(readOnly = true)
    public Map<String, Object> conditions(String version, String set) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        String v = version == null || version.isBlank() ? rules.resolved("-", null, "CRITICAL_ILLNESS",
                com.nsure.common.BusinessTime.today()).get("CONDITION_SET_VERSION") : version.trim();
        String s = set == null || set.isBlank() ? null : set.trim().toUpperCase(Locale.ROOT);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("version", v);
        out.put("versions", em.createQuery("select distinct c.setVersion from CiCondition c order by c.setVersion",
                String.class).getResultList());
        out.put("sets", CiCondition.SETS);
        out.put("conditions", em.createQuery("select c from CiCondition c where c.setVersion = :v order by c.relatedGroup,"
                + " c.code", CiCondition.class).setParameter("v", v).getResultList().stream()
                .filter(c -> s == null || c.inSet(s)).map(c -> {
                    Map<String, Object> x = new java.util.LinkedHashMap<>();
                    x.put("code", c.getCode());
                    x.put("name", c.getName());
                    x.put("minSet", c.getMinSet());
                    x.put("relatedGroup", c.getRelatedGroup());
                    x.put("payoutPercent", c.getPayoutPercent());
                    x.put("definition", c.getDefinition());
                    x.put("sets", CiCondition.SETS.stream().filter(c::inSet).toList());
                    return x;
                }).toList());
        return out;
    }

    // ── PACK-FAM ─────────────────────────────────────────────────────────────────────────────────

    /** What earlier claims on the same family life have used (claimed while pending, approved once decided). */
    private BigDecimal claimedOnLife(SchemeMember member, String life, String lifeName) {
        if (!"MEMBER".equals(life) && lifeName == null) {
            return BigDecimal.ZERO; // an unnamed child or stillbirth cannot be matched to an earlier event
        }
        BigDecimal used = BigDecimal.ZERO;
        for (GroupClaim c : em.createQuery("select c from GroupClaim c where c.member = :m and c.benefitType = 'FAMILY'"
                + " and c.lifeInsured = :life and c.status <> :declined", GroupClaim.class).setParameter("m", member)
                .setParameter("life", life).setParameter("declined", GroupClaim.DECLINED).getResultList()) {
            if (lifeName != null && (c.getLifeName() == null || !c.getLifeName().equalsIgnoreCase(lifeName))) {
                continue;
            }
            BigDecimal paid = c.getApprovedAmount() != null ? c.getApprovedAmount() : c.getClaimedAmount();
            BigDecimal support = c.getSupportAmount() == null ? BigDecimal.ZERO : c.getSupportAmount();
            used = used.add(paid.subtract(support).max(BigDecimal.ZERO));
        }
        return used;
    }

    // ── PACK-IP: partial income, schedule, reviews, cessation and recovery ───────────────────────

    /** The share of the benefit paid with the given current earnings: 1 when not working. */
    private static BigDecimal partialFactor(Map<String, String> terms, BigDecimal earnings, BigDecimal current) {
        if (current == null || current.signum() == 0) {
            return BigDecimal.ONE;
        }
        if (earnings == null || earnings.signum() <= 0) {
            throw new IllegalArgumentException("Current earnings need the pre-disability earnings to compare with.");
        }
        if (current.compareTo(earnings) >= 0) {
            throw new IllegalArgumentException("Current earnings of " + current.toPlainString() + " are not below the "
                    + earnings.toPlainString() + " earned before disability, so no income is lost.");
        }
        if ("NONE".equals(terms.get("PARTIAL_INCOME"))) {
            throw new IllegalArgumentException("The scheme pays no benefit on a partial return to work"
                    + " (PARTIAL_INCOME NONE).");
        }
        return BigDecimal.ONE.subtract(current.divide(earnings, 6, java.math.RoundingMode.HALF_UP));
    }

    /** At approval: the base benefit, the rehabilitation programme and the schedule to the first review. */
    private void startIncome(GroupClaim claim, BigDecimal approved, JsonNode body) {
        BigDecimal factor = claim.getPartialFactor();
        BigDecimal base = factor.signum() == 0 ? approved : approved.divide(factor, 2, java.math.RoundingMode.HALF_UP);
        if (claim.getBaseMonthlyBenefit() == null || base.compareTo(claim.getBaseMonthlyBenefit()) < 0) {
            claim.baseMonthly(base);
        }
        String plan = GroupRecords.text(body, "rehabilitationPlan");
        if (plan != null) {
            if (plan.length() > 500) {
                throw new IllegalArgumentException("Rehabilitation plan must be at most 500 characters");
            }
            claim.rehabilitation(plan, "REQUIRED");
        }
        income.extend(claim, claim.getNextReviewDate());
    }

    /**
     * A review of an income benefit in payment: new earnings while partially back at work re-price the unpaid
     * instalments, and where a rehabilitation programme is set the review records whether it is kept. Not keeping it
     * holds the payments, or ceases the benefit where the scheme's REHAB_NON_COMPLIANCE term is CEASE. Returns false
     * when the review ceased the benefit.
     */
    private boolean review(GroupClaim claim, JsonNode body, String note, String actor) {
        if (!"INCOME_PROTECTION".equals(claim.getBenefitType())) {
            return true;
        }
        Map<String, String> terms = terms(claim);
        LocalDate today = com.nsure.common.BusinessTime.today();
        if (body.has("currentEarnings")) {
            BigDecimal current = GroupRecords.decimal(body, "currentEarnings", "Current earnings");
            current = current == null ? null : GroupRecords.money(current, "Current earnings", true);
            claim.partialIncome(current, partialFactor(terms, claim.getPreDisabilityEarnings(), current));
            income.reprice(claim, today.withDayOfMonth(1));
        }
        String plan = GroupRecords.text(body, "rehabilitationPlan");
        if (plan != null) {
            claim.rehabilitation(plan.length() > 500 ? plan.substring(0, 500) : plan, "REQUIRED");
        }
        if (claim.getRehabPlan() != null) {
            if (!body.has("rehabCompliant")) {
                throw new IllegalArgumentException("A rehabilitation programme is set: record whether the member keeps"
                        + " to it (rehabCompliant).");
            }
            boolean kept = body.path("rehabCompliant").asBoolean(false);
            claim.rehabStatus(kept ? "COMPLIANT" : "NOT_COMPLIANT");
            if (!kept && "CEASE".equals(terms.get("REHAB_NON_COMPLIANCE"))) {
                cease(claim, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode(),
                        "Rehabilitation programme not kept: " + note, actor);
                return false;
            }
            income.hold(claim, !kept);
        }
        return true;
    }

    /** {ceasedFrom?}: the benefit stops from that day (today by default); paid days after it become a recovery. */
    private void cease(GroupClaim claim, JsonNode body, String note, String actor) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        LocalDate from = GroupRecords.text(body, "ceasedFrom") == null ? today
                : GroupRecords.date(body, "ceasedFrom", "Ceased from");
        if (from.isAfter(today)) {
            throw new IllegalArgumentException("The benefit cannot be ceased from a future date.");
        }
        if (from.isBefore(claim.getEventDate())) {
            throw new IllegalArgumentException("The benefit cannot cease before the event date " + claim.getEventDate()
                    + ".");
        }
        claim.cease(note, actor);
        if ("INCOME_PROTECTION".equals(claim.getBenefitType())) {
            claim.ceasedFrom(from);
            BigDecimal overpaid = income.cease(claim, from);
            if (overpaid.signum() > 0) {
                claim.recovery(overpaid);
            }
        }
    }

    /** {paymentReference}: pays the instalments due by today and posts them as one group claim payment. */
    private void payInstalments(GroupClaim claim, String reference, String actor) {
        List<ClaimInstalment> paid = income.payDue(claim, reference, actor);
        if (paid.isEmpty()) {
            throw new IllegalArgumentException(claim.getRef() + " has no instalment due for payment"
                    + ("NOT_COMPLIANT".equals(claim.getRehabStatus()) ? " (instalments are held: rehabilitation"
                    + " programme not kept)" : "") + ".");
        }
        BigDecimal total = paid.stream().map(ClaimInstalment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("schemeRef", claim.getScheme().getRef());
        data.put("claimRef", claim.getRef());
        data.put("memberKey", claim.getMember().getMemberKey());
        data.put("benefit", claim.getBenefitType());
        data.put("paymentReference", reference);
        data.put("instalments", paid.stream().map(ClaimInstalment::getInstalmentNo).toList());
        data.put("amount", total.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        records.publish(com.nsure.integration.Events.GROUP_CLAIM_PAID, claim.getRef(), data, actor);
    }

    /** {amount, paymentReference}: money recovered from an overpaid income benefit. */
    private void recover(GroupClaim claim, JsonNode body, String actor) {
        BigDecimal due = claim.getRecoveryAmount() == null ? BigDecimal.ZERO
                : claim.getRecoveryAmount().subtract(claim.getRecoveredAmount());
        if (due.signum() <= 0) {
            throw new IllegalArgumentException(claim.getRef() + " has nothing to recover.");
        }
        BigDecimal amount = GroupRecords.money(GroupRecords.decimal(body, "amount", "Amount"), "Amount", false);
        if (amount.compareTo(due) > 0) {
            throw new IllegalArgumentException("Only " + due.toPlainString() + " is left to recover.");
        }
        String reference = GroupRecords.requiredText(body, "paymentReference", "Receipt reference", 80);
        claim.recovered(amount, actor);
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("schemeRef", claim.getScheme().getRef());
        data.put("claimRef", claim.getRef());
        data.put("memberKey", claim.getMember().getMemberKey());
        data.put("benefit", claim.getBenefitType());
        data.put("paymentReference", reference);
        // A recovery reverses part of the benefit paid.
        data.put("amount", amount.negate().toPlainString());
        data.put("recovery", true);
        records.publish(com.nsure.integration.Events.GROUP_CLAIM_PAID, claim.getRef(), data, actor);
    }

    /** PACK-IP: a claim's instalment schedule. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> instalments(String ref) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        GroupClaim claim = em.createQuery("select c from GroupClaim c where c.ref = :ref", GroupClaim.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Claim " + ref + " not found"));
        return income.instalments(claim).stream().map(IncomeBenefits::view).toList();
    }

    /** The benefit's sum assured for the member from the scheme's definition (multiple of salary or fixed). */
    private BigDecimal sumAssured(SchemeMember member, String benefit) {
        Object[] def = em.createQuery("select b.basis, b.multiple, b.fixedAmount from SchemeBenefit b where b.schemeRef = :r"
                        + " and b.benefitType = :t", Object[].class)
                .setParameter("r", member.getScheme().getRef()).setParameter("t", benefit).getResultStream().findFirst()
                .orElse(null);
        if (def == null) {
            return member.getAcceptedCover();
        }
        if ("FIXED".equals(def[0]) && def[2] != null) {
            return (BigDecimal) def[2];
        }
        if ("SALARY_MULTIPLE".equals(def[0]) && def[1] != null && member.getSalary() != null) {
            return member.getSalary().multiply((BigDecimal) def[1]).setScale(2, java.math.RoundingMode.HALF_UP);
        }
        return member.getAcceptedCover();
    }

    /** Admitted (approved or paid) amounts already on the member's claims for the benefit, or one condition group. */
    private BigDecimal admitted(SchemeMember member, String benefit, String conditionGroup) {
        BigDecimal total = em.createQuery("select coalesce(sum(c.approvedAmount), 0) from GroupClaim c where c.member = :m"
                        + " and c.benefitType = :b and c.status in :admitted"
                        + (conditionGroup == null ? "" : " and c.conditionGroup = :g"), BigDecimal.class)
                .setParameter("m", member).setParameter("b", benefit).setParameter("admitted", GroupClaim.ADMITTED)
                .setParameter(conditionGroup == null ? "b" : "g", conditionGroup == null ? benefit : conditionGroup)
                .getSingleResult();
        return total == null ? BigDecimal.ZERO : total;
    }

    private static String reason(String note, String what) {
        if (note == null) {
            throw new IllegalArgumentException("Please enter a note for " + what);
        }
        return note;
    }

    private static void expect(GroupClaim claim, String status) {
        if (!status.equals(claim.getStatus())) {
            throw new ConflictException(claim.getRef() + " is " + claim.getStatus().toLowerCase(Locale.ROOT)
                    .replace('_', ' ') + "; this step needs it " + status.toLowerCase(Locale.ROOT).replace('_', ' ')
                    + ".");
        }
    }

    GroupViews.ClaimView view(GroupClaim c) {
        SchemeMember m = c.getMember();
        Map<String, Object> d = new java.util.LinkedHashMap<>();
        if (c.getConditionCode() != null) {
            d.put("conditionCode", c.getConditionCode());
            d.put("conditionSetVersion", c.getConditionSetVersion());
        }
        if ("INCOME_PROTECTION".equals(c.getBenefitType())) {
            d.put("earningsDefinition", c.getEarningsDefinition());
            d.put("preDisabilityEarnings", c.getPreDisabilityEarnings());
            d.put("currentEarnings", c.getCurrentEarnings());
            d.put("baseMonthlyBenefit", c.getBaseMonthlyBenefit());
            d.put("partialFactor", c.getPartialFactor());
            d.put("rehabPlan", c.getRehabPlan());
            d.put("rehabStatus", c.getRehabStatus());
            d.put("ceasedFrom", c.getCeasedFrom());
            d.put("recoveryAmount", c.getRecoveryAmount());
            d.put("recoveredAmount", c.getRecoveredAmount());
            List<ClaimInstalment> plan = income.instalments(c);
            d.put("instalmentsScheduled", plan.size());
            d.put("instalmentsPaid", plan.stream().filter(i -> ClaimInstalment.PAID.equals(i.getStatus())).count());
            d.put("paidToDate", plan.stream().filter(i -> ClaimInstalment.PAID.equals(i.getStatus()))
                    .map(ClaimInstalment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
            d.put("dueNow", plan.stream().filter(i -> ClaimInstalment.DUE.equals(i.getStatus())
                    && !i.getDueDate().isAfter(com.nsure.common.BusinessTime.today()))
                    .map(ClaimInstalment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
            d.put("held", plan.stream().filter(i -> ClaimInstalment.HELD.equals(i.getStatus())).count());
        }
        if (c.getSupportAmount() != null) {
            d.put("supportAmount", c.getSupportAmount());
            d.put("supportPayee", c.getSupportPayee());
        }
        if (c.getEvidenceReceived() != null) {
            d.put("evidenceReceived", c.getEvidenceReceived());
        } else if ("GLA".equals(c.getBenefitType()) && GroupClaim.NOTIFIED.equals(c.getStatus())) {
            // PACK-GLA: what the approver must confirm (DEATH_EVIDENCE in the member's terms on the event date).
            String evidence = terms(c).get("DEATH_EVIDENCE");
            d.put("requiredEvidence", evidence == null ? List.of() : java.util.Arrays.stream(evidence.split("[,;]"))
                    .map(String::trim).filter(x -> !x.isEmpty()).toList());
        }
        if (c.isCoverContinuity()) {
            d.put("coverContinuity", true);
        }
        return new GroupViews.ClaimView(c.getRef(), c.getScheme().getRef(), m.getId(), m.getMemberKey(), m.fullName(),
                c.getBenefitType(), c.getEventDate(), c.getClaimedAmount(), c.getApprovedAmount(), c.getStatus(),
                c.getNextReviewDate(), c.getPaymentReference(), c.getNote(), c.getNotifiedBy(), c.getNotifiedAt(),
                c.getDecidedBy(), c.getDecidedAt(), c.getLifeInsured(), c.getLifeName(), c.getConditionGroup(),
                c.isPartial(), c.isAccident(), c.getBenefitLimit(), c.getFirstPaymentDate(), c.getCessationDate(),
                c.getEscalationPercent(), c.getSurvivalConfirmedOn(), c.getAcceleratedAmount(), c.getReinstatedOn(), d);
    }
}
