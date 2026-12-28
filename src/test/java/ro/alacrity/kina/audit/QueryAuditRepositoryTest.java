package ro.alacrity.kina.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import ro.alacrity.kina.TestcontainersConfiguration;
import ro.alacrity.kina.domain.ProjectName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Array;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code query_audit} and {@code user_projects} on PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class QueryAuditRepositoryTest {

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS);

    @Autowired
    QueryAuditRepository repository;

    @Autowired
    JdbcClient jdbc;

    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM query_audit").update();
        jdbc.sql("DELETE FROM user_projects").update();
        jdbc.sql("DELETE FROM access_tokens").update();
        jdbc.sql("DELETE FROM users").update();
    }

    private UUID user(String subject, String displayName) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, issuer, subject, display_name) VALUES (?, 'test', ?, ?)")
                .params(id, subject, displayName).update();
        return id;
    }

    private UUID token(UUID userId, String clientId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO access_tokens (id, user_id, name, token_hash, token_prefix, oauth_client_id,
                            expires_at)
                        VALUES (?, ?, 't', ?, 'kina_test', ?, now() + interval '1 hour')""")
                .params(id, userId, id.toString(), clientId).update();
        return id;
    }

    private static AuditEntry.AuditEntryBuilder entry(UUID userId, String project, Instant at) {
        return AuditEntry.builder().occurredAt(at).userId(userId).channel(AuditChannel.MCP)
                .operation(AuditOperation.SEARCH).project(ProjectName.parse(project)).query("100nF 0805")
                .outcome(AuditEntry.OK);
    }

    private List<Map<String, Object>> rows() {
        return jdbc.sql("SELECT * FROM query_audit ORDER BY id").query().listOfRows();
    }

    private static Instant instant(Object column) {
        return ((java.sql.Timestamp) column).toInstant();
    }

    @Test
    void storesEveryColumnOfOneEntry() throws SQLException {
        UUID user = user("alice", "Alice");
        UUID token = token(user, "client-abc");
        UUID batch = UUID.randomUUID();
        List<String> distributors = List.of("MOUSER", "a \"quoted\", value", "back\\slash", "{braces}", "NULL", "");

        repository.insert(List.of(AuditEntry.builder().occurredAt(NOW).userId(user).tokenId(token)
                .channel(AuditChannel.REST).operation(AuditOperation.LOOKUP).batchId(batch)
                .project(ProjectName.parse("PSU-48V rev B")).query("CC0805 \"x\", 'y'").distributor("MOUSER")
                .distributors(distributors).quantity(25).maxResults(7).detail("full").bypassCache(true)
                .outcome(AuditEntry.ERROR).error("rate_limited").durationMs(1234L)
                .results(Map.of("MOUSER", Map.of("returned", 3, "cache", "hit", "live_calls", 0)))
                .build()));

        Map<String, Object> row = rows().getFirst();
        assertThat(instant(row.get("occurred_at"))).isEqualTo(NOW);
        assertThat(row).containsEntry("user_id", user).containsEntry("token_id", token)
                .containsEntry("client_id", "client-abc").containsEntry("channel", "rest")
                .containsEntry("operation", "lookup").containsEntry("batch_id", batch)
                .containsEntry("project", "PSU-48V rev B").containsEntry("project_key", "psu-48v rev b")
                .containsEntry("query", "CC0805 \"x\", 'y'").containsEntry("distributor", "MOUSER")
                .containsEntry("quantity", 25).containsEntry("max_results", 7).containsEntry("detail", "full")
                .containsEntry("bypass_cache", true).containsEntry("outcome", "error")
                .containsEntry("error", "rate_limited").containsEntry("duration_ms", 1234);
        assertThat((Object[]) ((Array) row.get("distributors")).getArray()).containsExactlyElementsOf(distributors);
        JsonNode results = json.readTree(row.get("results").toString());
        assertThat(results.path("MOUSER").path("returned").asInt()).isEqualTo(3);
        assertThat(results.path("MOUSER").path("cache").asString()).isEqualTo("hit");
        assertThat(results.path("MOUSER").path("live_calls").asInt()).isZero();
    }

    @Test
    void theClientIdIsNullWithoutATokenOrForAStaticOrUnknownToken() {
        UUID user = user("bob", "Bob");
        UUID staticToken = token(user, null);

        repository.insert(List.of(entry(user, null, NOW).build(),
                entry(user, null, NOW).tokenId(staticToken).build(),
                entry(user, null, NOW).tokenId(UUID.randomUUID()).build()));

        assertThat(rows()).hasSize(3).allSatisfy(row -> assertThat(row.get("client_id")).isNull());
        Map<String, Object> first = rows().getFirst();
        assertThat(first.get("token_id")).isNull();
        assertThat(first.get("batch_id")).isNull();
        assertThat(first.get("project")).isNull();
        assertThat(first.get("project_key")).isNull();
        assertThat(first.get("quantity")).isNull();
        assertThat(first.get("duration_ms")).isNull();
        assertThat((Object[]) sqlArray(first.get("distributors"))).isEmpty();
        assertThat(first.get("results").toString()).isEqualTo("{}");
    }

    private static Object sqlArray(Object column) {
        try {
            return ((Array) column).getArray();
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aBatchSharesItsIdAndCountsEveryQueryInTheRegister() {
        UUID user = user("carol", "Carol");
        UUID batch = UUID.randomUUID();

        repository.insert(List.of(
                entry(user, "Amp", NOW).operation(AuditOperation.BATCH).batchId(batch).query("a").build(),
                entry(user, "Amp", NOW).operation(AuditOperation.BATCH).batchId(batch).query("b").build(),
                entry(user, "AMP", NOW).operation(AuditOperation.BATCH).batchId(batch).query("c").build()));

        assertThat(rows()).extracting(r -> r.get("query")).containsExactly("a", "b", "c");
        assertThat(rows()).extracting(r -> r.get("batch_id")).containsOnly(batch);
        assertThat(repository.userProjects()).singleElement().satisfies(p -> {
            assertThat(p.requests()).isEqualTo(3);
            assertThat(p.project()).isEqualTo("AMP");
            assertThat(p.projectKey()).isEqualTo("amp");
        });
    }

    @Test
    void theRegisterKeepsFirstSeenRaisesLastSeenSumsRequestsAndTakesTheLastSpelling() {
        UUID user = user("dan", "Dan");
        Instant first = NOW.minus(Duration.ofDays(3));
        Instant later = NOW.minus(Duration.ofDays(1));

        repository.insert(List.of(entry(user, "psu board", first).build()));
        repository.insert(List.of(entry(user, "PSU Board", later).build(), entry(user, "PSU Board", later).build()));
        // an older request written late does not move last_seen back
        repository.insert(List.of(entry(user, "Psu Board", first.plusSeconds(60)).build()));

        assertThat(repository.userProjects()).singleElement().satisfies(p -> {
            assertThat(p.firstSeen()).isEqualTo(first);
            assertThat(p.lastSeen()).isEqualTo(later);
            assertThat(p.requests()).isEqualTo(4);
            assertThat(p.project()).isEqualTo("Psu Board");
            assertThat(p.projectKey()).isEqualTo("psu board");
        });
    }

    @Test
    void requestsWithoutAProjectOrAUserSkipTheRegister() {
        UUID user = user("erin", "Erin");

        repository.insert(List.of(entry(user, null, NOW).build(), entry(null, "orphan", NOW).build()));

        assertThat(rows()).hasSize(2);
        assertThat(repository.userProjects()).isEmpty();
        assertThat(repository.withoutProject()).isEqualTo(1);
    }

    @Test
    void purgeDeletesOldRowsAndLeavesTheRegister() {
        UUID user = user("fay", "Fay");
        repository.insert(List.of(entry(user, "old", NOW.minus(Duration.ofDays(40))).query("old").build()));
        repository.insert(List.of(entry(user, "new", NOW).query("new").build()));

        int deleted = repository.purgeOlderThan(NOW.minus(Duration.ofDays(30)));

        assertThat(deleted).isEqualTo(1);
        assertThat(rows()).extracting(r -> r.get("query")).containsExactly("new");
        assertThat(repository.userProjects()).extracting(QueryAuditRepository.UserProject::projectKey)
                .containsExactly("new", "old");
    }

    @Test
    void userProjectsNamesTheUserByDisplayNameThenSubjectThenId() {
        UUID named = user("sub-named", "Grace Hopper");
        UUID unnamed = user("sub-unnamed", "");
        UUID noName = user("sub-null", null);
        UUID deleted = UUID.randomUUID();

        repository.insert(List.of(entry(named, "p1", NOW.minusSeconds(3)).build(),
                entry(unnamed, "p2", NOW.minusSeconds(2)).build(), entry(noName, "p3", NOW.minusSeconds(1)).build(),
                entry(deleted, "p4", NOW).build()));

        assertThat(repository.userProjects())
                .extracting(QueryAuditRepository.UserProject::userId, QueryAuditRepository.UserProject::user)
                .containsExactly(org.assertj.core.api.Assertions.tuple(deleted, deleted.toString()),
                        org.assertj.core.api.Assertions.tuple(noName, "sub-null"),
                        org.assertj.core.api.Assertions.tuple(unnamed, "sub-unnamed"),
                        org.assertj.core.api.Assertions.tuple(named, "Grace Hopper"));
    }

    @Test
    void recentReturnsTheNewestFirstWithTheReturnedPartsSummed() {
        UUID user = user("hana", "Hana");
        repository.insert(List.of(
                entry(user, "p", NOW.minusSeconds(30)).query("oldest").build(),
                entry(user, null, NOW).query("newest").durationMs(5L)
                        .results(Map.of("MOUSER", Map.of("returned", 3), "TME", Map.of("returned", 4),
                                "LCSC", Map.of("error", "unavailable"))).build(),
                entry(user, "p", NOW.minusSeconds(10)).query("middle")
                        .results(Map.of("MOUSER", Map.of("returned", 0))).build()));

        List<QueryAuditRepository.RecentRequest> recent = repository.recent(2);

        assertThat(recent).extracting(QueryAuditRepository.RecentRequest::query).containsExactly("newest", "middle");
        QueryAuditRepository.RecentRequest newest = recent.getFirst();
        assertThat(newest.returned()).isEqualTo(7);
        assertThat(newest.user()).isEqualTo("Hana");
        assertThat(newest.project()).isNull();
        assertThat(newest.channel()).isEqualTo("mcp");
        assertThat(newest.operation()).isEqualTo("search");
        assertThat(newest.outcome()).isEqualTo("ok");
        assertThat(newest.durationMs()).isEqualTo(5);
        assertThat(newest.at()).isEqualTo(NOW);
        assertThat(recent.get(1).returned()).isZero();
        assertThat(repository.recent(10).getLast().returned()).isNull();
    }

    @Test
    void totalsCountPerChannelAndOutcome() {
        repository.insert(List.of(entry(null, null, NOW).build(), entry(null, "p", NOW).build(),
                entry(null, null, NOW).outcome(AuditEntry.REJECTED).build(),
                entry(null, "p", NOW).channel(AuditChannel.WEB).build()));

        assertThat(repository.totals()).containsExactly(Map.entry("mcp ok", 2L), Map.entry("mcp rejected", 1L),
                Map.entry("web ok", 1L));
        assertThat(repository.withoutProject()).isEqualTo(2);
    }

    @Test
    void anEntryWithoutATimeIsStampedNow() {
        repository.insert(List.of(entry(null, null, null).build()));

        OffsetDateTime at = jdbc.sql("SELECT occurred_at FROM query_audit").query(OffsetDateTime.class).single();
        assertThat(at).isAfter(NOW.minusSeconds(60).atOffset(ZoneOffset.UTC));
    }
}
