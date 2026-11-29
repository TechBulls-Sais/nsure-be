package com.nsure.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** SH03 calculation services: formulas, traces and replay, golden vectors and premium charges. */
@RestController
@RequestMapping("/calculations")
public class CalculationController {

    private final CalculationTraces traces;
    private final GoldenVectors golden;
    private final PremiumCharges charges;
    private final PlatformSecurityContext security;

    public CalculationController(CalculationTraces traces, GoldenVectors golden, PremiumCharges charges,
            PlatformSecurityContext security) {
        this.traces = traces;
        this.golden = golden;
        this.charges = charges;
        this.security = security;
    }

    @GetMapping("/formulas")
    public List<Map<String, Object>> formulas() {
        reader();
        return CalculationFormulas.all().stream().map(f -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", f.key());
            m.put("id", f.id());
            m.put("version", f.version());
            m.put("description", f.description());
            m.put("inputs", f.inputs());
            m.put("fingerprint", f.fingerprint());
            return m;
        }).toList();
    }

    /** {formula, inputs}: runs a formula without saving anything (the calculation tester). */
    @PostMapping("/evaluate")
    public Map<String, Object> evaluate(@RequestBody JsonNode body) {
        reader();
        String key = body == null ? null : body.path("formula").asText(null);
        if (key == null || key.isBlank()) {
            throw new com.nsure.common.exception.InvalidFieldException("formula", "Name the formula, e.g. claim-benefit/1.");
        }
        CalculationFormulas.Result result = CalculationFormulas.run(key, body.path("inputs"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("formula", key);
        out.put("result", result.result());
        out.put("steps", result.steps());
        out.put("rounding", result.rounding());
        out.put("inputHash", CalculationFormulas.sha256(CalculationFormulas.canonical(body.path("inputs"))));
        out.put("saved", false);
        return out;
    }

    @GetMapping("/traces")
    public List<Map<String, Object>> traces(@RequestParam(required = false) String domain,
            @RequestParam(required = false) String sourceRef) {
        return traces.list(domain, sourceRef);
    }

    @GetMapping("/traces/{ref}")
    public Map<String, Object> trace(@PathVariable String ref) {
        return traces.view(ref);
    }

    @GetMapping("/traces/{ref}/replay")
    public Map<String, Object> replay(@PathVariable String ref) {
        return traces.replay(ref);
    }

    @GetMapping("/golden-vectors")
    public Map<String, Object> goldenVectors() {
        reader();
        return golden.runShipped();
    }

    @GetMapping("/charges")
    public List<Map<String, Object>> charges() {
        return charges.list();
    }

    @PostMapping("/charges")
    public Map<String, Object> proposeCharge(@RequestBody JsonNode body) {
        return charges.propose(body);
    }

    @PostMapping("/charges/{id}/approve")
    public Map<String, Object> approveCharge(@PathVariable long id) {
        return charges.approve(id);
    }

    private void reader() {
        AppUser user = security.authenticatedUser();
        for (String code : CalculationTraces.READERS) {
            if (user.hasPermissionTo(code)) {
                return;
            }
        }
        user.validateHasPermissionTo("READ_RATE_TABLE");
    }
}
