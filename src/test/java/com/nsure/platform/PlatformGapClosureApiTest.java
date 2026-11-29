package com.nsure.platform;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.nsure.common.PartyReassignment;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.integration.OutboxDispatcher;
import com.nsure.support.ModuleTestUsers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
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
 * The platform gaps of workstream 5: versioned API (NS-SH12-001, API-EX), interface contracts (NS-SH12-006), manifests
 * for every batch type (NS-SH12-002), enforced workflow definitions (NS-SH10-001), reporting dimensions and journey
 * KPIs (NS-SH13-002, BP-KPI), versioned extract templates, as-of and schedules (NS-SH13-006, EXT-ACT), posting of
 * approved actuarial results (RFP-IFRS), party merge through domain services (NS-ARC-002), effective dating
 * (NS-DAT-002), money rounding (NS-DAT-003), approval impact (NS-UX-004) and assistant portfolio scope (NS-AIG-002).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-ws5-platform;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class PlatformGapClosureApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    Outbox outbox;
    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    ExtractTemplates templates;
    @Autowired
    List<PartyReassignment> reassignments;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void provisionModuleUsers() {
        ModuleTestUsers.provision(jdbc);
    }

    // ── NS-SH12-001 / API-EX ──────────────────────────────────────────────────────────────────────

    @Test
    void everyEndpointIsServedUnderV1AndTheOpenApiNamesIt() throws Exception {
        mockMvc.perform(get("/v1/me").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(header().string("Nsure-Api-Version", "1"))
                .andExpect(jsonPath("$.username").value("admin"));
        mockMvc.perform(get("/me").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(header().string("Nsure-Api-Version", "1"));
        // The same access rule applies to both forms.
        mockMvc.perform(get("/v1/integration/contracts").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/v2/me").with(signedIn("admin", "password")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("API_VERSION_NOT_SUPPORTED"));
        mockMvc.perform(json(post("/v1/integration/contracts/payment.callback/validation"), "ops",
                        "{\"payload\":{\"provider\":\"OrangeMoney\",\"providerTransactionId\":\"T-1\",\"policyRef\":"
                                + "\"POL-1\",\"amount\":\"10.00\",\"status\":\"SETTLED\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.mapped.providerReference").value("T-1"));
        String docs = mockMvc.perform(get("/v3/api-docs").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(docs, "$.servers[0].url")).isEqualTo("/v1");
        assertThat(JsonPath.<String>read(docs, "$.info.version")).isEqualTo("v1");
    }

    // ── NS-SH12-006 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void contractVersionsAreBackwardCompatibleApprovedBySomeoneElseAndEnforced() throws Exception {
        String contracts = ok(get("/integration/contracts"), "ops", null);
        assertThat(JsonPath.<List<String>>read(contracts, "$[*].code")).contains("census.batch", "batch.manifest",
                "payment.callback", "outbound.event-envelope");
        // Contract test: every active contract's sample satisfies its own version.
        for (String code : List.of("census.batch", "batch.manifest", "payment.callback", "outbound.event-envelope")) {
            String sample = mapper.writeValueAsString(JsonPath.read(ok(get("/integration/contracts/" + code), "ops",
                    null), "$.active.sample"));
            mockMvc.perform(json(post("/integration/contracts/" + code + "/validation"), "ops",
                            "{\"payload\":" + sample + "}"))
                    .andExpect(jsonPath("$.valid").value(true));
        }
        mockMvc.perform(json(post("/integration/contracts/payment.callback/validation"), "ops",
                        "{\"payload\":{\"provider\":\"OM\",\"amount\":\"ten\"}}"))
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.errors").value(hasItem("amount: must be number")))
                .andExpect(jsonPath("$.errors").value(hasItem("status: required")));
        String fields = "[{\"path\":\"provider\",\"type\":\"string\",\"required\":true},"
                + "{\"path\":\"providerTransactionId\",\"type\":\"string\",\"required\":true},"
                + "{\"path\":\"policyRef\",\"type\":\"string\",\"required\":true},"
                + "{\"path\":\"amount\",\"type\":\"number\",\"required\":true},"
                + "{\"path\":\"currency\",\"type\":\"string\"},{\"path\":\"method\",\"type\":\"string\"},"
                + "{\"path\":\"status\",\"type\":\"string\",\"required\":true}";
        String sample = "{\"provider\":\"OM\",\"providerTransactionId\":\"T\",\"policyRef\":\"P\",\"amount\":\"1\","
                + "\"status\":\"SETTLED\",\"channel\":\"USSD\"}";
        // Breaking: a new required field, and a removed field.
        mockMvc.perform(json(post("/integration/contracts/payment.callback/versions"), "ops",
                        "{\"fields\":" + fields + ",{\"path\":\"channel\",\"type\":\"string\",\"required\":true}],"
                                + "\"sample\":" + sample + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("channel is new and required")));
        mockMvc.perform(json(post("/integration/contracts/payment.callback/versions"), "ops",
                        "{\"fields\":[{\"path\":\"provider\",\"type\":\"string\",\"required\":true}],"
                                + "\"sample\":{\"provider\":\"OM\"}}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("amount removed")));
        // Compatible: a new optional field.
        mockMvc.perform(json(post("/integration/contracts/payment.callback/versions"), "ops",
                        "{\"description\":\"Adds the payment channel\",\"fields\":" + fields
                                + ",{\"path\":\"channel\",\"type\":\"string\"}],\"sample\":" + sample + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.status").value("DRAFT"));
        mockMvc.perform(post("/integration/contracts/payment.callback/versions/2/approval")
                        .with(signedIn("ops", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/integration/contracts/payment.callback/versions/2/approval")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(jdbc.queryForObject("select status from int_contract where contract_code = 'payment.callback' and"
                + " version_no = 1", String.class)).isEqualTo("SUPERSEDED");

        // Enforced on the way out: a partner webhook records the envelope contract version it was sent under.
        tx.executeWithoutResult(s -> outbox.publish(Events.POLICY_ISSUED, "POL-WS5", Map.of("policyRef", "POL-WS5",
                "product", "Tap Cover"), "admin"));
        dispatcher.dispatch();
        assertThat(jdbc.queryForObject("select contract_version from int_outbound_message where aggregate_ref ="
                + " 'POL-WS5' and handler_name = 'partner.webhooks'", String.class))
                .isEqualTo("outbound.event-envelope v1");
        // And on the way in: a census payload missing a required manifest field is rejected with the contract named.
        String scheme = jdbc.queryForList("select record_ref from ins_scheme order by id", String.class).get(0);
        String csv = "memberKey,firstName,lastName,dateOfBirth,gender,salary,category,action";
        String census = mockMvc.perform(json(post("/integration/batches/census"), "grpadmin", "{\"schemeRef\":\""
                        + scheme + "\",\"csv\":\"" + csv + "\",\"manifest\":{\"schemaVersion\":\"census-1\","
                        + "\"externalBatchId\":\"HR-WS5\",\"recordCount\":0,\"controlTotal\":\"0\",\"checksum\":\""
                        + sha256(csv) + "\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(census).contains("Contract census.batch: manifest.source: required");
    }

    // ── NS-SH12-002 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void otherInboundBatchTypesAndEveryOutboundBatchCarryAManifest() throws Exception {
        int n = SEQ.incrementAndGet();
        String rows = "[{\"legacyId\":\"WS5-B" + n + "\",\"name\":\"Batch Person " + n + "\",\"email\":\"ws5-batch-" + n
                + "@example.com\",\"phone\":\"+267 71 500 0" + (10 + n) + "\"}]";
        String good = manifest("migration-1", "MIG-WS5-" + n, 1, "1", sha256(compact(rows)));
        String receipt = mockMvc.perform(json(post("/integration/batches/migration"), "admin",
                        "{\"entityType\":\"CUSTOMER\",\"rows\":" + rows + ",\"manifest\":" + good + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("STAGED"))
                .andExpect(jsonPath("$.batchType").value("MIGRATION"))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(receipt, "$.stagedRef")).startsWith("MIG");
        mockMvc.perform(json(post("/integration/batches/migration"), "admin",
                        "{\"entityType\":\"CUSTOMER\",\"rows\":" + rows + ",\"manifest\":"
                                + manifest("migration-1", "MIG-WS5-X" + n, 2, "2", "0".repeat(64)) + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.problems").value(hasItem(containsString("declares 2 record(s)"))))
                .andExpect(jsonPath("$.problems").value(hasItem(containsString("checksum does not match"))));
        mockMvc.perform(json(post("/integration/batches/unknown"), "admin", "{\"rows\":[],\"manifest\":{}}"))
                .andExpect(status().isNotFound());
        // The sender needs the batch type's own permission.
        mockMvc.perform(json(post("/integration/batches/migration"), "grpadmin",
                        "{\"entityType\":\"CUSTOMER\",\"rows\":" + rows + ",\"manifest\":" + good + "}"))
                .andExpect(status().isForbidden());

        // Outbound: an extract run's manifest is kept and later changes to the batch show as not verified.
        String run = JsonPath.read(ok(post("/platform/extracts"), "admin", "{\"extractType\":\"CLAIMS\"}"), "$.ref");
        String manifests = ok(get("/integration/outbound-manifests").param("type", "DATA_EXTRACT"), "ops", null);
        assertThat(JsonPath.<List<Boolean>>read(manifests, "$[?(@.batchRef == '" + run + "')].verified"))
                .containsExactly(true);
        jdbc.update("update rpt_extract_run set checksum = ? where record_ref = ?", "f".repeat(64), run);
        mockMvc.perform(get("/integration/outbound-manifests/DATA_EXTRACT/" + run).with(signedIn("ops", "password")))
                .andExpect(jsonPath("$.verified").value(false));
    }

    // ── NS-SH10-001 ───────────────────────────────────────────────────────────────────────────────

    @Test
    void workflowEntryRulesRolesAuthorityAndEvidenceAreEnforced() throws Exception {
        mockMvc.perform(json(put("/ops/workflow/definitions/SERVICE_REQUEST"), "admin",
                        "{\"entryRule\":\"channel ~ PHONE\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(put("/ops/workflow/definitions/SERVICE_REQUEST"), "admin",
                        "{\"entryRule\":\"channel in PHONE,PORTAL; category != Fraud\",\"evidenceTypes\":\"ID_COPY\"}"))
                .andExpect(status().isOk());
        String customer = customer("Workflow Person");
        mockMvc.perform(json(post("/service/cases"), "service", "{\"customerRef\":\"" + customer
                        + "\",\"caseType\":\"SERVICE_REQUEST\",\"category\":\"Policy\",\"subject\":\"Address\","
                        + "\"channel\":\"EMAIL\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("entry criteria")));
        String sr = JsonPath.read(ok(post("/service/cases"), "service", "{\"customerRef\":\"" + customer
                + "\",\"caseType\":\"SERVICE_REQUEST\",\"category\":\"Policy\",\"subject\":\"Address\","
                + "\"channel\":\"PHONE\"}"), "$.case.ref");
        String code = jdbc.queryForList("select code from svc_resolution_code where active = 'Y' and case_type in"
                + " ('ALL', 'SERVICE_REQUEST') order by code", String.class).get(0);
        String resolve = "{\"resolution\":\"Address changed\",\"resolutionCode\":\"" + code + "\"}";
        mockMvc.perform(json(post("/service/cases/" + sr + "/resolve"), "service", resolve))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("ID_COPY")));
        jdbc.update("insert into svc_case_document (case_ref, document_type, file_name, content_type, size_bytes,"
                + " storage_path, sha256, uploaded_by, uploaded_at, channel, released_by, upload_id) values (?, 'ID_COPY',"
                + " 'id.pdf', 'application/pdf', 10, 'x', ?, 'service', CURRENT_TIMESTAMP, 'STAFF', 'admin', 1)", sr,
                "0".repeat(64));
        mockMvc.perform(json(post("/service/cases/" + sr + "/resolve"), "service", resolve))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.case.status").value("RESOLVED"));
        mockMvc.perform(json(put("/ops/workflow/definitions/SERVICE_REQUEST"), "admin",
                        "{\"entryRule\":\"channel in PORTAL,PHONE,EMAIL,WALK_IN,WHATSAPP\",\"evidenceTypes\":\"\"}"))
                .andExpect(status().isOk());

        // Authority limit: a manual journal above it goes to an escalation holder; the module action is refused.
        mockMvc.perform(json(put("/ops/workflow/definitions/MANUAL_JOURNAL"), "admin", "{\"authorityLimit\":\"100\"}"))
                .andExpect(status().isOk());
        jdbc.update("INSERT INTO app_role_permission (role_id, permission_id) SELECT r.id, p.id FROM app_role r JOIN"
                + " app_permission p ON p.code = 'APPROVE_JOURNAL' WHERE r.name = 'Test module role finance' AND NOT"
                + " EXISTS (SELECT 1 FROM app_role_permission x WHERE x.role_id = r.id AND x.permission_id = p.id)");
        String journal = JsonPath.read(ok(post("/finance/manual-journals"), "admin", "{\"description\":\"Large accrual\","
                + "\"reason\":\"Year-end accrual above the desk limit\",\"lines\":[{\"account\":\"5000\",\"debit\":"
                + "\"500.00\"},{\"account\":\"1000\",\"credit\":\"500.00\"}]}"), "$.ref");
        String queue = ok(get("/ops/queue"), "admin", null);
        assertThat(JsonPath.<List<Boolean>>read(queue, "$[?(@.key == 'MANUAL_JOURNAL:" + journal
                + "')].overAuthorityLimit")).containsExactly(true);
        mockMvc.perform(post("/finance/manual-journals/" + journal + "/approve").with(signedIn("finance", "password")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("authority limit")));
        mockMvc.perform(post("/finance/manual-journals/" + journal + "/approve").with(signedIn("secadmin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("POSTED"));
        mockMvc.perform(json(put("/ops/workflow/definitions/MANUAL_JOURNAL"), "admin", "{\"authorityLimit\":\"\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select count(*) from wf_definition_version where code = 'MANUAL_JOURNAL' and"
                + " authority_limit = 100", Integer.class)).isEqualTo(1);
    }

    // ── NS-SH13-002, BP-KPI ───────────────────────────────────────────────────────────────────────

    @Test
    void reportsFilterByProductVersionAndSchemeCategoryAndShowJourneyKpis() throws Exception {
        String report = ok(get("/reports/management").param("productVersion", "1").param("category", "STAFF"), "admin",
                null);
        assertThat(JsonPath.<List<String>>read(report, "$.filters")).contains("Product version v1",
                "Scheme category STAFF");
        assertThat(JsonPath.<List<String>>read(report, "$.dimensionValues.productVersions[*].value")).contains("1");
        assertThat(JsonPath.<List<String>>read(report, "$.sections[?(@.key == 'newbusiness')].metrics[*].label"))
                .contains("Quote to issue (average)", "Manual touches per policy");
        assertThat(JsonPath.<List<String>>read(report, "$.sections[?(@.key == 'individual')].breakdowns[*].title"))
                .contains("Sum assured in force by product version");
        assertThat(JsonPath.<List<String>>read(report, "$.sections[?(@.key == 'group')].breakdowns[*].title"))
                .contains("Cover by scheme category");
        mockMvc.perform(get("/reports/management").param("productVersion", "latest").with(signedIn("admin", "password")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/reports/drill").param("key", "group.members").param("category", "STAFF")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    // ── NS-SH13-006, EXT-ACT ──────────────────────────────────────────────────────────────────────

    @Test
    void extractTemplatesAreVersionedDataAndExtractsTakeAnAsOfDateAndASchedule() throws Exception {
        String list = ok(get("/platform/extract-templates"), "admin", null);
        assertThat(JsonPath.<List<String>>read(list, "$[?(@.kind == 'REGULATORY')].code"))
                .contains("REG-LIFE-INFORCE", "REG-CLAIMS-REGISTER");
        String customer = customer("Extract Person");
        String policy = migratedPolicy(customer, "WS5-EXT-" + SEQ.incrementAndGet());
        String regulatory = ok(post("/platform/extracts"), "admin", "{\"template\":\"REG-LIFE-INFORCE\"}");
        assertThat(JsonPath.<String>read(regulatory, "$.schemaVersion")).isEqualTo("reg-life-inforce-1");
        assertThat(JsonPath.<List<String>>read(regulatory, "$.rows[*].product")).contains("Tap Cover");
        assertThat(JsonPath.<Object>read(regulatory, "$.rows[0].policies")).isNotNull();
        // As of a date before the policy started, it is not in the extract; as of today it is.
        String early = ok(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\",\"asOf\":\"2024-01-01\"}");
        assertThat(JsonPath.<String>read(early, "$.asOf")).isEqualTo("2024-01-01");
        assertThat(JsonPath.<List<String>>read(early, "$.rows[*].policyRef")).doesNotContain(policy);
        assertThat(JsonPath.<List<String>>read(ok(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\"}"),
                "$.rows[*].policyRef")).contains(policy);
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\",\"asOf\":\""
                        + LocalDate.now().plusDays(5) + "\"}"))
                .andExpect(status().isUnprocessableEntity());
        // A new template version: proposed by one person, approved by another, then used by runs.
        mockMvc.perform(json(post("/platform/extract-templates/REG-CLAIMS-REGISTER/versions"), "admin",
                        "{\"definition\":{\"columns\":[\"claimRef\",\"nonsense\"]}}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/platform/extract-templates/REG-CLAIMS-REGISTER/versions"), "admin",
                        "{\"note\":\"Adds the policy reference\",\"definition\":{\"columns\":[\"claimRef\",\"policyRef\","
                                + "\"product\",\"status\",\"paidAmount\"]}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value("reg-claims-register-2"));
        mockMvc.perform(post("/platform/extract-templates/REG-CLAIMS-REGISTER/versions/2/approval")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/platform/extract-templates/REG-CLAIMS-REGISTER/versions/2/approval")
                        .with(signedIn("secadmin", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"template\":\"REG-CLAIMS-REGISTER\"}"))
                .andExpect(jsonPath("$.schemaVersion").value("reg-claims-register-2"))
                .andExpect(jsonPath("$.templateVersion").value(2));
        // A schedule runs as its owner with its as-of rule.
        String schedule = ok(post("/platform/extract-schedules"), "admin", "{\"template\":\"REG-LIFE-INFORCE\","
                + "\"frequency\":\"MONTHLY\",\"asOfRule\":\"PREVIOUS_MONTH_END\",\"periodRule\":\"NONE\"}");
        Integer id = JsonPath.read(schedule, "$.id");
        String ran = ok(post("/platform/extract-schedules/" + id + "/run"), "admin", null);
        assertThat(JsonPath.<String>read(ran, "$.run.asOf"))
                .isEqualTo(java.time.YearMonth.now().minusMonths(1).atEndOfMonth().toString());
        assertThat(jdbc.queryForObject("select schedule_id from rpt_extract_run where record_ref = ?", Long.class,
                (String) JsonPath.read(ran, "$.run.ref"))).isEqualTo(id.longValue());
        assertThat(templates.runDueSchedules()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("select next_run_on from rpt_extract_schedule where id = ?", java.sql.Date.class,
                id).toLocalDate()).isEqualTo(java.time.YearMonth.now().plusMonths(1).atDay(1));
    }

    // ── RFP-IFRS ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void approvedActuarialResultsPostTheirMovementsThroughApprovedPostingRules() throws Exception {
        String extract = JsonPath.read(ok(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\"}"), "$.ref");
        String first = submitAndApprove(extract, "1000.00");
        mockMvc.perform(json(post("/platform/actuarial-results/" + first + "/posting"), "admin", "{\"note\":\"x\"}"))
                .andExpect(status().isForbidden());
        ok(post("/platform/actuarial-results/" + first + "/posting"), "finance", "{\"note\":\"Month-end reserves\"}");
        mockMvc.perform(json(post("/platform/actuarial-results/" + first + "/posting"), "finance", "{}"))
                .andExpect(status().isConflict());
        dispatcher.dispatch();
        String posted = ok(get("/platform/actuarial-results/" + first), "admin", null);
        assertThat(JsonPath.<List<String>>read(posted, "$.journals[*].eventType")).contains("ActuarialReservesMovement");
        String second = submitAndApprove(extract, "1500.00");
        ok(post("/platform/actuarial-results/" + second + "/posting"), "finance", "{\"note\":\"Next month\"}");
        dispatcher.dispatch();
        String moved = ok(get("/platform/actuarial-results/" + second), "admin", null);
        assertThat(JsonPath.<String>read(moved, "$.postedFromRef")).isEqualTo(first);
        assertThat(JsonPath.<List<Number>>read(moved, "$.journals[*].amount"))
                .anySatisfy(a -> assertThat(new java.math.BigDecimal(a.toString())).isEqualByComparingTo("500"));
    }

    private String submitAndApprove(String extract, String amount) throws Exception {
        String ref = JsonPath.read(ok(post("/platform/actuarial-results"), "admin", "{\"extractRef\":\"" + extract
                + "\",\"resultType\":\"RESERVES\",\"valuationDate\":\"" + LocalDate.now().minusDays(1)
                + "\",\"basis\":\"Demo basis, model v1 " + amount + "\",\"controlTotal\":\"" + amount + "\",\"lines\":"
                + "[{\"product\":\"Tap Cover\",\"measure\":\"GROSS_RESERVE\",\"amount\":\"" + amount + "\"}]}"), "$.ref");
        ok(post("/platform/actuarial-results/" + ref + "/decision"), "secadmin", "{\"approve\":true,\"note\":\"Ok\"}");
        return ref;
    }

    // ── NS-ARC-002 ────────────────────────────────────────────────────────────────────────────────

    @Test
    void aPartyMergeMovesOtherModulesRecordsOnlyThroughThoseModules() throws Exception {
        String source = Files.readString(Path.of("src/main/java/com/nsure/portfolio/PartyService.java"));
        Pattern foreignWrite = Pattern.compile("(?i)(update|insert into|delete from)\\s+(bil_|uw_|crd_|svc_|com_|"
                + "payment_|ins_receipt|premium_payment|nb_quote)");
        assertThat(foreignWrite.matcher(source).find()).as("PartyService writes another module's table").isFalse();
        assertThat(reassignments.stream().map(r -> r.getClass().getPackageName().replace("com.nsure.", "")))
                .contains("collections", "underwriting", "credit", "servicedesk", "communication", "payment",
                        "portfolio");
        String keep = customer("Merge Keep");
        String gone = customer("Merge Gone");
        jdbc.update("delete from com_preference where customer_ref in (?, ?) and channel = 'SMS'", keep, gone);
        jdbc.update("insert into com_preference (customer_ref, channel, status, verified, updated_by, updated_at)"
                + " values (?, 'SMS', 'OPTED_IN', 'N', 'admin', CURRENT_TIMESTAMP)", gone);
        String request = JsonPath.read(ok(post("/portfolio/parties/merge-requests"), "admin", "{\"survivingRef\":\""
                + keep + "\",\"mergedRef\":\"" + gone + "\",\"reason\":\"Same person registered twice\"}"), "$.ref");
        ok(post("/portfolio/parties/merge-requests/" + request + "/approve"), "secadmin", "{\"note\":\"Checked\"}");
        assertThat(jdbc.queryForObject("select count(*) from com_preference where customer_ref = ? and channel = 'SMS'",
                Integer.class, keep)).isEqualTo(1);
    }

    // ── NS-DAT-002, NS-DAT-003 ────────────────────────────────────────────────────────────────────

    @Test
    void agreementVersionsNeverOverlapAndMoneyFollowsTheConfiguredPolicy() throws Exception {
        int n = SEQ.incrementAndGet();
        String agent = JsonPath.read(ok(post("/distribution/intermediaries"), "distribution", "{\"name\":\"Dated Agent "
                + n + "\",\"type\":\"AGENT\",\"licenceNumber\":\"WS5-" + n + "\",\"appointmentExpiry\":\""
                + LocalDate.now().plusYears(2) + "\"}"), "$.ref");
        LocalDate start = LocalDate.now().minusDays(30);
        String v1 = JsonPath.read(ok(post("/distribution/agreements"), "distribution", "{\"intermediaryRef\":\"" + agent
                + "\",\"clawbackMonths\":12,\"effectiveFrom\":\"" + start + "\"}"), "$.ref");
        ok(post("/distribution/agreements/" + v1 + "/activate"), "admin", null);
        String backdated = JsonPath.read(ok(post("/distribution/agreements"), "distribution", "{\"intermediaryRef\":\""
                + agent + "\",\"clawbackMonths\":6,\"effectiveFrom\":\"" + start.minusDays(10) + "\"}"), "$.ref");
        mockMvc.perform(post("/distribution/agreements/" + backdated + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("never overlap")));
        jdbc.update("delete from dist_agreement where record_ref = ?", backdated);
        String v2 = JsonPath.read(ok(post("/distribution/agreements"), "distribution", "{\"intermediaryRef\":\"" + agent
                + "\",\"clawbackMonths\":6,\"effectiveFrom\":\"" + LocalDate.now() + "\"}"), "$.ref");
        ok(post("/distribution/agreements/" + v2 + "/activate"), "admin", null);
        assertThat(jdbc.queryForObject("select effective_to from dist_agreement where record_ref = ?", java.sql.Date.class,
                v1).toLocalDate()).isEqualTo(LocalDate.now().minusDays(1));
        String check = ok(get("/platform/versioned-data"), "admin", null);
        assertThat(JsonPath.<List<Boolean>>read(check, "$[?(@.dataset == 'Commission agreements')].ok"))
                .containsExactly(true);
        assertThat(JsonPath.<List<String>>read(check, "$[*].recordedAt")).doesNotContainNull();

        mockMvc.perform(get("/public/money-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minorUnits").value(2))
                .andExpect(jsonPath("$.roundingMode").value("HALF_UP"))
                .andExpect(jsonPath("$.roundingStage").value("LINE"));
    }

    // ── NS-UX-004 ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void theApprovalInboxShowsBeforeAfterAndTheEffect() throws Exception {
        long superRole = jdbc.queryForObject("select id from app_role where name = 'Super Admin'", Long.class);
        String username = "impact" + SEQ.incrementAndGet();
        String pending = mockMvc.perform(json(post("/users"), "admin", "{\"username\":\"" + username
                        + "\",\"password\":\"password\",\"enabled\":true,\"roleIds\":[" + superRole + "]}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        Number id = JsonPath.read(pending, "$.commandId");
        String impact = ok(get("/audits/" + id + "/impact"), "secadmin", null);
        assertThat(JsonPath.<List<String>>read(impact, "$.changes[*].field")).contains("Username", "Roles", "Password");
        assertThat(JsonPath.<List<String>>read(impact, "$.changes[?(@.field == 'Roles')].after")).contains("Super Admin");
        assertThat(JsonPath.<List<String>>read(impact, "$.effects")).anySatisfy(e -> assertThat(e)
                .contains(username + " gains").contains("UPDATE_USER"));
        assertThat(impact).doesNotContain("$2");
        mockMvc.perform(get("/audits/" + id + "/impact").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
    }

    // ── NS-AIG-002 ────────────────────────────────────────────────────────────────────────────────

    @Test
    void assistantsOnlyReadRecordsInsideTheRequestersPortfolio() throws Exception {
        String kept = customer("Scope Kept");
        String hidden = customer("Scope Hidden");
        String keptClaim = migratedClaim(migratedPolicy(kept, "WS5-AK" + SEQ.incrementAndGet()));
        String hiddenClaim = migratedClaim(migratedPolicy(hidden, "WS5-AH" + SEQ.incrementAndGet()));
        mockMvc.perform(post("/platform/assistants/claim-summary/" + hiddenClaim).with(signedIn("assessor", "password")))
                .andExpect(status().isOk());
        ok(post("/portfolio-scopes"), "admin", "{\"username\":\"assessor\",\"kind\":\"CUSTOMER\",\"ref\":\"" + kept + "\"}");
        mockMvc.perform(post("/platform/assistants/claim-summary/" + hiddenClaim).with(signedIn("assessor", "password")))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/platform/assistants/claim-summary/" + keptClaim).with(signedIn("assessor", "password")))
                .andExpect(status().isOk());
        ok(post("/portfolio-scopes"), "admin", "{\"username\":\"onboarding\",\"kind\":\"CUSTOMER\",\"ref\":\"" + kept
                + "\"}");
        mockMvc.perform(post("/platform/assistants/risk-indicators/" + hidden).with(signedIn("onboarding", "password")))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/platform/assistants/risk-indicators/" + kept).with(signedIn("onboarding", "password")))
                .andExpect(status().isOk());
        jdbc.update("delete from sec_staff_scope where lower(username) in ('assessor', 'onboarding')");
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private String customer(String name) throws Exception {
        int n = SEQ.incrementAndGet();
        return JsonPath.read(ok(post("/portfolio/customers"), "admin", "{\"name\":\"" + name + " " + n
                + "\",\"email\":\"ws5-" + n + "@example.com\",\"phone\":\"+267 71 600 " + String.format("%03d", n)
                + "\"}"), "$.id");
    }

    private String migratedPolicy(String customerRef, String legacyPolicy) throws Exception {
        String legacyCustomer = "C-" + legacyPolicy;
        ok(post("/migration/external-ids"), "admin", "{\"system\":\"LEGACY-WS5\",\"entityType\":\"CUSTOMER\","
                + "\"externalId\":\"" + legacyCustomer + "\",\"entityRef\":\"" + customerRef + "\"}");
        String batch = JsonPath.read(ok(post("/migration/batches"), "admin", "{\"entityType\":\"POLICY\","
                + "\"sourceSystem\":\"LEGACY-WS5\",\"externalBatchId\":\"" + legacyPolicy + "\",\"rows\":[{\"legacyId\":\""
                + legacyPolicy + "\",\"customerLegacyId\":\"" + legacyCustomer + "\",\"product\":\"Tap Cover\","
                + "\"sumAssured\":\"5000\",\"premium\":\"25\",\"status\":\"Active\",\"inceptionDate\":\"2024-06-01\"}]}"),
                "$.ref");
        return JsonPath.read(ok(post("/migration/batches/" + batch + "/commit"), "secadmin", null), "$.rows[0].targetRef");
    }

    private String migratedClaim(String policyRef) throws Exception {
        String legacy = "CL-" + policyRef;
        String batch = JsonPath.read(ok(post("/migration/batches"), "admin", "{\"entityType\":\"CLAIM\",\"sourceSystem\":"
                + "\"LEGACY-WS5\",\"externalBatchId\":\"" + legacy + "\",\"rows\":[{\"legacyId\":\"" + legacy
                + "\",\"policyRef\":\"" + policyRef + "\",\"claimType\":\"Death\",\"amount\":\"1000\",\"status\":"
                + "\"Closed\"}]}"), "$.ref");
        return JsonPath.read(ok(post("/migration/batches/" + batch + "/commit"), "secadmin", null), "$.rows[0].targetRef");
    }

    private String manifest(String schema, String external, int count, String total, String checksum) {
        return "{\"schemaVersion\":\"" + schema + "\",\"source\":\"LEGACY-WS5\",\"externalBatchId\":\"" + external
                + "\",\"createdOn\":\"2026-11-20\",\"recordCount\":" + count + ",\"currency\":\"BWP\",\"controlTotal\":\""
                + total + "\",\"checksum\":\"" + checksum + "\"}";
    }

    private String compact(String json) throws Exception {
        return mapper.writeValueAsString(mapper.readTree(json));
    }

    private String ok(MockHttpServletRequestBuilder request, String user, String body) throws Exception {
        MockHttpServletRequestBuilder r = request.with(signedIn(user, "password"));
        if (body != null) {
            r = r.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mockMvc.perform(r).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
