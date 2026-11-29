package com.nsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH13-006 / EXT-ACT: versioned extract templates (valuation and regulatory) and scheduled extracts. */
@RestController
@RequestMapping("/platform")
public class ExtractTemplateController {

    private final ExtractTemplates templates;

    public ExtractTemplateController(ExtractTemplates templates) {
        this.templates = templates;
    }

    @GetMapping("/extract-templates")
    public List<Map<String, Object>> templates() {
        return templates.list();
    }

    @PostMapping("/extract-templates/{code}/versions")
    public Map<String, Object> propose(@PathVariable String code, @RequestBody JsonNode body) {
        return templates.propose(code, body);
    }

    @PostMapping("/extract-templates/{code}/versions/{version}/approval")
    public Map<String, Object> approve(@PathVariable String code, @PathVariable int version) {
        return templates.approve(code, version);
    }

    @GetMapping("/extract-schedules")
    public List<Map<String, Object>> schedules() {
        return templates.schedules();
    }

    @PostMapping("/extract-schedules")
    public Map<String, Object> createSchedule(@RequestBody JsonNode body) {
        return templates.createSchedule(body);
    }

    @PostMapping("/extract-schedules/{id}/run")
    public Map<String, Object> runNow(@PathVariable long id) {
        return templates.runNow(id);
    }

    @PostMapping("/extract-schedules/{id}/status")
    public Map<String, Object> status(@PathVariable long id, @RequestBody JsonNode body) {
        return templates.setEnabled(id, body);
    }
}
