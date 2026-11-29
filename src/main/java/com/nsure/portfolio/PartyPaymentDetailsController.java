package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH01-005: party payment details with a one-time code to the contact on record and independent approval. */
@RestController
@RequestMapping("/portfolio")
public class PartyPaymentDetailsController {

    private final PartyPaymentDetails details;
    private final PortfolioService portfolio;

    public PartyPaymentDetailsController(PartyPaymentDetails details, PortfolioService portfolio) {
        this.details = details;
        this.portfolio = portfolio;
    }

    @GetMapping("/customers/{ref}/bank-accounts")
    public Map<String, Object> list(@PathVariable String ref) {
        return details.list(ref);
    }

    @PostMapping("/customers/{ref}/bank-accounts")
    public Map<String, Object> request(@PathVariable String ref, @RequestBody JsonNode body) {
        return details.request(ref, body);
    }

    @PostMapping("/bank-account-changes/{ref}/verify")
    public Map<String, Object> verify(@PathVariable String ref, @RequestBody JsonNode body) {
        return details.verify(ref, body, null);
    }

    @PostMapping("/bank-account-changes/{ref}/approve")
    public Map<String, Object> approve(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return details.decide(ref, true, body);
    }

    @PostMapping("/bank-account-changes/{ref}/reject")
    public Map<String, Object> reject(@PathVariable String ref, @RequestBody JsonNode body) {
        return details.decide(ref, false, body);
    }

    @GetMapping("/shop/bank-accounts")
    public Map<String, Object> mine() {
        return details.mine(portfolio.customerForLogin());
    }

    @PostMapping("/shop/bank-accounts")
    public Map<String, Object> requestOwn(@RequestBody JsonNode body) {
        return details.requestOwn(portfolio.customerForLogin(), body);
    }

    @PostMapping("/shop/bank-account-changes/{ref}/verify")
    public Map<String, Object> verifyOwn(@PathVariable String ref, @RequestBody JsonNode body) {
        return details.verify(ref, body, portfolio.customerForLogin());
    }
}
