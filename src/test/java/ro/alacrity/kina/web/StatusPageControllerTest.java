package ro.alacrity.kina.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import ro.alacrity.kina.audit.QueryAuditRepository;
import ro.alacrity.kina.distributor.ApiQuotaTracker;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.metrics.MetricsGauges;
import ro.alacrity.kina.metrics.ProjectGauges;
import ro.alacrity.kina.security.DevModeIntegrationTest;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** The Status tab (DESIGN.md 6, "Web UI"). */
@DevModeIntegrationTest
class StatusPageControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MetricsGauges gauges;

    @Autowired
    ApiQuotaTracker quota;

    @Autowired
    ProjectGauges projects;

    @MockitoSpyBean
    QueryAuditRepository audit;

    @Value("${spring.ai.mcp.server.version:dev}")
    String version;

    @Test
    void rendersEveryCardWithTheCacheByType() throws Exception {
        String key = "status-page-" + System.nanoTime();
        jdbc.sql("""
                        INSERT INTO cached_searches (distributor, query_key, part_numbers, fetched_at, type)
                        VALUES ('TME', ?, '[]'::jsonb, now(), 'resistor')""").param(key).update();
        try {
            gauges.refresh();
            MockHttpServletResponse response = mvc.perform(get("/status")).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            String page = response.getContentAsString();
            assertThat(page)
                    .contains("aria-current=\"page\" class=\"active\">Status</a>")
                    .contains("id=\"version\">" + version + "<")
                    .contains("<dd>dev</dd>")
                    .contains("http://localhost")
                    .contains("id=\"distributors\"", "id=\"ranking\"", "id=\"cache\"", "id=\"counters\"",
                            "id=\"users\"", "id=\"cache-by-distributor\"", "id=\"cache-by-type\"")
                    .contains("TME parts", "TME searches", "MOUSER parts")
                    // columns: TME parts, TME searches, MOUSER parts, MOUSER searches
                    .containsPattern("<td>resistor</td>\\s*<td class=\"num\">\\d[\\d,]*</td>\\s*<td class=\"num\">"
                            + "[1-9][\\d,]*</td>")
                    .contains("Tool calls", "Search queries by type", "Backfill runs", "Moved by the backfill")
                    .contains("id=\"backfill-last-run\"")
                    .contains("JLCPCB");
        } finally {
            jdbc.sql("DELETE FROM cached_searches WHERE query_key = ?").param(key).update();
        }
    }

    @Test
    void showsTheDistributorApiQuotaAsUsedOverLimit() throws Exception {
        for (int i = 0; i < 3; i++) {
            quota.record(Distributor.MOUSER);
        }
        quota.throttle(Distributor.TME, Duration.ofSeconds(90));

        String page = mvc.perform(get("/status")).andReturn().getResponse().getContentAsString();

        assertThat(page).contains("id=\"quota\"", "Distributor API quota", "sliding");
        assertThat(page).containsPattern("<td>MOUSER</td>\\s*<td class=\"num\">\\d+/30</td>\\s*"
                + "<td class=\"num\">\\d+/1000</td>");
        assertThat(page).containsPattern("<td>TME</td>\\s*<td class=\"num\">\\d+/30</td>\\s*"
                + "<td class=\"num\">\\d+/2000</td>\\s*<td>throttled until ");
    }

    @Test
    void showsTheProjectRegisterAndTheRecentRequests() throws Exception {
        clearAudit();
        UUID ana = user("Ana Pop");
        UUID hidden = user("hidden.person@example.org");
        register(ana, "PSU-48V", 7, "3 days");
        register(hidden, "Motor Driver", 2, "1 day");
        request(ana, "PSU-48V", "10k 0603 older", "2 hours");
        request(hidden, "Motor Driver", "100nF <script>", "1 hour");
        request(ana, null, "no project query", "3 hours");
        try {
            projects.refresh();

            String page = page("/status");

            String shortId = "user " + hidden.toString().substring(0, 8);
            assertThat(page).contains("id=\"projects\"", "id=\"audit\"")
                    .doesNotContain("hidden.person", "No project has been recorded yet.")
                    .containsPattern("<span id=\"without-project\">1</span>")
                    // most recently seen first
                    .containsPattern("(?s)<td>" + shortId + "</td>\\s*<td>Motor Driver</td>\\s*<td class=\"num\">2</td>"
                            + ".*<td>Ana Pop</td>\\s*<td>PSU-48V</td>\\s*<td class=\"num\">7</td>\\s*<td>20")
                    .containsPattern("<td>" + shortId + "</td>\\s*<td>Motor Driver</td>\\s*<td>mcp</td>\\s*"
                            + "<td>search</td>\\s*<td>100nF &lt;script&gt;</td>\\s*<td></td>\\s*"
                            + "<td class=\"num\">5</td>\\s*<td>ok</td>\\s*<td class=\"num\">42</td>")
                    .containsSubsequence("100nF", "10k 0603 older", "no project query");

            assertThat(page("/status?project=psu-48v")).contains("10k 0603 older", "Show all")
                    .doesNotContain("100nF", "no project query");
            assertThat(page("/status?user=Ana%20Pop")).contains("10k 0603 older", "no project query")
                    .doesNotContain("100nF");
            assertThat(page("/status?project=nothing&user=Ana%20Pop")).contains("No request to show.");
        } finally {
            clearAudit();
            jdbc.sql("DELETE FROM users WHERE id IN (?, ?)").params(ana, hidden).update();
            projects.refresh();
        }
    }

    @Test
    void saysSoWhenNothingWasRecorded() throws Exception {
        clearAudit();
        projects.refresh();

        assertThat(page("/status")).contains("No project has been recorded yet.", "No request to show.")
                .containsPattern("<span id=\"without-project\">0</span>");
    }

    @Test
    void stillRendersWhenTheAuditLogCannotBeRead() throws Exception {
        doThrow(new DataAccessResourceFailureException("down")).when(audit).recent(anyInt(), any(), any());

        assertThat(page("/status")).contains("The audit log could not be read.", "id=\"counters\"", "id=\"projects\"");
    }

    private String page(String path) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(java.net.URI.create(path))).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return response.getContentAsString();
    }

    private void clearAudit() {
        jdbc.sql("DELETE FROM query_audit").update();
        jdbc.sql("DELETE FROM user_projects").update();
    }

    private UUID user(String displayName) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, issuer, subject, display_name) VALUES (?, 'status-test', ?, ?)")
                .params(id, id.toString(), displayName).update();
        return id;
    }

    private void register(UUID user, String project, int requests, String lastSeenAgo) {
        jdbc.sql("""
                        INSERT INTO user_projects (user_id, project_key, project, first_seen_at, last_seen_at, requests)
                        VALUES (?, lower(?), ?, now() - interval '10 days', now() - ?::interval, ?)""")
                .params(user, project, project, lastSeenAgo, requests).update();
    }

    private void request(UUID user, String project, String query, String ago) {
        jdbc.sql("""
                        INSERT INTO query_audit (occurred_at, user_id, channel, operation, project, project_key, query,
                            outcome, duration_ms, results)
                        VALUES (now() - ?::interval, ?, 'mcp', 'search', ?, lower(?), ?, 'ok', 42,
                            '{"TME": {"returned": 2}, "LCSC": {"returned": 3}}'::jsonb)""")
                .params(ago, user, project, project, query).update();
    }

    @Test
    void durationsAreShort() {
        assertThat(StatusPageController.duration(Duration.ofSeconds(65))).isEqualTo("1m 5s");
        assertThat(StatusPageController.duration(Duration.ofMinutes(125))).isEqualTo("2h 5m");
        assertThat(StatusPageController.duration(Duration.ofHours(120))).isEqualTo("5d 0h 0m");
    }
}
