package ro.alacrity.kina.metrics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import ro.alacrity.kina.TestcontainersConfiguration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The user+project gauges as Prometheus scrapes them (DESIGN.md 3.7, 3.9). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "management.server.port=0",
        "kina.security.mode=prod",
        "kina.security.oidc.issuer-uri=http://127.0.0.1:9/fake-issuer",
        "kina.security.oidc.client-id=kina-test",
        "kina.security.oidc.client-secret=not-a-real-secret"})
class ProjectGaugesTest {

    private static final long LAST_SEEN = 1_790_000_000L;

    @LocalManagementPort
    int managementPort;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ProjectGauges gauges;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final UUID ana = UUID.randomUUID();
    final UUID dan = UUID.randomUUID();

    @BeforeEach
    void seed() {
        clear();
        user(ana, "Ana Pop");
        user(dan, "Dan Ion");
        register(ana, "psu-48v", "PSU-48V", 7);
        register(dan, "psu-48v", "psu-48v", 2);
        register(dan, "motor", "Motor", 1);
        jdbc.sql("""
                INSERT INTO query_audit (user_id, channel, operation, query, outcome)
                VALUES (?, 'mcp', 'search', 'a', 'ok'), (?, 'web', 'search', 'b', 'ok')""").params(ana, dan).update();
    }

    @AfterEach
    void clear() {
        jdbc.sql("DELETE FROM query_audit").update();
        jdbc.sql("DELETE FROM user_projects").update();
        jdbc.sql("DELETE FROM users WHERE issuer = 'gauge-test'").update();
    }

    @Test
    void exposesTheRegisterAndForgetsRemovedRows() throws Exception {
        gauges.refresh();
        String scrape = scrape();

        assertThat(value(scrape, "kina_project_requests" + labels("psu-48v", "Ana Pop", ana))).isEqualTo(7);
        assertThat(value(scrape, "kina_project_requests" + labels("psu-48v", "Dan Ion", dan))).isEqualTo(2);
        assertThat(value(scrape, "kina_project_requests" + labels("motor", "Dan Ion", dan))).isEqualTo(1);
        assertThat(value(scrape, "kina_project_last_seen_seconds" + labels("motor", "Dan Ion", dan)))
                .isEqualTo(LAST_SEEN);
        assertThat(value(scrape, "kina_project_users{project=\"psu-48v\"}")).isEqualTo(2);
        assertThat(value(scrape, "kina_project_users{project=\"motor\"}")).isEqualTo(1);
        assertThat(value(scrape, "kina_projects")).isEqualTo(2);
        assertThat(value(scrape, "kina_audit_requests_without_project")).isEqualTo(2);

        jdbc.sql("DELETE FROM user_projects WHERE project_key = 'motor'").update();
        gauges.refresh();
        String after = scrape();

        assertThat(after).doesNotContain("project=\"motor\"")
                .contains("kina_project_requests" + labels("psu-48v", "Ana Pop", ana));
        assertThat(value(after, "kina_projects")).isEqualTo(1);
    }

    private static String labels(String project, String user, UUID userId) {
        return "{project=\"" + project + "\",user=\"" + user + "\",user_id=\"" + userId + "\"}";
    }

    private static double value(String scrape, String sample) {
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(sample) + " (\\S+)$").matcher(scrape);
        assertThat(m.find()).as("sample %s", sample).isTrue();
        return Double.parseDouble(m.group(1));
    }

    private String scrape() throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + managementPort + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private void user(UUID id, String displayName) {
        jdbc.sql("INSERT INTO users (id, issuer, subject, display_name) VALUES (?, 'gauge-test', ?, ?)")
                .params(id, id.toString(), displayName).update();
    }

    private void register(UUID user, String key, String project, int requests) {
        jdbc.sql("""
                        INSERT INTO user_projects (user_id, project_key, project, first_seen_at, last_seen_at, requests)
                        VALUES (?, ?, ?, to_timestamp(?), to_timestamp(?), ?)""")
                .params(user, key, project, LAST_SEEN, LAST_SEEN, requests).update();
    }
}
