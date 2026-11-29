package com.nsure.perf;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.config.Caches;
import com.nsure.reference.Gender;
import com.nsure.security.domain.AppUser;
import com.nsure.security.session.SessionTokenService;
import com.nsure.support.ModuleTestUsers;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Performance work (slow data loading): read caches that a write evicts at once, conditional GET with ETags, and the
 * list endpoints whose query count no longer grows with the number of rows (N+1 removed).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-perf;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@Import(PerformanceGapClosureApiTest.Counting.class)
class PerformanceGapClosureApiTest {

    @TestConfiguration
    static class Counting {
        @Bean
        static SqlCounter sqlCounter() {
            return new SqlCounter();
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    CacheManager caches;
    @Autowired
    EntityManager em;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    SessionTokenService sessions;
    @Autowired
    UserDetailsService users;

    @BeforeEach
    void provision() {
        ModuleTestUsers.provision(jdbc);
    }

    // ── read caches: a write is visible on the very next read ────────────────────────────────────────────────

    @Test
    void aPlanChangeIsVisibleInTheCachedCatalogueOnTheNextRead() throws Exception {
        assertThat(premium(read("admin", "/portfolio/products"), "Care Cash", "Gold")).isNotEqualTo(733);
        // The second read is served from the cache: no query beyond checking the caller's session.
        int signedInOnly = queries("/me");
        assertThat(queries("/portfolio/products")).isEqualTo(signedInOnly);
        assertThat(caches.getCache(Caches.PRODUCTS).get("staff")).isNotNull();
        read(null, "/public/products");
        read("admin", "/admin/rate-tables");
        read(null, "/reference/genders");
        assertThat(caches.getCache(Caches.RATE_TABLES).get("summaries")).isNotNull();

        send("admin", put("/portfolio/products/Care Cash/tiers/Gold"), "{\"cover\":2000,\"premium\":733}", 200);
        // A plan change evicts every catalogue view built from plans: products, rate tables, reference lists.
        assertThat(caches.getCache(Caches.RATE_TABLES).get("summaries")).isNull();
        assertThat(caches.getCache(Caches.REFERENCE).get("genders")).isNull();

        assertThat(premium(read("admin", "/portfolio/products"), "Care Cash", "Gold")).isEqualTo(733);
        String publicProducts = read(null, "/public/products");
        assertThat(JsonPath.<List<Object>>read(publicProducts,
                "$[?(@.name == 'Care Cash')].tiers[?(@.name == 'Gold')].premium")).containsExactly(733);
    }

    @Test
    void aRoleCreatedOrRegrantedIsVisibleInTheCachedRoleList() throws Exception {
        read("admin", "/roles");
        read("admin", "/permissions");
        send("admin", post("/roles"), "{\"name\":\"Cache visible role\",\"description\":\"perf test\"}", 201);
        assertThat(JsonPath.<List<String>>read(read("admin", "/roles"), "$[*].name")).contains("Cache visible role");

        Number permissionId = JsonPath.<List<Number>>read(read("admin", "/permissions"),
                "$[?(@.code == 'READ_REPORT')].id").get(0);
        String grouping = JsonPath.<List<String>>read(read("admin", "/permissions"),
                "$[?(@.code == 'READ_REPORT')].grouping").get(0);
        send("admin", put("/permissions/" + permissionId), "{\"grouping\":\"perf-cache\"}", 200);
        assertThat(JsonPath.<List<String>>read(read("admin", "/permissions"), "$[?(@.code == 'READ_REPORT')].grouping"))
                .containsExactly("perf-cache");
        send("admin", put("/permissions/" + permissionId), "{\"grouping\":\"" + grouping + "\"}", 200);
    }

    @Test
    void aProductConfigurationSaveIsVisibleInTheCachedList() throws Exception {
        String body = "{\"name\":\"%s\",\"code\":\"PF-01\",\"status\":\"Draft\",\"benefits\":[\"Death benefit\"],"
                + "\"channels\":[\"Customer portal\"],\"rules\":{\"ageBasis\":\"LAST_BIRTHDAY\"}}";
        String ref = JsonPath.read(send("admin", post("/portfolio/product-configs"), body.formatted("Perf Life"), 200), "$.id");
        assertThat(JsonPath.<List<String>>read(read("admin", "/portfolio/product-configs"),
                "$[?(@.id == '" + ref + "')].name")).containsExactly("Perf Life");
        send("admin", put("/portfolio/product-configs/" + ref), body.formatted("Perf Life Renamed"), 200);
        assertThat(JsonPath.<List<String>>read(read("admin", "/portfolio/product-configs"),
                "$[?(@.id == '" + ref + "')].name")).containsExactly("Perf Life Renamed");
    }

    @Test
    void aMetricProposalAndAnInterfaceSwitchMadeWithPlainSqlStillEvict() throws Exception {
        read("admin", "/platform/metrics");
        read("admin", "/reports/management");
        send("admin", post("/platform/metrics/claims_ratio/versions"),
                "{\"changeNote\":\"Cache eviction check on the dictionary\"}", 200);
        assertThat(JsonPath.<List<String>>read(read("admin", "/platform/metrics"),
                "$[?(@.key == 'claims_ratio' && @.changeNote == 'Cache eviction check on the dictionary')].status"))
                .containsExactly("PENDING_APPROVAL");

        read("ops", "/integration/interfaces");
        send("ops", put("/integration/interfaces/PARTNER_WEBHOOKS/availability"),
                "{\"available\":false,\"reason\":\"Cache eviction check\"}", 200);
        assertThat(JsonPath.<List<Boolean>>read(read("ops", "/integration/interfaces"),
                "$.interfaces[?(@.code == 'PARTNER_WEBHOOKS')].available")).containsExactly(false);
        send("ops", put("/integration/interfaces/PARTNER_WEBHOOKS/availability"),
                "{\"available\":true,\"reason\":\"Cache eviction check done\"}", 200);
        assertThat(JsonPath.<List<Boolean>>read(read("ops", "/integration/interfaces"),
                "$.interfaces[?(@.code == 'PARTNER_WEBHOOKS')].available")).containsExactly(true);
    }

    /** Any JPA write path evicts, not only the services that know about the cache. */
    @Test
    void referenceDataWrittenThroughAnyJpaPathIsVisibleOnTheNextRead() throws Exception {
        assertThat(JsonPath.<List<String>>read(read(null, "/reference/genders"), "$[*].name")).doesNotContain("Perf");
        Long id = tx.execute(s -> {
            try {
                Gender gender = Gender.class.getDeclaredConstructor().newInstance();
                java.lang.reflect.Field name = Gender.class.getDeclaredField("name");
                name.setAccessible(true);
                name.set(gender, "Perf");
                em.persist(gender);
                return gender.getId();
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
        });
        assertThat(JsonPath.<List<String>>read(read(null, "/reference/genders"), "$[*].name")).contains("Perf");
        tx.executeWithoutResult(s -> em.remove(em.find(Gender.class, id)));
        assertThat(JsonPath.<List<String>>read(read(null, "/reference/genders"), "$[*].name")).doesNotContain("Perf");
    }

    // ── conditional GET ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    void anUnchangedJsonReadIsAnswered304AndAChangedOneSendsTheNewBody() throws Exception {
        MockHttpServletResponse first = mvc.perform(get("/portfolio/products").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.ETAG))
                .andReturn().getResponse();
        String etag = first.getHeader(HttpHeaders.ETAG);
        // Authenticated data still never goes to a browser's disk cache.
        assertThat(first.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");

        MockHttpServletResponse again = mvc.perform(get("/portfolio/products").with(signedIn("admin", "password"))
                        .header(HttpHeaders.IF_NONE_MATCH, etag))
                .andExpect(status().isNotModified())
                .andReturn().getResponse();
        assertThat(again.getContentAsString()).isEmpty();

        send("admin", put("/portfolio/products/Care Cash/tiers/Silver"), "{\"cover\":1000,\"premium\":411}", 200);
        MockHttpServletResponse changed = mvc.perform(get("/portfolio/products").with(signedIn("admin", "password"))
                        .header(HttpHeaders.IF_NONE_MATCH, etag))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(changed.getHeader(HttpHeaders.ETAG)).isNotEqualTo(etag);
        assertThat(premium(changed.getContentAsString(), "Care Cash", "Silver")).isEqualTo(411);

        // Refusals and writes carry no ETag, and a stale tag never turns a refusal into a 304.
        mvc.perform(get("/portfolio/products").header(HttpHeaders.IF_NONE_MATCH, etag))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.ETAG));
        mvc.perform(get("/roles").with(signedIn("customer", "password")).header(HttpHeaders.IF_NONE_MATCH, etag))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ETAG));
        mvc.perform(put("/portfolio/products/Care Cash/tiers/Silver").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cover\":1000,\"premium\":412}"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.ETAG));
    }

    // ── N+1: list query counts do not grow with the rows ─────────────────────────────────────────────────────

    @Test
    void listEndpointsCostTheSameNumberOfQueriesWhateverTheNumberOfRows() throws Exception {
        String token = sessions.issue((AppUser) users.loadUserByUsername("admin")).token();
        List<String> lists = List.of("/portfolio/claims", "/portfolio/applications", "/portfolio/policies",
                "/portfolio/receipts", "/roles", "/admin/rate-tables");
        Map<String, Integer> before = new LinkedHashMap<>();
        Map<String, Integer> rowsBefore = new LinkedHashMap<>();
        for (String path : lists) {
            caches.getCacheNames().forEach(name -> caches.getCache(name).clear());
            before.put(path, queries(path));
            rowsBefore.put(path, rows(token, path));
        }
        // Double the claims, applications, policies and receipts, each copy with its own reference.
        cloneRows("ins_claim");
        cloneRows("ins_application");
        cloneRows("ins_policy");
        cloneRows("ins_receipt");
        Map<String, Integer> after = new LinkedHashMap<>();
        for (String path : lists) {
            caches.getCacheNames().forEach(name -> caches.getCache(name).clear());
            after.put(path, queries(path));
        }
        for (String path : List.of("/portfolio/claims", "/portfolio/applications", "/portfolio/policies",
                "/portfolio/receipts")) {
            assertThat(rows(token, path)).as(path + " rows").isEqualTo(rowsBefore.get(path) * 2);
        }
        assertThat(after).as("queries per request after doubling the rows").isEqualTo(before);
        // Absolute budgets (sign-in included), so a new per-row lookup fails here rather than in production.
        assertThat(before.get("/portfolio/claims")).isLessThanOrEqualTo(12);
        assertThat(before.get("/portfolio/applications")).isLessThanOrEqualTo(6);
        assertThat(before.get("/portfolio/policies")).isLessThanOrEqualTo(9);
        assertThat(before.get("/portfolio/receipts")).isLessThanOrEqualTo(5);
        assertThat(before.get("/roles")).isLessThanOrEqualTo(5);
        assertThat(before.get("/admin/rate-tables")).isLessThanOrEqualTo(6);
    }

    @Test
    void theHotFiltersHaveIndexes() {
        List<String> indexes = jdbc.queryForList("select lower(index_name) from information_schema.indexes", String.class);
        assertThat(indexes).contains("ix_ins_claim_policy_ref", "ix_ins_claim_status", "ix_ins_policy_status",
                "ix_ins_application_status", "ix_ins_application_customer_ref", "ix_premium_payment_status_paid",
                "ix_fin_journal_line_account", "ix_int_outbox_event_type_time");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The SQL statements one GET costs. A new session is opened first (outside the count), so a session's once-a-minute
     * last-seen update never lands in the measured request on a slow machine.
     */
    private int queries(String path) throws Exception {
        String token = sessions.issue((AppUser) users.loadUserByUsername("admin")).token();
        SqlCounter.start();
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andExpect(status().isOk());
        return SqlCounter.stop().size();
    }

    private int rows(String token, String path) throws Exception {
        String body = mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.<List<Object>>read(body, "$").size();
    }

    /** Inserts a copy of every row of the table, the record reference suffixed so it stays unique. */
    private void cloneRows(String table) {
        List<String> columns = jdbc.queryForList("select column_name from information_schema.columns"
                + " where lower(table_name) = ? order by ordinal_position", String.class, table).stream()
                .filter(c -> !c.equalsIgnoreCase("id")).toList();
        List<String> select = new ArrayList<>();
        for (String c : columns) {
            select.add(c.equalsIgnoreCase("record_ref") ? "concat(\"" + c + "\", 'X')"
                    : c.equalsIgnoreCase("idempotency_key") ? "null" : "\"" + c + "\"");
        }
        String cols = columns.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", "));
        jdbc.update("insert into " + table + " (" + cols + ") select " + String.join(", ", select) + " from " + table);
    }

    private static int premium(String products, String product, String tier) {
        List<Integer> found = JsonPath.read(products,
                "$[?(@.name == '" + product + "')].tiers[?(@.name == '" + tier + "')].premium");
        return found.isEmpty() ? -1 : found.get(0);
    }

    private String read(String user, String path) throws Exception {
        MockHttpServletRequestBuilder request = get(path);
        if (user != null) {
            request = request.with(signedIn(user, "password"));
        }
        return mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String send(String user, MockHttpServletRequestBuilder request, String body, int expected) throws Exception {
        return mvc.perform(request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
    }
}
