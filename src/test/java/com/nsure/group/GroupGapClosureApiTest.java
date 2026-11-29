package com.nsure.group;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.testsupport.GroupSchemeSetup;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Group gap closures (ws3-group): NS-GL05-001 billing frequencies and the benefit breakdown, NS-GL05-004 member
 * arrears rules, NS-GL04-006 census checkpoints and resume after a failure mid-batch, NS-GL03-002 aggregate exposure
 * by party, PACK-IP (earnings definition, partial income, escalation, instalment schedule, rehabilitation, cessation
 * and recovery), PACK-CI (condition catalogue and related conditions), PACK-FAM (limit basis, support payee),
 * PACK-GLA (death evidence, cover continued during disability) and WS-LENDER (the lender's own certificates).
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsure-group-gaps;DB_CLOSE_DELAY=-1",
        "nsure.group.census.failure-drill=true", "nsure.group.billing.member-grace-days=45",
        "nsure.group.billing.member-cancellation-days=55", "nsure.group.underwriting.authority-limit=1000000"})
@AutoConfigureMockMvc
class GroupGapClosureApiTest {

    private static final String HEADER = "memberKey,firstName,lastName,dateOfBirth,category,salary,action,effectiveDate";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    // ── NS-GL05-001 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void everyBillingFrequencyChargesItsMonthsAndProratesPartPeriodCoverMonthByMonth() throws Exception {
        // Cover 100,000 at 1 per mille a month = 100.00 a month. F1 is on cover all period; F2 joins on 15 February
        // (14 of February's 28 days = 50.00).
        Map<String, String[]> expected = Map.of(
                "MONTHLY", new String[] {"100.0", "1", "2026-01-31"},
                "QUARTERLY", new String[] {"450.0", "3", "2026-03-31"},
                "SEMI_ANNUAL", new String[] {"1050.0", "6", "2026-06-30"},
                "ANNUAL", new String[] {"2250.0", "12", "2026-12-31"});
        for (Map.Entry<String, String[]> e : expected.entrySet()) {
            String scheme = scheme("2026-01-01");
            fixedCategory(scheme, "STAFF", "100000", "1");
            mockMvc.perform(json(put("/group/schemes/" + scheme + "/billing-frequency"), "admin",
                            "{\"billingFrequency\":\"" + e.getKey() + "\",\"reason\":\"Sponsor asked\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.scheme.billingFrequency").value(e.getKey()));
            commit(scheme, HEADER + "\nF1,Fay,Full,1985-01-01,STAFF,,JOIN,2026-01-01"
                    + "\nF2,Pat,Part,1985-01-01,STAFF,,JOIN,2026-02-15");
            String invoice = ok(post("/group/schemes/" + scheme + "/invoices"), "admin", "{\"period\":\"2026-01\"}")
                    .andExpect(jsonPath("$.months").value(Integer.parseInt(e.getValue()[1])))
                    .andExpect(jsonPath("$.billingFrequency").value(e.getKey()))
                    .andExpect(jsonPath("$.periodEnd").value(e.getValue()[2]))
                    .andReturn().getResponse().getContentAsString();
            BigDecimal full = new BigDecimal(e.getValue()[1]).multiply(BigDecimal.valueOf(100));
            assertThat(((List<Double>) JsonPath.read(invoice, "$.lines[?(@.memberKey == 'F1')].premium")).get(0))
                    .as(e.getKey() + " full period").isEqualTo(full.doubleValue());
            assertThat(new BigDecimal(JsonPath.read(invoice, "$.amount").toString()))
                    .as(e.getKey() + " total").isEqualByComparingTo(e.getValue()[0]);
        }
        // An unknown frequency is refused and needs a reason.
        String scheme = scheme("2026-01-01");
        mockMvc.perform(json(put("/group/schemes/" + scheme + "/billing-frequency"), "admin",
                        "{\"billingFrequency\":\"WEEKLY\",\"reason\":\"x\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void invoiceLinesCarryARealBenefitBreakdownThatAddsUpToTheLine() throws Exception {
        String scheme = scheme("2026-01-01");
        fixedCategory(scheme, "STAFF", "200000", "1");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"GLA\",\"basis\":\"FIXED\",\"fixedAmount\":200000}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin",
                "{\"benefitType\":\"LUMP_SUM_DISABILITY\",\"basis\":\"SALARY_MULTIPLE\",\"multiple\":2}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin",
                "{\"benefitType\":\"CRITICAL_ILLNESS\",\"basis\":\"SALARY_MULTIPLE\",\"multiple\":1}");
        commit(scheme, HEADER + "\nB1,Ben,Breakdown,1985-01-01,STAFF,100000,JOIN,2026-01-01");
        String invoice = ok(post("/group/schemes/" + scheme + "/invoices"), "admin", "{\"period\":\"2026-03\"}")
                .andExpect(jsonPath("$.lines[0].benefitCode").value("GLA,CI,LSD"))
                .andExpect(jsonPath("$.lines[0].benefits.length()").value(3))
                .andExpect(jsonPath("$.lines[0].benefits[0].benefitType").value("GLA"))
                .andExpect(jsonPath("$.lines[0].benefits[1].benefitType").value("CRITICAL_ILLNESS"))
                .andExpect(jsonPath("$.lines[0].benefits[1].sumAssured").value(100000.0))
                .andExpect(jsonPath("$.lines[0].benefits[2].sumAssured").value(200000.0))
                .andExpect(jsonPath("$.lines[0].benefits[0].basis").value(containsString("Rate table")))
                .andReturn().getResponse().getContentAsString();
        BigDecimal premium = new BigDecimal(JsonPath.read(invoice, "$.lines[0].premium").toString());
        List<Object> parts = JsonPath.read(invoice, "$.lines[0].benefits[*].premium");
        BigDecimal sum = parts.stream().map(p -> new BigDecimal(p.toString())).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sum).isEqualByComparingTo(premium);
        assertThat(premium).isEqualByComparingTo("200.00");
        // Each benefit's share is not a copy of the category: the shares differ.
        List<Object> shares = JsonPath.read(invoice, "$.lines[0].benefits[*].sharePercent");
        assertThat(shares).doesNotHaveDuplicates();
    }

    // ── NS-GL05-004 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void memberArrearsFollowGraceCancellationAndEscalateOnDisputesBeforeAnyAdverseAction() throws Exception {
        LocalDate today = LocalDate.now();
        YearMonth old = YearMonth.from(today).minusMonths(3);
        YearMonth recent = YearMonth.from(today).minusMonths(1);
        String scheme = scheme(old.minusMonths(1).atDay(1).toString());
        fixedCategory(scheme, "STAFF", "100000", "1");
        commit(scheme, HEADER + "\nA1,Ada,Arrears,1985-01-01,STAFF,,JOIN," + old.minusMonths(1).atDay(1)
                + "\nA2,Abe,Grace,1985-01-01,STAFF,,JOIN," + old.minusMonths(1).atDay(1));
        String oldInvoice = JsonPath.read(ok(post("/group/schemes/" + scheme + "/invoices"), "admin",
                "{\"period\":\"" + old + "\"}").andReturn().getResponse().getContentAsString(), "$.ref");
        // A2 pays the old month in full; only the recent month is unpaid (inside the 45-day grace).
        ok(post("/group/invoices/" + oldInvoice + "/receipts"), "admin", "{\"reference\":\"A2-OLD\",\"amount\":100}");
        jdbc.update("update grp_invoice_line set paid_amount = premium where member_key = 'A2' and invoice_id ="
                + " (select id from grp_invoice where record_ref = ?)", oldInvoice);
        ok(post("/group/schemes/" + scheme + "/invoices"), "admin", "{\"period\":\"" + recent + "\"}");
        Integer a1 = memberId(scheme, "A1");
        Integer a2 = memberId(scheme, "A2");

        mockMvc.perform(get("/group/member-arrears").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.memberId == " + a1 + " && @.invoiceRef == '" + oldInvoice + "')].stage")
                        .value(hasItem("CANCELLABLE")))
                .andExpect(jsonPath("$[?(@.memberId == " + a2 + ")].stage").value(hasItem("IN_GRACE")));
        // Inside the member grace period nobody is suspended.
        mockMvc.perform(json(post("/group/members/" + a2 + "/suspend-for-arrears"), "admin", "{\"reason\":\"Unpaid\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("grace period")));
        // A disputed line escalates instead of suspending, and is recorded.
        ok(post("/group/invoices/" + oldInvoice + "/disputes"), "admin",
                "{\"memberKey\":\"A1\",\"action\":\"RAISE\",\"note\":\"Sponsor says A1 left\"}");
        ok(post("/group/members/" + a1 + "/suspend-for-arrears"), "admin", "{\"reason\":\"Unpaid member premium\"}")
                .andExpect(jsonPath("$.outcome").value("ESCALATED"))
                .andExpect(jsonPath("$.blockers[0]").value(containsString("disputed")))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        ok(post("/group/invoices/" + oldInvoice + "/disputes"), "admin",
                "{\"memberKey\":\"A1\",\"action\":\"RESOLVE\",\"note\":\"A1 still employed\"}");
        ok(post("/group/members/" + a1 + "/suspend-for-arrears"), "admin", "{\"reason\":\"Unpaid member premium\"}")
                .andExpect(jsonPath("$.outcome").value("DONE"))
                .andExpect(jsonPath("$.status").value("SUSPENDED"));
        // Cancellation is someone else's decision, and keeps cover to the paid-to date.
        mockMvc.perform(json(post("/group/members/" + a1 + "/cancel-for-arrears"), "admin", "{\"reason\":\"Still unpaid\"}"))
                .andExpect(status().isForbidden());
        ok(post("/group/members/" + a1 + "/cancel-for-arrears"), "secadmin", "{\"reason\":\"Still unpaid\"}")
                .andExpect(jsonPath("$.outcome").value("DONE"))
                .andExpect(jsonPath("$.status").value("CEASED"))
                .andExpect(jsonPath("$.effectiveDate").value(old.atDay(1).minusDays(1).toString()));
        mockMvc.perform(get("/group/members/" + a1 + "/arrears-history").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].action").value("CANCEL"))
                .andExpect(jsonPath("$[0].actedBy").value("secadmin"))
                .andExpect(jsonPath("$[2].outcome").value("ESCALATED"));
        Long evidence = jdbc.queryForObject("select count(*) from audit_evidence where action in"
                + " ('Member suspended for arrears', 'Member cover cancelled for arrears', 'Member arrears escalated')",
                Long.class);
        assertThat(evidence).isGreaterThanOrEqualTo(3L);
    }

    // ── NS-GL04-006 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void aCommitThatFailsMidBatchKeepsCommittedBlocksAndResumesWithoutRepeatingRows() throws Exception {
        String scheme = scheme("2026-01-01");
        fixedCategory(scheme, "STAFF", "100000", "1");
        String batch = JsonPath.read(ok(post("/group/schemes/" + scheme + "/census-batches"), "admin",
                "{\"externalBatchId\":\"CP-1\",\"mode\":\"PARTIAL\",\"csv\":\"" + HEADER
                        + "\\nC1,A,One,1985-01-01,STAFF,,JOIN,2026-01-01\\nC2,B,Two,1985-01-01,STAFF,,JOIN,2026-01-01"
                        + "\\nC3,C,Three,1985-01-01,STAFF,,JOIN,2026-01-01\\nC4,D,Four,1985-01-01,STAFF,,JOIN,2026-01-01"
                        + "\\nC5,E,Five,1985-01-01,STAFF,,JOIN,2026-01-01\"}")
                .andReturn().getResponse().getContentAsString(), "$.ref");
        List<Integer> lines = JsonPath.read(mockMvc.perform(get("/group/census-batches/" + batch)
                .with(signedIn("admin", "password"))).andReturn().getResponse().getContentAsString(), "$.rows[*].lineNo");
        // Blocks of two rows; the drill fails the block holding the fourth row (rows 3-4 roll back together).
        mockMvc.perform(post("/group/census-batches/" + batch + "/commit").param("blockRows", "2")
                        .param("drillFailAtLine", String.valueOf(lines.get(3))).with(signedIn("admin", "password")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("resume")));
        mockMvc.perform(get("/group/census-batches/" + batch).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.status").value("INTERRUPTED"))
                .andExpect(jsonPath("$.rows[0].status").value("APPLIED"))
                .andExpect(jsonPath("$.rows[1].status").value("APPLIED"))
                .andExpect(jsonPath("$.rows[2].status").value("VALID"));
        mockMvc.perform(get("/group/census-batches/" + batch + "/checkpoints").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[*].phase").value(org.hamcrest.Matchers.contains("VALIDATED", "STARTED", "APPLYING",
                        "FAILED")))
                .andExpect(jsonPath("$[2].lastLine").value(lines.get(1)))
                .andExpect(jsonPath("$[3].note").value(containsString("Failure drill")));
        assertThat((List<Object>) JsonPath.read(detail(scheme), "$.members[*]")).hasSize(2);
        // Resume continues from the checkpoint: no row is applied twice.
        mockMvc.perform(post("/group/census-batches/" + batch + "/resume").param("blockRows", "2")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andExpect(jsonPath("$.acceptedRows").value(5));
        assertThat((List<String>) JsonPath.read(detail(scheme), "$.members[*].memberKey"))
                .containsExactlyInAnyOrder("C1", "C2", "C3", "C4", "C5");
        Long changes = jdbc.queryForObject("select count(*) from grp_member_change where batch_ref = ?", Long.class, batch);
        assertThat(changes).isEqualTo(5L);
        mockMvc.perform(get("/group/census-batches/" + batch + "/checkpoints").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[*].phase").value(hasItem("RESUMED")))
                .andExpect(jsonPath("$[-1].phase").value("APPLIED"));
        mockMvc.perform(post("/group/census-batches/" + batch + "/resume").with(signedIn("admin", "password")))
                .andExpect(status().isConflict());
    }

    // ── NS-GL03-002 ──────────────────────────────────────────────────────────────────────────────

    @Test
    void freeCoverAndAuthorityUseTheLifesAggregateExposureMatchedByParty() throws Exception {
        // Demo party CUS-1001 (Omang 880618404) has 300,000 on SCH-002 and an individual Term Life policy.
        String scheme = scheme("2026-01-01");
        category(scheme, "STAFF", "3", "500000");
        commit(scheme, HEADER + ",nationalId\nX1,Amara,Dube,1992-06-15,STAFF,100000,JOIN,2026-01-01,880618404");
        Integer x1 = memberId(scheme, "X1");
        String exposure = mockMvc.perform(get("/group/members/" + x1 + "/exposure").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matchedOn").value("party CUS-1001"))
                .andExpect(jsonPath("$.items[*].source").value(hasItem("GROUP_SCHEME")))
                .andExpect(jsonPath("$.items[*].ref").value(hasItem("SCH-002/KL-2005")))
                .andExpect(jsonPath("$.items[*].source").value(hasItem("INDIVIDUAL_POLICY")))
                .andReturn().getResponse().getContentAsString();
        BigDecimal elsewhere = new BigDecimal(JsonPath.read(exposure, "$.deathExposureElsewhere").toString());
        assertThat(elsewhere).isGreaterThanOrEqualTo(new BigDecimal("300000"));
        // 300,000 requested; 500,000 free cover less what the life holds elsewhere is all that may be free.
        BigDecimal free = new BigDecimal("500000").subtract(elsewhere).max(BigDecimal.ZERO).min(new BigDecimal("300000"));
        String member = mockMvc.perform(get("/group/members/" + x1 + "/underwriting-file").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.exposure.identified").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(new BigDecimal(JsonPath.read(member, "$.member.acceptedCover").toString())).isEqualByComparingTo(free);
        assertThat(new BigDecimal(JsonPath.read(member, "$.member.pendingCover").toString()))
                .isEqualByComparingTo(new BigDecimal("300000").subtract(free));
        assertThat(jdbc.queryForList("select detail from grp_member_change where member_id = ?", String.class, x1).toString())
                .contains("Free cover reduced");
        // Underwriting authority (1,000,000 here) is measured on the aggregate: 300,000 + elsewhere.
        GroupSchemeSetup.receiveEvidence(mockMvc, x1);
        ok(post("/group/members/" + x1 + "/underwriting"), "admin", "{\"decision\":\"ACCEPT\",\"reason\":\"Clear\"}");
        String file = mockMvc.perform(get("/group/members/" + x1 + "/underwriting-file").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        assertThat((List<String>) JsonPath.read(file, "$.decisions[*].status")).contains(
                new BigDecimal("300000").add(elsewhere).compareTo(new BigDecimal("1000000")) > 0 ? "AWAITING_AUTHORITY" : "FINAL");
        // A namesake with the same date of birth but no identity is not the same life.
        String other = scheme("2026-01-01");
        category(other, "STAFF", "3", "500000");
        commit(other, HEADER + "\nN1,Amara,Dube,1992-06-15,STAFF,100000,JOIN,2026-01-01");
        mockMvc.perform(get("/group/members/" + memberId(other, "N1") + "/exposure").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.identified").value(false))
                .andExpect(jsonPath("$.deathExposureElsewhere").value(0.0));
        mockMvc.perform(get("/group/members/" + memberId(other, "N1") + "/underwriting-file").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.member.acceptedCover").value(300000.0));
    }

    // ── PACK-IP / NS-GL02-004 ────────────────────────────────────────────────────────────────────

    @Test
    void incomeProtectionAppliesEarningsPartialIncomeEscalationScheduleRehabilitationCessationAndRecovery() throws Exception {
        String scheme = packScheme(Map.of("INCOME_PROTECTION", "\"EARNINGS_DEFINITION\":\"TOTAL\""));
        LocalDate disabled = LocalDate.now().minusMonths(8);
        String base = "{\"memberKey\":\"P1\",\"benefitType\":\"INCOME_PROTECTION\",\"eventDate\":\"" + disabled + "\"";
        // TOTAL earnings must be given; 144,000 x 75% / 12 = 9,000; back at work earning 48,000: x (1 - 1/3) = 6,000.
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin", base + ",\"amount\":6000}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("total earnings")));
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin",
                        base + ",\"amount\":6001,\"earnings\":144000,\"currentEarnings\":48000}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("limit of 6000.00")));
        String claim = JsonPath.read(ok(post("/group/schemes/" + scheme + "/claims"), "admin",
                        base + ",\"amount\":6000,\"earnings\":144000,\"currentEarnings\":48000}")
                .andExpect(jsonPath("$.detail.earningsDefinition").value("TOTAL"))
                .andExpect(jsonPath("$.detail.partialFactor").value(0.666667))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        ok(post("/group/claims/" + claim + "/decision"), "secadmin", "{\"action\":\"APPROVE\",\"note\":\"Disabled\","
                + "\"rehabilitationPlan\":\"Weekly physiotherapy and a graded return to work\"}")
                .andExpect(jsonPath("$.status").value("IN_PAYMENT"))
                .andExpect(jsonPath("$.detail.baseMonthlyBenefit").value(9000.0))
                .andExpect(jsonPath("$.detail.rehabStatus").value("REQUIRED"));
        // Backdated to 3 months before today; scheduled to the review a year from now; 5% escalation from year two.
        String plan = instalments(claim);
        assertThat((List<Object>) JsonPath.read(plan, "$[*]")).hasSize(15);
        assertThat(JsonPath.<String>read(plan, "$[0].periodFrom")).isEqualTo(LocalDate.now().minusMonths(3).toString());
        assertThat(JsonPath.<Double>read(plan, "$[0].amount")).isEqualTo(6000.0);
        assertThat(JsonPath.<Double>read(plan, "$[12].amount")).isEqualTo(6300.0);
        ok(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"PAY_INSTALMENTS\",\"paymentReference\":\"IP-EFT\"}")
                .andExpect(jsonPath("$.detail.instalmentsPaid").value(3))
                .andExpect(jsonPath("$.detail.paidToDate").value(18000.0));
        // A review must record the rehabilitation programme; not keeping it holds the payments.
        mockMvc.perform(json(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"REVIEW\",\"note\":\"Seen\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("rehabCompliant")));
        ok(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"REVIEW\",\"note\":\"Missed sessions\","
                + "\"rehabCompliant\":false}")
                .andExpect(jsonPath("$.detail.rehabStatus").value("NOT_COMPLIANT"));
        // Every unpaid instalment (including those the review scheduled to the next review) is held.
        assertThat((List<String>) JsonPath.read(instalments(claim), "$[3:].status")).containsOnly("HELD");
        // Kept again, and now earning 72,000: the unpaid instalments are re-priced at half the base benefit.
        ok(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"REVIEW\",\"note\":\"Back on track\","
                + "\"rehabCompliant\":true,\"currentEarnings\":72000}")
                .andExpect(jsonPath("$.detail.held").value(0))
                .andExpect(jsonPath("$.detail.partialFactor").value(0.5));
        plan = instalments(claim);
        assertThat(JsonPath.<Double>read(plan, "$[3].amount")).isEqualTo(4500.0);
        assertThat(JsonPath.<Double>read(plan, "$[12].amount")).isEqualTo(4725.0);
        assertThat(JsonPath.<Double>read(plan, "$[12].escalationFactor")).isEqualTo(1.05);
        // Ceased from the start of the third (already paid) month: it is recovered; later months are cancelled.
        String third = JsonPath.read(plan, "$[2].periodFrom");
        ok(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"CEASE\",\"note\":\"Returned to work\","
                + "\"ceasedFrom\":\"" + third + "\"}")
                .andExpect(jsonPath("$.status").value("CEASED"))
                .andExpect(jsonPath("$.detail.recoveryAmount").value(6000.0));
        assertThat((List<String>) JsonPath.read(instalments(claim), "$[3:].status")).containsOnly("CANCELLED");
        ok(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"RECOVER\",\"amount\":2500,"
                + "\"paymentReference\":\"RCV-1\"}")
                .andExpect(jsonPath("$.detail.recoveredAmount").value(2500.0));
        mockMvc.perform(json(post("/group/claims/" + claim + "/decision"), "admin", "{\"action\":\"RECOVER\",\"amount\":4000,"
                        + "\"paymentReference\":\"RCV-2\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("3500.00")));
    }

    // ── PACK-CI ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void criticalIllnessClaimsAreCheckedAgainstTheConditionCatalogueAndRelatedConditionsShareOnePayment() throws Exception {
        mockMvc.perform(get("/group/ci-conditions").param("set", "CORE").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.version").value("DEMO-2026.1"))
                .andExpect(jsonPath("$.conditions[*].code").value(hasItem("CANCER_MAJOR")))
                .andExpect(jsonPath("$.conditions[*].code").value(not(hasItem("CANCER_EARLY"))));
        mockMvc.perform(get("/group/ci-conditions").param("set", "EXTENSIVE").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.conditions[*].code").value(hasItem("MOTOR_NEURONE")));
        // CORE set (product default): an early-stage cancer is not covered.
        String core = packScheme(Map.of());
        LocalDate diagnosis = LocalDate.now().minusDays(60);
        mockMvc.perform(json(post("/group/schemes/" + core + "/claims"), "admin", ci("P1", diagnosis, 1000, "CANCER_EARLY")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("covered from the COMPREHENSIVE")));
        mockMvc.perform(json(post("/group/schemes/" + core + "/claims"), "admin", ci("P1", diagnosis, 1000, "TOOTHACHE")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("not a condition")));
        // COMPREHENSIVE: early cancer pays 25% of 120,000; a later major cancer pays only the balance of the group.
        String scheme = packScheme(Map.of("CRITICAL_ILLNESS", "\"CONDITION_SET\":\"COMPREHENSIVE\""));
        String early = JsonPath.read(ok(post("/group/schemes/" + scheme + "/claims"), "admin",
                        ci("P1", diagnosis, 30000, "CANCER_EARLY"))
                .andExpect(jsonPath("$.benefitLimit").value(30000.0))
                .andExpect(jsonPath("$.conditionGroup").value("CANCER"))
                .andExpect(jsonPath("$.detail.conditionCode").value("CANCER_EARLY"))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        ok(post("/group/claims/" + early + "/decision"), "secadmin", "{\"action\":\"APPROVE\",\"note\":\"ok\","
                + "\"survivalConfirmedOn\":\"" + diagnosis.plusDays(30) + "\"}");
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin",
                        ci("P1", diagnosis.plusDays(10), 100000, "CANCER_MAJOR")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("limit of 90000.00")));
        ok(post("/group/schemes/" + scheme + "/claims"), "admin", ci("P1", diagnosis.plusDays(10), 90000, "CANCER_MAJOR"));
        // An unrelated condition has its own payment.
        ok(post("/group/schemes/" + scheme + "/claims"), "admin", ci("P1", diagnosis.plusDays(11), 120000, "STROKE"))
                .andExpect(jsonPath("$.conditionGroup").value("CEREBROVASCULAR"));
    }

    // ── PACK-FAM and PACK-GLA ────────────────────────────────────────────────────────────────────

    @Test
    void familyLimitsApplyPerLifeOrPerEventAndFuneralSupportGoesToItsPayee() throws Exception {
        String scheme = packScheme(Map.of());
        ok(post("/group/schemes/" + scheme + "/claims"), "admin", family("SPOUSE", "Ann", "2026-05-01", 22000))
                .andExpect(jsonPath("$.detail.supportAmount").value(2000.0))
                .andExpect(jsonPath("$.detail.supportPayee").value("MEMBER"));
        // PER_LIFE (default): Ann's 20,000 is used up; only the funeral support of another event is left.
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin", family("SPOUSE", "Ann", "2026-05-09", 3000)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("limit of 2000.00")));
        // The member's own death: the support goes to the estate.
        ok(post("/group/schemes/" + scheme + "/claims"), "admin", family("MEMBER", null, "2026-05-10", 42000))
                .andExpect(jsonPath("$.detail.supportPayee").value("ESTATE"));
        jdbc.update("update grp_product_rule set default_value = 'PER_EVENT' where param_code = 'LIMIT_BASIS'");
        try {
            ok(post("/group/schemes/" + scheme + "/claims"), "admin", family("SPOUSE", "Ann", "2026-05-11", 22000))
                    .andExpect(jsonPath("$.benefitLimit").value(22000.0));
        } finally {
            jdbc.update("update grp_product_rule set default_value = 'PER_LIFE' where param_code = 'LIMIT_BASIS'");
        }
    }

    @Test
    void deathClaimsNeedTheSchemesEvidenceAndLifeCoverContinuesDuringDisabilityAfterLeaving() throws Exception {
        String scheme = packScheme(Map.of());
        LocalDate disabled = LocalDate.now().minusMonths(6);
        String ip = JsonPath.read(ok(post("/group/schemes/" + scheme + "/claims"), "admin", "{\"memberKey\":\"P1\","
                + "\"benefitType\":\"INCOME_PROTECTION\",\"eventDate\":\"" + disabled + "\",\"amount\":7500}")
                .andReturn().getResponse().getContentAsString(), "$.ref");
        ok(post("/group/claims/" + ip + "/decision"), "secadmin", "{\"action\":\"APPROVE\",\"note\":\"Disabled\"}");
        // P1 leaves employment while the income benefit is paid; P2 leaves without one.
        LocalDate left = LocalDate.now().minusMonths(2);
        commit(scheme, HEADER + "\nP1,,,,,,LEAVE," + left + "\nP2,,,,,,LEAVE," + left);
        String death = left.plusDays(20).toString();
        String gla = JsonPath.read(ok(post("/group/schemes/" + scheme + "/claims"), "admin", "{\"memberKey\":\"P1\","
                        + "\"benefitType\":\"GLA\",\"eventDate\":\"" + death + "\",\"amount\":100000}")
                .andExpect(jsonPath("$.detail.coverContinuity").value(true))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin", "{\"memberKey\":\"P2\","
                        + "\"benefitType\":\"GLA\",\"eventDate\":\"" + death + "\",\"amount\":100000}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("had no cover")));
        // DEATH_EVIDENCE: every item must be confirmed before approval.
        mockMvc.perform(json(post("/group/claims/" + gla + "/decision"), "secadmin", "{\"action\":\"APPROVE\",\"note\":\"ok\","
                        + "\"evidenceReceived\":[\"Death certificate\"]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("claimant identity, proof of membership")));
        ok(post("/group/claims/" + gla + "/decision"), "secadmin", "{\"action\":\"APPROVE\",\"note\":\"ok\","
                + "\"evidenceReceived\":[\"death certificate\",\"Claimant identity\",\"Proof of membership\"]}")
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.detail.evidenceReceived").value(containsString("Death certificate")));
        // Where the scheme does not continue cover during disability, the leaver has none.
        jdbc.update("update grp_product_rule set default_value = 'NO' where param_code = 'CONTINUE_DURING_DISABILITY'");
        try {
            mockMvc.perform(json(post("/group/schemes/" + scheme + "/claims"), "admin", "{\"memberKey\":\"P1\","
                            + "\"benefitType\":\"GLA\",\"eventDate\":\"" + left.plusDays(21) + "\",\"amount\":100000}"))
                    .andExpect(status().isUnprocessableEntity());
        } finally {
            jdbc.update("update grp_product_rule set default_value = 'YES' where param_code = 'CONTINUE_DURING_DISABILITY'");
        }
    }

    // ── WS-LENDER ────────────────────────────────────────────────────────────────────────────────

    @Test
    void aLenderRetrievesOnlyItsOwnBorrowersCertificatesAndCoverSchedule() throws Exception {
        // A loan on a scheme whose agreement does not name LND-0001 is another lender's borrower.
        jdbc.update("insert into grp_credit_loan (scheme_ref, certificate_no, lender_loan_id, borrower_name, loan_amount,"
                + " cover_amount, term_months, premium, status, batch_ref, start_date, created_at) values ('SCH-XLND',"
                + " 'SCH-XLND-L9', 'L9', 'Other Borrower', 1000, 1000, 12, 10, 'ACTIVE', 'B', ?, CURRENT_TIMESTAMP)",
                java.sql.Date.valueOf(LocalDate.now()));
        mockMvc.perform(get("/ops/portal/lender/certificates").with(signedIn("lender", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].certificateNo").value(hasItem("SCH-010-LKMF-1001")))
                .andExpect(jsonPath("$[*].certificateNo").value(not(hasItem("SCH-XLND-L9"))))
                .andExpect(jsonPath("$[?(@.certificateNo == 'SCH-010-LKMF-1001')].borrowerIdNumber")
                        .value(hasItem(containsString("*****"))));
        mockMvc.perform(get("/ops/portal/lender/certificates/SCH-010-LKMF-1001/document").with(signedIn("lender", "password")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(content().string(org.hamcrest.Matchers.startsWith("%PDF")));
        mockMvc.perform(get("/ops/portal/lender/certificates/SCH-XLND-L9/document").with(signedIn("lender", "password")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/ops/portal/lender/cover-schedule").with(signedIn("lender", "password")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"));
        // Another portal type has no lender documents; staff without the portal permission are refused.
        mockMvc.perform(get("/ops/portal/lender/certificates").with(signedIn("employer", "password")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/ops/portal/lender/certificates").with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    /**
     * An active scheme with a STAFF category (1 x salary of 120,000 = 120,000 life cover) and every benefit pack: CI
     * 1 x salary, family 40,000, lump-sum disability 2 x salary and income protection at 75% after 3 months (GIP),
     * with optional scheme-level parameters per benefit, approved; P1 and P2 on cover from 2025-01-01.
     */
    private String packScheme(Map<String, String> parameters) throws Exception {
        String scheme = scheme("2025-01-01");
        category(scheme, "STAFF", "1", "2000000");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"GLA\",\"basis\":\"SALARY_MULTIPLE\",\"multiple\":1}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"CRITICAL_ILLNESS\",\"basis\":\"SALARY_MULTIPLE\",\"multiple\":1}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"FAMILY\",\"basis\":\"FIXED\",\"fixedAmount\":40000}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"LUMP_SUM_DISABILITY\",\"basis\":\"SALARY_MULTIPLE\",\"multiple\":2}");
        ok(put("/group-life/schemes/" + scheme + "/benefits"), "admin", "{\"benefitType\":\"INCOME_PROTECTION\",\"basis\":\"MONTHLY_INCOME_PERCENT\","
                + "\"multiple\":75,\"waitingMonths\":3}");
        for (Map.Entry<String, String> p : parameters.entrySet()) {
            ok(put("/group-life/schemes/" + scheme + "/benefit-terms"), "admin", "{\"benefitType\":\"" + p.getKey()
                    + "\",\"parameters\":{" + p.getValue() + "},\"effectiveFrom\":\"2025-01-01\",\"reason\":\"Plan as quoted, from inception\"}");
        }
        ok(post("/group-life/schemes/" + scheme + "/plan-approval"), "secadmin", "{\"note\":\"Plan agreed\"}");
        commit(scheme, HEADER + "\nP1,Pia,Pack,1985-01-01,STAFF,120000,JOIN,2025-01-01"
                + "\nP2,Pete,Pack,1986-01-01,STAFF,120000,JOIN,2025-01-01");
        return scheme;
    }

    private String scheme(String inception) throws Exception {
        LocalDate start = LocalDate.parse(inception);
        String scheme = JsonPath.read(ok(post("/group/schemes"), "admin", "{\"name\":\"Gaps " + System.nanoTime()
                + "\",\"sector\":\"Retail\",\"inceptionDate\":\"" + start + "\",\"renewalDate\":\""
                + start.plusYears(2) + "\"}").andReturn().getResponse().getContentAsString(), "$.scheme.ref");
        GroupSchemeSetup.activate(mockMvc, scheme);
        return scheme;
    }

    private void fixedCategory(String scheme, String code, String cover, String rate) throws Exception {
        ok(post("/group/schemes/" + scheme + "/categories"), "admin", "{\"code\":\"" + code + "\",\"name\":\"" + code
                + "\",\"benefitBasis\":\"FIXED\",\"fixedCover\":" + cover + ",\"freeCoverLimit\":5000000,"
                + "\"ratePerMille\":" + rate + ",\"minEntryAge\":18,\"maxEntryAge\":64}");
    }

    private void category(String scheme, String code, String multiple, String freeCover) throws Exception {
        ok(post("/group/schemes/" + scheme + "/categories"), "admin", "{\"code\":\"" + code + "\",\"name\":\"" + code
                + "\",\"benefitBasis\":\"SALARY_MULTIPLE\",\"salaryMultiple\":" + multiple + ",\"freeCoverLimit\":"
                + freeCover + ",\"ratePerMille\":1,\"minEntryAge\":18,\"maxEntryAge\":64}");
    }

    private void commit(String scheme, String csv) throws Exception {
        String batch = JsonPath.read(ok(post("/group/schemes/" + scheme + "/census-batches"), "admin",
                "{\"externalBatchId\":\"G-" + System.nanoTime() + "\",\"mode\":\"PARTIAL\",\"csv\":\""
                        + csv.replace("\n", "\\n") + "\"}").andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/group/census-batches/" + batch + "/commit").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rejectedRows").value(0));
    }

    private Integer memberId(String scheme, String key) throws Exception {
        return ((List<Integer>) JsonPath.read(detail(scheme), "$.members[?(@.memberKey == '" + key + "')].id")).get(0);
    }

    private String instalments(String claim) throws Exception {
        return mockMvc.perform(get("/group/claims/" + claim + "/instalments").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String detail(String scheme) throws Exception {
        return mockMvc.perform(get("/group/schemes/" + scheme).with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
    }

    private static String ci(String member, LocalDate diagnosis, int amount, String condition) {
        return "{\"memberKey\":\"" + member + "\",\"benefitType\":\"CRITICAL_ILLNESS\",\"eventDate\":\"" + diagnosis
                + "\",\"amount\":" + amount + ",\"conditionCode\":\"" + condition + "\"}";
    }

    private static String family(String life, String name, String date, int amount) {
        return "{\"memberKey\":\"P2\",\"benefitType\":\"FAMILY\",\"life\":\"" + life + "\",\"eventDate\":\"" + date + "\","
                + (name == null ? "" : "\"lifeName\":\"" + name + "\",") + "\"amount\":" + amount + "}";
    }

    private ResultActions ok(MockHttpServletRequestBuilder request, String user, String body) throws Exception {
        return mockMvc.perform(json(request, user, body)).andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
