package ro.alacrity.kina.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import ro.alacrity.kina.TestWiring;
import ro.alacrity.kina.TestcontainersConfiguration;
import ro.alacrity.kina.domain.ProjectName;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The retention purge of {@code query_audit}. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AuditMaintenanceTest {

    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");

    @Autowired
    QueryAuditRepository repository;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void seed() {
        jdbc.sql("DELETE FROM query_audit").update();
        jdbc.sql("DELETE FROM user_projects").update();
        UUID user = UUID.randomUUID();
        for (int days : new int[] {400, 31, 29, 0}) {
            repository.insert(List.of(AuditEntry.builder().occurredAt(NOW.minus(Duration.ofDays(days))).userId(user)
                    .channel(AuditChannel.MCP).operation(AuditOperation.SEARCH).project(ProjectName.parse("p"))
                    .query(Integer.toString(days)).outcome(AuditEntry.OK).build()));
        }
    }

    private AuditMaintenance maintenance(String retention) {
        return TestWiring.wire(new AuditMaintenance(), "repository", repository,
                "properties", TestWiring.properties("kina.audit.retention", retention),
                "clock", Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private List<String> queries() {
        return jdbc.sql("SELECT query FROM query_audit ORDER BY occurred_at").query(String.class).list();
    }

    @Test
    void foreverDeletesNothing() {
        assertThat(maintenance("forever").purge()).isZero();

        assertThat(queries()).containsExactly("400", "31", "29", "0");
    }

    @Test
    void aRetentionDeletesOlderRowsOnlyAndNeverTheRegister() {
        maintenance("30d").scheduledPurge();

        assertThat(queries()).containsExactly("29", "0");
        assertThat(repository.userProjects()).singleElement()
                .satisfies(p -> assertThat(p.requests()).isEqualTo(4));
    }
}
