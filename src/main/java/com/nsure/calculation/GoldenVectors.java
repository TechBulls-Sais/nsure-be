package com.nsure.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * NS-SH03-006: the actuarial golden vectors ({@code calculation/golden-vectors.json}) — edge ages, leap years,
 * rounding, premium charges, proration, refunds, claim and Care Cash benefits — with their approved baseline (revision,
 * approver and checksum of the vectors).
 * <ul>
 *   <li>The build fails ({@code GoldenVectorBaselineTest}) when a formula no longer gives a vector's approved result,
 *       or when the vectors were changed without a revised baseline checksum.</li>
 *   <li>The deployment fails: at start-up the application refuses to run while a vector drifts
 *       ({@code nsure.calculation.fail-on-golden-drift}, default true).</li>
 * </ul>
 */
@Component
public class GoldenVectors implements ApplicationRunner {

    public static final String RESOURCE = "calculation/golden-vectors.json";
    private static final Logger log = LoggerFactory.getLogger(GoldenVectors.class);

    private final boolean failOnDrift;

    public GoldenVectors(@Value("${nsure.calculation.fail-on-golden-drift:true}") boolean failOnDrift) {
        this.failOnDrift = failOnDrift;
    }

    /** The file as shipped. */
    public static JsonNode load() {
        try (InputStream in = GoldenVectors.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is missing from the build.");
            }
            return CalculationFormulas.MAPPER.readTree(in);
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot read " + RESOURCE, ex);
        }
    }

    /** The checksum the vectors have now; it must equal the approved baseline's. */
    public static String checksum(JsonNode file) {
        return CalculationFormulas.sha256(CalculationFormulas.canonical(file.path("vectors")));
    }

    /** Runs every vector: {baseline, checksumMatches, passed, failed, results[]}. */
    public static Map<String, Object> run(JsonNode file) {
        List<Map<String, Object>> results = new ArrayList<>();
        int failed = 0;
        for (JsonNode v : file.path("vectors")) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", v.path("id").asText());
            row.put("formula", v.path("formula").asText());
            row.put("description", v.path("description").asText());
            row.put("expected", v.path("expected").asText());
            String actual;
            boolean pass;
            try {
                CalculationFormulas.Result result = CalculationFormulas.run(v.path("formula").asText(), v.path("inputs"));
                actual = result.result();
                pass = new BigDecimal(actual).compareTo(new BigDecimal(v.path("expected").asText())) == 0;
                row.put("steps", result.steps());
            } catch (RuntimeException ex) {
                actual = "ERROR: " + ex.getMessage();
                pass = false;
            }
            row.put("actual", actual);
            row.put("pass", pass);
            if (!pass) {
                failed++;
            }
            results.add(row);
        }
        String approved = file.path("baseline").path("checksum").asText();
        boolean checksumOk = approved.equals(checksum(file));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baselineRevision", file.path("baseline").path("revision").asInt());
        out.put("approvedBy", file.path("baseline").path("approvedBy").asText());
        out.put("approvedOn", file.path("baseline").path("approvedOn").asText());
        out.put("approvedChecksum", approved);
        out.put("checksum", checksum(file));
        out.put("checksumMatches", checksumOk);
        out.put("total", results.size());
        out.put("failed", failed);
        out.put("passed", failed == 0 && checksumOk);
        out.put("results", results);
        return out;
    }

    public Map<String, Object> runShipped() {
        return run(load());
    }

    @Override
    public void run(ApplicationArguments args) {
        Map<String, Object> outcome = runShipped();
        if (Boolean.TRUE.equals(outcome.get("passed"))) {
            log.info("Golden vectors: {} approved vectors pass (baseline revision {}).", outcome.get("total"),
                    outcome.get("baselineRevision"));
            return;
        }
        String problem = "Golden vectors drift from the approved baseline revision " + outcome.get("baselineRevision")
                + ": " + outcome.get("failed") + " failing, checksum " + (Boolean.TRUE.equals(outcome.get("checksumMatches"))
                        ? "ok" : "changed without a revised baseline");
        if (failOnDrift) {
            throw new IllegalStateException(problem + ". Deployment refused (nsure.calculation.fail-on-golden-drift).");
        }
        log.error(problem);
    }
}
