package com.nsure.credit;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * NS-IL05-004: the lender API, called by a lender's own system (no staff or portal login). Every call carries the
 * lender's API key in {@code X-Lender-Key-Id} and {@code X-Lender-Key}; it sees and sends only its own lender's files.
 * A processed file answers 201, a repeat of a processed file 200 (replayed), a file refused by its checks 422 with the
 * reason (nothing applied).
 */
@RestController
@RequestMapping("/lender-api/v1")
public class LenderApiController {

    private final LenderInterface lenders;

    public LenderApiController(LenderInterface lenders) {
        this.lenders = lenders;
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(LenderInterface.LenderKeyRefused.class)
    public ResponseEntity<java.util.Map<String, Object>> refused(LenderInterface.LenderKeyRefused ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(java.util.Map.of("status", 401, "message",
                ex.getMessage()));
    }

    @PostMapping("/files")
    public ResponseEntity<LenderInterface.Receipt> send(@RequestHeader(name = "X-Lender-Key-Id", required = false)
            String keyId, @RequestHeader(name = "X-Lender-Key", required = false) String key,
            @RequestBody JsonNode body) {
        String lender = lenders.authenticate(keyId, key);
        LenderInterface.Receipt receipt = lenders.receive(lender, LenderInterface.API, "lender-api:" + keyId, body);
        HttpStatus status = LenderInterface.REJECTED.equals(receipt.status()) ? HttpStatus.UNPROCESSABLE_ENTITY
                : receipt.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(receipt);
    }

    @GetMapping("/files")
    public List<LenderInterface.Receipt> files(@RequestHeader(name = "X-Lender-Key-Id", required = false) String keyId,
            @RequestHeader(name = "X-Lender-Key", required = false) String key) {
        return lenders.files(lenders.authenticate(keyId, key));
    }

    @GetMapping("/files/{ref}")
    public LenderInterface.Receipt file(@RequestHeader(name = "X-Lender-Key-Id", required = false) String keyId,
            @RequestHeader(name = "X-Lender-Key", required = false) String key, @PathVariable String ref) {
        return lenders.file(lenders.authenticate(keyId, key), ref);
    }
}
