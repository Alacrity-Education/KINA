package ro.alacrity.kina.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import ro.alacrity.kina.TestcontainersConfiguration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code kina.audit.require-project=true}: the MCP tools refuse a call without a project and record it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "kina.audit.require-project=true")
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
class McpRequireProjectIntegrationTest {

    @Autowired
    RestTestClient client;

    @Autowired
    JdbcClient jdbc;

    final JsonMapper json = JsonMapper.builder().build();

    private String refusal(String tool, String arguments) {
        String body = client.post().uri("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .body("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                        + "\",\"arguments\":" + arguments + "}}")
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseBody();
        JsonNode result = json.readTree(body).path("result");
        assertThat(result.path("isError").asBoolean(false)).as(body).isTrue();
        return result.path("content").get(0).path("text").asString();
    }

    private List<Map<String, Object>> rows(String query) {
        return jdbc.sql("SELECT * FROM query_audit WHERE query = ?").param(query).query().listOfRows();
    }

    private void assertRejected(String query, String operation) {
        assertThat(rows(query)).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("outcome", "rejected").containsEntry("operation", operation)
                    .containsEntry("channel", "mcp");
            assertThat(row.get("project")).isNull();
            assertThat(row.get("user_id")).isNotNull();
        });
    }

    @Test
    void searchWithoutAProjectIsRefusedAndRecorded() {
        assertThat(refusal("search_parts", "{\"query\":\"required search\"}")).contains("project is required");

        assertRejected("required search", "search");
        assertThat(jdbc.sql("SELECT count(*) FROM user_projects").query(Long.class).single()).isZero();
    }

    @Test
    void batchAndLookupWithABlankProjectAreRefusedAndRecorded() {
        assertThat(refusal("search_parts_batch",
                "{\"queries\":[{\"query\":\"required batch\"}],\"project\":\"  \"}")).contains("project is required");
        assertThat(refusal("get_part", "{\"distributor\":\"MOUSER\",\"part_number\":\"required lookup\"}"))
                .contains("project is required");

        assertRejected("required batch", "batch");
        assertRejected("required lookup", "lookup");
    }
}
