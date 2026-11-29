package com.nsure.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** SH06 commission structure: overrides, persistency, licence evidence, reconciliation and downline. */
@RestController
@RequestMapping("/distribution")
public class CommissionStructureController {

    private final CommissionStructure structure;

    public CommissionStructureController(CommissionStructure structure) {
        this.structure = structure;
    }

    @GetMapping("/overrides")
    public Map<String, Object> overrides() {
        return structure.overrides();
    }

    @PostMapping("/overrides")
    public Map<String, Object> proposeOverride(@RequestBody JsonNode body) {
        return structure.proposeOverride(body);
    }

    @PostMapping("/overrides/{ref}/approve")
    public Map<String, Object> approveOverride(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return structure.decideOverride(ref, true, body);
    }

    @PostMapping("/overrides/{ref}/reject")
    public Map<String, Object> rejectOverride(@PathVariable String ref, @RequestBody JsonNode body) {
        return structure.decideOverride(ref, false, body);
    }

    @PostMapping("/overrides/{ref}/end")
    public Map<String, Object> endOverride(@PathVariable String ref, @RequestBody JsonNode body) {
        return structure.endOverride(ref, body);
    }

    @GetMapping("/persistency")
    public Map<String, Object> persistency() {
        return structure.persistency();
    }

    @PostMapping("/persistency/terms")
    public Map<String, Object> proposeTerms(@RequestBody JsonNode body) {
        return structure.proposeTerms(body);
    }

    @PostMapping("/persistency/terms/{version}/approve")
    public Map<String, Object> approveTerms(@PathVariable int version) {
        return structure.approveTerms(version);
    }

    @PostMapping("/persistency/runs")
    public Map<String, Object> runPersistency(@RequestBody(required = false) JsonNode body) {
        return structure.runPersistency(body);
    }

    @PostMapping("/persistency/runs/{ref}/post")
    public Map<String, Object> postRun(@PathVariable String ref) {
        return structure.postRun(ref);
    }

    @GetMapping("/intermediaries/{ref}/licence-evidence")
    public Map<String, Object> evidence(@PathVariable String ref) {
        return structure.evidence(ref);
    }

    @PostMapping(path = "/intermediaries/{ref}/licence-evidence", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(@PathVariable String ref, @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String kind, @RequestParam(required = false) String referenceNo,
            @RequestParam(required = false) String issuedOn, @RequestParam(required = false) String expiresOn) {
        return structure.upload(ref, file, kind, referenceNo, issuedOn, expiresOn);
    }

    @PostMapping("/licence-evidence/{id}/verify")
    public Map<String, Object> verifyEvidence(@PathVariable long id, @RequestBody(required = false) JsonNode body) {
        return structure.decideEvidence(id, true, body);
    }

    @PostMapping("/licence-evidence/{id}/reject")
    public Map<String, Object> rejectEvidence(@PathVariable long id, @RequestBody JsonNode body) {
        return structure.decideEvidence(id, false, body);
    }

    @GetMapping("/licence-evidence/{id}/file")
    public ResponseEntity<byte[]> evidenceFile(@PathVariable long id) {
        Map<String, Object> file = structure.evidenceFile(id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(String.valueOf(file.get("contentType"))))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(String.valueOf(file.get("fileName"))).build().toString())
                .body((byte[]) file.get("bytes"));
    }

    @GetMapping("/reconciliation")
    public Map<String, Object> reconciliation(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return structure.reconciliation(from, to);
    }

    @GetMapping("/intermediaries/{ref}/downline")
    public List<Map<String, Object>> downline(@PathVariable String ref) {
        return structure.downline(ref);
    }
}
