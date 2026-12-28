package ro.alacrity.kina.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import ro.alacrity.kina.config.KinaProperties;
import ro.alacrity.kina.distributor.DistributorException;
import ro.alacrity.kina.domain.BatchSearchRequest;
import ro.alacrity.kina.domain.BatchSearchResponse;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.domain.DistributorResult;
import ro.alacrity.kina.domain.PartLookupResponse;
import ro.alacrity.kina.domain.ProjectName;
import ro.alacrity.kina.domain.SearchRequest;
import ro.alacrity.kina.domain.SearchResponse;
import ro.alacrity.kina.metrics.KinaMetrics;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The audit log (DESIGN.md 3.9): every search, batch and part lookup on the MCP, REST and web channels is written to
 * {@code query_audit} with the caller and the project, and raises the user+project register {@code user_projects}.
 * The entry points call {@link #project(String)} first (normalise, and refuse a missing project when
 * {@code kina.audit.require-project} is set), then run the request through {@link #search}, {@link #batch} or
 * {@link #lookup}. Writing never fails a request: an error is logged (no payload) and counted
 * ({@code kina_audit_write_failures_total}).
 */
@Slf4j
@Service
public class QueryAuditService {

    /** The message of a refused request without a project. */
    public static final String PROJECT_REQUIRED = "project is required: pass the name of the project the parts are "
            + "for (e.g. the KiCad project or repository name).";

    @Autowired private QueryAuditRepository repository;
    @Autowired private KinaProperties properties;
    @Autowired private KinaMetrics metrics;
    @Autowired private Clock clock;

    /** What a request asked, for its audit row. */
    public record Asked(AuditCaller caller, AuditChannel channel, ProjectName project) {
    }

    /** Whether {@code kina.audit.require-project} is set. */
    public boolean projectRequired() {
        return properties.audit().requireProject();
    }

    /**
     * The normalised project of a request.
     *
     * @throws IllegalArgumentException when it is invalid, or missing while {@code kina.audit.require-project} is set
     */
    public ProjectName project(String raw) {
        ProjectName project = ProjectName.parse(raw);
        if (project == null && projectRequired()) {
            throw new IllegalArgumentException(PROJECT_REQUIRED);
        }
        return project;
    }

    /** Runs one search and records it; the response carries the project. */
    public SearchResponse search(Asked asked, SearchRequest request, Supplier<SearchResponse> call) {
        Instant at = clock.instant();
        long started = System.nanoTime();
        try {
            SearchResponse response = call.get().withProject(ProjectName.displayOf(asked.project()));
            write(List.of(searchEntry(asked, AuditOperation.SEARCH, null, request, at, elapsed(started))
                    .outcome(AuditEntry.OK).results(results(response)).build()));
            return response;
        } catch (RuntimeException e) {
            write(List.of(searchEntry(asked, AuditOperation.SEARCH, null, request, at, elapsed(started))
                    .outcome(AuditEntry.ERROR).error(errorCode(e)).build()));
            throw e;
        }
    }

    /** Runs one batch and records one row per query (sharing a batch id); the response carries the project. */
    public BatchSearchResponse batch(Asked asked, BatchSearchRequest request, Supplier<BatchSearchResponse> call) {
        Instant at = clock.instant();
        long started = System.nanoTime();
        UUID batchId = UUID.randomUUID();
        List<SearchRequest> queries = request.expanded();
        try {
            BatchSearchResponse response = call.get().withProject(ProjectName.displayOf(asked.project()));
            long ms = elapsed(started);
            List<AuditEntry> entries = new ArrayList<>();
            for (int i = 0; i < queries.size(); i++) {
                SearchResponse r = i < response.results().size() ? response.results().get(i) : null;
                entries.add(searchEntry(asked, AuditOperation.BATCH, batchId, queries.get(i), at,
                        ms).outcome(r == null ? AuditEntry.ERROR : AuditEntry.OK)
                        .results(r == null ? Map.of() : results(r)).build());
            }
            write(entries);
            return response;
        } catch (RuntimeException e) {
            long ms = elapsed(started);
            write(queries.stream().map(q -> searchEntry(asked, AuditOperation.BATCH, batchId, q,
                    at, ms).outcome(AuditEntry.ERROR).error(errorCode(e)).build()).toList());
            throw e;
        }
    }

    /** Runs one part lookup and records it; the response carries the project. */
    public PartLookupResponse lookup(Asked asked, Distributor distributor, String partNumber, int quantity,
                                     String detail, boolean bypassCache, Supplier<PartLookupResponse> call) {
        Instant at = clock.instant();
        long started = System.nanoTime();
        AuditEntry.AuditEntryBuilder entry = base(asked, AuditOperation.LOOKUP, at)
                .query(partNumber == null ? "" : truncate(partNumber.strip()))
                .distributor(distributor == null ? null : distributor.name())
                .distributors(distributor == null ? List.of() : List.of(distributor.name()))
                .quantity(quantity).detail(detail).bypassCache(bypassCache);
        try {
            PartLookupResponse response = call.get().withProject(ProjectName.displayOf(asked.project()));
            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("found", response.found());
            outcome.put("cache", response.cache() == null ? null : response.cache().jsonValue());
            outcome.put("error", response.error());
            outcome.put("reason", response.reason());
            outcome.put("returned", response.part() == null ? 0 : 1);
            write(List.of(entry.durationMs(elapsed(started)).outcome(AuditEntry.OK)
                    .results(Map.of(distributor == null ? "?" : distributor.name(), outcome)).build()));
            return response;
        } catch (RuntimeException e) {
            write(List.of(entry.durationMs(elapsed(started)).outcome(AuditEntry.ERROR).error(errorCode(e)).build()));
            throw e;
        }
    }

    /**
     * Records a request refused before it ran (an invalid or missing project, an invalid parameter): outcome
     * {@code rejected}, nothing else asked.
     */
    public void rejected(AuditCaller caller, AuditChannel channel, AuditOperation operation, String query,
                         RuntimeException reason) {
        write(List.of(AuditEntry.builder().occurredAt(clock.instant()).userId(caller.userId())
                .tokenId(caller.tokenId()).channel(channel).operation(operation)
                .query(query == null ? "" : truncate(query.strip())).outcome(AuditEntry.REJECTED)
                .error(errorCode(reason)).build()));
    }

    private AuditEntry.AuditEntryBuilder base(Asked asked, AuditOperation operation, Instant at) {
        AuditCaller caller = asked.caller() == null ? AuditCaller.UNKNOWN : asked.caller();
        return AuditEntry.builder().occurredAt(at).userId(caller.userId()).tokenId(caller.tokenId())
                .channel(asked.channel()).operation(operation).project(asked.project());
    }

    private AuditEntry.AuditEntryBuilder searchEntry(Asked asked, AuditOperation operation, UUID batchId,
                                                     SearchRequest request, Instant at, long ms) {
        return base(asked, operation, at).batchId(batchId).query(truncate(request.query()))
                .distributors(request.distributors().stream().map(Distributor::name).sorted().toList())
                .quantity(request.quantity()).maxResults(request.maxResults()).detail(request.detail().jsonValue())
                .bypassCache(request.bypassCache()).durationMs(ms);
    }

    /** Per distributor: returned, cache, live calls, error. */
    static Map<String, Map<String, Object>> results(SearchResponse response) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (DistributorResult d : response.distributors()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("returned", d.returned());
            r.put("cache", d.cache() == null ? null : d.cache().jsonValue());
            r.put("live_calls", d.liveCalls());
            r.put("error", d.error());
            out.put(d.distributor().name(), r);
        }
        return out;
    }

    private void write(List<AuditEntry> entries) {
        if (!properties.audit().enabled() || entries.isEmpty()) {
            return;
        }
        try {
            repository.insert(entries);
            entries.forEach(e -> metrics.auditRecorded(e.channel().code()));
        } catch (RuntimeException e) {
            metrics.auditWriteFailed();
            log.warn("Writing {} audit row(s) failed: {}", entries.size(), e.getClass().getName());
        }
    }

    /** The distributor error code, or the exception's simple class name; never its message. */
    static String errorCode(RuntimeException e) {
        if (e instanceof DistributorException de) {
            return de.errorCode();
        }
        return e.getClass().getSimpleName();
    }

    private static String truncate(String query) {
        if (query == null) {
            return "";
        }
        return query.length() <= 1000 ? query : query.substring(0, 1000);
    }

    private static long elapsed(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
