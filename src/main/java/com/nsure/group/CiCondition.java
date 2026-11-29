package com.nsure.group;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.List;

/**
 * A condition in a critical-illness condition-set version (PACK-CI). The sets are nested: a condition first covered in
 * CORE is in COMPREHENSIVE and EXTENSIVE too. Conditions in the same related group share one payment (an early-stage
 * condition paid at its payout percentage leaves the balance for a later related major one). The insurer publishes the
 * lists; the seeded DEMO-2026.1 version is illustrative.
 */
@Entity
@Table(name = "grp_ci_condition")
public class CiCondition {

    /** The condition sets from narrowest to widest. */
    public static final List<String> SETS = List.of("CORE", "COMPREHENSIVE", "EXTENSIVE");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "set_version", nullable = false, length = 30)
    private String setVersion;

    @Column(name = "condition_code", nullable = false, length = 40)
    private String code;

    @Column(name = "condition_name", nullable = false, length = 150)
    private String name;

    /** The narrowest set that covers it. */
    @Column(name = "min_set", nullable = false, length = 20)
    private String minSet;

    @Column(name = "related_group", nullable = false, length = 60)
    private String relatedGroup;

    @Column(name = "payout_percent", nullable = false, precision = 5, scale = 2)
    private BigDecimal payoutPercent;

    @Column(length = 300)
    private String definition;

    protected CiCondition() {
    }

    /** Whether the condition is covered by the given set (sets are nested). */
    public boolean inSet(String set) {
        return SETS.indexOf(set) >= SETS.indexOf(minSet) && SETS.contains(set);
    }

    public String getSetVersion() {
        return setVersion;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public String getMinSet() {
        return minSet;
    }

    public String getRelatedGroup() {
        return relatedGroup;
    }

    public BigDecimal getPayoutPercent() {
        return payoutPercent;
    }

    public String getDefinition() {
        return definition;
    }
}
