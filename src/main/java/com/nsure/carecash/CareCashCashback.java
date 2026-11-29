package com.nsure.carecash;

import com.nsure.common.Money;
import com.nsure.portfolio.CoverEpisode;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.ProductOptions;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Care Cash cashback inside the Care Cash rule set (section 07 "Cashback", CC-CASH): every
 * {@code cashbackIntervalMonths} months in cover the policy pays {@code cashbackPremiumMultiple} × the eligible monthly
 * premium. The rule set says whether the cashback is OPTIONAL (only on policies that elected it at quote/application)
 * or GUARANTEED, which premium counts (the plan premium, without option premiums, or the total premium), how months
 * without cover between a lapse and its reinstatement count (PAUSE: they do not count and later due dates move by
 * them; RESTART: the clock starts again at reinstatement) and whether a claim paid in the period stops it (PAYABLE
 * despite claims, as the source describes, or NOT_PAYABLE). The due cashbacks are raised by the contractual benefit
 * run and approved and paid like every other contractual benefit.
 */
@Service
public class CareCashCashback {

    /** A cashback falling (or next to fall) due, with how it was worked out. */
    public record Due(LocalDate dueDate, BigDecimal amount, String basis) {
    }

    static final String PRODUCT = "Care Cash";

    private final EntityManager em;
    private final CareCashRules rules;
    private final ProductOptions options;

    public CareCashCashback(EntityManager em, CareCashRules rules, ProductOptions options) {
        this.em = em;
        this.rules = rules;
        this.options = options;
    }

    public boolean appliesTo(InsurancePolicy policy) {
        return PRODUCT.equals(policy.getProduct());
    }

    /**
     * The cashbacks due by {@code asOf} ({@code dueOnly}), or the next one after today. Empty when the product is not
     * Care Cash, the rule set has no cashback, or it is optional and the policy did not elect it.
     */
    public List<Due> schedule(InsurancePolicy policy, LocalDate asOf, boolean dueOnly) {
        List<Due> out = new ArrayList<>();
        if (!appliesTo(policy) || policy.getCoverStartDate() == null) {
            return out;
        }
        LocalDate today = com.nsure.common.BusinessTime.today();
        CareCashRules.Values v = rules.inForce(today);
        int multiple = v.i("cashbackPremiumMultiple");
        int interval = v.i("cashbackIntervalMonths");
        if (multiple <= 0 || interval <= 0) {
            return out;
        }
        boolean optional = "OPTIONAL".equals(v.s("cashbackElection"));
        if (optional && !options.elected(policy.getRef(), "CASHBACK")) {
            return out;
        }
        BigDecimal premium = "TOTAL_PREMIUM".equals(v.s("cashbackPremiumBasis"))
                ? (policy.getPremium() == null ? BigDecimal.ZERO : policy.getPremium())
                : options.planPremium(policy);
        BigDecimal amount = Money.of(premium.multiply(BigDecimal.valueOf(multiple)).setScale(2, RoundingMode.HALF_UP));
        // Months without cover: the gaps between the policy's cover episodes (lapse to reinstatement).
        List<LocalDate[]> gaps = gaps(policy.getRef());
        boolean restart = "RESTART".equals(v.s("cashbackLapseTreatment"));
        LocalDate start = policy.getCoverStartDate();
        if (restart && !gaps.isEmpty()) {
            start = gaps.get(gaps.size() - 1)[1];
        }
        boolean claimsStop = "NOT_PAYABLE".equals(v.s("cashbackAfterClaims"));
        String component = "TOTAL_PREMIUM".equals(v.s("cashbackPremiumBasis")) ? "total monthly premium"
                : "plan premium (option premiums excluded)";
        for (int k = 1; k < 100; k++) {
            LocalDate due = start.plusMonths((long) k * interval);
            long paused = 0;
            if (!restart) {
                for (LocalDate[] gap : gaps) {
                    if (!gap[0].isAfter(due)) {
                        long days = ChronoUnit.DAYS.between(gap[0], gap[1]);
                        due = due.plusDays(days);
                        paused += days;
                    }
                }
            }
            LocalDate periodStart = due.minusMonths(interval);
            String basis = multiple + " × " + component + " " + Money.text(premium) + " after " + interval
                    + " months in cover (Care Cash rules v" + v.version() + ", cashback " + (optional ? "elected" : "guaranteed")
                    + (restart ? (gaps.isEmpty() ? "" : "; clock restarted at reinstatement on " + start)
                            : paused > 0 ? "; " + paused + " day(s) without cover do not count" : "")
                    + (claimsStop ? "" : "; payable despite claims") + ").";
            if (dueOnly) {
                if (due.isAfter(asOf)) {
                    break;
                }
                if (claimsStop && claimPaidBetween(policy.getRef(), periodStart, due)) {
                    continue;
                }
                out.add(new Due(due, amount, basis));
            } else if (due.isAfter(today)) {
                out.add(new Due(due, amount, basis));
                break;
            }
        }
        return out;
    }

    /** [end of cover, restart of cover] for each period without cover between two cover episodes. */
    private List<LocalDate[]> gaps(String policyRef) {
        List<CoverEpisode> episodes = em.createQuery("select e from CoverEpisode e where e.policyRef = :ref and"
                        + " e.coverStatus = :in order by e.startedOn, e.id", CoverEpisode.class)
                .setParameter("ref", policyRef).setParameter("in", CoverEpisode.IN_COVER).getResultList();
        List<LocalDate[]> gaps = new ArrayList<>();
        for (int i = 1; i < episodes.size(); i++) {
            LocalDate ended = episodes.get(i - 1).getEndedOn();
            LocalDate restarted = episodes.get(i).getStartedOn();
            if (ended != null && restarted != null && restarted.isAfter(ended.plusDays(1))) {
                gaps.add(new LocalDate[] {ended.plusDays(1), restarted});
            }
        }
        return gaps;
    }

    private boolean claimPaidBetween(String policyRef, LocalDate from, LocalDate to) {
        return em.createQuery("select count(e) from CareCashEvent e where e.policyRef = :ref and e.status in"
                        + " ('APPROVED', 'PAYMENT_SENT', 'PAID') and e.admitDate > :from and e.admitDate <= :to", Long.class)
                .setParameter("ref", policyRef).setParameter("from", from).setParameter("to", to)
                .getSingleResult() > 0;
    }
}
