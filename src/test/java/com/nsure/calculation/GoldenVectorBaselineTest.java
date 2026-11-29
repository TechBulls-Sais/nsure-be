package com.nsure.calculation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NS-SH03-006 build gate: every approved golden vector (edge ages, leap years, rounding, charges, proration, refunds,
 * claim and Care Cash benefits) must still give its approved result, and the vectors must match the checksum of the
 * approved baseline. A formula change that moves a validated result, or an edited vector without a revised baseline,
 * fails the build (and, at start-up, the deployment).
 */
class GoldenVectorBaselineTest {

    @Test
    void everyApprovedVectorStillGivesItsBaselineResult() {
        Map<String, Object> outcome = GoldenVectors.run(GoldenVectors.load());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) outcome.get("results");
        assertThat(results.stream().filter(r -> !Boolean.TRUE.equals(r.get("pass"))).toList())
                .as("vectors drifting from the approved baseline").isEmpty();
        assertThat(outcome.get("checksumMatches")).as("vectors changed without a revised baseline checksum")
                .isEqualTo(true);
        assertThat(results).extracting(r -> r.get("id")).contains("AGE-LEAP-01", "AGE-LEAP-02", "AGE-EDGE-04",
                "PRO-LEAP-01", "REF-LEAP-01", "CLM-02", "CC-01");
    }

    @Test
    void aDriftingResultOrAnUnapprovedEditFailsTheGate() {
        JsonNode file = GoldenVectors.load().deepCopy();
        ObjectNode first = (ObjectNode) file.path("vectors").get(0);
        first.put("expected", "99");
        Map<String, Object> outcome = GoldenVectors.run(file);
        assertThat(outcome.get("passed")).isEqualTo(false);
        assertThat(outcome.get("failed")).isEqualTo(1);
        assertThat(outcome.get("checksumMatches")).isEqualTo(false);
    }

    @Test
    void everyFormulaVersionIsCoveredByAtLeastOneVector() {
        List<String> covered = new java.util.ArrayList<>();
        GoldenVectors.load().path("vectors").forEach(v -> covered.add(v.path("formula").asText()));
        assertThat(covered).containsAll(CalculationFormulas.all().stream().map(CalculationFormulas.Formula::key)
                .toList());
    }
}
