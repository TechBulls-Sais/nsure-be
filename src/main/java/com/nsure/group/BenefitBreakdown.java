package com.nsure.group;

import com.nsure.portfolio.GroupScheme;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * The benefit-level breakdown of a member's invoice line (NS-GL05-001). The category's rate per mille prices the
 * member's whole package; this splits that premium between the benefits the member's category actually has on the
 * billing date (scheme benefits, less those the category terms exclude). Each benefit is weighted by the approved
 * group rate table's technical premium for the member's age and sum assured on that benefit; when a benefit has no
 * approved table (or no band for the age), the whole line is apportioned by sum assured instead and says so. The last
 * share takes the rounding remainder, so the shares always add up to the billed premium. Runs in the caller's
 * transaction.
 */
@Component
class BenefitBreakdown {

    static final Map<String, String> SHORT = Map.of("GLA", "GLA", "LUMP_SUM_DISABILITY", "LSD", "CRITICAL_ILLNESS",
            "CI", "FAMILY", "FAM", "INCOME_PROTECTION", "IP", "CREDIT", "CR");

    private final EntityManager em;
    private final BenefitRules rules;
    private final GroupRating rating;

    BenefitBreakdown(EntityManager em, BenefitRules rules, GroupRating rating) {
        this.em = em;
        this.rules = rules;
        this.rating = rating;
    }

    /** A benefit's share of one member's line, before it is attached to the line. */
    record Share(String benefitType, BigDecimal sumAssured, BigDecimal sharePercent, BigDecimal premium, String basis) {
    }

    /** The scheme's benefit definitions, loaded once per invoice: type to {basis, multiple, fixedAmount}. */
    final class Scheme {
        private final String schemeRef;
        private final Map<String, Object[]> definitions = new LinkedHashMap<>();
        private final Map<String, List<String>> includedByCategory = new HashMap<>();

        Scheme(GroupScheme scheme) {
            this.schemeRef = scheme.getRef();
            for (Object[] row : em.createQuery("select b.benefitType, b.basis, b.multiple, b.fixedAmount from"
                    + " SchemeBenefit b where b.schemeRef = :r order by b.benefitType", Object[].class)
                    .setParameter("r", schemeRef).getResultList()) {
                if (!"CREDIT".equals(row[0])) {
                    definitions.put((String) row[0], row);
                }
            }
        }

        /** The benefits the category has on the day: GLA alone for a scheme without benefit definitions. */
        List<String> benefits(String category, LocalDate asAt) {
            return includedByCategory.computeIfAbsent(category + "@" + asAt, k -> {
                if (definitions.isEmpty()) {
                    return List.of("GLA");
                }
                List<String> out = new ArrayList<>();
                // The life cover first: the category rate is a rate on the accepted life cover.
                if (definitions.containsKey("GLA") && rules.included(schemeRef, category, "GLA", asAt)) {
                    out.add("GLA");
                }
                for (String type : definitions.keySet()) {
                    if (!"GLA".equals(type) && rules.included(schemeRef, category, type, asAt)) {
                        out.add(type);
                    }
                }
                return out.isEmpty() ? List.of("GLA") : out;
            });
        }

        /** The member's sum assured on a benefit: life cover, a salary multiple, a fixed amount or a year's income. */
        BigDecimal sumAssured(String type, SchemeMember m, BigDecimal lifeCover) {
            Object[] def = definitions.get(type);
            if ("GLA".equals(type) || def == null) {
                return lifeCover;
            }
            String basis = (String) def[1];
            BigDecimal multiple = (BigDecimal) def[2];
            BigDecimal fixed = (BigDecimal) def[3];
            BigDecimal salary = m.getSalary();
            if ("FIXED".equals(basis) && fixed != null) {
                return fixed;
            }
            if ("MONTHLY_INCOME_PERCENT".equals(basis) && multiple != null && salary != null) {
                return salary.multiply(multiple).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            }
            if ("SALARY_MULTIPLE".equals(basis) && multiple != null && salary != null) {
                return salary.multiply(multiple).setScale(2, RoundingMode.HALF_UP);
            }
            return fixed != null ? fixed : lifeCover;
        }

        /** Splits the member's billed premium between the category's benefits on the billing date. */
        List<Share> split(SchemeMember m, String category, BigDecimal lifeCover, BigDecimal premium, LocalDate asAt) {
            List<String> types = benefits(category, asAt);
            int age = Period.between(m.getDateOfBirth(), asAt).getYears();
            List<BigDecimal> sums = new ArrayList<>();
            List<BigDecimal> weights = new ArrayList<>();
            List<String> sources = new ArrayList<>();
            boolean tabled = true;
            for (String type : types) {
                BigDecimal sa = sumAssured(type, m, lifeCover).setScale(2, RoundingMode.HALF_UP);
                sums.add(sa);
                GroupRating.LifeRate r = types.size() == 1 ? null : rating.lifeRate(type, age, m.getSalary(), sa);
                if (r == null || r.premium().signum() <= 0) {
                    tabled = false;
                } else {
                    weights.add(r.premium());
                    sources.add("Rate table " + r.source() + ", age " + age);
                }
            }
            if (types.size() == 1) {
                return List.of(new Share(types.get(0), sums.get(0), new BigDecimal("100.0000"), premium,
                        "Whole line: the category's only benefit"));
            }
            if (!tabled) {
                weights = new ArrayList<>(sums);
                sources = new ArrayList<>();
                for (int i = 0; i < types.size(); i++) {
                    sources.add("Sum assured (no approved rate table for every benefit)");
                }
            }
            BigDecimal total = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            List<Share> out = new ArrayList<>();
            BigDecimal allocated = BigDecimal.ZERO.setScale(2);
            for (int i = 0; i < types.size(); i++) {
                BigDecimal percent = total.signum() == 0 ? BigDecimal.valueOf(100).divide(BigDecimal.valueOf(types.size()),
                        4, RoundingMode.HALF_UP) : weights.get(i).multiply(BigDecimal.valueOf(100))
                        .divide(total, 4, RoundingMode.HALF_UP);
                BigDecimal part = i == types.size() - 1 ? premium.subtract(allocated)
                        : total.signum() == 0 ? premium.divide(BigDecimal.valueOf(types.size()), 2, RoundingMode.DOWN)
                        : premium.multiply(weights.get(i)).divide(total, 2, RoundingMode.DOWN);
                allocated = allocated.add(part);
                out.add(new Share(types.get(i), sums.get(i), percent, part, sources.get(i)));
            }
            return out;
        }
    }

    Scheme forScheme(GroupScheme scheme) {
        return new Scheme(scheme);
    }

    /** The line's benefit code: the benefits it charges, abbreviated (e.g. "GLA,LSD,CI"). */
    static String code(List<Share> shares) {
        String joined = String.join(",", shares.stream().map(s -> SHORT.getOrDefault(s.benefitType(), s.benefitType()))
                .toList());
        return joined.length() > 40 ? joined.substring(0, 40) : joined;
    }
}
