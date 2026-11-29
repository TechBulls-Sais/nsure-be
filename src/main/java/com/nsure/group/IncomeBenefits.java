package com.nsure.group;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * The recurring payment schedule of an income-protection claim in payment (PACK-IP, NS-GL02-004). Instalments are
 * monthly from the first payment date (after the deferred period, backdated within the backdating limit), one per month
 * of disability, each due at the end of its month, and are only scheduled up to the next review: a review extends the
 * schedule. Each instalment is the base monthly benefit (earnings on the scheme's earnings definition x the income
 * percentage) x the escalation factor (the annual escalation compounds on each anniversary of the first payment) x the
 * partial-income factor (the share of earnings still lost while partially back at work). Nothing is scheduled past the
 * cessation date (TIP benefit period end, or retirement age for GIP); a cessation cancels what is unpaid after it and
 * turns what was paid for days after it into a recovery. Runs in the caller's transaction.
 */
@Component
class IncomeBenefits {

    private final EntityManager em;

    IncomeBenefits(EntityManager em) {
        this.em = em;
    }

    List<ClaimInstalment> instalments(GroupClaim claim) {
        if (claim.getId() == null) {
            return List.of();
        }
        return em.createQuery("select i from ClaimInstalment i where i.claim = :c order by i.instalmentNo",
                ClaimInstalment.class).setParameter("c", claim).getResultList();
    }

    /** The compound escalation factor for a month starting on the day: (1 + e%) ^ whole years since first payment. */
    static BigDecimal escalationFactor(GroupClaim claim, LocalDate periodFrom) {
        BigDecimal e = claim.getEscalationPercent();
        int years = Math.max(0, Period.between(claim.getFirstPaymentDate(), periodFrom).getYears());
        if (e == null || e.signum() == 0 || years == 0) {
            return BigDecimal.ONE.setScale(8);
        }
        return BigDecimal.ONE.add(e.divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP))
                .pow(years, MathContext.DECIMAL64).setScale(8, RoundingMode.HALF_UP);
    }

    /** Base x escalation x partial, prorated when the instalment covers less than its whole month. */
    static BigDecimal amount(BigDecimal base, BigDecimal escalation, BigDecimal partial, LocalDate from, LocalDate to,
            LocalDate fullTo) {
        BigDecimal full = base.multiply(escalation).multiply(partial);
        if (!to.equals(fullTo)) {
            long days = ChronoUnit.DAYS.between(from, to) + 1;
            long month = ChronoUnit.DAYS.between(from, fullTo) + 1;
            full = full.multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(month), 10, RoundingMode.HALF_UP);
        }
        return full.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Schedules the instalments for the months starting before {@code until} (the next review) and before the benefit
     * ends; the ones already scheduled are kept. A member not keeping to the rehabilitation programme has them HELD.
     */
    List<ClaimInstalment> extend(GroupClaim claim, LocalDate until) {
        if (claim.getFirstPaymentDate() == null || claim.getBaseMonthlyBenefit() == null) {
            return List.of();
        }
        List<ClaimInstalment> existing = instalments(claim);
        LocalDate end = claim.getCessationDate();
        if (claim.getCeasedFrom() != null && (end == null || claim.getCeasedFrom().isBefore(end))) {
            end = claim.getCeasedFrom();
        }
        List<ClaimInstalment> added = new ArrayList<>();
        String status = "NOT_COMPLIANT".equals(claim.getRehabStatus()) ? ClaimInstalment.HELD : ClaimInstalment.DUE;
        for (int n = existing.size() + 1; n <= 600; n++) {
            LocalDate from = claim.getFirstPaymentDate().plusMonths(n - 1L);
            if (!from.isBefore(until) || end != null && !from.isBefore(end)) {
                break;
            }
            LocalDate fullTo = claim.getFirstPaymentDate().plusMonths(n).minusDays(1);
            LocalDate to = end != null && !fullTo.isBefore(end) ? end.minusDays(1) : fullTo;
            BigDecimal esc = escalationFactor(claim, from);
            BigDecimal partial = claim.getPartialFactor().setScale(6, RoundingMode.HALF_UP);
            BigDecimal amount = amount(claim.getBaseMonthlyBenefit(), esc, partial, from, to, fullTo);
            String note = (esc.compareTo(BigDecimal.ONE) > 0 ? "Escalated x" + esc.stripTrailingZeros().toPlainString()
                    + "; " : "") + (partial.compareTo(BigDecimal.ONE) < 0 ? "partial income x"
                    + partial.stripTrailingZeros().toPlainString() + "; " : "") + (to.equals(fullTo) ? ""
                    : "part month to the cessation date; ") + (ClaimInstalment.HELD.equals(status)
                    ? "held: rehabilitation programme not kept" : "");
            ClaimInstalment i = new ClaimInstalment(claim, n, from, to, claim.getBaseMonthlyBenefit(), esc, partial,
                    amount, status, note.isBlank() ? null : note.replaceAll("; $", ""));
            em.persist(i);
            added.add(i);
        }
        return added;
    }

    /** A review's partial-income factor applies to the unpaid instalments for months from {@code from} on. */
    void reprice(GroupClaim claim, LocalDate from) {
        BigDecimal partial = claim.getPartialFactor().setScale(6, RoundingMode.HALF_UP);
        for (ClaimInstalment i : instalments(claim)) {
            if ((ClaimInstalment.DUE.equals(i.getStatus()) || ClaimInstalment.HELD.equals(i.getStatus()))
                    && !i.getPeriodFrom().isBefore(from) && i.getPartialFactor().compareTo(partial) != 0) {
                LocalDate fullTo = i.getPeriodFrom().plusMonths(1).minusDays(1);
                i.reprice(partial, amount(i.getBaseAmount(), i.getEscalationFactor(), partial, i.getPeriodFrom(),
                        i.getPeriodTo(), fullTo), "Partial income x" + partial.stripTrailingZeros().toPlainString()
                        + " from the review");
            }
        }
    }

    /** Holds (rehabilitation not kept) or releases the unpaid instalments. */
    void hold(GroupClaim claim, boolean hold) {
        for (ClaimInstalment i : instalments(claim)) {
            if (hold && ClaimInstalment.DUE.equals(i.getStatus())) {
                i.status(ClaimInstalment.HELD, "Held: rehabilitation programme not kept");
            } else if (!hold && ClaimInstalment.HELD.equals(i.getStatus())) {
                i.status(ClaimInstalment.DUE, "Released: rehabilitation programme kept");
            }
        }
    }

    /**
     * The benefit stops from {@code ceasedFrom}: unpaid instalments after it are cancelled, one straddling it is cut to
     * the day before, and what was already paid for days from it on is returned as the amount to recover.
     */
    BigDecimal cease(GroupClaim claim, LocalDate ceasedFrom) {
        BigDecimal overpaid = BigDecimal.ZERO.setScale(2);
        for (ClaimInstalment i : instalments(claim)) {
            if (ClaimInstalment.CANCELLED.equals(i.getStatus()) || i.getPeriodTo().isBefore(ceasedFrom)) {
                continue;
            }
            boolean paid = ClaimInstalment.PAID.equals(i.getStatus());
            if (!i.getPeriodFrom().isBefore(ceasedFrom)) {
                if (paid) {
                    overpaid = overpaid.add(i.getAmount());
                } else {
                    i.status(ClaimInstalment.CANCELLED, "Cancelled: benefit ceased from " + ceasedFrom);
                }
            } else {
                LocalDate lastDay = ceasedFrom.minusDays(1);
                BigDecimal kept = amount(i.getAmount(), BigDecimal.ONE, BigDecimal.ONE, i.getPeriodFrom(), lastDay,
                        i.getPeriodTo());
                if (paid) {
                    overpaid = overpaid.add(i.getAmount().subtract(kept));
                } else {
                    i.shorten(lastDay, kept, "Part month: benefit ceased from " + ceasedFrom);
                }
            }
        }
        return overpaid;
    }

    /** Pays every DUE instalment due by today; returns those paid. */
    List<ClaimInstalment> payDue(GroupClaim claim, String reference, String actor) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<ClaimInstalment> paid = new ArrayList<>();
        for (ClaimInstalment i : instalments(claim)) {
            if (ClaimInstalment.DUE.equals(i.getStatus()) && !i.getDueDate().isAfter(today)) {
                i.paid(reference + "-" + i.getInstalmentNo(), actor);
                paid.add(i);
            }
        }
        return paid;
    }

    static Map<String, Object> view(ClaimInstalment i) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("instalmentNo", i.getInstalmentNo());
        v.put("periodFrom", i.getPeriodFrom());
        v.put("periodTo", i.getPeriodTo());
        v.put("dueDate", i.getDueDate());
        v.put("baseAmount", i.getBaseAmount());
        v.put("escalationFactor", i.getEscalationFactor());
        v.put("partialFactor", i.getPartialFactor());
        v.put("amount", i.getAmount());
        v.put("status", i.getStatus());
        v.put("note", i.getNote());
        v.put("paymentReference", i.getPaymentReference());
        v.put("paidBy", i.getPaidBy());
        v.put("paidAt", i.getPaidAt());
        return v;
    }
}
