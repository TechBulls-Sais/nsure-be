package com.nsure.savings;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** RFP-ENDOW / RFP-INVEST: policy savings accounts, declared rates, withdrawals and statements. */
@RestController
@RequestMapping("/servicing/savings")
public class SavingsController {

    private final SavingsAccounts savings;

    public SavingsController(SavingsAccounts savings) {
        this.savings = savings;
    }

    @GetMapping("/accounts")
    public List<SavingsAccounts.Account> accounts() {
        return savings.accounts();
    }

    @GetMapping("/accounts/{policyRef}")
    public SavingsAccounts.Account account(@PathVariable String policyRef) {
        return savings.account(policyRef);
    }

    @GetMapping("/accounts/{policyRef}/statement")
    public SavingsAccounts.Statement statement(@PathVariable String policyRef,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return savings.statement(policyRef, from, to);
    }

    @GetMapping("/rules")
    public List<Map<String, Object>> rules() {
        return savings.rules();
    }

    /** Opens accounts, allocates premiums and credits declared interest and bonuses up to date. */
    @PostMapping("/run")
    public SavingsAccounts.RunResult run() {
        return savings.run();
    }

    /** {amount, reason} */
    @PostMapping("/accounts/{policyRef}/withdrawals")
    public SavingsAccounts.Transaction withdraw(@PathVariable String policyRef, @RequestBody JsonNode body) {
        return savings.requestWithdrawal(policyRef, body);
    }

    /** {approve, note, paymentReference} */
    @PostMapping("/withdrawals/{ref}/decision")
    public SavingsAccounts.Transaction decide(@PathVariable String ref, @RequestBody JsonNode body) {
        return savings.decideWithdrawal(ref, body);
    }

    @GetMapping("/declarations")
    public List<SavingsAccounts.Declaration> declarations() {
        return savings.declarations();
    }

    /** {product, rateType, periodFrom, periodTo, annualRatePercent, reason} */
    @PostMapping("/declarations")
    public SavingsAccounts.Declaration propose(@RequestBody JsonNode body) {
        return savings.propose(body);
    }

    /** {approve, note} */
    @PostMapping("/declarations/{id}/decision")
    public SavingsAccounts.Declaration decideDeclaration(@PathVariable long id, @RequestBody JsonNode body) {
        return savings.decideDeclaration(id, body);
    }
}
