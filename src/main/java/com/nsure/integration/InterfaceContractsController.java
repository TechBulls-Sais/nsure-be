package com.nsure.integration;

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

/**
 * NS-SH12-006 contract registry and NS-SH12-002 manifests for every batch type: versioned payload contracts with
 * backward-compatibility checks, inbound batches other than census, and outbound batch manifests.
 */
@RestController
@RequestMapping("/integration")
public class InterfaceContractsController {

    private final ContractRegistry contracts;
    private final BatchGateway batches;
    private final OutboundManifests manifests;

    public InterfaceContractsController(ContractRegistry contracts, BatchGateway batches, OutboundManifests manifests) {
        this.contracts = contracts;
        this.batches = batches;
        this.manifests = manifests;
    }

    @GetMapping("/contracts")
    public List<Map<String, Object>> contracts() {
        return contracts.list();
    }

    @GetMapping("/contracts/{code}")
    public Map<String, Object> contract(@PathVariable String code) {
        return contracts.get(code);
    }

    /** The next version of a contract; refused when it is not backward compatible. */
    @PostMapping("/contracts/{code}/versions")
    public Map<String, Object> propose(@PathVariable String code, @RequestBody JsonNode body) {
        return contracts.propose(code, body);
    }

    @PostMapping("/contracts/{code}/versions/{version}/approval")
    public Map<String, Object> approve(@PathVariable String code, @PathVariable int version) {
        return contracts.approve(code, version);
    }

    /** {version?, payload}: checks a payload against the contract and shows it mapped to Nsure's names. */
    @PostMapping("/contracts/{code}/validation")
    public Map<String, Object> validate(@PathVariable String code, @RequestBody JsonNode body) {
        return contracts.validate(code, body);
    }

    /** Any other inbound batch type (LENDER_FILE, MIGRATION) with its manifest, checked before staging. */
    @PostMapping("/batches/{type}")
    public Map<String, Object> receive(@PathVariable String type, @RequestBody JsonNode body) {
        return batches.receive(type, body);
    }

    @GetMapping("/outbound-manifests")
    public List<Map<String, Object>> outbound(@RequestParam(required = false) String type) {
        return manifests.list(type);
    }

    @GetMapping("/outbound-manifests/{type}/{ref}")
    public Map<String, Object> outboundOne(@PathVariable String type, @PathVariable String ref) {
        return manifests.get(type, ref);
    }
}
