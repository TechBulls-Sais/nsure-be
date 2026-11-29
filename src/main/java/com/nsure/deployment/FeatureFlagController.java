package com.nsure.deployment;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** NS-REL-001: per-product / per-role feature flags. */
@RestController
public class FeatureFlagController {

    private final FeatureFlags flags;

    public FeatureFlagController(FeatureFlags flags) {
        this.flags = flags;
    }

    @GetMapping("/me/features")
    public Map<String, Object> mine() {
        return flags.mine();
    }

    @GetMapping("/admin/feature-flags")
    public List<Map<String, Object>> list() {
        return flags.list();
    }

    @PutMapping("/admin/feature-flags/{key}")
    public Map<String, Object> update(@PathVariable String key, @RequestBody JsonNode body) {
        return flags.update(key, body);
    }
}
