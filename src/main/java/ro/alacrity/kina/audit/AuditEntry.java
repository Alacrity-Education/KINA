package ro.alacrity.kina.audit;

import lombok.Builder;
import ro.alacrity.kina.domain.ProjectName;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One row of {@code query_audit} (DESIGN.md 3.9, 8). {@code results} maps a distributor name to its outcome
 * ({@code returned}, {@code cache}, {@code live_calls}, {@code error}, {@code reason}); never parts or prices.
 *
 * @param outcome {@value #OK}, {@value #ERROR} or {@value #REJECTED}
 * @param error   a short error code or exception class name, never a message
 */
@Builder(toBuilder = true)
public record AuditEntry(Instant occurredAt, UUID userId, UUID tokenId, AuditChannel channel,
                         AuditOperation operation, UUID batchId, ProjectName project, String query,
                         String distributor, List<String> distributors, Integer quantity, Integer maxResults,
                         String detail, boolean bypassCache, String outcome, String error, Long durationMs,
                         Map<String, Map<String, Object>> results) {

    public static final String OK = "ok";
    public static final String ERROR = "error";
    public static final String REJECTED = "rejected";

    public AuditEntry {
        distributors = distributors == null ? List.of() : List.copyOf(distributors);
        results = results == null ? Map.of() : results;
        query = query == null ? "" : query;
    }
}
