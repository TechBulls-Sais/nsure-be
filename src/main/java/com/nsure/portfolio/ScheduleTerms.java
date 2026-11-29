package com.nsure.portfolio;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NS-IL02-005, NS-IL03-002: what the policy schedule and wording package print beyond the plan itself: the loadings,
 * exclusions and declined lives underwriting decided (per life and benefit, as accepted on the offer), and the riders
 * in force with their rated premium and wording.
 */
final class ScheduleTerms {

    /** One special term: who it applies to, the benefit, and the term itself. */
    record Term(String who, String benefit, String term) {
    }

    record Rider(String code, String name, BigDecimal cover, BigDecimal monthlyPremium, String from, String wording) {
    }

    record Extras(String caseRef, List<Term> terms, List<Rider> riders) {
        static final Extras NONE = new Extras(null, List.of(), List.of());

        boolean isEmpty() {
            return terms.isEmpty() && riders.isEmpty();
        }

        /** The terms as one paragraph, for the merged schedule statement ({{underwritingTerms}}). */
        String summary() {
            if (terms.isEmpty()) {
                return "";
            }
            List<String> parts = new ArrayList<>();
            for (Term t : terms) {
                parts.add(t.who() + " (" + t.benefit() + "): " + t.term());
            }
            return String.join("; ", parts);
        }
    }

    private ScheduleTerms() {
    }

    @SuppressWarnings("unchecked")
    static Extras of(EntityManager em, InsurancePolicy policy) {
        List<Term> terms = new ArrayList<>();
        String caseRef = null;
        if (policy.getApplicationRef() != null) {
            List<Object[]> cases = em.createNativeQuery("select record_ref, decision, loading_percent, exclusion,"
                            + " offer_status from uw_case where application_ref = ?1")
                    .setParameter(1, policy.getApplicationRef()).getResultList();
            if (!cases.isEmpty()) {
                Object[] c = cases.get(0);
                caseRef = (String) c[0];
                boolean withTerms = "ACCEPT_WITH_TERMS".equals(c[1]);
                if (withTerms && c[2] != null) {
                    terms.add(new Term("All insured lives", "Plan cover", "Premium loading of "
                            + new BigDecimal(c[2].toString()).stripTrailingZeros().toPlainString()
                            + "% (" + caseRef + ")"));
                }
                if (withTerms && c[3] != null && !c[3].toString().isBlank()) {
                    terms.add(new Term("All insured lives", "Plan cover", "Exclusion: " + c[3]));
                }
                if (withTerms) {
                    Number last = (Number) em.createNativeQuery("select max(sequence_no) from uw_decision where"
                            + " case_ref = ?1").setParameter(1, caseRef).getSingleResult();
                    if (last != null) {
                        for (Object[] l : (List<Object[]>) em.createNativeQuery("select life_name, benefit_code, decision,"
                                        + " loading_percent, exclusion, postpone_until from uw_decision_line where"
                                        + " case_ref = ?1 and sequence_no = ?2 order by id")
                                .setParameter(1, caseRef).setParameter(2, last.intValue()).getResultList()) {
                            String benefit = "BASE".equals(l[1]) ? "Plan cover" : (String) l[1];
                            if (l[3] != null) {
                                terms.add(new Term((String) l[0], benefit, "Premium loading of "
                                        + new BigDecimal(l[3].toString()).stripTrailingZeros().toPlainString() + "%"));
                            }
                            if (l[4] != null && !l[4].toString().isBlank()) {
                                terms.add(new Term((String) l[0], benefit, "Exclusion: " + l[4]));
                            }
                            if ("DECLINE".equals(l[2])) {
                                terms.add(new Term((String) l[0], benefit, "Declined by underwriting: not covered"));
                            } else if ("POSTPONE".equals(l[2])) {
                                terms.add(new Term((String) l[0], benefit, "Postponed until " + l[5]
                                        + ": not covered until a new application is accepted"));
                            }
                        }
                    }
                }
            }
        }
        if (terms.isEmpty() && policy.getUwTerms() != null && !policy.getUwTerms().isBlank()) {
            // Issued before per-life terms were kept: the accepted terms as recorded on the contract.
            terms.add(new Term("Policy", "Plan cover", policy.getUwTerms()));
        }
        List<Rider> riders = new ArrayList<>();
        for (Object[] r : (List<Object[]>) em.createNativeQuery("select r.rider_code, d.name, r.cover_amount,"
                        + " r.monthly_premium, r.effective_from, d.wording from pol_rider r left join prd_rider d on"
                        + " d.rider_code = r.rider_code and d.product = ?2 where r.policy_ref = ?1 and r.status = 'ACTIVE'"
                        + " order by r.id")
                .setParameter(1, policy.getRef()).setParameter(2, policy.getProduct()).getResultList()) {
            riders.add(new Rider((String) r[0], r[1] == null ? ((String) r[0]).toUpperCase(Locale.ROOT) : (String) r[1],
                    r[2] == null ? null : new BigDecimal(r[2].toString()),
                    r[3] == null ? null : new BigDecimal(r[3].toString()), String.valueOf(r[4]), (String) r[5]));
        }
        return new Extras(caseRef, terms, riders);
    }
}
