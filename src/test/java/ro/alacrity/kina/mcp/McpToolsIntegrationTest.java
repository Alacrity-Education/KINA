package ro.alacrity.kina.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import ro.alacrity.kina.TestWiring;
import ro.alacrity.kina.TestcontainersConfiguration;
import ro.alacrity.kina.distributor.DistributorClient;
import ro.alacrity.kina.distributor.DistributorException;
import ro.alacrity.kina.distributor.DistributorRegistry;
import ro.alacrity.kina.distributor.DistributorSearchPage;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.domain.Part;
import ro.alacrity.kina.domain.PriceBreak;
import ro.alacrity.kina.metrics.KinaMetrics;
import ro.alacrity.kina.metrics.Metric;
import ro.alacrity.kina.metrics.MetricsStore;
import ro.alacrity.kina.security.AccessTokenService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MCP tools end to end through {@code POST /mcp} (stateless Streamable HTTP) with Testcontainers Postgres and a
 * fake Mouser client registered in place of the real distributor registry.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
class McpToolsIntegrationTest {

    static final FakeMouser MOUSER = new FakeMouser();

    @TestBean
    DistributorRegistry distributorRegistry;

    static DistributorRegistry distributorRegistry() {
        return TestWiring.registry(List.of(MOUSER));
    }

    @Autowired
    RestTestClient client;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    KinaMetrics metrics;

    @Autowired
    AccessTokenService tokens;

    final JsonMapper json = JsonMapper.builder().build();

    /** 60 MLCCs, every third one without ships-now stock (dropped like the real client does). */
    static final class FakeMouser implements DistributorClient {
        final AtomicInteger searches = new AtomicInteger();
        final List<Part> raw = new ArrayList<>();

        FakeMouser() {
            for (int i = 0; i < 60; i++) {
                raw.add(i % 3 == 2 ? null : new Part(Distributor.MOUSER, "603-CC0805KRX7R" + i, "YAGEO",
                        "CC0805KRX7R" + i, (i == 4 ? "MLCC 10uF 25V X7R 0805 10%" : "MLCC 100nF 50V X7R 0805 10%"),
                        "Ceramic Capacitors", null, 1000 + i, 1, 1,
                        List.of(new PriceBreak(1, new BigDecimal("0.10"), "EUR"),
                                new PriceBreak(10, new BigDecimal("0.05"), "EUR"),
                                new PriceBreak(100, new BigDecimal("0.03"), "EUR"),
                                new PriceBreak(1000, new BigDecimal("0.01"), "EUR")),
                        "https://example.invalid/ds.pdf", "https://example.invalid/p.jpg",
                        "https://example.invalid/p", Map.of(), Map.of("rohs", "RoHS Compliant"), Instant.now()));
            }
        }

        @Override
        public Distributor distributor() {
            return Distributor.MOUSER;
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public int maxPageSize() {
            return 50;
        }

        @Override
        public DistributorSearchPage search(String query, int offset, int limit) {
            searches.incrementAndGet();
            if (query.contains("ratelimit")) {
                throw new DistributorException(Distributor.MOUSER, DistributorException.Kind.RATE_LIMITED, "429");
            }
            int to = Math.min(raw.size(), offset + limit);
            List<Part> parts = offset >= raw.size() ? List.of()
                    : raw.subList(offset, to).stream().filter(p -> p != null).toList();
            return new DistributorSearchPage(parts, raw.size(), to < raw.size());
        }

        @Override
        public Optional<Part> getPart(String partNumber) {
            return raw.stream().filter(p -> p != null && p.distributorPartNumber().equals(partNumber)).findFirst();
        }
    }

    JsonNode call(String tool, String arguments) {
        return call(null, tool, arguments);
    }

    /** Calls a tool, with {@code bearer} as the access token unless null (then as the development admin). */
    JsonNode call(String bearer, String tool, String arguments) {
        String body = client.post().uri("/mcp")
                .headers(h -> {
                    if (bearer != null) {
                        h.setBearerAuth(bearer);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                        + "\",\"arguments\":" + arguments + "}}")
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseBody();
        JsonNode rpc = json.readTree(body);
        assertThat(rpc.path("error").isMissingNode()).as(body).isTrue();
        JsonNode result = rpc.path("result");
        assertThat(result.path("isError").asBoolean(false)).as(body).isFalse();
        return json.readTree(result.path("content").get(0).path("text").asString());
    }

    @Test
    void searchPartsThroughMcpCachesInPostgresAndServesTheRepeatFromCache() {
        int before = MOUSER.searches.get();
        JsonNode first = call("search_parts",
                "{\"query\":\"10uF X7R 0805\",\"max_results\":5,\"distributors\":[\"mouser\"]}");

        assertThat(first.path("query").asString()).isEqualTo("10uF X7R 0805");
        assertThat(first.path("parsed").path("dielectric").asString()).isEqualTo("X7R");
        assertThat(first.path("ranking").asString()).isIn("blended", "fallback");
        JsonNode mouser = first.path("distributors").get(0);
        assertThat(mouser.path("distributor").asString()).isEqualTo("MOUSER");
        assertThat(mouser.path("cache").asString()).isEqualTo("miss");
        assertThat(mouser.path("total_results").asInt()).isEqualTo(60);
        assertThat(mouser.path("fetched").asInt()).isEqualTo(34);   // 50 raw records, every third without stock
        // the capacitance is never relaxed: the 33 100nF parts are excluded, no substitute fills the list
        assertThat(mouser.path("returned").asInt()).isEqualTo(1);
        assertThat(mouser.path("excluded_by_constraints").asInt()).isEqualTo(33);
        assertThat(mouser.path("excluded_by_constraints_detail").path("capacitance").asInt()).isEqualTo(33);
        assertThat(mouser.path("hint").isMissingNode()).isTrue();
        assertThat(mouser.path("error").isNull()).isTrue();
        assertThat(mouser.path("distributor_query").isNull()).isTrue();   // sent verbatim
        assertThat(first.path("parsed").path("connector").isMissingNode()).isTrue();
        JsonNode top = mouser.path("parts").get(0);
        assertThat(top.path("rank").asInt()).isEqualTo(1);
        assertThat(top.path("part_number").asString()).isEqualTo("603-CC0805KRX7R4");   // the only 10uF part
        assertThat(top.path("prices")).hasSize(3);
        assertThat(top.path("attributes").path("Capacitance").asString()).isEqualTo("10uF");
        // detail "compact" (default): no photo, no raw extra; availability is always there
        assertThat(top.path("photo_url").isMissingNode()).isTrue();
        assertThat(top.path("extra").isMissingNode()).isTrue();
        assertThat(top.path("availability").path("status").asString()).isEqualTo("in_stock");
        assertThat(MOUSER.searches.get() - before).isEqualTo(1);

        Integer cachedRows = jdbc.sql("SELECT count(*) FROM cached_parts WHERE distributor = 'MOUSER'")
                .query(Integer.class).single();
        assertThat(cachedRows).isGreaterThanOrEqualTo(34);
        Integer nextOffset = jdbc.sql("SELECT next_offset FROM cached_searches WHERE query_key = '10uf x7r 0805'")
                .query(Integer.class).single();
        assertThat(nextOffset).isEqualTo(50);

        JsonNode again = call("search_parts", "{\"query\":\"10uF  x7r 0805\",\"max_results\":20}");
        JsonNode cached = again.path("distributors").get(0);
        assertThat(cached.path("cache").asString()).isEqualTo("hit");
        assertThat(cached.path("returned").asInt()).isEqualTo(1);
        assertThat(MOUSER.searches.get() - before).isEqualTo(1);
    }

    @Test
    void connectorQueriesReportTheDistributorPhraseAndTheParsedConnector() {
        JsonNode response = call("search_parts", "{\"query\":\"female header 1x6 right angle 2.54mm\","
                + "\"distributors\":[\"mouser\"],\"bypass_cache\":true}");

        JsonNode connector = response.path("parsed").path("connector");
        assertThat(response.path("parsed").path("family").asString()).isEqualTo("connector");
        assertThat(connector.path("type").asString()).isEqualTo("female header");
        assertThat(connector.path("gender").asString()).isEqualTo("female");
        assertThat(connector.path("positions").asInt()).isEqualTo(6);
        assertThat(connector.path("rows").asInt()).isEqualTo(1);
        assertThat(connector.path("pitch").asString()).isEqualTo("2.54mm");
        assertThat(connector.path("orientation").asString()).isEqualTo("right angle");
        JsonNode mouser = response.path("distributors").get(0);
        assertThat(mouser.path("distributor_query").asString())
                .isEqualTo("female header 6 pos 2.54mm right angle");
        assertThat(mouser.path("fallback_query").isNull()).isTrue();
    }

    @Test
    void distributorErrorsAndUnconfiguredDistributorsAreReportedNotThrown() {
        JsonNode response = call("search_parts",
                "{\"query\":\"ratelimit 1k\",\"distributors\":[\"MOUSER\",\"TME\"],\"bypass_cache\":true}");

        JsonNode distributors = response.path("distributors");
        assertThat(distributors).hasSize(2);
        assertThat(distributors.get(0).path("distributor").asString()).isEqualTo("TME");
        assertThat(distributors.get(0).path("error").asString()).isEqualTo("not_configured");
        assertThat(distributors.get(1).path("error").asString()).isEqualTo("rate_limited");
        assertThat(distributors.get(1).path("cache").asString()).isEqualTo("bypassed");
        assertThat(distributors.get(1).path("parts")).isEmpty();
    }

    @Test
    void batchGetPartAndListDistributors() {
        JsonNode batch = call("search_parts_batch",
                "{\"queries\":[{\"query\":\"100nF X7R 0805\",\"max_results\":2},{\"query\":\"10uF 0805\"}]}");
        assertThat(batch.path("results")).hasSize(2);
        assertThat(batch.path("results").get(0).path("distributors").get(0).path("returned").asInt()).isEqualTo(2);
        assertThat(batch.path("results").get(1).path("distributors").get(0).path("returned").asInt()).isEqualTo(1);

        JsonNode found = call("get_part", "{\"distributor\":\"mouser\",\"part_number\":\"603-CC0805KRX7R1\"}");
        assertThat(found.path("found").asBoolean()).isTrue();
        assertThat(found.path("part").path("mpn").asString()).isEqualTo("CC0805KRX7R1");
        assertThat(found.path("part").path("prices")).hasSize(3);

        JsonNode missing = call("get_part", "{\"distributor\":\"MOUSER\",\"part_number\":\"nope\",\"bypass_cache\":true}");
        assertThat(missing.path("found").asBoolean()).isFalse();
        assertThat(missing.path("part").isNull()).isTrue();

        JsonNode unconfigured = call("get_part", "{\"distributor\":\"tme\",\"part_number\":\"X\"}");
        assertThat(unconfigured.path("found").asBoolean()).isFalse();
        assertThat(unconfigured.path("error").asString()).isEqualTo("not_configured");

        JsonNode list = call("list_distributors", "{}");
        assertThat(list.path("distributors")).hasSize(3);
        assertThat(list.path("distributors").get(0).path("distributor").asString()).isEqualTo("LCSC");
        assertThat(list.path("distributors").get(2).path("configured").asBoolean()).isTrue();
        assertThat(list.path("distributors").get(1).path("configured").asBoolean()).isFalse();
        assertThat(list.path("cache").path("parts").asLong()).isPositive();
        assertThat(list.path("ranking").path("model").asString()).isEqualTo("cross-encoder/ms-marco-MiniLM-L6-v2");
        // Spring tests never download the model (src/test/resources/config/application.yml)
        assertThat(list.path("ranking").path("ready").asBoolean()).isFalse();
        assertThat(list.path("ranking").path("mode").asString()).isEqualTo("fallback");
        assertThat(list.path("ranking").path("cross_encoder_enabled").asBoolean()).isTrue();
        // the field index state with the size of the phrase journal (DESIGN.md 3.8)
        assertThat(list.path("field_index").path("mode").asString()).isEqualTo("off");
        assertThat(list.path("field_index").path("journal_rows").isNumber()).isTrue();
    }

    @Test
    void toolCallsAndSearchesAreCounted() {
        MetricsStore store = metrics.store();
        long searches = store.sum(Metric.SEARCHES);
        long queries = store.sum(Metric.SEARCH_QUERIES);
        long toolCalls = store.get(Metric.TOOL_CALLS.key("search_parts"));
        long batchCalls = store.get(Metric.TOOL_CALLS.key("search_parts_batch"));
        // the type tag is the parser family: "100nF ..." is a capacitor, "ratelimit metrics" has no type
        long mouserOk = store.get(Metric.DISTRIBUTOR_CALLS.key("MOUSER", "ok", "capacitor"));
        long rateLimited = store.get(Metric.DISTRIBUTOR_CALLS.key("MOUSER", "rate_limited", "unknown"));
        long returned = store.get(Metric.PARTS_RETURNED.key("MOUSER", "capacitor"));
        Map<String, Long> byType = store.sumBy(Metric.SEARCH_QUERIES, "type");

        call("search_parts", "{\"query\":\"100nF X7R 0805 metrics\",\"max_results\":3,\"distributors\":[\"mouser\"]}");
        call("search_parts", "{\"query\":\"ratelimit metrics\",\"distributors\":[\"mouser\"]}");
        call("search_parts_batch", "{\"queries\":[{\"query\":\"100nF 0805 a\"},{\"query\":\"100nF 0805 b\"}],"
                + "\"distributors\":[\"mouser\"]}");

        assertThat(store.sum(Metric.SEARCHES)).isEqualTo(searches + 3);
        assertThat(store.sum(Metric.SEARCH_QUERIES)).isEqualTo(queries + 4);
        assertThat(store.get(Metric.TOOL_CALLS.key("search_parts"))).isEqualTo(toolCalls + 2);
        assertThat(store.get(Metric.TOOL_CALLS.key("search_parts_batch")))
                .isEqualTo(batchCalls + 1);
        assertThat(store.get(Metric.DISTRIBUTOR_CALLS.key("MOUSER", "ok", "capacitor"))).isEqualTo(mouserOk + 3);
        assertThat(store.get(Metric.DISTRIBUTOR_CALLS.key("MOUSER", "rate_limited", "unknown")))
                .isEqualTo(rateLimited + 1);
        assertThat(store.get(Metric.PARTS_RETURNED.key("MOUSER", "capacitor")))
                .isGreaterThanOrEqualTo(returned + 3);
        Map<String, Long> byTypeAfter = store.sumBy(Metric.SEARCH_QUERIES, "type");
        assertThat(byTypeAfter.get("capacitor")).isEqualTo(byType.getOrDefault("capacitor", 0L) + 3);
        assertThat(byTypeAfter.get("unknown")).isEqualTo(byType.getOrDefault("unknown", 0L) + 1);

        JsonNode list = call("list_distributors", "{}");
        assertThat(list.path("metrics").path("searches").asLong()).isGreaterThanOrEqualTo(searches + 3);
        assertThat(list.path("metrics").path("tool_calls").path("search_parts").asLong())
                .isGreaterThanOrEqualTo(toolCalls + 2);
        assertThat(list.path("metrics").has("cache_added")).isTrue();
        assertThat(list.path("metrics").has("rate_limited_calls")).isTrue();
        assertThat(list.path("metrics").path("cross_encoder_executions").asLong()).isZero();
        assertThat(list.path("metrics").path("search_queries_by_type").path("capacitor").asLong())
                .isGreaterThanOrEqualTo(3);

        for (JsonNode d : list.path("distributors")) {
            if (d.path("distributor").asString().equals("LCSC")) {
                assertThat(d.has("quota")).isFalse();
            } else {
                assertThat(d.path("quota").path("minute").path("limit").asInt()).isEqualTo(30);
                assertThat(d.path("quota").path("day").path("used").isNumber()).isTrue();
                assertThat(d.path("quota").has("throttled_until")).isTrue();
            }
        }

        client.get().uri("/api/v1/distributors").exchange().expectStatus().isOk();
        String summary = client.get().uri("/api/v1/metrics/summary").exchange()
                .expectStatus().isOk().returnResult(String.class).getResponseBody();
        JsonNode summaryJson = json.readTree(summary);
        assertThat(summaryJson.path("summary").path("searches").asLong()).isGreaterThanOrEqualTo(searches + 3);
        assertThat(summaryJson.path("summary").path("search_queries_by_type").path("unknown").asLong())
                .isGreaterThanOrEqualTo(1);
        assertThat(summaryJson.path("distributor_quota").path("MOUSER").path("day").path("limit").asInt())
                .isEqualTo(1000);
        assertThat(summaryJson.path("distributor_quota").path("TME").path("day").path("limit").asInt())
                .isEqualTo(2000);
        List<String> names = new ArrayList<>();
        summaryJson.path("counters").forEach(c -> names.add(c.path("name").asString()));
        assertThat(names).contains("kina_searches_total", "kina_tool_calls_total", "kina_search_duration_seconds_count",
                "kina_search_duration_seconds_sum", "kina_api_requests_total");
    }

    @Test
    void toolListDescribesTheSearchParameters() {
        String body = client.post().uri("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseBody();
        JsonNode tools = json.readTree(body).path("result").path("tools");
        List<String> names = new ArrayList<>();
        tools.forEach(t -> names.add(t.path("name").asString()));
        assertThat(names).contains("ping", "search_parts", "search_parts_batch", "get_part", "list_distributors");
        JsonNode search = null;
        for (JsonNode t : tools) {
            if (t.path("name").asString().equals("search_parts")) {
                search = t;
            }
        }
        assertThat(search).isNotNull();
        JsonNode properties = search.path("inputSchema").path("properties");
        assertThat(properties.has("query")).isTrue();
        assertThat(properties.has("max_results")).isTrue();
        assertThat(properties.has("bypass_cache")).isTrue();
        assertThat(properties.has("allow_below_spec")).isTrue();
        assertThat(properties.path("allow_below_spec").path("description").asString()).contains("below_spec");
        assertThat(search.path("description").asString()).contains("query_understood", "constraints_relaxed",
                "unverified", "pass quantity", "excluded_below_spec");
        assertThat(search.path("inputSchema").path("required").toString()).contains("query")
                .doesNotContain("max_results");
        assertThat(properties.path("max_results").path("description").asString()).contains("PER DISTRIBUTOR");
        assertThat(search.path("description").asString()).contains("up to 2 minutes", "rate_limit_waited_ms");
        // the description stays a summary (about 2,500 characters); the field reference is docs/API.md
        assertThat(search.path("description").asString())
                .contains("allow_below_spec", "never relaxed or substituted", "imperial", "requested_part_found",
                        "\"out_of_stock\"", "not a confirmed fit", "exact_matches", "detail=\"full\"",
                        "cached for 3 days", "Field reference: docs/API.md")
                .hasSizeLessThan(2700);
        JsonNode getPart = tool(tools, "get_part");
        assertThat(getPart.path("description").asString())
                .contains("reason \"out_of_stock\"", "stock 0", "\"not_found\"", "detail \"full\" is the default",
                        "Field reference: docs/API.md")
                .hasSizeLessThan(900);
        assertThat(tool(tools, "ping").path("annotations").path("title").asString()).isNotBlank();
    }

    @Test
    void theAuditedToolsListProjectAsOptionalAndHideTheTransportContext() {
        String body = client.post().uri("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseBody();
        JsonNode tools = json.readTree(body).path("result").path("tools");

        for (String name : List.of("search_parts", "search_parts_batch", "get_part")) {
            JsonNode schema = tool(tools, name).path("inputSchema");
            JsonNode properties = schema.path("properties");
            assertThat(properties.path("project").path("description").asString()).as(name)
                    .contains("Name of the project the parts are for", "audit log", "does not change the results");
            assertThat(properties.path("project").path("type").asString()).as(name).isEqualTo("string");
            assertThat(schema.path("required").toString()).as(name).doesNotContain("project");
            assertThat(properties.has("context")).as(name).isFalse();
            assertThat(schema.toString()).as(name).doesNotContainIgnoringCase("transportContext");
        }
        assertThat(tool(tools, "search_parts").path("description").asString())
                .hasSizeLessThan(2700);
    }

    private UUID devAdmin() {
        return jdbc.sql("SELECT id FROM users WHERE issuer = 'dev' AND subject = 'admin'").query(UUID.class).single();
    }

    private List<Map<String, Object>> auditRows(String projectKey) {
        return jdbc.sql("SELECT * FROM query_audit WHERE project_key = ? ORDER BY id").param(projectKey)
                .query().listOfRows();
    }

    /** The key check of the caller: the stateless server runs tools on a worker thread (McpAuditContext). */
    @Test
    void aSearchEchoesTheProjectAndIsAuditedWithTheCaller() {
        String arguments = "{\"query\":\"100nF X7R 0805 audited\",\"distributors\":[\"mouser\"],"
                + "\"project\":\"  PSU-48V   rev B \"}";

        JsonNode response = call("search_parts", arguments);

        assertThat(response.path("project").asString()).isEqualTo("PSU-48V rev B");
        assertThat(auditRows("psu-48v rev b")).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("channel", "mcp").containsEntry("operation", "search")
                    .containsEntry("project", "PSU-48V rev B").containsEntry("outcome", "ok")
                    .containsEntry("query", "100nF X7R 0805 audited").containsEntry("user_id", devAdmin());
            assertThat(row.get("token_id")).isNull();
            assertThat(row.get("client_id")).isNull();
            assertThat(json.readTree(row.get("results").toString()).path("MOUSER").path("returned").isNumber())
                    .isTrue();
        });

        call("search_parts", arguments);
        assertThat(jdbc.sql("SELECT requests FROM user_projects WHERE user_id = ? AND project_key = 'psu-48v rev b'")
                .param(devAdmin()).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void aBearerCallIsAuditedWithTheTokensUserTokenAndClient() {
        UUID user = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, issuer, subject, display_name) VALUES (?, 'test', 'auditee', 'Auditee')")
                .param(user).update();
        AccessTokenService.IssuedToken issued = tokens.create(user, "audit test", "mcp", "audit-client");

        call(issued.plaintext(), "search_parts",
                "{\"query\":\"100nF 0805 bearer\",\"distributors\":[\"mouser\"],\"project\":\"Bearer board\"}");

        assertThat(auditRows("bearer board")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("user_id", user).containsEntry("token_id", issued.token().id())
                .containsEntry("client_id", "audit-client").containsEntry("channel", "mcp"));
    }

    @Test
    void aBatchWritesOneRowPerQueryAndGetPartALookupRow() {
        JsonNode batch = call("search_parts_batch",
                "{\"queries\":[{\"query\":\"100nF 0805 one\"},{\"query\":\"100nF 0805 two\"}],"
                        + "\"distributors\":[\"mouser\"],\"project\":\"Batch board\"}");
        JsonNode lookup = call("get_part", "{\"distributor\":\"mouser\",\"part_number\":\"603-CC0805KRX7R1\","
                + "\"project\":\"Lookup board\"}");

        assertThat(batch.path("project").asString()).isEqualTo("Batch board");
        assertThat(batch.path("results").get(1).path("project").asString()).isEqualTo("Batch board");
        List<Map<String, Object>> rows = auditRows("batch board");
        assertThat(rows).extracting(r -> r.get("query")).containsExactly("100nF 0805 one", "100nF 0805 two");
        assertThat(rows).extracting(r -> r.get("operation")).containsOnly("batch");
        assertThat(rows).extracting(r -> r.get("batch_id")).containsOnly(rows.getFirst().get("batch_id"))
                .doesNotContainNull();
        assertThat(rows).extracting(r -> r.get("user_id")).containsOnly(devAdmin());

        assertThat(lookup.path("project").asString()).isEqualTo("Lookup board");
        assertThat(auditRows("lookup board")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("operation", "lookup").containsEntry("channel", "mcp")
                .containsEntry("query", "603-CC0805KRX7R1").containsEntry("distributor", "MOUSER")
                .containsEntry("user_id", devAdmin()));
    }

    @Test
    void aSearchWithoutAProjectIsAuditedAndHasNoProjectField() {
        JsonNode response = call("search_parts",
                "{\"query\":\"100nF 0805 anonymous\",\"distributors\":[\"mouser\"]}");

        assertThat(response.path("project").isMissingNode()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM query_audit WHERE query = '100nF 0805 anonymous' "
                + "AND project IS NULL").query(Long.class).single()).isEqualTo(1);
    }

    private static JsonNode tool(JsonNode tools, String name) {
        for (JsonNode t : tools) {
            if (t.path("name").asString().equals(name)) {
                return t;
            }
        }
        throw new AssertionError("tool " + name + " not listed");
    }
}
