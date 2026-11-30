package com.nsure.finance;

import com.nsure.integration.live.ProviderHttp;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Corporate general ledger at {@code nsure.providers.gl.url}. A batch id is posted once; status is asked by that id. */
@Component
@ConditionalOnProperty(name = "nsure.finance.gl", havingValue = "LIVE")
public class HttpCorporateGl implements CorporateGl {

    private final ProviderHttp http;
    private final String url;
    private final String token;

    public HttpCorporateGl(ProviderHttp http, @Value("${nsure.providers.gl.url}") String url,
            @Value("${nsure.providers.gl.token:}") String token) {
        this.http = http;
        this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.token = token;
    }

    @Override
    public String name() {
        return "LIVE_GL";
    }

    @Override
    public Ack send(ExportFile file, String simulate) {
        var body = http.post(url + "/batches", token, Map.of("batchRef", file.batchRef(), "debitTotal",
                file.debitTotal(), "creditTotal", file.creditTotal(), "lineCount", file.lineCount(), "currency",
                file.currency()));
        return ack(body.path("status").asText("POSTED"), body.path("glReference").asText(""), file.debitTotal(),
                file.creditTotal(), body.path("reason").asText(""));
    }

    @Override
    public Ack status(String batchRef) {
        var body = http.post(url + "/batches/status", token, Map.of("batchRef", batchRef));
        return ack(body.path("status").asText("UNKNOWN"), body.path("glReference").asText(""), null, null,
                body.path("reason").asText(""));
    }

    private static Ack ack(String status, String reference, BigDecimal debit, BigDecimal credit, String reason) {
        return new Ack(status, reference, debit, credit, 1, reason);
    }
}
