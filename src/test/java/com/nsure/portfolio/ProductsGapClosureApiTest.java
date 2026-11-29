package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.testsupport.PricingInputs;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * ws2-products gap closure: PACK-TERM (per-policy cashback or return of premium, priced and honoured), PACK-FUN (Gold
 * within the funeral maximum, additional life cover to 250,000, double accidental benefit with immediate accident
 * cover), CC-CASH (cashback in the Care Cash rule set: election, premium basis, lapse treatment, payable despite
 * claims), RFP-ENDOW / RFP-INVEST (Endowment with a savings account) and demo data completeness (every product quotes
 * at its youngest, middle and oldest entry age; every seeded release passes its checklist).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-products-gaps;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProductsGapClosureApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private int people;

    private final Map<String, String> pricingInputs = new java.util.HashMap<>();

    // ── demo data completeness ───────────────────────────────────────────────────────────────────

    /**
     * Every product with every rate table as seeded (read before any other test changes data), written for the product
     * and rates workbook ({@code nsure.products-rates.out}, default target/products-rates.json). Every active rated plan
     * has a published version whose bands cover every age its life rules accept: no gaps.
     */
    @Test
    @Order(1)
    void everyProductAndRateTableIsCompleteAndExported() throws Exception {
        List<Map<String, Object>> products = new ProductRatesCatalogue(jdbc).products();
        assertThat(products).extracting(p -> p.get("productName")).contains("Term Life", "Whole of Life", "Family Funeral",
                "Care Cash", "Individual Credit", "Endowment", "Group Life Assurance", "Group lump-sum disability",
                "Group critical illness", "Group family (funeral) benefit", "Group income protection", "Group credit life");
        for (String ref : jdbc.queryForList("select r.record_ref from ins_rate_table r join ins_cover_tier t on t.id ="
                + " r.tier_id where r.active = true and t.active = true", String.class)) {
            String detail = mockMvc.perform(get("/admin/rate-tables/" + ref).with(signedIn("admin", "password")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            List<String> issues = JsonPath.read(detail, "$.version.issues");
            assertThat(issues.stream().filter(i -> !i.startsWith("Warning")).toList()).as(ref + " gaps").isEmpty();
            assertThat((String) JsonPath.read(detail, "$.version.label")).as(ref).isNotBlank();
        }
        java.io.File out = new java.io.File(System.getProperty("nsure.products-rates.out", "target/products-rates.json"));
        out.getAbsoluteFile().getParentFile().mkdirs();
        new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .writerWithDefaultPrettyPrinter().writeValue(out, products);
        assertThat(out.length()).isPositive();
    }

    /** Every saleable plan of every individual product quotes at its youngest, a middle and its oldest entry age. */
    @Test
    void everyIndividualProductQuotesAtItsYoungestMiddleAndOldestEntryAge() throws Exception {
        List<Map<String, Object>> plans = jdbc.queryForList("select p.name product, t.name tier from ins_cover_tier t"
                + " join ins_product p on p.id = t.product_id where t.active = true order by p.name, t.display_order");
        List<String> products = plans.stream().map(p -> (String) p.get("product")).distinct().toList();
        assertThat(products).contains("Term Life", "Whole of Life", "Family Funeral", "Care Cash", "Individual Credit",
                "Tap Cover", "Endowment");
        List<String> quoted = new ArrayList<>();
        for (Map<String, Object> plan : plans) {
            String product = (String) plan.get("product");
            String tier = (String) plan.get("tier");
            int[] ages = entryAges(product, tier);
            for (int age : new int[] {ages[0], (ages[0] + ages[1]) / 2, ages[1]}) {
                List<Integer> terms = jdbc.queryForList("select term_years from prod_term_factor where product = ? and"
                        + " (max_end_age is null or ? + term_years <= max_end_age) order by term_years", Integer.class,
                        product, age);
                String term = terms.isEmpty() ? "" : ",\"termYears\":" + terms.get(terms.size() - 1);
                String body = "{\"product\":\"" + product + "\",\"tier\":\"" + tier + "\",\"dateOfBirth\":\""
                        + LocalDate.now().minusYears(age).minusDays(30) + "\"" + term + "," + inputs(product) + "}";
                MvcResult result = mockMvc.perform(json(post("/portfolio/calculation-test"), "actuary", body)).andReturn();
                assertThat(result.getResponse().getStatus()).as(product + " " + tier + " age " + age + ": "
                        + result.getResponse().getContentAsString()).isEqualTo(200);
                BigDecimal premium = new BigDecimal(JsonPath.read(result.getResponse().getContentAsString(),
                        "$.result.premium").toString());
                assertThat(premium.signum()).as(product + " " + tier + " age " + age).isPositive();
                quoted.add(product + "/" + tier + "/" + age);
            }
            // One day too old is refused, never priced from a nearby band.
            String tooOld = "{\"product\":\"" + product + "\",\"tier\":\"" + tier + "\",\"dateOfBirth\":\""
                    + LocalDate.now().minusYears(ages[1] + 1) + "\"," + inputs(product) + "}";
            mockMvc.perform(json(post("/portfolio/calculation-test"), "actuary", tooOld))
                    .andExpect(status().is4xxClientError());
        }
        assertThat(quoted).hasSizeGreaterThanOrEqualTo(plans.size() * 3);
    }

    /** Every group benefit quotes on its rating basis at ages 16, 43 and 70 (the census ages that can be rated). */
    @Test
    void everyGroupBenefitQuotesAtTheYoungestMiddleAndOldestCensusAge() throws Exception {
        String[][] benefits = {{"GLA", "SUM_ASSURED"}, {"GLA", "SALARY"}, {"GLA", "PER_MEMBER"},
                {"LUMP_SUM_DISABILITY", "SUM_ASSURED"}, {"CRITICAL_ILLNESS", "SUM_ASSURED"}, {"FAMILY", "PER_MEMBER"},
                {"INCOME_PROTECTION", "SALARY"}, {"CREDIT", "LOAN_BALANCE"}};
        LocalDate today = LocalDate.now();
        String census = "memberKey,dateOfBirth,category,salary,loanBalance\\nY1," + today.minusYears(16).minusDays(30)
                + ",STAFF,120000,50000\\nM1," + today.minusYears(43).minusDays(30) + ",STAFF,240000,150000\\nO1,"
                + today.minusYears(70).minusDays(30) + ",STAFF,300000,90000";
        for (String[] b : benefits) {
            mockMvc.perform(json(post("/group-life/quotes"), "admin", "{\"sponsorName\":\"Completeness " + b[0] + " "
                            + b[1] + " " + System.nanoTime() + "\",\"sector\":\"Retail\",\"lives\":3,\"salaryRoll\":660000,"
                            + "\"benefits\":[\"" + b[0] + "\"],\"ratingBasis\":\"" + b[1] + "\",\"freeCoverLimit\":500000,"
                            + "\"categories\":[{\"code\":\"STAFF\",\"name\":\"Staff\",\"benefitBasis\":\"SALARY_MULTIPLE\","
                            + "\"salaryMultiple\":2}],\"census\":\"" + census + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.pricingStatus").value("RATED"))
                    .andExpect(jsonPath("$.annualPremium").value(org.hamcrest.Matchers.greaterThan(0.0)));
        }
    }

    /** Every seeded release passes its checklist: rules, rates, wording, accounting, commission and golden cases. */
    @Test
    void everySeededProductReleasePassesItsChecklist() throws Exception {
        List<String> refs = jdbc.queryForList("select record_ref from ins_product_config where status = 'Active' and"
                + " record_ref like 'CFG-%' and record_ref not like 'CFG-0%'", String.class);
        assertThat(refs).hasSizeGreaterThanOrEqualTo(24).contains("CFG-TL-BRZ", "CFG-FUN-GLD", "CFG-CC-PLT", "CFG-END-STD");
        for (String ref : refs) {
            String checklist = mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist")
                    .with(signedIn("admin", "password"))).andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString();
            assertThat((Boolean) JsonPath.read(checklist, "$.passed")).as(ref + ": " + checklist).isTrue();
        }
        // PACK-TERM: Term Life offers both survival benefits, as alternatives, so the rule checker accepts it.
        mockMvc.perform(get("/portfolio/product-configs/CFG-TL-BRZ/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'rules')].ok").value(hasItem(true)));
    }

    // ── PACK-TERM ────────────────────────────────────────────────────────────────────────────────

    @Test
    void termLifeElectsCashbackOrReturnOfPremiumAndOnlyTheElectedBenefitIsPaid() throws Exception {
        String customer = customer(36);
        String quote = "{\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\","
                + inputs("Term Life");
        // Priced with the plan: 12% (cashback) or 25% (return of premium) of the plan premium of 230.
        mockMvc.perform(json(post("/portfolio/quote"), "admin", quote + ",\"options\":[\"CASHBACK\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.planPremium").value(230.0))
                .andExpect(jsonPath("$.options[0].monthlyPremium").value(27.6))
                .andExpect(jsonPath("$.premium").value(257.6));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", quote + ",\"options\":[\"RETURN_OF_PREMIUM\"]}"))
                .andExpect(jsonPath("$.premium").value(287.5));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", quote + ",\"options\":[\"CASHBACK\",\"RETURN_OF_PREMIUM\"]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("alternatives")));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", quote + ",\"options\":[\"ADDITIONAL_LIFE\"]}"))
                .andExpect(status().isUnprocessableEntity());

        // A stored quote keeps the options on its inputs and trace; its replay reproduces the premium.
        String stored = mockMvc.perform(json(post("/portfolio/quotes"), "admin", quote + ",\"options\":[\"CASHBACK\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(257.6))
                .andExpect(jsonPath("$.trace.options[0].code").value("CASHBACK"))
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(get("/portfolio/quotes/" + JsonPath.read(stored, "$.ref") + "/replay").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reproduced").value(true));

        String cashback = policy(customer, "Term Life", "Bronze", ",\"options\":[\"CASHBACK\"]");
        String rop = policy(customer(40), "Term Life", "Bronze", ",\"options\":[\"RETURN_OF_PREMIUM\"]");
        String neither = policy(customer(41), "Term Life", "Bronze", "");
        mockMvc.perform(get("/servicing/policies/" + cashback + "/options").with(signedIn("support", "password")))
                .andExpect(jsonPath("$[0].code").value("CASHBACK"))
                .andExpect(jsonPath("$[0].monthlyPremium").value(27.6));
        // The schedule shows only the elected benefit; the cashback is 10 plan premiums (the option premium excluded).
        mockMvc.perform(get("/servicing/policies/" + cashback).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.schedule[*].benefitType").value(hasItem("CASHBACK")))
                .andExpect(jsonPath("$.schedule[*].benefitType").value(not(hasItem("RETURN_OF_PREMIUM"))))
                .andExpect(jsonPath("$.schedule[0].amount").value(2300.0));
        mockMvc.perform(get("/servicing/policies/" + rop).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.schedule[*].benefitType").value(hasItem("RETURN_OF_PREMIUM")))
                .andExpect(jsonPath("$.schedule[*].benefitType").value(not(hasItem("CASHBACK"))));
        mockMvc.perform(get("/servicing/policies/" + neither).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.schedule").isEmpty());
        // After 37 months only the policy that elected the cashback has one raised by the benefit run.
        for (String ref : List.of(cashback, rop, neither)) {
            jdbc.update("update ins_policy set cover_start_date = ?, next_premium_due = ?, grace_period_end = ? where"
                    + " record_ref = ?", LocalDate.now().minusMonths(37), LocalDate.now().plusDays(1),
                    LocalDate.now().plusDays(31), ref);
        }
        mockMvc.perform(post("/servicing/benefit-events/run").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        assertThat(benefits(cashback, "CASHBACK")).isEqualTo(1);
        assertThat(benefits(rop, "CASHBACK")).isZero();
        assertThat(benefits(neither, "CASHBACK")).isZero();
    }

    // ── PACK-FUN ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void funeralPlansStayWithinTheMaximumAndAccidentsPayDoubleFromDayOneWithAdditionalLifeCover() throws Exception {
        // Gold covers adults for the 50,000 funeral maximum (RT-00003 v2), never 100,000.
        String customer = customer(40);
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Family Funeral\",\"tier\":\"Gold\"," + inputs("Family Funeral") + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cover").value(50000))
                .andExpect(jsonPath("$.rateTableVersion").value("RT-00003-v2"))
                .andExpect(jsonPath("$.lives[0].coverAmount").value(50000.0));
        assertThat(jdbc.queryForObject("select max(i.cover_amount) from ins_rate_table_item i join ins_rate_table_version v"
                + " on v.id = i.version_id join ins_rate_table r on r.id = v.rate_table_id where r.record_ref in"
                + " ('RT-00001', 'RT-00002', 'RT-00003') and v.status = 'PUBLISHED'", BigDecimal.class))
                .isLessThanOrEqualTo(new BigDecimal("50000"));
        // Additional life cover up to 250,000, rated per 1,000 by age (40-44: 1.05).
        String silver = "{\"customerRef\":\"" + customer + "\",\"product\":\"Family Funeral\",\"tier\":\"Silver\","
                + inputs("Family Funeral");
        mockMvc.perform(json(post("/portfolio/quote"), "admin", silver
                        + ",\"options\":[{\"code\":\"ADDITIONAL_LIFE\",\"coverAmount\":100000}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.options[0].monthlyPremium").value(105.0))
                .andExpect(jsonPath("$.premium").value(64.75 + 105.0));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", silver
                        + ",\"options\":[{\"code\":\"ADDITIONAL_LIFE\",\"coverAmount\":260000}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("250,000")));

        // Cover starts today: an accident is covered at once and pays double; an illness waits.
        String policy = policy(customer, "Family Funeral", "Silver",
                ",\"options\":[{\"code\":\"ADDITIONAL_LIFE\",\"coverAmount\":100000}]");
        String accident = claim(policy, "Accidental death");
        String illness = claim(policy, "Funeral benefit");
        Map<String, Object> a = jdbc.queryForMap("select amount, check_waiting_period w, check_policy_active p from ins_claim"
                + " where record_ref = ?", accident);
        Map<String, Object> n = jdbc.queryForMap("select amount, check_waiting_period w from ins_claim where record_ref = ?",
                illness);
        // 2 x 50,000 funeral cover (accident uplift) + 100,000 additional life cover.
        assertThat(new BigDecimal(a.get("amount").toString())).isEqualByComparingTo("200000");
        assertThat(a.get("w")).isEqualTo("Pass").isEqualTo(a.get("p"));
        assertThat(new BigDecimal(n.get("amount").toString())).isEqualByComparingTo("150000");
        assertThat(n.get("w")).isEqualTo("Fail");
        mockMvc.perform(get("/portfolio/claims/" + accident + "/financials").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.calculation.sumAssuredBasis").value(containsString("accident uplift")));
        mockMvc.perform(get("/public/product-options").param("product", "Family Funeral"))
                .andExpect(jsonPath("$.claimFeatures[0].maxCoverPerLife").value(50000.0))
                .andExpect(jsonPath("$.options[0].maxCover").value(250000.0));
    }

    // ── CC-CASH ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void careCashCashbackFollowsItsRuleSetElectionPremiumBasisAndLapseTreatment() throws Exception {
        mockMvc.perform(get("/care-cash/rules").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].rules.cashbackPremiumMultiple").value(3))
                .andExpect(jsonPath("$[0].rules.cashbackIntervalMonths").value(36))
                .andExpect(jsonPath("$[0].rules.cashbackElection").value("OPTIONAL"))
                .andExpect(jsonPath("$[0].rules.cashbackLapseTreatment").value("PAUSE"))
                .andExpect(jsonPath("$[0].rules.cashbackAfterClaims").value("PAYABLE"));
        String elected = policy(customer(34), "Care Cash", "Bronze", ",\"options\":[\"CASHBACK\"]");
        String notElected = policy(customer(35), "Care Cash", "Bronze", "");
        String lapsed = policy(customer(36), "Care Cash", "Bronze", ",\"options\":[\"CASHBACK\"]");
        mockMvc.perform(get("/servicing/policies/" + elected + "/options").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].monthlyPremium").value(11.6));
        for (String ref : List.of(elected, notElected, lapsed)) {
            jdbc.update("update ins_policy set cover_start_date = ?, next_premium_due = ?, grace_period_end = ? where"
                    + " record_ref = ?", LocalDate.now().minusMonths(37), LocalDate.now().plusDays(1),
                    LocalDate.now().plusDays(31), ref);
        }
        // The lapsed one was without cover for 60 days between a lapse and its reinstatement: those days do not count.
        jdbc.update("update pol_cover_episode set started_on = ?, ended_on = ? where policy_ref = ?",
                LocalDate.now().minusMonths(37), LocalDate.now().minusMonths(20), lapsed);
        jdbc.update("insert into pol_cover_episode (policy_ref, cover_status, contract_status, started_on, reason, recorded_at)"
                + " values (?, 'IN_COVER', 'Active', ?, 'Reinstated', current_timestamp)", lapsed,
                LocalDate.now().minusMonths(20).plusDays(61));
        mockMvc.perform(post("/servicing/benefit-events/run").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        // Elected: 3 x the plan premium 145 (the 11.60 option premium excluded), payable despite claims.
        assertThat(jdbc.queryForObject("select amount from pol_benefit_event where policy_ref = ? and benefit_type ="
                + " 'CASHBACK'", BigDecimal.class, elected)).isEqualByComparingTo("435.00");
        assertThat(benefits(notElected, "CASHBACK")).isZero();
        assertThat(benefits(lapsed, "CASHBACK")).isZero();
        mockMvc.perform(get("/servicing/policies/" + lapsed).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.schedule[0].benefitType").value("CASHBACK"))
                .andExpect(jsonPath("$.schedule[0].basis").value(containsString("day(s) without cover do not count")));
    }

    // ── RFP-ENDOW / RFP-INVEST ───────────────────────────────────────────────────────────────────

    @Test
    void anEndowmentSavesThroughItsAccountAndPaysTheGreaterOfSumAssuredAndSavings() throws Exception {
        String customer = customer(35);
        // The term is a rating factor: 297.50 (20-year basis, age 35-39) x 1.42 for 15 years.
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Endowment\",\"tier\":\"Standard\",\"termYears\":15," + inputs("Endowment") + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.termYears").value(15))
                .andExpect(jsonPath("$.premium").value(422.45));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer(58)
                        + "\",\"product\":\"Endowment\",\"tier\":\"Standard\",\"termYears\":20," + inputs("Endowment") + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("past the latest age of 75")));
        String policy = policy(customer, "Endowment", "Standard", ",\"termYears\":15");
        assertThat(jdbc.queryForObject("select term_years from ins_policy where record_ref = ?", Integer.class, policy))
                .isEqualTo(15);
        // In force 26 months: the first premium is allocated (92%) and declared interest credited month by month.
        jdbc.update("update ins_policy set cover_start_date = ?, next_premium_due = ?, grace_period_end = ? where"
                + " record_ref = ?", LocalDate.now().minusMonths(26), LocalDate.now().plusDays(1), LocalDate.now().plusDays(31),
                policy);
        jdbc.update("update premium_payment set period_start = ?, period_end = ? where policy_ref = ?",
                LocalDate.now().minusMonths(26), LocalDate.now().minusMonths(25), policy);
        mockMvc.perform(post("/servicing/savings/run").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/servicing/savings/run").with(signedIn("support", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.opened").value(1))
                .andExpect(jsonPath("$.contributions").value(1));
        mockMvc.perform(post("/servicing/savings/run").with(signedIn("support", "password")))
                .andExpect(jsonPath("$.contributions").value(0))
                .andExpect(jsonPath("$.interestCredits").value(0));
        String account = mockMvc.perform(get("/servicing/savings/accounts/" + policy).with(signedIn("support", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.contributions").value(388.65))
                .andExpect(jsonPath("$.transactions[0].type").value("CONTRIBUTION"))
                .andExpect(jsonPath("$.transactions[*].type").value(hasItem("INTEREST")))
                .andReturn().getResponse().getContentAsString();
        BigDecimal balance = new BigDecimal(JsonPath.read(account, "$.balance").toString());
        assertThat(balance).isGreaterThan(new BigDecimal("388.65"));
        mockMvc.perform(get("/servicing/savings/accounts/" + policy + "/statement").with(signedIn("support", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openingBalance").value(0.0))
                .andExpect(jsonPath("$.closingBalance").value(balance.doubleValue()));

        // A partial withdrawal: within 50% of the account, requested by one person and approved and paid by another.
        // (The demo minimum balance of 1,000 would stop any withdrawal from this one-premium account; lowered here.)
        mockMvc.perform(json(post("/servicing/savings/accounts/" + policy + "/withdrawals"), "support",
                        "{\"amount\":100,\"reason\":\"School fees\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("keep at least")));
        jdbc.update("update sav_product_rule set min_balance = 100 where product = 'Endowment'");
        mockMvc.perform(json(post("/servicing/savings/accounts/" + policy + "/withdrawals"), "support",
                        "{\"amount\":" + balance + ",\"reason\":\"School fees\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("50%")));
        String txn = JsonPath.read(mockMvc.perform(json(post("/servicing/savings/accounts/" + policy + "/withdrawals"),
                        "admin", "{\"amount\":100,\"reason\":\"School fees\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/savings/withdrawals/" + txn + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"ok\",\"paymentReference\":\"EFT-1\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/savings/withdrawals/" + txn + "/decision"), "assessor",
                        "{\"approve\":true,\"note\":\"Signed request on file\",\"paymentReference\":\"EFT-SAV-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.balanceAfter").value(balance.subtract(new BigDecimal("100")).doubleValue()));
        assertThat(jdbc.queryForObject("select count(*) from int_outbox_event where event_type = 'ContractualBenefitPaid'"
                + " and aggregate_ref = ?", Long.class, txn)).isEqualTo(1);

        // Declared rates: proposed by one person, approved by another.
        String declared = mockMvc.perform(json(post("/servicing/savings/declarations"), "actuary",
                        "{\"product\":\"Endowment\",\"rateType\":\"BONUS\",\"periodFrom\":\"2026-01-01\",\"periodTo\":"
                                + "\"2026-12-31\",\"annualRatePercent\":2.75,\"reason\":\"Board bonus declaration 2026\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(declared, "$.id")).longValue();
        mockMvc.perform(json(post("/servicing/savings/declarations/" + id + "/decision"), "actuary",
                        "{\"approve\":true,\"note\":\"own\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/savings/declarations/" + id + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Approved by the board\"}"))
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // Surrender: 95% of the account (5% charge); a death claim pays the sum assured (more than the account).
        BigDecimal now = new BigDecimal(JsonPath.read(mockMvc.perform(get("/servicing/savings/accounts/" + policy)
                .with(signedIn("support", "password"))).andReturn().getResponse().getContentAsString(), "$.balance").toString());
        mockMvc.perform(get("/servicing/policies/" + policy + "/surrender-quote").with(signedIn("support", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value(now.multiply(new BigDecimal("0.95")).setScale(2,
                        java.math.RoundingMode.HALF_UP).doubleValue()));
        // At the end of the 15-year term the maturity is the sum assured (above the account), and paying it closes it.
        jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?", LocalDate.now().minusYears(15)
                .minusDays(1), policy);
        mockMvc.perform(post("/servicing/benefit-events/run").with(signedIn("admin", "password"))).andExpect(status().isOk());
        String maturity = jdbc.queryForObject("select record_ref from pol_benefit_event where policy_ref = ? and"
                + " benefit_type = 'MATURITY'", String.class, policy);
        assertThat(jdbc.queryForObject("select amount from pol_benefit_event where record_ref = ?", BigDecimal.class,
                maturity)).isEqualByComparingTo("100000");
        mockMvc.perform(json(post("/servicing/benefit-events/" + maturity + "/decision"), "assessor",
                "{\"approve\":true,\"note\":\"Matured\"}")).andExpect(status().isOk());
        mockMvc.perform(json(post("/servicing/benefit-events/" + maturity + "/payment"), "assessor",
                "{\"paymentReference\":\"EFT-MAT-1\"}")).andExpect(status().isOk());
        mockMvc.perform(get("/servicing/savings/accounts/" + policy).with(signedIn("support", "password")))
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.balance").value(0.0))
                .andExpect(jsonPath("$.transactions[*].type").value(hasItem("MATURITY_PAYOUT")));
    }

    @Test
    void productOptionsAreMaintainedOnlyWithTheBenefitRulePermission() throws Exception {
        mockMvc.perform(json(put("/servicing/product-options"), "support",
                        "{\"product\":\"Term Life\",\"code\":\"CASHBACK\",\"loadingPercent\":10}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(put("/servicing/product-options"), "admin",
                        "{\"product\":\"Family Funeral\",\"code\":\"ADDITIONAL_LIFE\",\"maxCover\":300000}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(put("/servicing/product-options"), "admin",
                        "{\"product\":\"Care Cash\",\"code\":\"CASHBACK\",\"loadingPercent\":9}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loadingPercent").value(9.0));
        mockMvc.perform(json(put("/servicing/product-options"), "admin",
                        "{\"product\":\"Care Cash\",\"code\":\"CASHBACK\",\"loadingPercent\":8}"))
                .andExpect(status().isOk());
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    /** {youngest, oldest} entry age of the plan's main insured: its life rule when rated, else the underwriting rule. */
    private int[] entryAges(String product, String tier) {
        List<Map<String, Object>> rule = jdbc.queryForList("select r.min_age mn, r.max_age mx from ins_life_assured_rule r"
                + " join ins_cover_tier t on t.id = r.tier_id join ins_product p on p.id = t.product_id join relationship_type"
                + " rt on rt.id = r.relationship_type_id where p.name = ? and t.name = ? and rt.is_self_relationship = true",
                product, tier);
        boolean rated = jdbc.queryForObject("select count(*) from ins_rate_table r join ins_cover_tier t on t.id = r.tier_id"
                + " join ins_product p on p.id = t.product_id where p.name = ? and t.name = ? and r.active = true",
                Integer.class, product, tier) > 0;
        if (rated && !rule.isEmpty()) {
            return new int[] {((Number) rule.get(0).get("mn")).intValue(), ((Number) rule.get(0).get("mx")).intValue()};
        }
        Map<String, Object> uw = jdbc.queryForList("select min_entry_age mn, max_entry_age mx from uw_rule_set where"
                + " product = ? or product is null order by product", product).get(0);
        return new int[] {((Number) uw.get("mn")).intValue(), ((Number) uw.get("mx")).intValue()};
    }

    /**
     * NS-SH03-001 (ws4): a price names its effective date, currency and product version; read from what is in force, as
     * the quote screens do.
     */
    private String inputs(String product) throws Exception {
        return pricingInputs.computeIfAbsent(product, p -> {
            try {
                return PricingInputs.fields(mockMvc, p);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    private String customer(int age) throws Exception {
        people++;
        String name = "Gap Customer " + people + " " + System.nanoTime() % 100000;
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                        + "\",\"email\":\"gap" + people + "x" + System.nanoTime() % 100000 + "@example.com\",\"phone\":\"+267 71 77"
                        + String.format("%04d", people) + "\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(age).minusDays(40)
                        + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    /** An active policy issued for the customer with the extra fields, its first premium paid today. */
    private String policy(String customer, String product, String tier, String extra) throws Exception {
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"" + extra + "}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        return policy;
    }

    private String claim(String policy, String type) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/claims"), "assessor", "{\"policy\":\"" + policy
                                + "\",\"claimantName\":\"Next Of Kin\",\"claimantMobile\":\"+267 72 000 001\","
                                + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now() + "\","
                                + "\"description\":\"" + type + " of the main insured.\",\"type\":\"" + type + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    private long benefits(String policy, String type) {
        return jdbc.queryForObject("select count(*) from pol_benefit_event where policy_ref = ? and benefit_type = ?",
                Long.class, policy, type);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
