package com.nsure.portfolio;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH05-003: a second person verifies a benefit line's own payee before a split payout is approved. */
@RestController
@RequestMapping("/portfolio")
public class ClaimSharesController {

    private final ClaimShares shares;

    public ClaimSharesController(ClaimShares shares) {
        this.shares = shares;
    }

    @PostMapping("/claims/{ref}/benefit-lines/{lineNo}/verify-payee")
    public List<Map<String, Object>> verifyPayee(@PathVariable String ref, @PathVariable int lineNo) {
        return shares.verifyPayee(ref, lineNo);
    }
}
