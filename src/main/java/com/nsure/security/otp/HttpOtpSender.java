package com.nsure.security.otp;

import com.nsure.integration.live.ProviderHttp;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Delivers one-time codes through the contracted email and SMS service at {@code nsure.providers.messaging.url}. */
@Component
@ConditionalOnProperty(name = "nsure.otp.sender", havingValue = "LIVE")
public class HttpOtpSender implements OneTimeCodeSender {

    private final ProviderHttp http;
    private final String url;
    private final String token;

    public HttpOtpSender(ProviderHttp http, @Value("${nsure.providers.messaging.url}") String url,
            @Value("${nsure.providers.messaging.token:}") String token) {
        this.http = http;
        this.url = url;
        this.token = token;
    }

    @Override
    public void send(OneTimeCodes.Purpose purpose, String destination, String code) {
        http.post(url, token, Map.of("purpose", purpose.name(), "destination", destination, "code", code,
                "channel", destination.contains("@") ? "EMAIL" : "SMS"));
    }
}
