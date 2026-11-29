package com.nsure.security.command;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** NS-UX-004: the before/after values and effect of a change waiting in the approval inbox. */
@RestController
public class ApprovalImpactController {

    private final ApprovalImpact impact;

    public ApprovalImpactController(ApprovalImpact impact) {
        this.impact = impact;
    }

    @GetMapping("/audits/{id}/impact")
    public Map<String, Object> impact(@PathVariable Long id) {
        return impact.impact(id);
    }
}
