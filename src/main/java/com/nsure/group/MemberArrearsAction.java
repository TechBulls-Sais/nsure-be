package com.nsure.group;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-GL05-004: one step on a member's arrears: SUSPEND, CANCEL or REINSTATE, with its outcome (DONE, or ESCALATED when
 * disputed lines, unallocated sponsor money or a disability benefit in payment had to be resolved first), the unpaid
 * line it was taken on, the reason, who and when. Never updated; the member's arrears history.
 */
@Entity
@Table(name = "grp_member_arrears_action")
public class MemberArrearsAction {

    public static final String SUSPEND = "SUSPEND";
    public static final String CANCEL = "CANCEL";
    public static final String DONE = "DONE";
    public static final String ESCALATED = "ESCALATED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Column(name = "scheme_ref", nullable = false, length = 20)
    private String schemeRef;

    @Column(name = "invoice_ref", length = 20)
    private String invoiceRef;

    @Column(name = "action_type", nullable = false, length = 20)
    private String action;

    @Column(nullable = false, length = 20)
    private String outcome;

    @Column(name = "effective_date")
    private LocalDate effectiveDate;

    @Column(nullable = false, length = 500)
    private String reason;

    @Column(length = 500)
    private String blockers;

    @Column(name = "acted_by", nullable = false, length = 100)
    private String actedBy;

    @Column(name = "acted_at", nullable = false)
    private LocalDateTime actedAt;

    protected MemberArrearsAction() {
    }

    MemberArrearsAction(SchemeMember member, String invoiceRef, String action, String outcome, LocalDate effectiveDate,
            String reason, String blockers, String actor) {
        this.memberId = member.getId();
        this.schemeRef = member.getScheme().getRef();
        this.invoiceRef = invoiceRef;
        this.action = action;
        this.outcome = outcome;
        this.effectiveDate = effectiveDate;
        this.reason = reason.length() > 500 ? reason.substring(0, 500) : reason;
        this.blockers = blockers == null || blockers.length() <= 500 ? blockers : blockers.substring(0, 500);
        this.actedBy = actor;
        this.actedAt = LocalDateTime.now().withNano(0);
    }

    public Long getMemberId() {
        return memberId;
    }

    public String getInvoiceRef() {
        return invoiceRef;
    }

    public String getAction() {
        return action;
    }

    public String getOutcome() {
        return outcome;
    }

    public LocalDate getEffectiveDate() {
        return effectiveDate;
    }

    public String getReason() {
        return reason;
    }

    public String getBlockers() {
        return blockers;
    }

    public String getActedBy() {
        return actedBy;
    }

    public LocalDateTime getActedAt() {
        return actedAt;
    }
}
