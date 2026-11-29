package com.nsure.compliance;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * NS-SH11-006: a data-subject request is logged with its due date, nothing is released before the requester's
 * identity is verified, and it is decided by someone other than the person who logged it.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-privacy;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class PrivacyRequestApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void anAccessRequestReleasesDataOnlyAfterIdentityAndIsDecidedBySomeoneElse() throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Privacy Client\",\"email\":\"privacy@example.com\",\"phone\":\"+267 71 800 990\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(40) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/compliance/privacy-requests"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"requestType\":\"FORGET_ME\",\"channel\":\"EMAIL\"}"))
                .andExpect(status().isBadRequest());
        String ref = JsonPath.read(mockMvc.perform(json(post("/compliance/privacy-requests"), "admin",
                        "{\"customerRef\":\"" + customer + "\",\"requestType\":\"ACCESS\",\"channel\":\"EMAIL\","
                                + "\"detail\":\"Copy of everything you hold about me\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.dueOn").value(LocalDate.now().plusDays(30).toString()))
                .andReturn().getResponse().getContentAsString(), "$.ref");

        mockMvc.perform(get("/compliance/privacy-requests/" + ref + "/data-package").with(signedIn("admin", "password")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("Verify the requester's identity")));
        mockMvc.perform(json(post("/compliance/privacy-requests/" + ref + "/verify-identity"), "admin",
                        "{\"method\":\"Omang seen at branch\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        mockMvc.perform(get("/compliance/privacy-requests/" + ref + "/data-package").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customer.customerRef").value(customer))
                .andExpect(jsonPath("$.policies").isArray());

        mockMvc.perform(json(post("/compliance/privacy-requests/" + ref + "/decision"), "admin",
                        "{\"outcome\":\"FULFILLED\",\"reason\":\"Package sent by secure link\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/compliance/privacy-requests/" + ref + "/decision"), "secadmin",
                        "{\"outcome\":\"FULFILLED\",\"reason\":\"Package sent by secure portal link on the due date\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.decidedBy").value("secadmin"));
        mockMvc.perform(get("/compliance/privacy-requests")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/compliance/privacy-requests").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
