package com.nsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-NFR-009: the insurer exit export package and its run register. */
@RestController
@RequestMapping("/platform")
public class ExitExportController {

    private final ExitExport exits;

    public ExitExportController(ExitExport exits) {
        this.exits = exits;
    }

    @GetMapping("/exit-exports")
    public List<Map<String, Object>> runs() {
        return exits.runs();
    }

    /** The ZIP itself; its reference, SHA-256 and reconciliation verdict are in the response headers. */
    @PostMapping("/exit-export")
    public ResponseEntity<byte[]> export(@RequestBody JsonNode body) {
        ExitExport.Package p = exits.export(body);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + p.ref() + ".zip\"")
                .header("X-Export-Ref", p.ref())
                .header("X-Package-Sha256", p.sha256())
                .header("X-Reconciled", String.valueOf(p.reconciled()))
                .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, "X-Export-Ref, X-Package-Sha256, X-Reconciled,"
                        + " Content-Disposition")
                .body(p.zip());
    }
}
