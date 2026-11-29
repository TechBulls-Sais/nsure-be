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
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * One monthly instalment of an income-protection benefit in payment (PACK-IP, NS-GL02-004): the month it pays for,
 * when it is due, the base benefit with the escalation and partial-income factors applied, and its status. DUE until
 * paid; HELD while the member does not keep to the rehabilitation programme; CANCELLED when the benefit ceased before
 * the month (a part month is prorated to the last day of benefit).
 */
@Entity
@Table(name = "grp_claim_instalment")
public class ClaimInstalment {

    public static final String DUE = "DUE";
    public static final String HELD = "HELD";
    public static final String PAID = "PAID";
    public static final String CANCELLED = "CANCELLED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "claim_id", nullable = false)
    private GroupClaim claim;

    @Column(name = "instalment_no", nullable = false)
    private int instalmentNo;

    @Column(name = "period_from", nullable = false)
    private LocalDate periodFrom;

    @Column(name = "period_to", nullable = false)
    private LocalDate periodTo;

    @Column(name = "due_date", nullable = false)
    private LocalDate dueDate;

    @Column(name = "base_amount", nullable = false, precision = 15, scale = 2)
    private BigDecimal baseAmount;

    @Column(name = "escalation_factor", nullable = false, precision = 12, scale = 8)
    private BigDecimal escalationFactor;

    @Column(name = "partial_factor", nullable = false, precision = 9, scale = 6)
    private BigDecimal partialFactor;

    @Column(nullable = false, precision = 15, scale = 2)
    private BigDecimal amount;

    @Column(name = "instalment_status", nullable = false, length = 20)
    private String status;

    @Column(length = 300)
    private String note;

    @Column(name = "payment_reference", length = 80)
    private String paymentReference;

    @Column(name = "paid_by", length = 100)
    private String paidBy;

    @Column(name = "paid_at")
    private LocalDateTime paidAt;

    protected ClaimInstalment() {
    }

    ClaimInstalment(GroupClaim claim, int instalmentNo, LocalDate periodFrom, LocalDate periodTo, BigDecimal baseAmount,
            BigDecimal escalationFactor, BigDecimal partialFactor, BigDecimal amount, String status, String note) {
        this.claim = claim;
        this.instalmentNo = instalmentNo;
        this.periodFrom = periodFrom;
        this.periodTo = periodTo;
        this.dueDate = periodTo;
        this.baseAmount = baseAmount;
        this.escalationFactor = escalationFactor;
        this.partialFactor = partialFactor;
        this.amount = amount;
        this.status = status;
        this.note = note;
    }

    void reprice(BigDecimal partial, BigDecimal newAmount, String newNote) {
        this.partialFactor = partial;
        this.amount = newAmount;
        this.note = newNote;
    }

    void status(String newStatus, String newNote) {
        this.status = newStatus;
        if (newNote != null) {
            this.note = newNote;
        }
    }

    /** The benefit stopped inside this month: it pays to the last day of benefit only. */
    void shorten(LocalDate lastDay, BigDecimal newAmount, String newNote) {
        this.periodTo = lastDay;
        this.amount = newAmount;
        this.note = newNote;
    }

    void paid(String reference, String actor) {
        this.status = PAID;
        this.paymentReference = reference;
        this.paidBy = actor;
        this.paidAt = LocalDateTime.now().withNano(0);
    }

    public Long getId() {
        return id;
    }

    public GroupClaim getClaim() {
        return claim;
    }

    public int getInstalmentNo() {
        return instalmentNo;
    }

    public LocalDate getPeriodFrom() {
        return periodFrom;
    }

    public LocalDate getPeriodTo() {
        return periodTo;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public BigDecimal getBaseAmount() {
        return baseAmount;
    }

    public BigDecimal getEscalationFactor() {
        return escalationFactor;
    }

    public BigDecimal getPartialFactor() {
        return partialFactor;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getStatus() {
        return status;
    }

    public String getNote() {
        return note;
    }

    public String getPaymentReference() {
        return paymentReference;
    }

    public String getPaidBy() {
        return paidBy;
    }

    public LocalDateTime getPaidAt() {
        return paidAt;
    }
}
