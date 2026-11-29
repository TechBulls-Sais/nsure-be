package com.nsure.testsupport;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.jayway.jsonpath.JsonPath;
import org.springframework.test.web.servlet.MockMvc;

/**
 * NS-SH03-001: pricing requests must name their effective date, currency and product version. Tests read what is in
 * force from {@code GET /portfolio/pricing-inputs}, as the screens do, and send it.
 */
public final class PricingInputs {

    private PricingInputs() {
    }

    /** {@code "effectiveDate":"…","currency":"…","productVersion":n} for the product today (no braces, no comma). */
    public static String fields(MockMvc mockMvc, String product) throws Exception {
        String body = mockMvc.perform(get("/portfolio/pricing-inputs").param("product", product)
                        .with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        Object version = JsonPath.read(body, "$.productVersion");
        return "\"effectiveDate\":\"" + JsonPath.read(body, "$.effectiveDate") + "\",\"currency\":\""
                + JsonPath.read(body, "$.currency") + "\"" + (version == null ? "" : ",\"productVersion\":" + version);
    }
}
