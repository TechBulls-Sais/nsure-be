package com.nsure.credit;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-IL05-004, staff side: the files lenders sent (API and portal) and the lenders' API keys. */
@RestController
@RequestMapping("/credit")
public class LenderInterfaceController {

    private final LenderInterface lenders;

    public LenderInterfaceController(LenderInterface lenders) {
        this.lenders = lenders;
    }

    @GetMapping("/lender-files")
    public List<LenderInterface.Receipt> files(@RequestParam(required = false) String lender) {
        return lenders.staffFiles(lender);
    }

    @GetMapping("/lenders/{ref}/api-keys")
    public List<LenderInterface.KeyView> keys(@PathVariable String ref) {
        return lenders.keys(ref);
    }

    /** {label}: the secret is in this answer only. */
    @PostMapping("/lenders/{ref}/api-keys")
    public LenderInterface.IssuedKey issue(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return lenders.issueKey(ref, body);
    }

    @PostMapping("/api-keys/{keyId}/revoke")
    public LenderInterface.KeyView revoke(@PathVariable String keyId) {
        return lenders.revokeKey(keyId);
    }
}
