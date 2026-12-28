package ro.alacrity.kina.audit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import ro.alacrity.kina.domain.ProjectName;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code query_audit} and {@code user_projects} (DESIGN.md 3.9, 8): plain SQL over {@link JdbcClient}. A write adds the
 * rows of one request and, for the rows with a user and a project, raises the user+project register in the same
 * transaction.
 */
@Repository
public class QueryAuditRepository {

    @Autowired private JdbcClient jdbc;
    @Autowired private JsonMapper jsonMapper;

    /** Inserts {@code entries} (one request: a search, a lookup or every query of a batch) and updates the register. */
    @Transactional
    public void insert(List<AuditEntry> entries) {
        Map<List<Object>, ProjectCount> register = new LinkedHashMap<>();
        for (AuditEntry e : entries) {
            ProjectName project = e.project();
            jdbc.sql("""
                            INSERT INTO query_audit (occurred_at, user_id, token_id, client_id, channel, operation,
                                batch_id, project, project_key, query, distributor, distributors, quantity, max_results,
                                detail, bypass_cache, outcome, error, duration_ms, results)
                            VALUES (?, ?, ?, (SELECT oauth_client_id FROM access_tokens WHERE id = ?), ?, ?, ?, ?, ?, ?,
                                ?, ?::text[], ?, ?, ?, ?, ?, ?, ?, ?::jsonb)""")
                    .params(utc(e.occurredAt()), e.userId(), e.tokenId(), e.tokenId(), e.channel().code(),
                            e.operation().code(), e.batchId(), ProjectName.displayOf(project),
                            project == null ? null : project.key(), e.query(), e.distributor(),
                            arrayLiteral(e.distributors()), e.quantity(), e.maxResults(), e.detail(), e.bypassCache(),
                            e.outcome(), e.error(), e.durationMs() == null ? null : (int) Math.min(Integer.MAX_VALUE,
                                    e.durationMs()), jsonMapper.writeValueAsString(e.results()))
                    .update();
            if (e.userId() != null && project != null) {
                register.merge(List.of(e.userId(), project.key()), new ProjectCount(project, e.occurredAt(), 1),
                        (a, b) -> new ProjectCount(b.project(), b.at(), a.requests() + b.requests()));
            }
        }
        register.forEach((key, count) -> jdbc.sql("""
                        INSERT INTO user_projects (user_id, project_key, project, first_seen_at, last_seen_at, requests)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (user_id, project_key) DO UPDATE
                           SET project = EXCLUDED.project,
                               last_seen_at = GREATEST(user_projects.last_seen_at, EXCLUDED.last_seen_at),
                               requests = user_projects.requests + EXCLUDED.requests""")
                .params(key.get(0), count.project().key(), count.project().display(), utc(count.at()),
                        utc(count.at()), count.requests())
                .update());
    }

    private record ProjectCount(ProjectName project, Instant at, long requests) {
    }

    /** Deletes {@code query_audit} rows older than {@code cutoff}; {@code user_projects} is never purged. */
    public int purgeOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM query_audit WHERE occurred_at < ?").param(utc(cutoff)).update();
    }

    // ---- reading (the Status tab and the project gauges) ----------------------------------------------------------

    /**
     * One row of the user+project register, with the user's display name (or provider subject) from {@code users}.
     */
    public record UserProject(UUID userId, String user, String project, String projectKey, Instant firstSeen,
                              Instant lastSeen, long requests) {
    }

    /** The whole register, most recently active first. */
    public List<UserProject> userProjects() {
        return jdbc.sql("""
                        SELECT p.user_id, COALESCE(NULLIF(u.display_name, ''), u.subject, p.user_id::text) AS user_name,
                               p.project, p.project_key, p.first_seen_at, p.last_seen_at, p.requests
                          FROM user_projects p LEFT JOIN users u ON u.id = p.user_id
                         ORDER BY p.last_seen_at DESC, p.project_key, p.user_id""")
                .query((rs, n) -> new UserProject(rs.getObject("user_id", UUID.class), rs.getString("user_name"),
                        rs.getString("project"), rs.getString("project_key"),
                        instant(rs.getTimestamp("first_seen_at")), instant(rs.getTimestamp("last_seen_at")),
                        rs.getLong("requests")))
                .list();
    }

    /** One recent audited request, for the Status tab. */
    public record RecentRequest(Instant at, UUID userId, String user, String project, String channel, String operation,
                                String query, String distributor, String outcome, Integer durationMs,
                                Integer returned) {
    }

    /** The newest {@code limit} audited requests, newest first. */
    public List<RecentRequest> recent(int limit) {
        return recent(limit, null, null);
    }

    /**
     * The newest {@code limit} audited requests, newest first. {@code projectKey} (lower case) and {@code user} (the
     * name as {@link RecentRequest#user()} shows it) filter by exact match; null means no filter.
     */
    public List<RecentRequest> recent(int limit, String projectKey, String user) {
        return jdbc.sql("""
                        SELECT a.occurred_at, a.user_id, COALESCE(NULLIF(u.display_name, ''), u.subject, a.user_id::text) AS user_name,
                               a.project, a.channel, a.operation, a.query, a.distributor, a.outcome, a.duration_ms,
                               (SELECT sum((v ->> 'returned')::int) FROM jsonb_each(a.results) AS r(k, v)
                                 WHERE jsonb_typeof(v -> 'returned') = 'number') AS returned
                          FROM query_audit a LEFT JOIN users u ON u.id = a.user_id
                         WHERE (CAST(:project AS text) IS NULL OR a.project_key = :project)
                           AND (CAST(:user AS text) IS NULL
                                OR COALESCE(NULLIF(u.display_name, ''), u.subject, a.user_id::text) = :user)
                         ORDER BY a.occurred_at DESC, a.id DESC
                         LIMIT :limit""")
                .param("project", projectKey)
                .param("user", user)
                .param("limit", limit)
                .query((rs, n) -> new RecentRequest(instant(rs.getTimestamp("occurred_at")),
                        rs.getObject("user_id", UUID.class), rs.getString("user_name"),
                        rs.getString("project"), rs.getString("channel"), rs.getString("operation"),
                        rs.getString("query"), rs.getString("distributor"), rs.getString("outcome"),
                        (Integer) rs.getObject("duration_ms"), rs.getObject("returned") == null ? null
                                : ((Number) rs.getObject("returned")).intValue()))
                .list();
    }

    /** Audited requests per channel and outcome (the totals the Status tab shows). */
    public Map<String, Long> totals() {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.sql("SELECT channel, outcome, count(*) AS n FROM query_audit GROUP BY channel, outcome ORDER BY 1, 2")
                .query(rs -> {
                    out.put(rs.getString("channel") + " " + rs.getString("outcome"), rs.getLong("n"));
                });
        return out;
    }

    /** Audited requests without a project. */
    public long withoutProject() {
        Long n = jdbc.sql("SELECT count(*) FROM query_audit WHERE project_key IS NULL").query(Long.class).single();
        return n == null ? 0 : n;
    }

    /**
     * The user name shown on the Status tab and in the {@code user} tag of the project gauges: the display name, or,
     * when it is missing or an e-mail address (the login's last resort), {@code user <first 8 characters of the id>}.
     * E-mail addresses are never shown.
     */
    public static String shownUser(String name, UUID userId) {
        if (name != null && !name.isBlank() && !name.contains("@")) {
            return name;
        }
        return userId == null ? "unknown" : "user " + userId.toString().substring(0, 8);
    }

    private static String arrayLiteral(List<String> values) {
        List<String> quoted = new ArrayList<>(values.size());
        for (String v : values) {
            quoted.add('"' + v.replace("\\", "\\\\").replace("\"", "\\\"") + '"');
        }
        return "{" + String.join(",", quoted) + "}";
    }

    private static OffsetDateTime utc(Instant instant) {
        return (instant == null ? Instant.now() : instant).atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
