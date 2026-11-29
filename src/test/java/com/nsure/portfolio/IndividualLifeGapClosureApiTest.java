package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Individual life gap closure (IL02-IL05): per-life underwriting decisions with conditions, product authority and
 * overrides, underwriting terms on the schedule, rated riders and sum assured changes, cover episodes, service case
 * status and corrective reversals, insured lives as parties, dependant eligibility rules, and the lender interface.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-il-gaps;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class IndividualLifeGapClosureApiTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EntityManager em;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    PolicyWorkflow policies;
    @Autowired
    com.nsure.integration.OutboxDispatcher dispatcher;

    // ── NS-IL02-003 / NS-IL02-005 ─────────────────────────────────────────────────────────────────

    @Test
    void decisionsArePerLifeAndBenefitAndUnmetConditionsBlockIssueAndTermsReachTheSchedule() throws Exception {
        String customer = customer("Kabo Lines", 36);
        String app = application(customer, "Family Funeral", "YES", lives("Neo Lines", 34, "Lesedi Lines", 6));
        String detail = mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("underwriter", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.status").value("REFERRED"))
                .andExpect(jsonPath("$.benefits[0].code").value("BASE"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(detail, "$.underwritingCase.ref");
        assertThat((List<String>) JsonPath.read(detail, "$.benefits[*].code")).contains("BASE", "ADB", "REPAT");
        Integer main = ((List<Integer>) JsonPath.read(detail, "$.lives[?(@.relationship == 'Main Insured')].id")).get(0);
        Integer spouse = ((List<Integer>) JsonPath.read(detail, "$.lives[?(@.relationship == 'Spouse')].id")).get(0);
        Integer child = ((List<Integer>) JsonPath.read(detail, "$.lives[?(@.relationship == 'Child')].id")).get(0);
        String decision = "/underwriting/cases/" + ref + "/decision";

        // A line must name a life on this application and a benefit the product has.
        mockMvc.perform(json(post(decision), "underwriter", "{\"decision\":\"ACCEPT_WITH_TERMS\",\"reason\":\"Smoker"
                        + " loading on the main life\",\"lines\":[{\"lifeId\":999999,\"decision\":\"ACCEPT_WITH_TERMS\","
                        + "\"loadingPercent\":25}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("is not on " + app)));
        mockMvc.perform(json(post(decision), "underwriter", "{\"decision\":\"ACCEPT_WITH_TERMS\",\"reason\":\"Smoker"
                        + " loading on the main life\",\"lines\":[{\"lifeId\":" + main + ",\"benefit\":\"NOPE\","
                        + "\"decision\":\"ACCEPT_WITH_TERMS\",\"exclusion\":\"x\"}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("is not a benefit of Family Funeral")));
        // The main life's own cover cannot be declined inside an acceptance.
        mockMvc.perform(json(post(decision), "underwriter", "{\"decision\":\"ACCEPT_WITH_TERMS\",\"reason\":\"Decline"
                        + " the main life\",\"lines\":[{\"lifeId\":" + main + ",\"decision\":\"DECLINE\"}]}"))
                .andExpect(status().isUnprocessableEntity());

        String decided = mockMvc.perform(json(post(decision), "underwriter", "{\"decision\":\"ACCEPT_WITH_TERMS\","
                        + "\"reason\":\"Smoker loading on the main life; spouse motor sport\",\"lines\":["
                        + "{\"lifeId\":" + main + ",\"benefit\":\"BASE\",\"decision\":\"ACCEPT_WITH_TERMS\",\"loadingPercent\":20},"
                        + "{\"lifeId\":" + spouse + ",\"benefit\":\"ADB\",\"decision\":\"ACCEPT_WITH_TERMS\","
                        + "\"exclusion\":\"Motor racing\"},"
                        + "{\"lifeId\":" + child + ",\"benefit\":\"BASE\",\"decision\":\"ACCEPT_STANDARD\"}],"
                        + "\"conditions\":[\"Signed exclusion endorsement returned by the applicant\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.status").value("OFFERED"))
                .andExpect(jsonPath("$.decisionLines.length()").value(3))
                .andExpect(jsonPath("$.unmetConditions.length()").value(1))
                .andExpect(jsonPath("$.conditions[0].status").value("OPEN"))
                .andReturn().getResponse().getContentAsString();
        BigDecimal applied = new BigDecimal(JsonPath.read(decided, "$.underwritingCase.appliedPremium").toString());
        BigDecimal offer = new BigDecimal(JsonPath.read(decided, "$.underwritingCase.offerPremium").toString());
        // The loading is on the main life's own premium only, not the whole family's.
        assertThat(offer).isGreaterThan(applied);
        assertThat(offer).isLessThan(applied.multiply(new BigDecimal("1.20")));

        mockMvc.perform(json(post("/underwriting/cases/" + ref + "/offer"), "admin",
                        "{\"accept\":true,\"note\":\"Signed offer received\"}"))
                .andExpect(status().isOk());
        String issue = "{\"applicationRef\":\"" + app + "\",\"customerRef\":\"" + customer
                + "\",\"product\":\"Family Funeral\",\"tier\":\"Bronze\"}";
        // NS-IL02-003: the unmet condition is named and blocks issue.
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("Signed exclusion endorsement")));
        Integer condition = JsonPath.read(decided, "$.conditions[0].id");
        mockMvc.perform(json(post("/underwriting/cases/" + ref + "/conditions/" + condition + "/resolve"), "admin",
                        "{\"status\":\"MET\",\"note\":\"Signed endorsement scanned to the file\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unmetConditions.length()").value(0));
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", issue))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.id");
        assertThat(jdbc.queryForObject("select uw_terms from ins_policy where record_ref = ?", String.class, policy))
                .contains("Neo Lines").contains("Motor racing").contains("loading 20%");

        // NS-IL02-005: the per-life loading and exclusion are printed on the schedule and endorsed on the wording.
        byte[] pdf = mockMvc.perform(get("/portfolio/policies/" + policy + "/documents/schedule/preview")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String text = new PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
            assertThat(text).contains("Special terms agreed at underwriting", "Premium loading of 20%",
                    "Exclusion: Motor racing", "Underwriting endorsement");
        }
    }

    // ── NS-IL02-004 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void authorityIsByProductAndAnOverrideNeedsASeniorApproverAndKeepsTheReason() throws Exception {
        String customer = customer("Thato Override", 40);
        String app = application(customer, "Family Funeral", "YES", "");
        String ref = JsonPath.read(mockMvc.perform(get("/underwriting/applications/" + app)
                        .with(signedIn("underwriter", "password")))
                .andReturn().getResponse().getContentAsString(), "$.underwritingCase.ref");
        String postpone = "{\"decision\":\"POSTPONE\",\"postponeUntil\":\"" + LocalDate.now().plusMonths(3)
                + "\",\"reason\":\"Await the result of the cardiac investigation.\"";
        // The junior role may postpone in general, but not on Family Funeral (its product row).
        mockMvc.perform(json(post("/underwriting/cases/" + ref + "/decision"), "underwriter2", postpone + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("for Family Funeral")));
        mockMvc.perform(json(post("/underwriting/cases/" + ref + "/override-request"), "underwriter2", postpone
                        + ",\"overrideReason\":\"Clear clinical case for postponement; senior is away today.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overrides[0].status").value("PENDING"))
                .andExpect(jsonPath("$.overrides[0].authorityGap").value(containsString("Family Funeral")));
        Integer id = ((List<Integer>) JsonPath.read(mockMvc.perform(get("/underwriting/overrides").param("status", "PENDING")
                        .with(signedIn("underwriter", "password")))
                .andReturn().getResponse().getContentAsString(), "$[?(@.caseRef == '" + ref + "')].id")).get(0);
        mockMvc.perform(json(post("/underwriting/overrides/" + id + "/decision"), "underwriter2",
                        "{\"approve\":true,\"note\":\"Approving my own\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/underwriting/overrides/" + id + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Agreed: postpone pending the cardiology report\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.status").value("POSTPONED"))
                .andExpect(jsonPath("$.underwritingCase.decidedBy").value("underwriter2"))
                .andExpect(jsonPath("$.overrides[0].status").value("APPROVED"))
                .andExpect(jsonPath("$.overrides[0].decidedBy").value("underwriter"));
        assertThat(jdbc.queryForMap("select override_reason, override_approved_by from uw_decision where case_ref = ?"
                + " order by sequence_no desc limit 1", ref))
                .containsEntry("OVERRIDE_APPROVED_BY", "underwriter")
                .satisfies(row -> assertThat(String.valueOf(row.get("OVERRIDE_REASON"))).contains("senior is away"));

        // A product row is set (and listed) beside the role's general row.
        Long junior = jdbc.queryForObject("select id from app_role where name = 'Junior Underwriter'", Long.class);
        mockMvc.perform(json(put("/underwriting/authorities/" + junior), "admin",
                        "{\"product\":\"Term Life\",\"maxSumAssured\":\"100000\",\"decisionTypes\":[\"ACCEPT_STANDARD\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.role == 'Junior Underwriter')].maxSumAssured").value(250000.0))
                .andExpect(jsonPath("$[?(@.role == 'Junior Underwriter')].productLimits[*].product",
                        org.hamcrest.Matchers.hasItems("Family Funeral", "Term Life")));
        mockMvc.perform(json(put("/underwriting/authorities/" + junior), "admin", "{\"product\":\"Term Life\"}"))
                .andExpect(status().isOk());
    }

    // ── NS-IL03-002 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void ridersAreProductDefinedRatedAndRemovableAndSumAssuredIsReRated() throws Exception {
        String policy = activePolicy("Lorato Rider", "Term Life", "Bronze", "");
        String base = "/servicing/policies/" + policy;
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin", "{\"type\":\"RIDER\",\"riderCode\":\"XYZ\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("does not offer a XYZ rider")));
        // Critical illness: 100,000 / 1,000 x 0.90 a month for a main life aged 36; any premium typed in is ignored.
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin",
                        "{\"type\":\"RIDER\",\"riderCode\":\"CI\",\"coverAmount\":\"100000\",\"monthlyPremium\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.route").value("UNDERWRITING"))
                .andExpect(jsonPath("$.newPremium").value(320.0))
                .andExpect(jsonPath("$.after").value(containsString("x 0.9 a month (age 36")));
        mockMvc.perform(json(post(base + "/endorsements"), "admin",
                        "{\"type\":\"RIDER\",\"riderCode\":\"CI\",\"coverAmount\":\"2000000\",\"reason\":\"Too much cover\"}"))
                .andExpect(status().isUnprocessableEntity());
        String rider = JsonPath.read(mockMvc.perform(json(post(base + "/endorsements"), "admin",
                        "{\"type\":\"RIDER\",\"riderCode\":\"CI\",\"coverAmount\":\"100000\",\"reason\":\"Customer asked for CI\"}"))
                .andExpect(jsonPath("$.status").value("REFERRED_UNDERWRITING"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/endorsements/" + rider + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Non-smoker, no history\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.premium").value(320.0))
                .andExpect(jsonPath("$.riders[0].riderCode").value("CI"))
                .andExpect(jsonPath("$.riders[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.riders[0].ratingBasis").value(containsString("1,000")))
                .andExpect(jsonPath("$.riderOptions[*].code", org.hamcrest.Matchers.hasItems("ADB", "CI")));

        // A sum assured change is a plan of the product, re-rated (with the riders kept), never pro rata.
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"amount\":\"123456\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("No Term Life plan gives a sum assured")));
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"amount\":\"500000\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newSumAssured").value(500000.0))
                .andExpect(jsonPath("$.newPremium").value(510.0))
                .andExpect(jsonPath("$.after").value(containsString("plus riders")));

        // Removing the rider takes its premium off; nothing typed in, no referral.
        mockMvc.perform(json(post(base + "/endorsements"), "admin",
                        "{\"type\":\"RIDER_REMOVAL\",\"riderCode\":\"CI\",\"reason\":\"Customer cancels the rider\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.newPremium").value(230.0));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.riders[0].status").value("REMOVED"))
                .andExpect(jsonPath("$.policy.premium").value(230.0));

        // Rated through the rate tables: a rated plan's lives are priced on the new plan's table.
        String rated = activePolicy("Kagiso Rated", "Family Funeral", "Bronze",
                ",\"lives\":[{\"relationship\":\"Spouse\",\"fullName\":\"Mpho Rated\",\"dateOfBirth\":\""
                        + LocalDate.now().minusYears(33) + "\"}]");
        mockMvc.perform(json(post("/servicing/policies/" + rated + "/endorsements/preview"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.after").value(containsString("rated on the Silver rate table")));
    }

    // ── NS-IL03-006 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void coverEpisodesFollowLapseAndReinstatementAndAnErroneousEndorsementIsReversedOnApproval() throws Exception {
        String policy = activePolicy("Boitumelo Episodes", "Term Life", "Bronze", "");
        String base = "/servicing/policies/" + policy;
        // Grace ran out unpaid: cover ends (the contract stays in force), then a late premium reinstates it.
        dates(policy, LocalDate.now().minusDays(70), LocalDate.now().minusDays(40), LocalDate.now().minusDays(10));
        policies.lapseOverdue();
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Active - No Cover"))
                .andExpect(jsonPath("$.coverEpisodes.length()").value(2))
                .andExpect(jsonPath("$.coverEpisodes[0].coverStatus").value("IN_COVER"))
                .andExpect(jsonPath("$.coverEpisodes[0].endedOn").value(LocalDate.now().minusDays(10).toString()))
                .andExpect(jsonPath("$.coverEpisodes[1].coverStatus").value("NO_COVER"))
                .andExpect(jsonPath("$.coverEpisodes[1].endedOn").isEmpty());
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        String view = mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.coverEpisodes.length()").value(3))
                .andExpect(jsonPath("$.coverEpisodes[2].coverStatus").value("IN_COVER"))
                .andExpect(jsonPath("$.coverEpisodes[2].startedOn").value(LocalDate.now().toString()))
                .andExpect(jsonPath("$.serviceCases.state").value("CLEAR"))
                .andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(view, "$.policy.serviceStatus")).isEqualTo("No open service work");

        // The service case position is its own status: a held endorsement shows there, not in the contract status.
        mockMvc.perform(json(post(base + "/endorsements"), "admin",
                        "{\"type\":\"SUM_ASSURED\",\"tier\":\"Silver\",\"reason\":\"More cover wanted\"}"))
                .andExpect(jsonPath("$.status").value("REFERRED_UNDERWRITING"));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.serviceCases.state").value("OPEN"))
                .andExpect(jsonPath("$.serviceCases.endorsementsHeld").value(1))
                .andExpect(jsonPath("$.policy.serviceStatus").value(containsString("awaiting a decision")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Active"));

        // A rider added and removed; the removal was a mistake: it is reversed by an approved correction, and the
        // premium adjustment it billed is billed back (net nothing).
        String payer = JsonPath.read(mockMvc.perform(json(post(base + "/endorsements"), "admin",
                        "{\"type\":\"PAYER\",\"payerName\":\"Wrong Payer\",\"payerRelationship\":\"Uncle\","
                                + "\"reason\":\"Keyed on the wrong policy\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        String correction = JsonPath.read(mockMvc.perform(json(post(base + "/corrections"), "admin",
                        "{\"endorsementRef\":\"" + payer + "\",\"reason\":\"Payer change keyed on the wrong policy\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/corrections/" + correction + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Self approval\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/servicing/corrections/" + correction + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Checked against the customer's letter\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.reconciliationNote").value(containsString("net")));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.payerName").doesNotExist())
                .andExpect(jsonPath("$.endorsements[?(@.ref == '" + payer + "')].status").value("REVERSED"))
                .andExpect(jsonPath("$.corrections[0].ref").value(correction));
        assertThat(jdbc.queryForObject("select count(*) from int_outbox_event where event_type = 'PolicyChanged' and"
                + " payload like ?", Long.class, "%" + correction + "%")).isEqualTo(1);
        // The same endorsement cannot be reversed twice.
        mockMvc.perform(json(post(base + "/corrections"), "admin",
                        "{\"endorsementRef\":\"" + payer + "\",\"reason\":\"Payer change keyed on the wrong policy\"}"))
                .andExpect(status().isConflict());

        // Financial reconciliation: a rider removal billed a credit; its reversal bills it back.
        String money = activePolicy("Naledi Reconcile", "Term Life", "Bronze", "");
        String mbase = "/servicing/policies/" + money;
        String add = JsonPath.read(mockMvc.perform(json(post(mbase + "/endorsements"), "admin",
                        "{\"type\":\"RIDER\",\"riderCode\":\"ADB\",\"coverAmount\":\"50000\",\"reason\":\"Add ADB\"}"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/endorsements/" + add + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Within appetite\"}")).andExpect(jsonPath("$.status").value("APPLIED"));
        String removal = JsonPath.read(mockMvc.perform(json(post(mbase + "/endorsements"), "admin",
                        "{\"type\":\"RIDER_REMOVAL\",\"riderCode\":\"ADB\",\"reason\":\"Removed in error\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        String fix = JsonPath.read(mockMvc.perform(json(post(mbase + "/corrections"), "admin",
                        "{\"endorsementRef\":\"" + removal + "\",\"reason\":\"The customer never asked to remove ADB\"}"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        String applied = mockMvc.perform(json(post("/servicing/corrections/" + fix + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Call recording checked\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        BigDecimal original = new BigDecimal(JsonPath.read(applied, "$.originalAdjustment").toString());
        BigDecimal reversal = new BigDecimal(JsonPath.read(applied, "$.reversalAdjustment").toString());
        assertThat(original.add(reversal).signum()).isZero();
        mockMvc.perform(get(mbase).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.riders[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.policy.premium").value(242.5));
    }

    // ── NS-IL04-001 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void insuredLivesArePartiesWithDatedRelationshipsAndExistingLivesAreBackfilled() throws Exception {
        String policy = activePolicy("Kitso Party", "Family Funeral", "Bronze",
                ",\"lives\":[{\"relationship\":\"Spouse\",\"fullName\":\"Onkemetse Party\",\"dateOfBirth\":\""
                        + LocalDate.now().minusYears(33) + "\"}]");
        dispatcher.dispatch();
        String view = mockMvc.perform(get("/servicing/policies/" + policy).with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        String holder = JsonPath.read(view, "$.policy.customerRef");
        assertThat((List<String>) JsonPath.read(view, "$.lives[?(@.mainInsured == true)].partyRef")).containsExactly(holder);
        String spouseParty = ((List<String>) JsonPath.read(view, "$.lives[?(@.relationship == 'Spouse')].partyRef")).get(0);
        assertThat(spouseParty).startsWith("CUS-").isNotEqualTo(holder);
        assertThat((List<String>) JsonPath.read(view, "$.lives[?(@.relationship == 'Spouse')].relationshipFrom"))
                .containsExactly(LocalDate.now().toString());
        mockMvc.perform(get("/portfolio/customers/" + spouseParty + "/relationships").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recorded[0].role").value("INSURED"))
                .andExpect(jsonPath("$.recorded[0].relatedRef").value(policy));

        // Removing the life ends the dated relationship.
        Integer spouse = ((List<Integer>) JsonPath.read(view, "$.lives[?(@.relationship == 'Spouse')].id")).get(0);
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin",
                        "{\"type\":\"REMOVE_LIFE\",\"lifeId\":" + spouse + ",\"reason\":\"Divorced\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"));
        mockMvc.perform(get("/servicing/policies/" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.lives[?(@.id == " + spouse + ")].relationshipTo").value(LocalDate.now().toString()));

        // Backfill (migration): a life held before parties existed is linked by the job, and the run is repeatable.
        jdbc.update("update ins_policy_life_cover set party_ref = null, relationship_ref = null where id = ?", spouse);
        mockMvc.perform(post("/servicing/lives/link-parties").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
        assertThat(jdbc.queryForObject("select party_ref from ins_policy_life_cover where id = ?", String.class, spouse))
                .isEqualTo(spouseParty);
        mockMvc.perform(post("/servicing/lives/link-parties").with(signedIn("support", "password")))
                .andExpect(status().isOk());
    }

    // ── NS-IL04-005 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void studentDisabilityStillbirthAndExtendedFamilyRulesApplyOnlyWhenApproved() throws Exception {
        // A rule applies only once someone else approves it.
        Integer proposed = JsonPath.read(mockMvc.perform(json(post("/servicing/eligibility-rules"), "admin",
                        "{\"product\":\"Tap Cover\",\"ruleType\":\"DISABILITY\",\"relationships\":\"Child\","
                                + "\"evidenceRequired\":\"Medical report\",\"description\":\"Disabled children stay covered\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/servicing/eligibility-rules/" + proposed + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Own approval\"}"))
                .andExpect(status().isForbidden());

        String policy = activePolicy("Masego Student", "Family Funeral", "Bronze",
                ",\"lives\":[{\"relationship\":\"Child\",\"fullName\":\"Tebogo Student\",\"dateOfBirth\":\""
                        + LocalDate.now().minusYears(15) + "\"}]");
        String base = "/servicing/policies/" + policy;
        jdbc.update("update ins_policy_life_cover set date_of_birth = ? where full_name = 'Tebogo Student'",
                LocalDate.now().minusYears(21).plusDays(20));
        mockMvc.perform(post("/servicing/life-reviews/run").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String reviews = mockMvc.perform(get("/servicing/life-reviews").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        Integer review = ((List<Integer>) JsonPath.read(reviews, "$[?(@.lifeName == 'Tebogo Student')].id")).get(0);
        assertThat(((List<String>) JsonPath.read(reviews, "$[?(@.lifeName == 'Tebogo Student')].note")).get(0))
                .contains("as a student to 25");
        String close = "/servicing/life-reviews/" + review + "/close";
        mockMvc.perform(json(post(close), "admin", "{\"outcome\":\"CONTINUE\",\"note\":\"Still at school\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post(close), "admin", "{\"outcome\":\"CONTINUE\",\"basis\":\"STUDENT\",\"note\":\"Enrolled\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("Proof of full-time enrolment")));
        mockMvc.perform(json(post(close), "admin", "{\"outcome\":\"CONTINUE\",\"basis\":\"STUDENT\",\"note\":\"Enrolled\","
                        + "\"evidence\":\"University of Botswana enrolment letter 2026\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONTINUED"));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.lives[?(@.fullName == 'Tebogo Student')].eligibilityBasis").value("STUDENT"))
                .andExpect(jsonPath("$.lives[?(@.fullName == 'Tebogo Student')].eligibleUntil")
                        .value(LocalDate.now().plusMonths(12).toString()))
                .andExpect(jsonPath("$.eligibilityRules[*].ruleType",
                        org.hamcrest.Matchers.hasItems("STUDENT", "DISABILITY", "STILLBIRTH", "EXTENDED_FAMILY")));

        // Additions: extended family only within the approved rule; a stillbirth only under its rule, checked by a
        // second person, at its share of the child cover and with no premium.
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin", "{\"type\":\"ADD_LIFE\",\"fullName\":"
                        + "\"Old Parent\",\"relationship\":\"Parents\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(90)
                        + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("up to age 85")));
        mockMvc.perform(json(post(base + "/endorsements/preview"), "admin", "{\"type\":\"ADD_LIFE\",\"fullName\":"
                        + "\"Baby Student\",\"relationship\":\"Child\",\"dateOfBirth\":\"" + LocalDate.now().minusDays(2)
                        + "\",\"stillbirth\":true,\"gestationWeeks\":20,\"evidence\":\"Stillbirth certificate SB-1\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("at least 26 weeks")));
        String still = JsonPath.read(mockMvc.perform(json(post(base + "/endorsements"), "admin", "{\"type\":\"ADD_LIFE\","
                        + "\"fullName\":\"Baby Student\",\"relationship\":\"Child\",\"dateOfBirth\":\""
                        + LocalDate.now().minusDays(2) + "\",\"stillbirth\":true,\"gestationWeeks\":30,"
                        + "\"evidence\":\"Stillbirth certificate SB-1\",\"reason\":\"Stillbirth notified\"}"))
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.newPremium").value(org.hamcrest.Matchers.notNullValue()))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/endorsements/" + still + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Certificate seen\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"));
        mockMvc.perform(get(base).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.lives[?(@.fullName == 'Baby Student')].eligibilityBasis").value("STILLBIRTH"))
                .andExpect(jsonPath("$.lives[?(@.fullName == 'Baby Student')].monthlyPremium").value(0.0));

        // Tap Cover supplies no extended-family rule, so no extended-family member is added to it.
        String tap = activePolicy("Kabelo Tap", "Tap Cover", "Silver", "");
        mockMvc.perform(json(post("/servicing/policies/" + tap + "/endorsements/preview"), "admin",
                        "{\"type\":\"ADD_LIFE\",\"fullName\":\"Tap Parent\",\"relationship\":\"Parents\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(60) + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("supplies no extended-family cover")));
    }

    // ── NS-IL05-004 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void theLenderApiAndPortalProcessBalanceAndSettlementFilesWithoutStaff() throws Exception {
        String[] loan = activeLoan("Goitse Lender", "LSH-IF01", 60000, 24);
        String today = LocalDate.now().toString();
        String balance = "{\"fileType\":\"BALANCE\",\"fileReference\":\"BAL-IF-1\",\"effectiveDate\":\"" + today
                + "\",\"recordCount\":1,\"controlTotal\":\"55000.00\",\"records\":[{\"lenderLoanId\":\"LSH-IF01\","
                + "\"effectiveDate\":\"" + today + "\",\"balance\":\"55000.00\"}]}";
        // No key, a wrong key: 401.
        mockMvc.perform(post("/lender-api/v1/files").contentType(MediaType.APPLICATION_JSON).content(balance))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "wrong").content(balance))
                .andExpect(status().isUnauthorized());
        // The file's controls are checked whole; nothing is applied when they fail.
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content(balance.replace("\"controlTotal\":\"55000.00\"", "\"controlTotal\":\"1.00\"")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(containsString("control total")));
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content(balance.replace("\"effectiveDate\":\"" + today + "\",\"recordCount\"",
                                "\"effectiveDate\":\"" + LocalDate.now().plusDays(3) + "\",\"recordCount\"")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.rejectionReason").value(containsString("in the future")));
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content(balance))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROCESSED"))
                .andExpect(jsonPath("$.applied").value(1))
                .andExpect(jsonPath("$.channel").value("API"));
        mockMvc.perform(get("/credit/loans/" + loan[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.balance").value(55000.0));
        // The same file again is a replay, not a second application; other content under the same reference is refused.
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content(balance))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content(balance.replace("55000.00", "54000.00")))
                .andExpect(status().isConflict());
        // A loan twice in one file is refused.
        mockMvc.perform(lenderApi(post("/lender-api/v1/files"), "lnd-0001-demo", "nsl_demo_LND0001_secret")
                        .content("{\"fileType\":\"BALANCE\",\"fileReference\":\"BAL-IF-2\",\"effectiveDate\":\"" + today
                                + "\",\"recordCount\":2,\"controlTotal\":\"2\",\"records\":[{\"lenderLoanId\":\"LSH-IF01\","
                                + "\"effectiveDate\":\"" + today + "\",\"balance\":\"1\"},{\"lenderLoanId\":\"LSH-IF01\","
                                + "\"effectiveDate\":\"" + today + "\",\"balance\":\"1\"}]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.rejectionReason").value(containsString("more than once")));

        // The lender portal sends the settlement file; the system closes the loan once, with one refund.
        String settlement = "{\"fileType\":\"SETTLEMENT\",\"fileReference\":\"SET-IF-1\",\"effectiveDate\":\"" + today
                + "\",\"recordCount\":1,\"controlTotal\":\"55000.00\",\"records\":[{\"lenderLoanId\":\"LSH-IF01\","
                + "\"settlementReference\":\"STL-IF01\",\"settlementDate\":\"" + today + "\",\"settlementAmount\":\"55000.00\"}]}";
        mockMvc.perform(json(post("/ops/portal/lender-files"), "lender", settlement))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.channel").value("PORTAL"))
                .andExpect(jsonPath("$.applied").value(1))
                .andExpect(jsonPath("$.results[0].outcome").value("SETTLED"));
        mockMvc.perform(json(post("/ops/portal/lender-files"), "lender", settlement))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));
        assertThat(jdbc.queryForObject("select count(*) from crd_refund where loan_ref = ?", Long.class, loan[0]))
                .isLessThanOrEqualTo(1L);
        mockMvc.perform(get("/credit/loans/" + loan[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("SETTLED"));
        mockMvc.perform(get("/ops/portal/lender-files").with(signedIn("lender", "password")))
                .andExpect(jsonPath("$.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));
        mockMvc.perform(get("/ops/portal/lender-files").with(signedIn("agent", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/credit/lender-files").with(signedIn("credit", "password")))
                .andExpect(jsonPath("$[?(@.fileReference == 'SET-IF-1')].status").value("PROCESSED"));

        // Staff issue a key (the secret is shown once) and revoke it; a revoked key is refused.
        String issued = mockMvc.perform(json(post("/credit/lenders/LND-0001/api-keys"), "admin",
                        "{\"label\":\"Core banking\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String keyId = JsonPath.read(issued, "$.keyId");
        String secret = JsonPath.read(issued, "$.secret");
        mockMvc.perform(lenderApi(get("/lender-api/v1/files"), keyId, secret)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select secret_sha256 from crd_lender_api_key where key_id = ?", String.class,
                keyId)).doesNotContain(secret).hasSize(64);
        mockMvc.perform(post("/credit/api-keys/" + keyId + "/revoke").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(lenderApi(get("/lender-api/v1/files"), keyId, secret)).andExpect(status().isUnauthorized());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private static MockHttpServletRequestBuilder lenderApi(MockHttpServletRequestBuilder request, String keyId,
            String secret) {
        return request.header("X-Lender-Key-Id", keyId).header("X-Lender-Key", secret)
                .contentType(MediaType.APPLICATION_JSON);
    }

    private String[] activeLoan(String name, String lenderLoanId, int principal, int term) throws Exception {
        String borrower = customer(name, 40);
        String created = mockMvc.perform(json(post("/credit/loans"), "credit", "{\"lenderRef\":\"LND-0001\","
                        + "\"lenderLoanId\":\"" + lenderLoanId + "\",\"customerRef\":\"" + borrower + "\",\"principal\":"
                        + principal + ",\"termMonths\":" + term + ",\"premiumBasis\":\"REGULAR\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.ref");
        String policy = JsonPath.read(created, "$.policyRef");
        mockMvc.perform(json(post("/credit/loans/" + ref + "/disbursement"), "credit",
                        "{\"disbursementDate\":\"" + LocalDate.now().minusDays(5) + "\",\"reference\":\"DISB-"
                                + lenderLoanId + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        return new String[] {ref, policy};
    }

    private static String lives(String spouse, int spouseAge, String child, int childAge) {
        return ",\"lives\":[{\"relationship\":\"Spouse\",\"fullName\":\"" + spouse + "\",\"dateOfBirth\":\""
                + LocalDate.now().minusYears(spouseAge) + "\"},{\"relationship\":\"Child\",\"fullName\":\"" + child
                + "\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(childAge) + "\"}]";
    }

    private String application(String customer, String product, String tobacco, String extra) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"" + product + "\",\"tier\":\"Bronze\","
                                + "\"declarationAccepted\":true,\"disclosures\":{\"TOBACCO\":\"" + tobacco
                                + "\",\"TREATMENT\":\"NO\"}" + extra + "}"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.id");
    }

    private String customer(String name, int age) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                                + "\",\"email\":\"il" + Math.abs(name.hashCode()) + "@example.com\",\"phone\":\"+267 71 960 001\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(age) + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    private String activePolicy(String name, String product, String tier, String extra) throws Exception {
        String customer = customer(name, 36);
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"" + extra + "}"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        return policy;
    }

    private void dates(String ref, LocalDate start, LocalDate nextDue, LocalDate graceEnd) {
        jdbc.update("update pol_cover_episode set started_on = ? where policy_ref = ?", start, ref);
        tx.executeWithoutResult(s -> em.createQuery("update InsurancePolicy p set p.coverStartDate = :start,"
                        + " p.nextPremiumDue = :due, p.gracePeriodEnd = :grace where p.ref = :ref")
                .setParameter("start", start).setParameter("due", nextDue).setParameter("grace", graceEnd)
                .setParameter("ref", ref).executeUpdate());
        tx.executeWithoutResult(s -> em.createQuery("update PremiumPayment t set t.periodStart = :start,"
                        + " t.periodEnd = :end where t.policyRef = :ref")
                .setParameter("start", start).setParameter("end", start.plusMonths(1).minusDays(1))
                .setParameter("ref", ref).executeUpdate());
        tx.executeWithoutResult(s -> em.createQuery("update Instalment i set i.periodStart = :start, i.dueDate = :start,"
                        + " i.periodEnd = :end where i.policyRef = :ref")
                .setParameter("start", start).setParameter("end", start.plusMonths(1).minusDays(1))
                .setParameter("ref", ref).executeUpdate());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
