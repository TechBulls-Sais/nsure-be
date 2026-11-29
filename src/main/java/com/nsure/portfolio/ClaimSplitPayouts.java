package com.nsure.portfolio;

import com.nsure.common.Money;
import com.nsure.payment.PayoutInstruction;
import com.nsure.payment.PayoutService;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * NS-SH05-003: a claim with benefit lines naming their own payees is paid as split payout instructions, one per line.
 * <ul>
 *   <li><b>Calculation</b>: the lines must account for the whole claim; the approved payout (after deductions, limits or
 *       a partial approval) is allocated to the lines in proportion to their amounts, rounded half-up to the cent
 *       with the remainder on the last line, and the allocation is recorded on each line.</li>
 *   <li><b>Control</b>: every line payee must be verified by someone other than who entered it.</li>
 *   <li><b>Payout</b>: each line gets its own payout instruction (source {@value #SOURCE}); a line without its own payee
 *       is paid to the claim's verified payee. The claim is Paid once every line's instruction has settled; a failed
 *       line is resent on its own.</li>
 * </ul>
 * A claim without such lines keeps the single payout instruction.
 */
@Component
public class ClaimSplitPayouts {

    public static final String SOURCE = "CLAIM_SPLIT";

    private final EntityManager em;
    private final PayoutService payouts;

    public ClaimSplitPayouts(EntityManager em, PayoutService payouts) {
        this.em = em;
        this.payouts = payouts;
    }

    List<ClaimBenefitLine> lines(String claimRef) {
        return em.createQuery("select l from ClaimBenefitLine l where l.claimRef = :ref order by l.lineNo",
                ClaimBenefitLine.class).setParameter("ref", claimRef).getResultList();
    }

    /** True when at least one benefit line names a payee of its own: the payout is split. */
    public boolean applies(InsuranceClaim claim) {
        return lines(claim.getRef()).stream().anyMatch(l -> l.getPayeeName() != null && l.getPayeeAccount() != null);
    }

    /** Checks the lines and allocates {@code payout} across them (the calculation step). */
    List<ClaimBenefitLine> allocate(InsuranceClaim claim, BigDecimal payout) {
        List<ClaimBenefitLine> lines = lines(claim.getRef());
        BigDecimal total = lines.stream().map(ClaimBenefitLine::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.compareTo(claim.getAmount()) != 0) {
            throw new IllegalArgumentException("The benefit lines add up to " + Money.display(total) + " but the claim is "
                    + Money.display(claim.getAmount()) + ". Record lines for the whole claim before approving a split"
                    + " payout.");
        }
        List<String> unverified = new ArrayList<>();
        for (ClaimBenefitLine line : lines) {
            if (line.getPayeeName() != null && line.getPayeeAccount() != null && line.getPayeeVerifiedBy() == null) {
                unverified.add("line " + line.getLineNo() + " (" + line.getPayeeName() + ")");
            }
        }
        if (!unverified.isEmpty()) {
            throw new IllegalArgumentException("Payee details on " + String.join(", ", unverified) + " are not verified"
                    + " yet; someone other than who entered them verifies them first.");
        }
        BigDecimal allocated = BigDecimal.ZERO;
        for (int i = 0; i < lines.size(); i++) {
            ClaimBenefitLine line = lines.get(i);
            BigDecimal share;
            String trace;
            if (i == lines.size() - 1) {
                share = payout.subtract(allocated);
                trace = "Remainder of the approved " + payout.toPlainString() + " after the other lines ("
                        + allocated.toPlainString() + ")";
            } else {
                share = payout.multiply(line.getAmount()).divide(total, 2, RoundingMode.HALF_UP);
                trace = "Approved " + payout.toPlainString() + " × line " + line.getAmount().toPlainString() + " / claim "
                        + total.toPlainString() + " = " + share.toPlainString() + " (half-up to the cent)";
            }
            allocated = allocated.add(share);
            line.allocate(share, trace);
        }
        return lines;
    }

    /**
     * Allocates the payout and authorises one instruction per line with an amount, in the approval's transaction.
     * Returns the first instruction (the claim's payout reference).
     */
    PayoutInstruction authorise(InsuranceClaim claim, BigDecimal payout, String approver) {
        PayoutInstruction first = null;
        for (ClaimBenefitLine line : allocate(claim, payout)) {
            if (line.getPayoutAmount().signum() <= 0) {
                continue;
            }
            PayoutInstruction instruction = payouts.authorise(request(claim, line), approver);
            line.instruction(instruction.getRef());
            if (first == null) {
                first = instruction;
            }
        }
        if (first == null) {
            throw new IllegalArgumentException("Nothing is payable on any benefit line.");
        }
        return first;
    }

    /** Sends every line not yet paid: an approved instruction as it is, a failed or returned one as a new one. */
    List<PayoutInstruction> submit(InsuranceClaim claim, String actor) {
        List<PayoutInstruction> sent = new ArrayList<>();
        for (ClaimBenefitLine line : lines(claim.getRef())) {
            if (line.getPayoutAmount() == null || line.getPayoutAmount().signum() <= 0) {
                continue;
            }
            List<PayoutInstruction> earlier = payouts.of(SOURCE, sourceRef(line));
            PayoutInstruction latest = earlier.isEmpty() ? null : earlier.get(0);
            if (latest != null && (PayoutInstruction.SETTLED.equals(latest.getStatus())
                    || PayoutInstruction.IN_FLIGHT.contains(latest.getStatus()))) {
                continue;
            }
            if (latest == null || !PayoutInstruction.APPROVED.equals(latest.getStatus())) {
                if (line.getPayeeName() != null && line.getPayeeAccount() != null && line.getPayeeVerifiedBy() == null) {
                    throw new IllegalArgumentException("Line " + line.getLineNo() + "'s payout failed. Correct and verify"
                            + " its payee details before sending it again.");
                }
                latest = payouts.authorise(request(claim, line), actor);
                line.instruction(latest.getRef());
            }
            payouts.submit(latest, actor);
            sent.add(latest);
        }
        if (sent.isEmpty()) {
            throw new IllegalArgumentException("Every benefit line of " + claim.getRef() + " is already paid or in flight.");
        }
        return sent;
    }

    /** True once every line with an amount has a settled latest instruction. */
    boolean allSettled(InsuranceClaim claim) {
        for (ClaimBenefitLine line : lines(claim.getRef())) {
            if (line.getPayoutAmount() == null || line.getPayoutAmount().signum() <= 0) {
                continue;
            }
            List<PayoutInstruction> earlier = payouts.of(SOURCE, sourceRef(line));
            if (earlier.isEmpty() || !PayoutInstruction.SETTLED.equals(earlier.get(0).getStatus())) {
                return false;
            }
        }
        return true;
    }

    /** The instructions of the claim's lines still with the bank. */
    List<PayoutInstruction> inFlight(InsuranceClaim claim) {
        List<PayoutInstruction> out = new ArrayList<>();
        for (ClaimBenefitLine line : lines(claim.getRef())) {
            List<PayoutInstruction> earlier = payouts.of(SOURCE, sourceRef(line));
            if (!earlier.isEmpty() && PayoutInstruction.IN_FLIGHT.contains(earlier.get(0).getStatus())) {
                out.add(earlier.get(0));
            }
        }
        return out;
    }

    /** Cancels the unsent instructions when the approval is set aside. */
    void cancelUnsent(InsuranceClaim claim, String reason, String actor) {
        for (ClaimBenefitLine line : lines(claim.getRef())) {
            payouts.cancelUnsent(SOURCE, sourceRef(line), reason, actor);
        }
    }

    /** The line a split instruction pays, so a failure clears that payee's verification. */
    ClaimBenefitLine lineOf(PayoutInstruction instruction) {
        String ref = instruction.getSourceRef();
        int slash = ref.lastIndexOf("/L");
        String claimRef = ref.substring(0, slash);
        int lineNo = Integer.parseInt(ref.substring(slash + 2));
        return lines(claimRef).stream().filter(l -> l.getLineNo() == lineNo).findFirst().orElse(null);
    }

    static String claimRefOf(PayoutInstruction instruction) {
        String ref = instruction.getSourceRef();
        return ref.substring(0, ref.lastIndexOf("/L"));
    }

    static String sourceRef(ClaimBenefitLine line) {
        return line.getClaimRef() + "/L" + line.getLineNo();
    }

    private PayoutService.Request request(InsuranceClaim claim, ClaimBenefitLine line) {
        boolean own = line.getPayeeName() != null && line.getPayeeAccount() != null;
        return new PayoutService.Request(SOURCE, sourceRef(line), claim.getPolicyRef(),
                own ? line.getPayeeName() : claim.getPayeeName(),
                own ? (line.getPayeeMethod() == null ? "Bank Account" : line.getPayeeMethod())
                        : claim.getPayeePayoutMethod(),
                own ? line.getPayeeAccount() : claim.getPayeeAccountRef(), line.getPayoutAmount(),
                com.nsure.common.InsurerCurrency.code());
    }
}
