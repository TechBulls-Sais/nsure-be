package com.nsure.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-SH05-003/006: one benefit and one payee on a claim. An income-protection line also carries the instalment date.
 * The lines of a claim add up to at most the claim amount.
 */
@Entity
@Table(name = "clm_benefit_line")
public class ClaimBenefitLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "claim_ref", nullable = false, length = 20)
    private String claimRef;

    @Column(name = "line_no", nullable = false)
    private int lineNo;

    @Column(nullable = false, length = 80)
    private String benefit;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "payee_name", length = 200)
    private String payeeName;

    @Column(name = "payee_account", length = 80)
    private String payeeAccount;

    @Column(name = "due_date")
    private LocalDate dueDate;

    @Column(name = "recorded_by", nullable = false, length = 100)
    private String recordedBy;

    // NS-SH05-003: how this line's payee is paid, who verified the payee (not who entered it), the share of the
    // approved payout allocated to the line and the payout instruction that pays it.
    @Column(name = "payee_method", length = 30)
    private String payeeMethod;

    @Column(name = "payee_verified_by", length = 100)
    private String payeeVerifiedBy;

    @Column(name = "payee_verified_at")
    private LocalDateTime payeeVerifiedAt;

    @Column(name = "payout_amount", precision = 19, scale = 2)
    private BigDecimal payoutAmount;

    @Column(name = "allocation_trace", length = 500)
    private String allocationTrace;

    @Column(name = "instruction_ref", length = 20)
    private String instructionRef;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    protected ClaimBenefitLine() {
    }

    ClaimBenefitLine(String claimRef, int lineNo, String benefit, BigDecimal amount, String payeeName,
            String payeeAccount, LocalDate dueDate, String recordedBy) {
        this.claimRef = claimRef;
        this.lineNo = lineNo;
        this.benefit = benefit;
        this.amount = amount;
        this.payeeName = payeeName;
        this.payeeAccount = payeeAccount;
        this.dueDate = dueDate;
        this.recordedBy = recordedBy;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    void payeeMethod(String method) {
        this.payeeMethod = method;
    }

    void verifyPayee(String by) {
        this.payeeVerifiedBy = by;
        this.payeeVerifiedAt = LocalDateTime.now().withNano(0);
    }

    void clearPayeeVerification() {
        this.payeeVerifiedBy = null;
        this.payeeVerifiedAt = null;
    }

    void allocate(BigDecimal amount, String trace) {
        this.payoutAmount = amount;
        this.allocationTrace = trace == null || trace.length() <= 500 ? trace : trace.substring(0, 500);
    }

    void instruction(String ref) {
        this.instructionRef = ref;
    }

    public String getClaimRef() {
        return claimRef;
    }

    public String getRecordedBy() {
        return recordedBy;
    }

    public String getPayeeMethod() {
        return payeeMethod;
    }

    public String getPayeeVerifiedBy() {
        return payeeVerifiedBy;
    }

    public BigDecimal getPayoutAmount() {
        return payoutAmount;
    }

    public String getAllocationTrace() {
        return allocationTrace;
    }

    public String getInstructionRef() {
        return instructionRef;
    }

    public int getLineNo() {
        return lineNo;
    }

    public String getBenefit() {
        return benefit;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getPayeeName() {
        return payeeName;
    }

    public String getPayeeAccount() {
        return payeeAccount;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }
}
