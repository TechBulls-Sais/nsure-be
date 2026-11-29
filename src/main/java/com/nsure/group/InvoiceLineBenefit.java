package com.nsure.group;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/**
 * One benefit's part of a member's invoice line (NS-GL05-001): the benefit, the member's sum assured on it, the weight
 * it was apportioned on (the approved rate table's technical premium for the member's age, or the sum assured where
 * a benefit has no approved table) and its share of the billed premium. The shares of a line add up to the line's
 * premium exactly. Never updated.
 */
@Entity
@Table(name = "grp_invoice_line_benefit")
public class InvoiceLineBenefit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "invoice_line_id", nullable = false)
    private InvoiceLine line;

    @Column(name = "benefit_type", nullable = false, length = 30)
    private String benefitType;

    @Column(name = "sum_assured", nullable = false, precision = 15, scale = 2)
    private BigDecimal sumAssured;

    @Column(name = "share_percent", nullable = false, precision = 7, scale = 4)
    private BigDecimal sharePercent;

    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal premium;

    @Column(name = "weight_basis", nullable = false, length = 120)
    private String weightBasis;

    protected InvoiceLineBenefit() {
    }

    InvoiceLineBenefit(InvoiceLine line, String benefitType, BigDecimal sumAssured, BigDecimal sharePercent,
            BigDecimal premium, String weightBasis) {
        this.line = line;
        this.benefitType = benefitType;
        this.sumAssured = sumAssured;
        this.sharePercent = sharePercent;
        this.premium = premium;
        this.weightBasis = weightBasis.length() > 120 ? weightBasis.substring(0, 120) : weightBasis;
    }

    public InvoiceLine getLine() {
        return line;
    }

    public String getBenefitType() {
        return benefitType;
    }

    public BigDecimal getSumAssured() {
        return sumAssured;
    }

    public BigDecimal getSharePercent() {
        return sharePercent;
    }

    public BigDecimal getPremium() {
        return premium;
    }

    public String getWeightBasis() {
        return weightBasis;
    }
}
