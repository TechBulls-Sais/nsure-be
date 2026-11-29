package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.integration.OutboxDispatcher;
import com.nsure.support.ModuleTestUsers;
import com.nsure.testsupport.PricingInputs;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The shared-capability gaps closed in workstream 4: party payment details and mandate account changes under a code
 * and independent approval (NS-SH01-005), typed benefits and pinned formulas (NS-SH02-001/002), explicit pricing
 * inputs, charges, traces, replay and golden vectors (NS-SH03-001/002/005/006), split claim payouts (NS-SH05-003),
 * licence evidence, commission dimensions, overrides, maximum totals, persistency, reconciliation and downline
 * (NS-SH06-001/002/004/006, RFP-PERS) and the customer's message language (NS-SH09B-002).
 */
@SuppressWarnings("unchecked")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-ws4-shared;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class SharedCapabilityGapsApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String CODE = "123456";
    private static final String EVIDENCE = "\"evidenceOverrideReason\":\"Certificate seen at the branch; copy to follow\"";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    Outbox outbox;
    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    EntityManager em;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void provisionModuleUsers() {
        ModuleTestUsers.provision(jdbc);
    }

    // ── NS-SH01-005 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void partyBankDetailsNeedACodeToTheContactOnRecordAndSomeoneElsesApproval() throws Exception {
        String customer = customer("Bank Holder");
        String body = "{\"purpose\":\"PAYOUT\",\"method\":\"BANK\",\"institution\":\"First National Bank Botswana\","
                + "\"branchCode\":\"281467\",\"accountNumber\":\"62001234567\",\"reason\":\"New salary account\"}";
        String requested = mockMvc.perform(json(post("/portfolio/customers/" + customer + "/bank-accounts"), "admin", body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_CODE"))
                .andExpect(jsonPath("$.accountNumber").value("****4567"))
                .andExpect(jsonPath("$.codeSentTo").value(Matchers.endsWith("001")))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(requested, "$.ref");
        String challenge = JsonPath.read(requested, "$.challenge");
        // Not approvable before the code; a wrong code is refused.
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/approve"), "secadmin", "{}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/verify"), "admin",
                        "{\"challenge\":\"" + challenge + "\",\"code\":\"000000\"}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/verify"), "admin",
                        "{\"challenge\":\"" + challenge + "\",\"code\":\"" + CODE + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_APPROVAL"));
        // Independent approval: not the requester, and only with APPROVE_PAYMENT_DETAILS.
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/approve"), "admin", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/approve"), "onboarding", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + ref + "/approve"), "secadmin", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.decidedBy").value("secadmin"));
        // A second change replaces it once approved; the first stays in the history.
        String second = mockMvc.perform(json(post("/portfolio/customers/" + customer + "/bank-accounts"), "admin",
                        body.replace("62001234567", "62009999888")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + JsonPath.read(second, "$.ref") + "/verify"), "admin",
                        "{\"challenge\":\"" + JsonPath.read(second, "$.challenge") + "\",\"code\":\"" + CODE + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/bank-account-changes/" + JsonPath.read(second, "$.ref") + "/approve"),
                        "secadmin", "{}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/customers/" + customer + "/bank-accounts").with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accounts.length()").value(2))
                .andExpect(jsonPath("$.accounts[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.accounts[1].status").value("REPLACED"))
                .andExpect(jsonPath("$.accounts[1].replacedBy").value(JsonPath.<String>read(second, "$.ref")));
    }

    @Test
    void aMandatesAccountChangesOnlyThroughTheSameControl() throws Exception {
        String name = "Mandate Holder " + SEQ.incrementAndGet();
        customer(name, "mandate" + SEQ.get());
        String policy = activePolicy(name, 50000, 30);
        String mandate = JsonPath.read(mockMvc.perform(json(post("/collections/mandates"), "finance",
                        "{\"policyRef\":\"" + policy + "\",\"channel\":\"DEBIT_ORDER\",\"institution\":\"FNBB\","
                                + "\"accountNumber\":\"62001110000\",\"debitDay\":5}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        // Replacing the account directly is refused: it goes through an account change.
        mockMvc.perform(json(post("/collections/mandates"), "finance",
                        "{\"policyRef\":\"" + policy + "\",\"channel\":\"DEBIT_ORDER\",\"institution\":\"FNBB\","
                                + "\"accountNumber\":\"62005550000\",\"debitDay\":5}"))
                .andExpect(status().isConflict());
        String change = mockMvc.perform(json(post("/collections/mandates/" + mandate + "/account-change"), "finance",
                        "{\"accountNumber\":\"62005550000\",\"reason\":\"Payer moved banks\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_CODE"))
                .andExpect(jsonPath("$.previousAccountMasked").value("****0000"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(change, "$.ref");
        mockMvc.perform(json(post("/collections/mandate-changes/" + ref + "/verify"), "finance",
                        "{\"challenge\":\"" + JsonPath.read(change, "$.challenge") + "\",\"code\":\"" + CODE + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_APPROVAL"));
        mockMvc.perform(json(post("/collections/mandate-changes/" + ref + "/approve"), "finance", "{}"))
                .andExpect(status().isForbidden());
        String applied = mockMvc.perform(json(post("/collections/mandate-changes/" + ref + "/approve"), "admin", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andReturn().getResponse().getContentAsString();
        String fresh = JsonPath.read(applied, "$.newMandateRef");
        mockMvc.perform(get("/collections/mandates").param("policyRef", policy).with(signedIn("finance", "password")))
                .andExpect(jsonPath("$[?(@.ref == '" + fresh + "')].status").value("ACTIVE"))
                .andExpect(jsonPath("$[?(@.ref == '" + fresh + "')].accountMasked").value("****0000"))
                .andExpect(jsonPath("$[?(@.ref == '" + mandate + "')].status").value("CANCELLED"));
    }

    // ── NS-SH02-001 / NS-SH02-002 ────────────────────────────────────────────────────────────────

    @Test
    void benefitsAreTypedAndTheManifestPinsTheirFormulas() throws Exception {
        mockMvc.perform(get("/portfolio/product-rules").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.key == 'benefits')].type").value("BENEFITS"))
                .andExpect(jsonPath("$[?(@.key == 'claimCalculation')].releaseGroup").value("Claims"))
                .andExpect(jsonPath("$[?(@.key == 'prorationBasis')].releaseGroup").value("Billing"));
        String bad = config("Typed Bad", "TB-" + SEQ.incrementAndGet(),
                "{\"benefits\":[{\"code\":\"HOSPITAL_CASH\",\"event\":\"DEATH\",\"basis\":\"DAILY_BENEFIT\",\"value\":100}]}");
        mockMvc.perform(json(post("/portfolio/product-configs"), "admin", bad))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("paid on HOSPITALISATION")));
        String rules = "{\"ageBasis\":\"LAST_BIRTHDAY\",\"cessationAge\":70,\"lapseAfterMissedPremiums\":2,"
                + "\"coolingOffDays\":30,\"refundOnCancellation\":\"PRO_RATA_UNEARNED\","
                + "\"benefits\":[{\"code\":\"DEATH\",\"event\":\"DEATH\",\"basis\":\"SUM_ASSURED_PERCENT\",\"value\":100},"
                + "{\"code\":\"HOSPITAL_CASH\",\"event\":\"HOSPITALISATION\",\"basis\":\"DAILY_BENEFIT\",\"value\":250,"
                + "\"waitingMonths\":3}],\"claimCalculation\":\"SUM_ASSURED\",\"billingTiming\":\"IN_ADVANCE\","
                + "\"prorationBasis\":\"DAILY\"}";
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        config("Typed Life", "TL-" + SEQ.incrementAndGet(), rules)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        // A claim calculation without a formula in this service version is a compatibility failure, not a default.
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'benefits')].ok").value(true))
                .andExpect(jsonPath("$.items[?(@.key == 'claims')].ok").value(true))
                .andExpect(jsonPath("$.items[?(@.key == 'billing')].ok").value(true))
                .andExpect(jsonPath("$.items[?(@.key == 'formulas')].ok").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'formulas')].detail")
                        .value(Matchers.hasItem(Matchers.containsString("claim-benefit-full/1"))))
                .andExpect(jsonPath("$.manifest.formulas[?(@.use == 'refund')].formula").value("refund-pro-rata/1"))
                .andExpect(jsonPath("$.manifest.formulas[?(@.use == 'hospitalCash')].formula")
                        .value("carecash-benefit/1"))
                .andExpect(jsonPath("$.manifest.formulas[?(@.use == 'proration')].formula").value("proration-daily/1"));
        String code = "TL-" + SEQ.get();
        String fixed = rules.replace("\"SUM_ASSURED\"", "\"SUM_ASSURED_LESS_ARREARS\"");
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator",
                        config("Typed Life", code, fixed).replace("\"Draft\"", "\"In review\"")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'formulas')].ok").value(true))
                .andExpect(jsonPath("$.items[?(@.key == 'compatibility')].ok").value(true))
                .andExpect(jsonPath("$.manifest.formulas[?(@.use == 'claim')].formula").value("claim-benefit/1"));

        // Released, with a policy in force on the plan: a next version that drops a benefit it holds is incompatible.
        String golden = JsonPath.read(mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/golden-cases"),
                        "configurator", "{\"label\":\"Thirty\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(30)
                                + "\",\"expectedPremium\":\"300.00\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id").toString();
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + golden + "/approve")
                        .with(signedIn("actuary", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        String holder = customer("Typed Holder");
        mockMvc.perform(post("/portfolio/customers/" + holder + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String plan = JsonPath.read(mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist")
                .with(signedIn("admin", "password"))).andReturn().getResponse().getContentAsString(), "$.manifest.plan");
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + holder + "\",\"product\":\"Typed Life\",\"tier\":\"" + plan + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        String dropped = fixed.replace(",{\"code\":\"HOSPITAL_CASH\",\"event\":\"HOSPITALISATION\",\"basis\":"
                + "\"DAILY_BENEFIT\",\"value\":250,\"waitingMonths\":3}", "");
        assertThat(dropped).doesNotContain("HOSPITAL_CASH");
        mockMvc.perform(json(put("/portfolio/product-configs/" + ref), "configurator",
                        config("Typed Life", code, dropped).replace("\"Draft\"", "\"In review\"")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'compatibility')].ok").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'compatibility')].detail")
                        .value(Matchers.hasItem(Matchers.containsString("hospital cash benefit"))));
    }

    // ── NS-SH03-001 / 002 / 005 / 006 ────────────────────────────────────────────────────────────

    @Test
    void chargesAreStepsOnTheQuoteAndTracesReplayUnderTheirFormulaVersion() throws Exception {
        String customer = customer("Charged Holder");
        String explicit = PricingInputs.fields(mockMvc, "Whole of Life");
        String quote = mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Whole of Life\",\"tier\":\"Gold\"," + explicit + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chargeSteps[?(@.label =~ /Discount LOYALTY5.*/)].value").value("-63.00"))
                .andExpect(jsonPath("$.chargeSteps[?(@.label =~ /Fee ADMINFEE.*/)].value").value("12.50"))
                .andReturn().getResponse().getContentAsString();
        BigDecimal risk = new BigDecimal(JsonPath.read(quote, "$.riskPremium").toString());
        BigDecimal premium = new BigDecimal(JsonPath.read(quote, "$.premium").toString());
        // 1260 - 5% (63.00) + 12.50 = 1209.50; + 1% levy 12.10 (12.095 half-up) = 1221.60.
        assertThat(risk).isEqualByComparingTo("1260");
        assertThat(premium).isEqualByComparingTo("1221.60");
        // A saved quote applies the same charges and replays them.
        String saved = mockMvc.perform(json(post("/portfolio/quotes"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Whole of Life\",\"tier\":\"Gold\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(1221.60))
                .andExpect(jsonPath("$.trace.chargesFormula").value("premium-charges/1"))
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(get("/portfolio/quotes/" + JsonPath.read(saved, "$.ref") + "/replay")
                        .with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reproduced").value(true));
        // Charges are proposed by one person and approved by another.
        String charge = mockMvc.perform(json(post("/calculations/charges"), "actuary",
                        "{\"code\":\"STAMP\",\"label\":\"Stamp duty (test)\",\"product\":\"Term Life\",\"kind\":\"TAX\","
                                + "\"method\":\"PERCENT\",\"value\":\"0.5\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/calculations/charges/" + JsonPath.read(charge, "$.id") + "/approve")
                        .with(signedIn("actuary", "password")))
                .andExpect(status().isForbidden());
        // Golden vectors and the calculation tester.
        mockMvc.perform(get("/calculations/golden-vectors").with(signedIn("actuary", "password")))
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.results[?(@.id == 'AGE-LEAP-02')].actual").value("26"));
        mockMvc.perform(json(post("/calculations/evaluate"), "actuary", "{\"formula\":\"refund-pro-rata/1\",\"inputs\":"
                        + "{\"premiumPaid\":\"1200.00\",\"coverFrom\":\"2028-01-01\",\"coverTo\":\"2029-01-01\","
                        + "\"cancelledOn\":\"2028-03-01\"}}"))
                .andExpect(jsonPath("$.result").value("1003.28"))
                .andExpect(jsonPath("$.saved").value(false));
        mockMvc.perform(json(post("/calculations/evaluate"), "actuary", "{\"formula\":\"refund-pro-rata/1\",\"inputs\":"
                        + "{\"premiumPaid\":\"1200.00\"}}"))
                .andExpect(status().isUnprocessableEntity());

        // A proration on an endorsement is traced and replays to the same amount.
        String policy = tieredPolicy("Prorated Holder", "Term Life", "Bronze");
        String endorsement = JsonPath.read(mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"),
                        "admin", "{\"type\":\"SUM_ASSURED\",\"tier\":\"Silver\",\"reason\":\"Customer wants more cover\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        String traces = mockMvc.perform(get("/calculations/traces").param("domain", "PRORATION")
                        .param("sourceRef", endorsement).with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].formulaId").value("proration-daily"))
                .andExpect(jsonPath("$[0].inputHash").value(Matchers.matchesPattern("[0-9a-f]{64}")))
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(get("/calculations/traces/" + JsonPath.read(traces, "$[0].ref") + "/replay")
                        .with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reproduced").value(true));
    }

    // ── NS-SH05-003 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void benefitLinesWithTheirOwnPayeesAreAllocatedAndPaidAsSplitInstructions() throws Exception {
        String name = "Split Holder " + SEQ.incrementAndGet();
        customer(name, "splitholder" + SEQ.get());
        String policy = activePolicy(name, 50000, 60);
        beneficiary(policy, "Mpho Split");
        String claim = JsonPath.read(mockMvc.perform(json(post("/portfolio/claims"), "assessor",
                        "{\"policy\":\"" + policy + "\",\"claimantName\":\"Mpho Split\",\"claimantMobile\":\"+267 72 000 000\","
                                + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now().minusDays(1)
                                + "\",\"description\":\"Passed away at home.\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/benefit-lines"), "assessor",
                        "{\"benefit\":\"Death\",\"amount\":\"30000\",\"payeeName\":\"Mpho Split\","
                                + "\"payeeAccount\":\"62001111\",\"payeeMethod\":\"Bank Account\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/benefit-lines"), "assessor",
                        "{\"benefit\":\"Funeral\",\"amount\":\"20000\",\"payeeName\":\"Kabo Undertakers\","
                                + "\"payeeAccount\":\"62002222\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[1].ownPayee").value(true));
        mockMvc.perform(post("/portfolio/claims/" + claim + "/assess").with(signedIn("assessor", "password")))
                .andExpect(status().isOk());
        String approve = "{\"reason\":\"Partial payout agreed with the family\",\"payoutAmount\":45000," + EVIDENCE + "}";
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approve))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("not verified")));
        mockMvc.perform(post("/portfolio/claims/" + claim + "/benefit-lines/1/verify-payee")
                        .with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/portfolio/claims/" + claim + "/benefit-lines/1/verify-payee").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/claims/" + claim + "/benefit-lines/2/verify-payee").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approve))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"));
        String lines = mockMvc.perform(get("/portfolio/claims/" + claim + "/benefit-lines").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        assertThat(new BigDecimal(JsonPath.read(lines, "$[0].payoutAmount").toString())).isEqualByComparingTo("27000");
        assertThat(new BigDecimal(JsonPath.read(lines, "$[1].payoutAmount").toString())).isEqualByComparingTo("18000");
        String first = JsonPath.read(lines, "$[0].instructionRef");
        String second = JsonPath.read(lines, "$[1].instructionRef");
        assertThat(first).isNotEqualTo(second);

        // NS-SH03-005: the claim's benefit calculation is traced and replays; the booked payout is the partial one.
        String trace = mockMvc.perform(get("/calculations/traces").param("domain", "CLAIM").param("sourceRef", claim)
                        .with(signedIn("assessor", "password")))
                .andExpect(jsonPath("$[0].booked").value("45000.00"))
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(get("/calculations/traces/" + JsonPath.read(trace, "$[0].ref") + "/replay")
                        .with(signedIn("assessor", "password")))
                .andExpect(jsonPath("$.reproduced").value(true));

        // Both lines go to the bank; one settles, the other is rejected: only that line is resent.
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("assessor", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Payout Sent"));
        mockMvc.perform(json(post("/payments/payouts/" + first + "/simulator"), "assessor", "{\"action\":\"SETTLE\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/payments/payouts/" + second + "/simulator"), "assessor",
                        "{\"action\":\"REJECT\",\"reasonCode\":\"AC01\",\"reasonText\":\"Account closed\"}"))
                .andExpect(status().isOk());
        assertThat(claimStatus(claim)).isEqualTo("Payout Failed");
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("assessor", "password")))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(post("/portfolio/claims/" + claim + "/benefit-lines/2/verify-payee").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("assessor", "password")))
                .andExpect(status().isOk());
        String resent = JsonPath.read(mockMvc.perform(get("/portfolio/claims/" + claim + "/benefit-lines")
                        .with(signedIn("admin", "password"))).andReturn().getResponse().getContentAsString(),
                "$[1].instructionRef");
        assertThat(resent).isNotEqualTo(second);
        mockMvc.perform(json(post("/payments/payouts/" + resent + "/simulator"), "assessor", "{\"action\":\"SETTLE\"}"))
                .andExpect(status().isOk());
        assertThat(claimStatus(claim)).isEqualTo("Paid");
    }

    // ── NS-SH06-001 / 002 / 004 / 006, RFP-PERS ──────────────────────────────────────────────────

    @Test
    void commissionFollowsLevelBasisAndAgreementWithApprovedOverridesWithinTheMaximum() throws Exception {
        String principal = appoint("Principal", "PRINCIPAL", null);
        String downline = appoint("Downline", "STANDARD", principal);
        // NS-SH06-002: a principal-level rule; a rate above the maximum permitted total is refused.
        mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"AGENT\",\"intermediaryLevel\":\"PRINCIPAL\","
                                + "\"initialRatePercent\":22,\"renewalRatePercent\":6,\"effectiveFrom\":\"2026-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intermediaryLevel").value("PRINCIPAL"));
        mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"AGENT\",\"initialRatePercent\":40,"
                                + "\"renewalRatePercent\":5,\"effectiveFrom\":\"2026-02-01\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("maximum permitted total")));
        // NS-SH06-004: an override is approved by someone else and only within the maximum.
        String override = JsonPath.read(mockMvc.perform(json(post("/distribution/overrides"), "distribution",
                        "{\"intermediaryRef\":\"" + principal + "\",\"basis\":\"INITIAL\",\"ratePercent\":3,"
                                + "\"effectiveFrom\":\"2026-01-01\",\"reason\":\"Principal agent override\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.recordRef");
        mockMvc.perform(json(post("/distribution/overrides/" + override + "/approve"), "distribution", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/distribution/overrides/" + override + "/approve"), "admin", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        String tooMuch = JsonPath.read(mockMvc.perform(json(post("/distribution/overrides"), "distribution",
                        "{\"intermediaryRef\":\"" + principal + "\",\"basis\":\"INITIAL\",\"ratePercent\":15,"
                                + "\"reason\":\"Far too generous override\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.recordRef");
        mockMvc.perform(json(post("/distribution/overrides/" + tooMuch + "/approve"), "admin", "{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("above the maximum permitted")));

        // The downline's premium: the standard 20% to the writer and the 3% override to the principal.
        String written = policyAssignedTo(downline, "Downline Client");
        premium(written, "100.00", true);
        List<Map<String, Object>> lines = commissions(written);
        assertThat(lines).hasSize(2);
        assertThat(amountOf(lines, downline)).isEqualByComparingTo("20.00");
        assertThat(amountOf(lines, principal)).isEqualByComparingTo("3.00");
        // The principal's own business uses the principal-level rule.
        String own = policyAssignedTo(principal, "Principal Client");
        premium(own, "100.00", true);
        assertThat(amountOf(commissions(own), principal)).isEqualByComparingTo("22.00");
        // An agreement-version rule on an annualised basis: 10% of twelve monthly premiums.
        String agreement = JsonPath.read(mockMvc.perform(json(post("/distribution/agreements"), "distribution",
                        "{\"intermediaryRef\":\"" + downline + "\",\"products\":\"Term Life\",\"clawbackMonths\":12}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/agreements/" + agreement + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"AGENT\",\"agreementRef\":\"" + agreement + "\","
                                + "\"premiumBasis\":\"ANNUALISED\",\"initialRatePercent\":10,\"renewalRatePercent\":4,"
                                + "\"effectiveFrom\":\"2026-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agreementVersion").value(1))
                .andExpect(jsonPath("$.premiumBasis").value("ANNUALISED"));
        String annualised = policyAssignedTo(downline, "Annual Client");
        premium(annualised, "100.00", true);
        List<Map<String, Object>> annual = commissions(annualised);
        assertThat(amountOf(annual, downline)).isEqualByComparingTo("120.00");
        assertThat(String.valueOf(annual.stream().filter(l -> downline.equals(l.get("intermediaryRef"))).findFirst()
                .orElseThrow().get("calcTrace"))).contains("annualised premium");
        // The override is on the same annualised base: 3% of 1200.
        assertThat(amountOf(annual, principal)).isEqualByComparingTo("36.00");
        mockMvc.perform(get("/distribution/intermediaries/" + principal + "/downline").with(signedIn("finance", "password")))
                .andExpect(jsonPath("$[0].ref").value(downline))
                .andExpect(jsonPath("$[0].level").value("STANDARD"));
    }

    @Test
    void persistencyIsMeasuredUnderApprovedTermsAndPostedByASecondPerson() throws Exception {
        String agent = appoint("Persistency", "STANDARD", null);
        LocalDate start = LocalDate.now().minusMonths(14);
        String kept = policyAssignedTo(agent, "Kept Client");
        String lapsed = policyAssignedTo(agent, "Lapsed Client");
        premium(kept, "100.00", true);
        premium(lapsed, "100.00", true);
        for (String policy : List.of(kept, lapsed)) {
            jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?", start, policy);
            jdbc.update("update dist_policy_assignment set effective_from = ? where policy_ref = ?", start, policy);
        }
        jdbc.update("update ins_policy set status = 'Lapsed', terminated_on = ? where record_ref = ?",
                start.plusMonths(4), lapsed);
        String run = mockMvc.perform(json(post("/distribution/persistency/runs"), "distribution", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CALCULATED"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(run, "$.recordRef");
        List<Map<String, Object>> mine = JsonPath.read(run, "$.measures[?(@.intermediaryRef == '" + agent + "')]");
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).get("outcome")).isEqualTo("CLAWBACK");
        assertThat(new BigDecimal(mine.get(0).get("persistencyPercent").toString())).isEqualByComparingTo("50");
        // 15% of the 40.00 initial commission on the cohort (demo terms) comes back.
        assertThat(new BigDecimal(mine.get(0).get("adjustmentAmount").toString())).isEqualByComparingTo("-6.00");
        mockMvc.perform(post("/distribution/persistency/runs/" + ref + "/post").with(signedIn("distribution", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/distribution/persistency/runs/" + ref + "/post").with(signedIn("finance", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"));
        BigDecimal posted = jdbc.queryForObject("select c.amount from dist_commission c join dist_intermediary i on"
                + " i.id = c.intermediary_id where i.record_ref = ? and c.line_kind = 'PERSISTENCY'", BigDecimal.class, agent);
        assertThat(posted).isEqualByComparingTo("-6.00");
        // New terms are approved by someone other than the proposer.
        String terms = mockMvc.perform(json(post("/distribution/persistency/terms"), "distribution",
                        "{\"bonusThresholdPercent\":90,\"bonusPercent\":5,\"clawbackThresholdPercent\":55,"
                                + "\"clawbackPercent\":10,\"note\":\"Test terms\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andReturn().getResponse().getContentAsString();
        int version = JsonPath.read(terms, "$.versionNo");
        mockMvc.perform(post("/distribution/persistency/terms/" + version + "/approve").with(signedIn("distribution", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/distribution/persistency/terms/" + version + "/approve").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    @Test
    void licenceEvidenceIsVerifiedBySomeoneElseAndMovesTheAppointment() throws Exception {
        String agent = appoint("Evidence", "STANDARD", null);
        LocalDate expiry = LocalDate.now().plusYears(4);
        MockMultipartFile pdf = new MockMultipartFile("file", "appointment.pdf", "application/pdf",
                "%PDF-1.4 appointment letter".getBytes());
        String uploaded = mockMvc.perform(multipart("/distribution/intermediaries/" + agent + "/licence-evidence")
                        .file(pdf).param("kind", "APPOINTMENT").param("referenceNo", "APP-2026-01")
                        .param("expiresOn", expiry.toString()).with(signedIn("distribution", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].status").value("PENDING"))
                .andExpect(jsonPath("$.evidenceStatus").value("MISSING licence and appointment"))
                .andReturn().getResponse().getContentAsString();
        Integer id = JsonPath.read(uploaded, "$.documents[0].id");
        mockMvc.perform(json(post("/distribution/licence-evidence/" + id + "/verify"), "distribution", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/distribution/licence-evidence/" + id + "/verify"), "admin", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].status").value("VERIFIED"))
                .andExpect(jsonPath("$.appointmentExpiry").value(expiry.toString()))
                .andExpect(jsonPath("$.evidenceStatus").value("MISSING licence"));
        mockMvc.perform(get("/distribution/licence-evidence/" + id + "/file").with(signedIn("finance", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(multipart("/distribution/intermediaries/" + agent + "/licence-evidence")
                        .file(new MockMultipartFile("file", "note.txt", "text/plain", "x".getBytes()))
                        .with(signedIn("distribution", "password")))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void commissionReconcilesToTheSubledgerAndTheBankAndAParentSeesItsDownline() throws Exception {
        String agent = appoint("Reconciled", "STANDARD", null);
        String policy = policyAssignedTo(agent, "Reconciled Client");
        premium(policy, "200.00", true);
        dispatcher.dispatch();
        String line = String.valueOf(commissions(policy).get(0).get("ref"));
        String statement = JsonPath.read(mockMvc.perform(json(post("/distribution/statements"), "finance",
                        "{\"intermediaryRef\":\"" + agent + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/statements/" + statement + "/approve").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String batch = JsonPath.read(mockMvc.perform(post("/distribution/payment-batches").with(signedIn("finance", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/payment-batches/" + batch + "/release").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        dispatcher.dispatch();
        String recon = mockMvc.perform(get("/distribution/reconciliation").with(signedIn("finance", "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Object> lineBreaks = JsonPath.read(recon, "$.breaks[?(@.ref == '" + line + "')]");
        assertThat(lineBreaks).isEmpty();
        List<Boolean> statementMatched = JsonPath.read(recon, "$.statements[?(@.statementRef == '" + statement + "')].matched");
        assertThat(statementMatched).containsExactly(true);
        List<Boolean> batchMatched = JsonPath.read(recon, "$.batches[?(@.batchRef == '" + batch + "')].matched");
        assertThat(batchMatched).containsExactly(true);
        List<Object> bank = JsonPath.read(recon, "$.batches[?(@.batchRef == '" + batch + "')].bankReference");
        assertThat(String.valueOf(bank.get(0))).startsWith("SIMBANK-");
        // The agent portal of INT-00001 (a principal in the demo hierarchy) shows its downline, INT-00003.
        mockMvc.perform(get("/ops/portal").with(signedIn("agent", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.downline[?(@.ref == 'INT-00003')].name").value("Boitumelo Tau"));
    }

    // ── NS-SH09B-002 ─────────────────────────────────────────────────────────────────────────────

    @Test
    void theCustomersLanguageChoosesTheTranslatedTemplate() throws Exception {
        String tswana = customer("Setswana Speaker");
        String english = customer("English Speaker");
        mockMvc.perform(json(put("/communications/preferences/" + tswana + "/language"), "service", "{\"language\":\"fr\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(put("/communications/preferences/" + tswana + "/language"), "service", "{\"language\":\"tn\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.language").value("tn"))
                .andExpect(jsonPath("$.languages").value(Matchers.hasItems("en", "tn")));
        for (String customer : List.of(tswana, english)) {
            String claimRef = "CLM-L" + SEQ.incrementAndGet();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("claimRef", claimRef);
            data.put("policyRef", "POL-L" + SEQ.get());
            data.put("customerRef", customer);
            data.put("customerName", "Language Test");
            tx.executeWithoutResult(s -> outbox.publish(Events.CLAIM_RECEIVED, claimRef, data, "system"));
        }
        dispatcher.dispatch();
        assertThat(templateFor(tswana)).isEqualTo("CLAIM_RECEIVED_EMAIL_TN");
        assertThat(templateFor(english)).isEqualTo("CLAIM_RECEIVED_EMAIL");
        // A translation names the template it translates.
        mockMvc.perform(json(post("/communications/templates"), "service",
                        "{\"code\":\"LOOSE_TN_EMAIL\",\"eventType\":\"ClaimReceived\",\"channel\":\"EMAIL\","
                                + "\"audience\":\"CUSTOMER\",\"language\":\"tn\",\"subject\":\"Kopo {{claimRef}}\","
                                + "\"body\":\"Dumela {{customerName}}\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private String customer(String name) throws Exception {
        int n = SEQ.incrementAndGet();
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"" + name + " " + n + "\",\"email\":\"ws4-" + n + "@example.com\","
                                + "\"phone\":\"+267 71 500 001\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(36) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    private void customer(String name, String username) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"" + name + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 71 000 001\","
                                + "\"username\":\"" + username + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/portfolio/customers/" + JsonPath.read(body, "$.id") + "/kyc")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    /** A staff-issued, flat-priced Term Life policy whose cover started {@code daysAgo} days ago, paid. */
    private String activePolicy(String name, int cover, int daysAgo) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin",
                        "{\"name\":\"" + name + "\",\"product\":\"Term Life\",\"amount\":" + cover + ",\"premium\":50}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + ref + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?", LocalDate.now().minusDays(daysAgo),
                ref);
        // The first premium's events are handled now, before any assignment a test makes.
        dispatcher.dispatch();
        return ref;
    }

    private String tieredPolicy(String name, String product, String tier) throws Exception {
        String customer = customer(name);
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        return policy;
    }

    private void beneficiary(String policy, String name) throws Exception {
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/beneficiaries"), "admin",
                        "{\"fullName\":\"" + name + "\",\"relationship\":\"Spouse\",\"mobile\":\"+267 72 000 000\","
                                + "\"payoutMethod\":\"Bank Account\",\"accountRef\":\"62004567\"}"))
                .andExpect(status().isOk());
        jdbc.update("update ins_policy_beneficiary set effective_from = (select p.cover_start_date from ins_policy p"
                + " where p.record_ref = ?) where full_name = ?", policy, name);
    }

    private String appoint(String label, String level, String parent) throws Exception {
        int n = SEQ.incrementAndGet();
        return JsonPath.read(mockMvc.perform(json(post("/distribution/intermediaries"), "distribution",
                        "{\"name\":\"" + label + " Agent " + n + "\",\"type\":\"AGENT\",\"level\":\"" + level + "\","
                                + "\"licenceNumber\":\"WS4-" + n + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(2)
                                + "\"" + (parent == null ? "" : ",\"parentRef\":\"" + parent + "\"") + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.level").value(level))
                .andReturn().getResponse().getContentAsString(), "$.ref");
    }

    private String policyAssignedTo(String intermediary, String client) throws Exception {
        String name = client + " " + SEQ.incrementAndGet();
        customer(name, "ws4client" + SEQ.get());
        String policy = activePolicy(name, 50000, 1);
        mockMvc.perform(json(post("/distribution/assignments"), "distribution",
                        "{\"policyRef\":\"" + policy + "\",\"intermediaryRef\":\"" + intermediary + "\"}"))
                .andExpect(status().isOk());
        return policy;
    }

    private void premium(String policy, String amount, boolean first) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policy);
        data.put("product", "Term Life");
        data.put("amount", amount);
        data.put("firstPremium", first);
        data.put("receiptRef", "RCT-W" + SEQ.incrementAndGet());
        tx.executeWithoutResult(s -> outbox.publish(Events.PREMIUM_RECEIVED, policy, data, "system",
                UUID.randomUUID().toString()));
        dispatcher.dispatch();
    }

    private List<Map<String, Object>> commissions(String policy) throws Exception {
        String body = mockMvc.perform(get("/distribution/commissions").param("policyRef", policy)
                        .with(signedIn("distribution", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> all = JsonPath.read(body, "$");
        return all.stream().filter(l -> !"Initial premium".equals(l.get("note"))).toList();
    }

    private static BigDecimal amountOf(List<Map<String, Object>> lines, String intermediary) {
        return lines.stream().filter(l -> intermediary.equals(l.get("intermediaryRef")))
                .map(l -> new BigDecimal(String.valueOf(l.get("amount")))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private String claimStatus(String claim) {
        return jdbc.queryForObject("select status from ins_claim where record_ref = ?", String.class, claim);
    }

    private String templateFor(String customer) {
        return jdbc.queryForObject("select template_code from com_message where customer_ref = ? and event_type ="
                + " 'ClaimReceived'", String.class, customer);
    }

    private static String config(String name, String code, String rules) {
        return "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"Draft\",\"premium\":300,"
                + "\"cover\":500000,\"minAge\":18,\"maxAge\":65,\"waiting\":3,\"grace\":30,\"benefits\":[\"Death benefit\"],"
                + "\"channels\":[\"Customer portal\"],\"rules\":" + rules + "}";
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
