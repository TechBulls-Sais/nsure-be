package com.nsure.portfolio;

import com.nsure.payment.PayoutInstruction;
import com.nsure.payment.PayoutOutcomeHandler;
import org.springframework.stereotype.Component;

/** NS-SH05-003: moves a claim when the rail answers for one of its split (per-line) instructions. */
@Component
public class ClaimSplitPayoutHandler implements PayoutOutcomeHandler {

    private final ClaimWorkflow claims;

    public ClaimSplitPayoutHandler(ClaimWorkflow claims) {
        this.claims = claims;
    }

    @Override
    public String sourceType() {
        return ClaimSplitPayouts.SOURCE;
    }

    @Override
    public void settled(PayoutInstruction instruction, String actor) {
        claims.splitSettled(instruction, actor);
    }

    @Override
    public void failed(PayoutInstruction instruction, String reason, String actor) {
        claims.splitFailed(instruction, reason, actor);
    }

    @Override
    public void returned(PayoutInstruction instruction, String reason, String actor) {
        claims.splitReturned(instruction, reason, actor);
    }
}
