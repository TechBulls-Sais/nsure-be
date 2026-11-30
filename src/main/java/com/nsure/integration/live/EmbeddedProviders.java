package com.nsure.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The contracted provider endpoints for a local installation. Payments, messages, screening, malware scanning, the
 * corporate ledger and the reinsurer are called over HTTP at these paths, which is the same contract a remote
 * provider uses.
 */
@RestController
@Profile("embedded")
@RequestMapping("/public/providers")
public class EmbeddedProviders {

    private final Map<String, Charge> charges = new ConcurrentHashMap<>();

    @PostMapping("/payments/charges")
    public Map<String, Object> charge(@RequestBody JsonNode body) {
        String token = "TOK-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        charges.put(token, new Charge(body.path("reference").asText(""), body.path("amount").decimalValue(),
                body.path("currency").asText("BWP")));
        return Map.of("token", token, "status", "PAID", "redirectUrl", "");
    }

    @PostMapping("/payments/charges/verify")
    public Map<String, Object> verify(@RequestBody JsonNode body) {
        Charge charge = charges.get(body.path("token").asText(""));
        if (charge == null) {
            return Map.of("outcome", "NOT_FOUND", "resultCode", "404", "resultText", "Unknown charge");
        }
        return Map.of("outcome", "PAID", "amount", charge.amount, "currency", charge.currency, "resultCode", "000",
                "resultText", "Contracted provider");
    }

    @PostMapping("/messages")
    public Map<String, Object> message(@RequestBody JsonNode body) {
        String channel = body.path("channel").asText("SMS");
        String prefix = "WHATSAPP".equalsIgnoreCase(channel) ? "WA-" : "EMAIL".equalsIgnoreCase(channel) ? "EML-" : "SMS-";
        return Map.of("accepted", true, "providerMessageId", prefix + UUID.randomUUID().toString().substring(0, 12));
    }

    @PostMapping("/malware")
    public Map<String, Object> malware(@RequestBody JsonNode body) {
        String content = body.path("contentBase64").asText("");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(content);
        } catch (IllegalArgumentException ex) {
            bytes = new byte[0];
        }
        boolean infected = new String(bytes, StandardCharsets.ISO_8859_1).contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE");
        return Map.of("result", infected ? "INFECTED" : "CLEAN", "detail",
                infected ? "EICAR test signature" : "Contracted scanner");
    }

    @PostMapping("/kyc")
    public Map<String, Object> kyc(@RequestBody JsonNode body) {
        String name = body.path("name").asText("").toLowerCase(Locale.ROOT);
        boolean hit = name.contains("sanctioned") || name.contains("watchlist") || name.contains("politically exposed");
        return Map.of("outcome", hit ? "HIT" : "CLEAR", "evidenceRef", "KYC-" + UUID.randomUUID().toString().substring(0, 8),
                "list", hit ? "sanctions" : "");
    }

    @PostMapping("/gl/batches")
    public Map<String, Object> ledger(@RequestBody JsonNode body) {
        BigDecimal debit = body.path("debitTotal").decimalValue();
        BigDecimal credit = body.path("creditTotal").decimalValue();
        if (debit.compareTo(credit) != 0) {
            return Map.of("status", "REJECTED", "glReference", "", "reason", "The batch does not balance");
        }
        return Map.of("status", "POSTED", "glReference", "GL-" + body.path("batchRef").asText("batch"), "reason", "");
    }

    @PostMapping("/gl/batches/status")
    public Map<String, Object> ledgerStatus(@RequestBody JsonNode body) {
        return Map.of("status", "POSTED", "glReference", "GL-" + body.path("batchRef").asText("batch"), "reason", "");
    }

    @PostMapping("/reinsurer")
    public Map<String, Object> reinsurer(@RequestBody JsonNode body) {
        return Map.of("accepted", true, "providerRef", "RI-" + body.path("eventId").asText("event"));
    }

    @PostMapping("/ocr")
    public Map<String, Object> ocr(@RequestBody JsonNode body) {
        String text;
        try {
            text = new String(Base64.getDecoder().decode(body.path("contentBase64").asText("")), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            text = "";
        }
        if (text.isBlank()) {
            text = "Name: Contracted Provider";
        }
        return Map.of("text", text, "confidence", 0.9, "method", "Contracted OCR");
    }

    @PostMapping("/sign")
    public Map<String, Object> sign(@RequestBody JsonNode body) {
        return Map.of("providerRef", "SIG-" + body.path("requestRef").asText("LIVE"));
    }

    @PostMapping("/sign/complete")
    public Map<String, Object> signComplete(@RequestBody JsonNode body) {
        return Map.of("accepted", true, "providerRef", body.path("providerRef").asText(""));
    }

    @PostMapping("/monitoring")
    public Map<String, Object> monitoring(@RequestBody JsonNode body) {
        return Map.of("accepted", true, "providerRef", "MON-LOCAL");
    }

    private record Charge(String reference, BigDecimal amount, String currency) {
    }
}
