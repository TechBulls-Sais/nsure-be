package com.nsure.collections;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH01-005: a mandate's account changes only with a code to the payer's contact and a second person's approval. */
@RestController
@RequestMapping("/collections")
public class MandateChangeController {

    private final MandateChanges changes;

    public MandateChangeController(MandateChanges changes) {
        this.changes = changes;
    }

    @GetMapping("/mandate-changes")
    public List<Map<String, Object>> list(@RequestParam String policyRef) {
        return changes.list(policyRef);
    }

    /** {institution?, accountNumber, accountHolder?, debitDay?, reason} */
    @PostMapping("/mandates/{ref}/account-change")
    public Map<String, Object> request(@PathVariable String ref, @RequestBody JsonNode body) {
        return changes.request(ref, body);
    }

    @PostMapping("/mandate-changes/{ref}/verify")
    public Map<String, Object> verify(@PathVariable String ref, @RequestBody JsonNode body) {
        return changes.verify(ref, body);
    }

    @PostMapping("/mandate-changes/{ref}/approve")
    public Map<String, Object> approve(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return changes.decide(ref, true, body);
    }

    @PostMapping("/mandate-changes/{ref}/reject")
    public Map<String, Object> reject(@PathVariable String ref, @RequestBody JsonNode body) {
        return changes.decide(ref, false, body);
    }
}
