package com.nsure.servicing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** NS-IL03-002: a rider added by endorsement, kept with the endorsement that added it. */
@Entity
@Table(name = "pol_rider")
public class PolicyRider {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "rider_code", nullable = false, length = 40)
    private String riderCode;

    @Column(name = "monthly_premium", nullable = false, precision = 12, scale = 2)
    private BigDecimal monthlyPremium;

    @Column(name = "cover_amount", precision = 19, scale = 2)
    private BigDecimal coverAmount;

    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;

    @Column(name = "endorsement_ref", length = 20)
    private String endorsementRef;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    /** ACTIVE or REMOVED (NS-IL03-002): a removed rider stays on the record with its dates. */
    @Column(nullable = false, length = 20)
    private String status = "ACTIVE";

    @Column(name = "removed_from")
    private LocalDate removedFrom;

    @Column(name = "removal_endorsement_ref", length = 20)
    private String removalEndorsementRef;

    /** How the premium was rated from the product's rider definition. */
    @Column(name = "rating_basis", length = 300)
    private String ratingBasis;

    protected PolicyRider() {
    }

    PolicyRider(String policyRef, String riderCode, BigDecimal monthlyPremium, BigDecimal coverAmount,
            LocalDate effectiveFrom, String endorsementRef) {
        this.policyRef = policyRef;
        this.riderCode = riderCode;
        this.monthlyPremium = monthlyPremium;
        this.coverAmount = coverAmount;
        this.effectiveFrom = effectiveFrom;
        this.endorsementRef = endorsementRef;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    PolicyRider(String policyRef, String riderCode, BigDecimal monthlyPremium, BigDecimal coverAmount,
            LocalDate effectiveFrom, String endorsementRef, String ratingBasis) {
        this(policyRef, riderCode, monthlyPremium, coverAmount, effectiveFrom, endorsementRef);
        this.ratingBasis = ratingBasis;
    }

    /** Ends the rider from {@code on}; the row stays with the endorsement (or correction) that ended it. */
    void remove(LocalDate on, String byRef) {
        this.status = "REMOVED";
        this.removedFrom = on;
        this.removalEndorsementRef = byRef;
    }

    /** A removal reversed by a correction: the rider is in force again as it was. */
    void restore() {
        this.status = "ACTIVE";
        this.removedFrom = null;
        this.removalEndorsementRef = null;
    }

    boolean isActive() {
        return "ACTIVE".equals(status);
    }

    public Long getId() {
        return id;
    }

    public String getPolicyRef() {
        return policyRef;
    }

    public String getRiderCode() {
        return riderCode;
    }

    public BigDecimal getMonthlyPremium() {
        return monthlyPremium;
    }

    public BigDecimal getCoverAmount() {
        return coverAmount;
    }

    public LocalDate getEffectiveFrom() {
        return effectiveFrom;
    }

    public String getEndorsementRef() {
        return endorsementRef;
    }

    public String getStatus() {
        return status;
    }

    public LocalDate getRemovedFrom() {
        return removedFrom;
    }

    public String getRemovalEndorsementRef() {
        return removalEndorsementRef;
    }

    public String getRatingBasis() {
        return ratingBasis;
    }
}
