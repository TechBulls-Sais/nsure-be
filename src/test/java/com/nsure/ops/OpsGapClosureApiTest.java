package com.nsure.ops;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.collections.BillingService;
import com.nsure.collections.CollectionsController;
import com.nsure.integration.InterfaceUnavailableException;
import com.nsure.integration.OutboundHttp;
import com.nsure.support.ModuleTestUsers;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Ops / NFR gap closure (ws6): NS-OPS-001 daily chain, input cut-off, checkpoints and counts; NS-NFR-010 crash during
 * a batch and bounded outbound timeouts; NS-NFR-007 alert rules with owner and escalation; NS-REL-001 feature flags,
 * manifest and backward compatibility with in-force product versions; NS-MIG-001 opening positions with control
 * totals; NS-NFR-009 exit export; NS-SH09A-004 / NS-SH09B-006 inbound attachments through quarantine.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-ops-gaps;DB_CLOSE_DELAY=-1",
        "nsure.jobs.chain.enforce=true",
        "nsure.collections.billing-chunk-size=1",
        "nsure.ops.backup-status-dir=target/ops-gaps-backup-status"})
@AutoConfigureMockMvc
class OpsGapClosureApiTest {

    private static final String BILLING = "CollectionsController.scheduledBillingRun";
    private static final String LAPSE = "WorkflowJobs.lapsePolicies";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    CollectionsController collections;

    @MockitoSpyBean
    BillingService billing;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
        jdbc.update("delete from ops_job_run where job_name in (select job_name from ops_job_chain)");
        jdbc.update("delete from ops_job_checkpoint");
    }

    @AfterEach
    void healthy() {
        reset(spy());
    }

    private BillingService spy() {
        return org.springframework.test.util.AopTestUtils.getUltimateTargetObject(billing);
    }

    // ── NS-OPS-001 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void theDailyChainWaitsForItsPredecessorAndPostedInputThenReleasesTheBlockedStep() throws Exception {
        // Step 2 run before step 1 succeeded today: refused by hand, recorded as blocked on schedule.
        mockMvc.perform(json(post("/ops/jobs/" + BILLING + "/run"), "admin", "{\"reason\":\"Billing before the lapse sweep\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(LAPSE)));
        collections.scheduledBillingRun();
        assertThat(jdbc.queryForObject("select status from ops_job_run where job_name = ? order by id desc limit 1",
                String.class, BILLING)).isEqualTo("BLOCKED_DEPENDENCY");

        // Step 1 needs yesterday's finance events posted: an unposted subledger delivery before the cut-off blocks it.
        long event = unpostedEvent(LocalDateTime.now().minusDays(1));
        mockMvc.perform(json(post("/ops/jobs/" + LAPSE + "/run"), "admin", "{\"reason\":\"Lapse sweep after the outage\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("not posted")));
        mockMvc.perform(get("/ops/jobs").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chainEnforced").value(true))
                .andExpect(jsonPath("$.chain[0].job").value(LAPSE))
                .andExpect(jsonPath("$.chain[0].readyToRun").value(false))
                .andExpect(jsonPath("$.chain[0].inputCutoff").isNotEmpty())
                .andExpect(jsonPath("$.chain[1].dependsOn[0]").value(LAPSE))
                .andExpect(jsonPath("$.unposted.subledgerOutstanding").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.pendingApprovals.byKind[*].kind", hasItem("Claim decisions")))
                .andExpect(jsonPath("$.pendingApprovals.total").isNumber());

        // Posted: step 1 runs, and the step it blocked runs straight after it (trigger CHAIN).
        jdbc.update("update int_event_delivery set status = 'DELIVERED', delivered_at = ? where outbox_event_id = ?",
                Timestamp.valueOf(LocalDateTime.now()), event);
        mockMvc.perform(json(post("/ops/jobs/" + LAPSE + "/run"), "admin", "{\"reason\":\"Lapse sweep after the outage\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.chainName").value("DAILY"))
                .andExpect(jsonPath("$.recordsProcessed").isNumber());
        Map<String, Object> released = jdbc.queryForMap("select run_trigger, status, records_read, control_total from"
                + " ops_job_run where job_name = ? order by id desc limit 1", BILLING);
        assertThat(released.get("RUN_TRIGGER")).isEqualTo("CHAIN");
        assertThat(released.get("STATUS")).isEqualTo("SUCCEEDED");
        assertThat(released.get("RECORDS_READ")).isNotNull();
        assertThat(released.get("CONTROL_TOTAL")).isNotNull();
    }

    @Test
    void aCrashMidBatchKeepsCommittedChunksAndTheRestartResumesAfterTheCheckpoint() throws Exception {
        List<String> mine = List.of(duePolicy("Chunk One", "+267 71 610 001"), duePolicy("Chunk Two", "+267 71 610 002"),
                duePolicy("Chunk Three", "+267 71 610 003"));
        Thread.sleep(5);
        LocalDateTime start = LocalDateTime.now();
        // The second instalment fails as if the server died: chunk one (one policy) is already committed.
        doCallRealMethod().doThrow(new IllegalStateException("Simulated crash")).when(spy())
                .instalmentFor(any(), any(), any(), any(), any());
        String body = "{\"reason\":\"Billing run for the crash drill\",\"overrideDependencies\":true}";
        mockMvc.perform(json(post("/ops/jobs/" + BILLING + "/run"), "admin", body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.recordsProcessed").value(1))
                .andExpect(jsonPath("$.lastCheckpoint").isNotEmpty());
        String checkpoint = jdbc.queryForObject("select checkpoint_key from ops_job_checkpoint where job_name = ?",
                String.class, BILLING);
        assertThat(created(start)).isEqualTo(1);

        reset(spy());
        mockMvc.perform(json(post("/ops/jobs/" + BILLING + "/run"), "admin", body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.resumedAfter").value(checkpoint))
                .andExpect(jsonPath("$.reason").value("Billing run for the crash drill"));
        Map<String, Object> run = jdbc.queryForMap("select records_processed, control_total from ops_job_run where job_name"
                + " = ? order by id desc limit 1", BILLING);
        // The day's count and control total carry on from the committed chunk and match what was issued.
        assertThat(((Number) run.get("RECORDS_PROCESSED")).intValue()).isEqualTo(created(start));
        assertThat((BigDecimal) run.get("CONTROL_TOTAL")).isEqualByComparingTo(jdbc.queryForObject(
                "select coalesce(sum(billed_amount), 0) from bil_instalment where created_at >= ? and created_by = 'system'",
                BigDecimal.class, Timestamp.valueOf(start)));
        for (String policy : mine) {
            assertThat(jdbc.queryForObject("select count(*) from bil_instalment where policy_ref = ?", Integer.class, policy))
                    .isEqualTo(2);
        }
        assertThat(jdbc.queryForObject("select count(*) from ops_job_checkpoint where job_name = ?", Integer.class,
                BILLING)).isZero();
    }

    // ── NS-NFR-007 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void failedJobsAndBackupsRaiseOwnedAlertsThatEscalateAndResolve() throws Exception {
        Path dir = Path.of("target/ops-gaps-backup-status");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("backup-1.json"), "{\"runRef\":\"BK-TEST-1\",\"kind\":\"BACKUP\",\"status\":"
                + "\"FAILED\",\"finishedAt\":\"" + LocalDateTime.now().withNano(0) + "\",\"detail\":\"mysqldump exit 2\"}");
        Files.writeString(dir.resolve("garbage.json"), "not json");
        jdbc.update("insert into ops_job_run (run_ref, job_name, owner, run_trigger, as_of, started_at, finished_at,"
                + " duration_ms, status, node) values ('JOB-ALERT-TEST', 'StpMonitor.check', 'Operations Control',"
                + " 'SCHEDULE', ?, ?, ?, 5, 'FAILED', 'test')", java.sql.Date.valueOf(LocalDate.now()),
                Timestamp.valueOf(LocalDateTime.now()), Timestamp.valueOf(LocalDateTime.now()));

        String view = mockMvc.perform(post("/ops/alerts/check").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.backups[?(@.runRef == 'BK-TEST-1')].status").value(hasItem("FAILED")))
                .andExpect(jsonPath("$.alerts[?(@.ruleCode == 'BACKUP_FAILED')].status").value(hasItem("OPEN")))
                .andExpect(jsonPath("$.alerts[?(@.ruleCode == 'FAILED_JOBS')].ownerTeam").value(hasItem("Operations")))
                .andReturn().getResponse().getContentAsString();
        assertThat(Files.exists(dir.resolve("garbage.json.rejected"))).isTrue();
        assertThat(Files.exists(dir.resolve("backup-1.json.ingested"))).isTrue();
        mockMvc.perform(get("/me/alerts").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[*].title", hasItem("Operations alert: backup or restore drill failed")));

        // Nobody acknowledges the backup alert within its escalation time: it escalates once.
        mockMvc.perform(json(put("/ops/alerts/rules/BACKUP_FAILED"), "admin", "{\"escalateAfterMinutes\":5,"
                        + "\"ownerTeam\":\"Infrastructure on call\",\"reason\":\"Tighter escalation for the drill\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.escalateAfterMinutes").value(5));
        mockMvc.perform(json(put("/ops/alerts/rules/BACKUP_FAILED"), "admin", "{\"notifyPermission\":\"NOT_A_CODE\","
                        + "\"reason\":\"Pointing it at nobody at all\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(put("/ops/alerts/rules/BACKUP_FAILED"), "compliance", "{\"threshold\":5,"
                        + "\"reason\":\"An auditor may not change it\"}"))
                .andExpect(status().isForbidden());
        jdbc.update("update ops_alert set raised_at = ? where rule_code = 'BACKUP_FAILED'",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(10)));
        mockMvc.perform(post("/ops/alerts/check").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.alerts[?(@.ruleCode == 'BACKUP_FAILED')].status").value(hasItem("ESCALATED")));
        mockMvc.perform(get("/me/alerts").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[*].title", hasItem(org.hamcrest.Matchers.startsWith("Escalated: backup"))));

        // Acknowledged by the owner, then resolved on its own once the failure is no longer in the window.
        Integer failedJobs = JsonPath.<List<Integer>>read(view, "$.alerts[?(@.ruleCode == 'FAILED_JOBS')].id").get(0);
        mockMvc.perform(post("/ops/alerts/" + failedJobs + "/acknowledge").with(signedIn("compliance", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/ops/alerts/" + failedJobs + "/acknowledge").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.acknowledgedBy").value("admin"));
        jdbc.update("delete from ops_backup_run where run_ref = 'BK-TEST-1'");
        jdbc.update("delete from ops_job_run where run_ref = 'JOB-ALERT-TEST'");
        jdbc.update("delete from ops_job_run where status = 'FAILED'");
        mockMvc.perform(post("/ops/alerts/check").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.alerts[?(@.ruleCode == 'BACKUP_FAILED')].status").value(hasItem("RESOLVED")))
                .andExpect(jsonPath("$.alerts[?(@.ruleCode == 'FAILED_JOBS')].status").value(hasItem("RESOLVED")));
    }

    // ── NS-REL-001 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void featureFlagsAreEnforcedByProductAndRoleAndListedInTheManifest() throws Exception {
        try {
            mockMvc.perform(get("/me/features").with(signedIn("customer", "password")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.flags['portal.quote'].enabled").value(true));
            mockMvc.perform(json(put("/admin/feature-flags/portal.quote"), "compliance", "{\"enabled\":false,"
                            + "\"reason\":\"Auditors may not switch features\"}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(json(put("/admin/feature-flags/portal.quote"), "admin", "{\"products\":[\"No Such Product\"],"
                            + "\"reason\":\"Staged launch of one product only\"}"))
                    .andExpect(status().isBadRequest());
            mockMvc.perform(json(put("/admin/feature-flags/portal.quote"), "admin", "{\"enabled\":true,"
                            + "\"products\":[\"Family Funeral\"],\"reason\":\"Staged launch of one product only\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.products[0]").value("Family Funeral"));
            mockMvc.perform(get("/me/features").with(signedIn("customer", "password")))
                    .andExpect(jsonPath("$.flags['portal.quote'].products[0]").value("Family Funeral"));
            mockMvc.perform(json(post("/portfolio/shop/quote"), "customer", "{\"product\":\"Term Life\",\"tier\":\"Bronze\"}"))
                    .andExpect(status().isForbidden());
            int allowed = mockMvc.perform(json(post("/portfolio/shop/quote"), "customer",
                    "{\"product\":\"Family Funeral\"}")).andReturn().getResponse().getStatus();
            assertThat(allowed).isNotEqualTo(403);

            mockMvc.perform(json(put("/admin/feature-flags/reports.export"), "admin", "{\"roles\":[\"Compliance & Auditor\"],"
                            + "\"reason\":\"Only auditors take data out\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(json(post("/reports/exports"), "admin", "{\"kind\":\"SECTION\",\"key\":\"portfolio\"}"))
                    .andExpect(status().isForbidden());
            int auditor = mockMvc.perform(json(post("/reports/exports"), "compliance", "{\"kind\":\"SECTION\","
                    + "\"key\":\"portfolio\"}")).andReturn().getResponse().getStatus();
            assertThat(auditor).isNotEqualTo(403);
            mockMvc.perform(get("/me/features").with(signedIn("admin", "password")))
                    .andExpect(jsonPath("$.flags['reports.export'].enabled").value(false));

            mockMvc.perform(get("/admin/release-manifest").with(signedIn("admin", "password")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.templates.messageTemplates").isArray())
                    .andExpect(jsonPath("$.templates.messageTemplates[0].code").isNotEmpty())
                    .andExpect(jsonPath("$.providerContracts[*].code", hasItem("BANK_PAYMENTS")))
                    .andExpect(jsonPath("$.configuration.featureFlags[?(@.key == 'reports.export')].roles")
                            .value(hasItem("Compliance & Auditor")))
                    .andExpect(jsonPath("$.signature").isNotEmpty());
            assertThat(jdbc.queryForObject("select count(*) from audit_evidence where action = 'Feature flag changed'",
                    Integer.class)).isGreaterThanOrEqualTo(2);
        } finally {
            jdbc.update("update ops_feature_flag set enabled = true, products = null, roles = null");
        }
    }

    @Test
    void everyInForceProductVersionStillPricesAndReadsWithThisRelease() throws Exception {
        List<Map<String, Object>> inForce = jdbc.queryForList("select distinct p.product from ins_policy p where p.status"
                + " in ('Active', 'Grace')");
        assertThat(inForce).isNotEmpty();
        int checked = 0;
        for (Map<String, Object> row : inForce) {
            String product = (String) row.get("PRODUCT");
            List<String> tiers = jdbc.queryForList("select t.name from ins_cover_tier t join ins_product p on p.id ="
                    + " t.product_id where p.name = ? order by t.display_order", String.class, product);
            List<Integer> versions = jdbc.queryForList("select version_no from ins_product_version where product_name = ?"
                    + " and approval_status = 'APPROVED'", Integer.class, product);
            // NS-SH03-001 (ws4): a price names its effective date and currency; this release's, as a screen sends them.
            String inForceInputs = mockMvc.perform(get("/portfolio/pricing-inputs").param("product", product)
                    .with(signedIn("admin", "password"))).andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString();
            String dateAndCurrency = ",\"effectiveDate\":\"" + JsonPath.read(inForceInputs, "$.effectiveDate")
                    + "\",\"currency\":\"" + JsonPath.read(inForceInputs, "$.currency") + "\"";
            for (Integer version : versions.isEmpty() ? java.util.Collections.<Integer>singletonList(null) : versions) {
                String body = "{\"product\":\"" + product + "\",\"dateOfBirth\":\"1985-06-15\"" + dateAndCurrency
                        + (tiers.isEmpty() ? "" : ",\"tier\":\"" + tiers.get(0) + "\"")
                        + (version == null ? "" : ",\"productVersion\":" + version) + "}";
                int answer = mockMvc.perform(json(post("/portfolio/calculation-test"), "admin", body))
                        .andReturn().getResponse().getStatus();
                assertThat(answer).as("pricing %s version %s", product, version).isIn(200, 422);
                checked++;
            }
        }
        for (String ref : jdbc.queryForList("select record_ref from ins_policy where status in ('Active', 'Grace')",
                String.class)) {
            mockMvc.perform(get("/portfolio/policies/" + ref + "/terms").with(signedIn("admin", "password")))
                    .andExpect(status().isOk());
        }
        assertThat(checked).isPositive();
    }

    // ── NS-MIG-001 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void openingPositionsLoadWithFinancialControlTotalsThatMustBalance() throws Exception {
        String policy = jdbc.queryForObject("select min(record_ref) from ins_policy where status = 'Active'", String.class);
        // A batch whose rows do not add up to its declared control total is never committed.
        String broken = stage("POLICY_BALANCE", "BAL-BROKEN", "{\"rowCount\":1,\"total\":\"999.00\"}",
                "[{\"legacyId\":\"OB-1\",\"policyRef\":\"" + policy + "\",\"paidToDate\":\"2026-10-31\","
                        + "\"arrearsAmount\":\"120.00\",\"suspenseAmount\":\"15.50\"}]");
        assertThat((String) JsonPath.read(broken, "$.status")).isEqualTo("CONTROL_BREAK");
        mockMvc.perform(post("/migration/batches/" + JsonPath.read(broken, "$.ref") + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andExpect(status().isConflict());

        String balance = commit(stage("POLICY_BALANCE", "BAL-1", "{\"rowCount\":1,\"total\":\"135.50\"}",
                "[{\"legacyId\":\"OB-1\",\"policyRef\":\"" + policy + "\",\"paidToDate\":\"2026-10-31\","
                        + "\"arrearsAmount\":\"120.00\",\"suspenseAmount\":\"15.50\"}]"));
        assertThat((Boolean) JsonPath.read(balance, "$.reconciliation.controlTotals.balanced")).isTrue();
        assertThat((Boolean) JsonPath.read(balance, "$.reconciliation.balanced")).isTrue();
        assertThat(jdbc.queryForObject("select next_premium_due from ins_policy where record_ref = ?", java.sql.Date.class,
                policy).toLocalDate()).isEqualTo(LocalDate.of(2026, 11, 1));

        String schedule = commit(stage("PREMIUM_SCHEDULE", "SCH-1", "{\"rowCount\":2,\"total\":\"200.00\"}",
                "[{\"legacyId\":\"IN-1\",\"policyRef\":\"" + policy + "\",\"periodStart\":\"2001-01-01\",\"periodEnd\":"
                        + "\"2001-01-31\",\"amount\":\"100.00\",\"status\":\"PAID\"},{\"legacyId\":\"IN-2\",\"policyRef\":\""
                        + policy + "\",\"periodStart\":\"2001-02-01\",\"periodEnd\":\"2001-02-28\",\"amount\":\"100.00\"}]"));
        assertThat((Boolean) JsonPath.read(schedule, "$.reconciliation.controlTotals.balanced")).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from bil_allocation where source_type = 'MIGRATION' and policy_ref = ?",
                Integer.class, policy)).isEqualTo(1);

        commit(stage("COVER_HISTORY", "COV-1", "{\"rowCount\":1}", "[{\"legacyId\":\"CV-1\",\"policyRef\":\"" + policy
                + "\",\"coverStatus\":\"IN_COVER\",\"contractStatus\":\"Active\",\"startedOn\":\"2001-01-01\","
                + "\"endedOn\":\"2001-06-30\",\"reason\":\"Legacy first term\"}]"));
        assertThat(jdbc.queryForObject("select count(*) from pol_cover_episode where policy_ref = ? and started_on = ?",
                Integer.class, policy, java.sql.Date.valueOf("2001-01-01"))).isEqualTo(1);

        commit(stage("BENEFIT_COUNTER", "CNT-1", "{\"total\":\"2500.00\"}", "[{\"legacyId\":\"BC-1\",\"policyRef\":\""
                + policy + "\",\"usedAmount\":\"2500.00\"}]"));
        assertThat(jdbc.queryForObject("select sum(amount) from clm_limit_entry where policy_ref = ? and entry = 'CONSUMED'"
                + " and claim_ref like 'MIG-%'", BigDecimal.class, policy)).isEqualByComparingTo("2500.00");

        String scheme = commit(stage("SCHEME", "GRP-1", "{\"rowCount\":1}", "[{\"legacyId\":\"LS-1\",\"name\":"
                + "\"Legacy Mining Co\",\"sector\":\"Mining\",\"inceptionDate\":\"2026-01-01\",\"renewalDate\":"
                + "\"2027-01-01\",\"categories\":[{\"code\":\"ALL\",\"name\":\"All staff\",\"benefitBasis\":"
                + "\"SALARY_MULTIPLE\",\"salaryMultiple\":3,\"freeCoverLimit\":1000000,\"ratePerMille\":2.5,"
                + "\"minEntryAge\":18,\"maxEntryAge\":65}]}]"));
        String schemeRef = JsonPath.read(scheme, "$.rows[0].targetRef");
        assertThat(jdbc.queryForObject("select scheme_status from ins_scheme where record_ref = ?", String.class, schemeRef))
                .isEqualTo("ACTIVE");

        // The second member's legacy cover does not match the category formula: the load shows the break.
        String members = commit(stage("MEMBER", "MEM-1", "{\"rowCount\":2,\"total\":\"310000.00\"}",
                "[{\"legacyId\":\"LM-1\",\"schemeLegacyId\":\"LS-1\",\"categoryCode\":\"ALL\",\"memberKey\":\"E001\","
                        + "\"firstName\":\"Kabo\",\"lastName\":\"Sello\",\"dateOfBirth\":\"1980-03-01\",\"joinDate\":"
                        + "\"2026-01-01\",\"salary\":\"50000.00\",\"coverAmount\":\"150000.00\"},{\"legacyId\":\"LM-2\","
                        + "\"schemeLegacyId\":\"LS-1\",\"categoryCode\":\"ALL\",\"memberKey\":\"E002\",\"firstName\":"
                        + "\"Mpho\",\"lastName\":\"Dintwa\",\"dateOfBirth\":\"1982-07-01\",\"joinDate\":\"2026-01-01\","
                        + "\"salary\":\"50000.00\",\"coverAmount\":\"160000.00\"}]"));
        assertThat((Boolean) JsonPath.read(members, "$.reconciliation.controlTotals.extractMatchesDeclared")).isTrue();
        assertThat((Boolean) JsonPath.read(members, "$.reconciliation.controlTotals.balanced")).isFalse();
        assertThat(new BigDecimal(JsonPath.read(members, "$.reconciliation.controlTotals.loadedDifference").toString()))
                .isEqualByComparingTo("-10000.00");
        assertThat(jdbc.queryForObject("select count(*) from grp_member_cover c join grp_member m on m.id = c.member_id"
                + " where m.member_key in ('E001', 'E002') and c.change_type = 'MIGRATED'", Integer.class)).isEqualTo(2);
    }

    // ── NS-NFR-009 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void theExitExportIsAScopedChecksummedAndReconciledPackage() throws Exception {
        String product = jdbc.queryForObject("select min(product) from ins_policy where status = 'Active'", String.class);
        mockMvc.perform(json(post("/platform/exit-export"), "compliance", "{\"reason\":\"Auditor may not take it\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/platform/exit-export"), "admin", "{\"reason\":\"short\"}"))
                .andExpect(status().isBadRequest());
        var response = mockMvc.perform(json(post("/platform/exit-export"), "admin", "{\"reason\":\"Exit rehearsal for "
                        + product + "\",\"products\":[\"" + product + "\"]}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        byte[] zip = response.getContentAsByteArray();
        assertThat(response.getHeader("X-Package-Sha256")).isEqualTo(sha256(zip));
        assertThat(response.getHeader("X-Reconciled")).isEqualTo("true");
        Map<String, byte[]> files = unzip(zip);
        assertThat(files).containsKeys("records/policies.csv", "records/customers.csv", "records/claims.csv",
                "relationships/policy_customer.csv", "configuration/products.csv", "configuration/roles_permissions.csv",
                "audit/audit_evidence.csv", "documents/index.json", "manifest.json", "reconciliation.json");
        String manifest = new String(files.get("manifest.json"), StandardCharsets.UTF_8);
        List<Map<String, Object>> listed = JsonPath.read(manifest, "$.files");
        for (Map<String, Object> f : listed) {
            assertThat(sha256(files.get((String) f.get("path")))).as((String) f.get("path")).isEqualTo(f.get("sha256"));
        }
        String policies = new String(files.get("records/policies.csv"), StandardCharsets.UTF_8);
        assertThat(policies.lines().skip(1)).allMatch(line -> line.contains(product));
        assertThat(policies).doesNotContain("password");
        String reconciliation = new String(files.get("reconciliation.json"), StandardCharsets.UTF_8);
        assertThat((Boolean) JsonPath.read(reconciliation, "$.reconciled")).isTrue();
        List<Object> premium = JsonPath.read(reconciliation, "$.records[?(@.file == 'records/policies.csv')].exportedTotal");
        assertThat(premium).hasSize(1);
        mockMvc.perform(get("/platform/exit-exports").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].recordRef").value(response.getHeader("X-Export-Ref")))
                .andExpect(jsonPath("$[0].reconciled").value(true));
    }

    // ── NS-SH09A-004 / NS-SH09B-006 ──────────────────────────────────────────────────────────────────

    @Test
    void inboundAttachmentsAreValidatedAndQuarantinedAndFollowTheVerifiedSender() throws Exception {
        String pdf = Base64.getEncoder().encodeToString("%PDF-1.4\n1 0 obj << >> endobj\n%%EOF".getBytes(StandardCharsets.ISO_8859_1));
        String eicar = Base64.getEncoder().encodeToString(("%PDF-1.4\nX5O!P%@AP[4\\PZX54(P^)7CC)7}$"
                + "EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*").getBytes(StandardCharsets.ISO_8859_1));
        String exe = Base64.getEncoder().encodeToString("MZ\u0090\u0000binary".getBytes(StandardCharsets.ISO_8859_1));
        String body = "{\"providerMessageId\":\"att-in-1\",\"channel\":\"EMAIL\",\"from\":\"stranger@example.org\","
                + "\"text\":\"Please find my documents\",\"attachments\":[{\"fileName\":\"statement.pdf\",\"contentType\":"
                + "\"application/pdf\",\"contentBase64\":\"" + pdf + "\"},{\"fileName\":\"virus.pdf\",\"contentBase64\":\""
                + eicar + "\"},{\"fileName\":\"setup.exe\",\"contentBase64\":\"" + exe + "\"},{\"fileName\":\"x.pdf\","
                + "\"contentBase64\":\"%%%not base64%%%\"}]}";
        mockMvc.perform(post("/integration/messaging/inbound").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Nsure-Signature", "sha256=" + hmac(body)).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TRIAGE"));
        Long inbound = jdbc.queryForObject("select id from com_inbound where provider_message_id = 'att-in-1'", Long.class);
        String attachments = mockMvc.perform(get("/communications/inbound/" + inbound + "/attachments")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(4))
                .andExpect(jsonPath("$[0].outcome").value("QUARANTINED"))
                .andExpect(jsonPath("$[0].quarantineStatus").value("PENDING"))
                .andExpect(jsonPath("$[0].ownerKind").value("INBOUND"))
                .andExpect(jsonPath("$[1].outcome").value("QUARANTINED"))
                .andExpect(jsonPath("$[1].quarantineStatus").value("REJECTED"))
                .andExpect(jsonPath("$[2].outcome").value("REFUSED"))
                .andExpect(jsonPath("$[2].reason").value("Only PDF, JPG and PNG files can be uploaded."))
                .andExpect(jsonPath("$[3].outcome").value("REFUSED"))
                .andReturn().getResponse().getContentAsString();
        Integer upload = JsonPath.read(attachments, "$[0].uploadId");

        // Not releasable while the sender is unverified.
        mockMvc.perform(json(post("/portfolio/document-quarantine/" + upload + "/release"), "admin",
                        "{\"note\":\"Opened and checked the statement\"}"))
                .andExpect(status().isConflict());

        // Verified and linked: the held attachment becomes the case's pending evidence, released by a person.
        String customer = jdbc.queryForObject("select min(record_ref) from ins_customer", String.class);
        String method = "Called back on the registered number";
        mockMvc.perform(json(post("/communications/inbound/" + inbound + "/assign"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"method\":\"" + method + "\",\"note\":\"Confirmed by phone\"}"))
                .andExpect(status().isOk());
        String caseRef = jdbc.queryForObject("select case_ref from com_inbound where id = ?", String.class, inbound);
        assertThat(jdbc.queryForObject("select owner_kind || ':' || owner_ref from doc_quarantine where id = ?", String.class,
                upload)).isEqualTo("SERVICE_CASE:" + caseRef);
        mockMvc.perform(json(post("/portfolio/document-quarantine/" + upload + "/release"), "admin",
                        "{\"note\":\"Opened and checked the statement\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from svc_case_document where case_ref = ? and upload_id = ?",
                Integer.class, caseRef, upload)).isEqualTo(1);
    }

    // ── NS-NFR-010 ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void outboundCallsAreBoundedRetriedOnlyWhenIdempotentAndBreakTheCircuit() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow", exchange -> {
            hits.incrementAndGet();
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/ok", exchange -> {
            exchange.getResponseHeaders().add("X-Ack-Ref", "ACK-42");
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            OutboundHttp http = new OutboundHttp(500, 300, 2, 10, 2, 60);
            assertThat(http.postJson("PARTNER_WEBHOOKS", URI.create(base + "/ok"), "{}", Map.of(), true).ackRef())
                    .isEqualTo("ACK-42");

            long t0 = System.nanoTime();
            assertThatThrownBy(() -> http.postJson("PARTNER_WEBHOOKS", URI.create(base + "/slow"), "{}", Map.of(), true))
                    .isInstanceOf(InterfaceUnavailableException.class)
                    .hasMessageContaining("2 attempt(s)").hasMessageContaining("no answer within 300 ms");
            assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(1_500);
            assertThat(hits.get()).isEqualTo(2);

            // A non-idempotent call is never retried; the second consecutive failure opens the circuit.
            assertThatThrownBy(() -> http.postJson("PARTNER_WEBHOOKS", URI.create(base + "/slow"), "{}", Map.of(), false))
                    .hasMessageContaining("1 attempt(s)");
            assertThat(hits.get()).isEqualTo(3);
            assertThatThrownBy(() -> http.postJson("PARTNER_WEBHOOKS", URI.create(base + "/ok"), "{}", Map.of(), true))
                    .isInstanceOf(InterfaceUnavailableException.class).hasMessageContaining("circuit open");
            // Another provider is not affected by this one's outage.
            assertThat(http.postJson("REINSURER", URI.create(base + "/ok"), "{}", Map.of(), true).status()).isEqualTo(202);
        } finally {
            server.stop(0);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private String stage(String type, String batchId, String control, String rows) throws Exception {
        return mockMvc.perform(json(post("/migration/batches"), "admin", "{\"entityType\":\"" + type + "\","
                        + "\"sourceSystem\":\"LEGACY\",\"externalBatchId\":\"" + batchId + "\",\"control\":" + control
                        + ",\"rows\":" + rows + "}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String commit(String staged) throws Exception {
        assertThat((Integer) JsonPath.read(staged, "$.reconciliation.rejected")).as(staged).isZero();
        return mockMvc.perform(post("/migration/batches/" + JsonPath.read(staged, "$.ref") + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMMITTED"))
                .andReturn().getResponse().getContentAsString();
    }

    private long unpostedEvent(LocalDateTime occurred) {
        String id = java.util.UUID.randomUUID().toString();
        jdbc.update("insert into int_outbox_event (event_id, event_type, aggregate_ref, payload, correlation_id,"
                + " published_by, occurred_at) values (?, 'PremiumCollected', 'POL-TEST', '{}', ?, 'test', ?)", id, id,
                Timestamp.valueOf(occurred));
        long event = jdbc.queryForObject("select id from int_outbox_event where event_id = ?", Long.class, id);
        jdbc.update("insert into int_event_delivery (outbox_event_id, handler_name, status, attempts, next_attempt_at,"
                + " updated_at) values (?, 'finance.subledger', 'PENDING', 0, ?, ?)", event, Timestamp.valueOf(occurred),
                Timestamp.valueOf(occurred));
        return event;
    }

    private int created(LocalDateTime since) {
        return jdbc.queryForObject("select count(*) from bil_instalment where created_at >= ? and created_by = 'system'",
                Integer.class, Timestamp.valueOf(since));
    }

    /** A paid policy whose next premium fell due five days ago, so the billing run issues it. */
    private String duePolicy(String name, String phone) throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                                "{\"name\":\"" + name + "\",\"email\":\"" + phone.replaceAll("\\D", "") + "@example.com\","
                                        + "\"phone\":\"" + phone + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"Term Life\",\"amount\":20000,\"premium\":50}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", "{\"method\":\"Bank EFT\"}"))
                .andExpect(status().isOk());
        jdbc.update("update ins_policy set next_premium_due = ? where record_ref = ?", LocalDate.now().minusDays(5), policy);
        return policy;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String hmac(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("local-messaging-webhook-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws Exception {
        Map<String, byte[]> out = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.put(e.getName(), in.readAllBytes());
            }
        }
        return out;
    }
}
