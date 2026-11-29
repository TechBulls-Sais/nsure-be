package com.nsure.ops.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-NFR-007: operational alert rules, live alerts, acknowledgement and backup run reports. */
@RestController
@RequestMapping("/ops/alerts")
public class OpsAlertController {

    private final OpsAlertService alerts;

    public OpsAlertController(OpsAlertService alerts) {
        this.alerts = alerts;
    }

    @GetMapping
    public Map<String, Object> view() {
        return alerts.view();
    }

    @PostMapping("/check")
    public Map<String, Object> check() {
        return alerts.checkNow();
    }

    @PutMapping("/rules/{code}")
    public Map<String, Object> updateRule(@PathVariable String code, @RequestBody JsonNode body) {
        return alerts.updateRule(code, body);
    }

    @PostMapping("/{id}/acknowledge")
    public Map<String, Object> acknowledge(@PathVariable Long id) {
        return alerts.acknowledge(id);
    }
}
