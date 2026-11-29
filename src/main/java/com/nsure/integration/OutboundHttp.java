package com.nsure.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-NFR-010: the one way an outbound adapter calls a provider over HTTP, so no call can hang a worker:
 * <ul>
 * <li>a connect timeout ({@code nsure.integration.outbound.connect-timeout-ms}, 3 s) and a whole-request timeout
 * ({@code request-timeout-ms}, 10 s) on every call;</li>
 * <li>bounded retries ({@code max-attempts}, 3) with doubling backoff ({@code backoff-ms}, 200 ms), and only for a
 * request the caller declares idempotent; a 4xx answer is never retried;</li>
 * <li>a circuit breaker per interface: after {@code breaker-failures} (5) failed calls in a row the interface is not
 * called at all for {@code breaker-open-seconds} (60), so one provider's outage cannot tie up the dispatcher;</li>
 * <li>a timeout, connection failure, 5xx after the last attempt or an open breaker throws
 * {@link InterfaceUnavailableException}: the outbox dispatcher treats it as TRANSIENT (retried later with backoff,
 * dead-lettered after its own limit), and a caller that needed an answer must treat the outcome as unknown.</li>
 * </ul>
 * The worst case for one call is attempts × request timeout + the backoffs (by default about 31 s), always bounded.
 */
@Component
public class OutboundHttp {

    /** A provider's answer. */
    public record Response(int status, String body, String ackRef) {
    }

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxAttempts;
    private final long backoffMs;
    private final int breakerFailures;
    private final Duration breakerOpen;
    private final Map<String, int[]> failures = new ConcurrentHashMap<>();
    private final Map<String, Instant> openUntil = new ConcurrentHashMap<>();

    public OutboundHttp(@Value("${nsure.integration.outbound.connect-timeout-ms:3000}") long connectTimeoutMs,
            @Value("${nsure.integration.outbound.request-timeout-ms:10000}") long requestTimeoutMs,
            @Value("${nsure.integration.outbound.max-attempts:3}") int maxAttempts,
            @Value("${nsure.integration.outbound.backoff-ms:200}") long backoffMs,
            @Value("${nsure.integration.outbound.breaker-failures:5}") int breakerFailures,
            @Value("${nsure.integration.outbound.breaker-open-seconds:60}") long breakerOpenSeconds) {
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.max(1, connectTimeoutMs)))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.requestTimeout = Duration.ofMillis(Math.max(1, requestTimeoutMs));
        this.maxAttempts = Math.max(1, Math.min(maxAttempts, 10));
        this.backoffMs = Math.max(0, backoffMs);
        this.breakerFailures = Math.max(1, breakerFailures);
        this.breakerOpen = Duration.ofSeconds(Math.max(1, breakerOpenSeconds));
    }

    /** POSTs a JSON body. {@code idempotent}: the receiver deduplicates it, so a retry is safe. */
    public Response postJson(String interfaceCode, URI uri, String body, Map<String, String> headers,
            boolean idempotent) {
        Instant open = openUntil.get(interfaceCode);
        if (open != null && Instant.now().isBefore(open)) {
            throw new InterfaceUnavailableException(interfaceCode + " is not being called until " + open
                    + " (circuit open after " + breakerFailures + " failed calls in a row)");
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        if (headers != null) {
            headers.forEach(request::header);
        }
        int attempts = idempotent ? maxAttempts : 1;
        String lastProblem = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                HttpResponse<String> answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
                if (answer.statusCode() < 500) {
                    succeeded(interfaceCode);
                    return new Response(answer.statusCode(), answer.body(),
                            answer.headers().firstValue("X-Ack-Ref").orElse("HTTP-" + answer.statusCode()));
                }
                lastProblem = "HTTP " + answer.statusCode();
            } catch (HttpTimeoutException timeout) {
                lastProblem = "no answer within " + requestTimeout.toMillis() + " ms";
            } catch (IOException failed) {
                lastProblem = failed.getClass().getSimpleName() + (failed.getMessage() == null ? ""
                        : ": " + failed.getMessage());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastProblem = "interrupted";
                break;
            }
            if (attempt < attempts && backoffMs > 0) {
                try {
                    Thread.sleep(Math.min(backoffMs << (attempt - 1), 5_000));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        failed(interfaceCode);
        throw new InterfaceUnavailableException(interfaceCode + " call to " + uri.getHost() + " failed after "
                + attempts + " attempt(s): " + lastProblem + "; the outcome is unknown and the delivery will be retried");
    }

    private void succeeded(String interfaceCode) {
        failures.remove(interfaceCode);
        openUntil.remove(interfaceCode);
    }

    private void failed(String interfaceCode) {
        int[] count = failures.computeIfAbsent(interfaceCode, k -> new int[1]);
        synchronized (count) {
            count[0]++;
            if (count[0] >= breakerFailures) {
                openUntil.put(interfaceCode, Instant.now().plus(breakerOpen));
                count[0] = 0;
            }
        }
    }

    /** For monitoring and tests: each interface's consecutive failures and open circuit. */
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        failures.forEach((k, v) -> out.put(k + ".consecutiveFailures", v[0]));
        openUntil.forEach((k, v) -> out.put(k + ".openUntil", v.toString()));
        out.put("requestTimeoutMs", requestTimeout.toMillis());
        out.put("maxAttempts", maxAttempts);
        return out;
    }
}
