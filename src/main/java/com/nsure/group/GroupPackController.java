package com.nsure.group;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Group business gap closures: billing frequency (NS-GL05-001), member arrears rules (NS-GL05-004), census resume
 * (NS-GL04-006), aggregate exposure (NS-GL03-002), the critical-illness condition catalogue (PACK-CI) and income
 * benefit instalments (PACK-IP).
 */
@RestController
@RequestMapping("/group")
public class GroupPackController {

    private final SchemeBillingService billing;
    private final GroupSchemeService schemes;
    private final CensusService census;
    private final GroupClaimService claims;
    private final MemberUnderwriting underwriting;

    public GroupPackController(SchemeBillingService billing, GroupSchemeService schemes, CensusService census,
            GroupClaimService claims, MemberUnderwriting underwriting) {
        this.billing = billing;
        this.schemes = schemes;
        this.census = census;
        this.claims = claims;
        this.underwriting = underwriting;
    }

    /** {billingFrequency, reason}: from the scheme's next invoice. */
    @PutMapping("/schemes/{ref}/billing-frequency")
    public GroupViews.SchemeDetailView billingFrequency(@PathVariable String ref, @RequestBody JsonNode body) {
        return billing.billingFrequency(ref, body, schemes);
    }

    @GetMapping("/members/{id}/arrears-history")
    public List<Map<String, Object>> arrearsHistory(@PathVariable Long id) {
        return billing.memberArrearsHistory(id);
    }

    /** {reason}: cancels a suspended member's cover for arrears, by someone other than who suspended them. */
    @PostMapping("/members/{id}/cancel-for-arrears")
    public Map<String, Object> cancelForArrears(@PathVariable Long id, @RequestBody JsonNode body) {
        return billing.cancelForArrears(id, body);
    }

    @GetMapping("/members/{id}/exposure")
    public Map<String, Object> exposure(@PathVariable Long id) {
        return underwriting.exposure(id);
    }

    /** Continues an interrupted census commit after its last committed checkpoint. */
    @PostMapping("/census-batches/{ref}/resume")
    public GroupViews.CensusBatchView resume(@PathVariable String ref,
            @RequestParam(required = false) Integer drillFailAtLine,
            @RequestParam(required = false) Integer blockRows) {
        return census.resume(ref, drillFailAtLine, blockRows);
    }

    @GetMapping("/ci-conditions")
    public Map<String, Object> conditions(@RequestParam(required = false) String version,
            @RequestParam(required = false) String set) {
        return claims.conditions(version, set);
    }

    @GetMapping("/claims/{ref}/instalments")
    public List<Map<String, Object>> instalments(@PathVariable String ref) {
        return claims.instalments(ref);
    }
}
