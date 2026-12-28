package ro.alacrity.kina.audit;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import ro.alacrity.kina.TestWiring;
import ro.alacrity.kina.cache.CacheStatus;
import ro.alacrity.kina.distributor.DistributorException;
import ro.alacrity.kina.domain.BatchSearchRequest;
import ro.alacrity.kina.domain.BatchSearchResponse;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.domain.DistributorResult;
import ro.alacrity.kina.domain.PartLookupResponse;
import ro.alacrity.kina.domain.ProjectName;
import ro.alacrity.kina.domain.RankingMode;
import ro.alacrity.kina.domain.ResponseDetail;
import ro.alacrity.kina.domain.SearchRequest;
import ro.alacrity.kina.domain.SearchResponse;
import ro.alacrity.kina.metrics.KinaMetrics;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class QueryAuditServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");
    private static final UUID USER = UUID.randomUUID();
    private static final UUID TOKEN = UUID.randomUUID();

    private final QueryAuditRepository repository = mock(QueryAuditRepository.class);
    private final KinaMetrics metrics = mock(KinaMetrics.class);

    private QueryAuditService service(String... properties) {
        return TestWiring.wire(new QueryAuditService(), "repository", repository,
                "properties", TestWiring.properties(properties), "metrics", metrics,
                "clock", Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static QueryAuditService.Asked asked(String project) {
        return new QueryAuditService.Asked(new AuditCaller(USER, TOKEN), AuditChannel.MCP, ProjectName.parse(project));
    }

    private static SearchResponse response(String query) {
        return new SearchResponse(query, null, RankingMode.FALLBACK, null, List.of(
                DistributorResult.builder().distributor(Distributor.MOUSER).returned(3).cache(CacheStatus.MISS)
                        .liveCalls(2).build(),
                DistributorResult.failed(Distributor.TME, "rate_limited", CacheStatus.BYPASSED)));
    }

    @SuppressWarnings("unchecked")
    private List<AuditEntry> written() {
        ArgumentCaptor<List<AuditEntry>> captor = ArgumentCaptor.forClass(List.class);
        verify(repository).insert(captor.capture());
        return captor.getValue();
    }

    @Test
    void aSearchIsRecordedWithItsResultsPerDistributorAndEchoesTheProject() {
        SearchRequest request = SearchRequest.of("10uF 0805", 7, EnumSet.of(Distributor.TME, Distributor.MOUSER),
                true, 25, ResponseDetail.FULL, null);

        SearchResponse out = service().search(asked("  PSU   rev B "), request, () -> response("10uF 0805"));

        assertThat(out.project()).isEqualTo("PSU rev B");
        AuditEntry e = written().getFirst();
        assertThat(e.occurredAt()).isEqualTo(NOW);
        assertThat(e.userId()).isEqualTo(USER);
        assertThat(e.tokenId()).isEqualTo(TOKEN);
        assertThat(e.channel()).isEqualTo(AuditChannel.MCP);
        assertThat(e.operation()).isEqualTo(AuditOperation.SEARCH);
        assertThat(e.batchId()).isNull();
        assertThat(e.project()).isEqualTo(new ProjectName("PSU rev B", "psu rev b"));
        assertThat(e.query()).isEqualTo("10uF 0805");
        assertThat(e.distributor()).isNull();
        assertThat(e.distributors()).containsExactly("MOUSER", "TME");
        assertThat(e.quantity()).isEqualTo(25);
        assertThat(e.maxResults()).isEqualTo(7);
        assertThat(e.detail()).isEqualTo("full");
        assertThat(e.bypassCache()).isTrue();
        assertThat(e.outcome()).isEqualTo(AuditEntry.OK);
        assertThat(e.error()).isNull();
        assertThat(e.durationMs()).isNotNegative();
        assertThat(e.results()).containsOnlyKeys("MOUSER", "TME");
        assertThat(e.results().get("MOUSER")).containsEntry("returned", 3).containsEntry("cache", "miss")
                .containsEntry("live_calls", 2).containsEntry("error", null);
        assertThat(e.results().get("TME")).containsEntry("returned", 0).containsEntry("cache", "bypassed")
                .containsEntry("live_calls", 0).containsEntry("error", "rate_limited");
        verify(metrics).auditRecorded("mcp");
    }

    @Test
    void withoutAProjectTheResponseHasNoneAndTheQueryIsCut() {
        SearchResponse out = service().search(asked(null), SearchRequest.of("x".repeat(1500)), () -> response("x"));

        assertThat(out.project()).isNull();
        assertThat(written().getFirst().project()).isNull();
        assertThat(written().getFirst().query()).hasSize(1000);
    }

    @Test
    void aBatchWritesOneRowPerQueryWithTheBatchSettingsApplied() {
        BatchSearchRequest request = BatchSearchRequest.of(
                List.of(SearchRequest.of("a", 2, null, null, 5, null, null), SearchRequest.of("b")),
                Set.of(Distributor.MOUSER), true, ResponseDetail.FULL, null);

        BatchSearchResponse out = service().batch(asked("Amp"), request,
                () -> new BatchSearchResponse(List.of(response("a"), response("b"))));

        assertThat(out.project()).isEqualTo("Amp");
        assertThat(out.results()).extracting(SearchResponse::project).containsOnly("Amp");
        List<AuditEntry> entries = written();
        assertThat(entries).extracting(AuditEntry::query).containsExactly("a", "b");
        assertThat(entries).extracting(AuditEntry::batchId).containsOnly(entries.getFirst().batchId())
                .doesNotContainNull();
        assertThat(entries).allSatisfy(e -> {
            assertThat(e.operation()).isEqualTo(AuditOperation.BATCH);
            assertThat(e.distributors()).containsExactly("MOUSER");
            assertThat(e.detail()).isEqualTo("full");
            assertThat(e.bypassCache()).isTrue();
            assertThat(e.outcome()).isEqualTo(AuditEntry.OK);
            assertThat(e.results()).containsKey("MOUSER");
        });
        assertThat(entries).extracting(AuditEntry::quantity).containsExactly(5, 1);
        assertThat(entries).extracting(AuditEntry::maxResults).containsExactly(2, 10);
        verify(metrics, times(2)).auditRecorded("mcp");
    }

    @Test
    void aFailedBatchRecordsEveryQueryAsErrorAndRethrows() {
        BatchSearchRequest request = BatchSearchRequest.of(
                List.of(SearchRequest.of("a"), SearchRequest.of("b")), Set.of(), false);
        IllegalStateException failure = new IllegalStateException("secret detail");

        assertThatThrownBy(() -> service().batch(asked("Amp"), request, () -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(written()).hasSize(2).allSatisfy(e -> {
            assertThat(e.outcome()).isEqualTo(AuditEntry.ERROR);
            assertThat(e.error()).isEqualTo("IllegalStateException");
        });
    }

    @Test
    void aLookupIsRecorded() {
        PartLookupResponse out = service().lookup(asked("Amp"), Distributor.MOUSER, "  603-X ", 4, "full", true,
                () -> PartLookupResponse.notFound(Distributor.MOUSER, "603-X", CacheStatus.MISS, "timeout"));

        assertThat(out.project()).isEqualTo("Amp");
        AuditEntry e = written().getFirst();
        assertThat(e.operation()).isEqualTo(AuditOperation.LOOKUP);
        assertThat(e.query()).isEqualTo("603-X");
        assertThat(e.distributor()).isEqualTo("MOUSER");
        assertThat(e.distributors()).containsExactly("MOUSER");
        assertThat(e.quantity()).isEqualTo(4);
        assertThat(e.detail()).isEqualTo("full");
        assertThat(e.bypassCache()).isTrue();
        assertThat(e.outcome()).isEqualTo(AuditEntry.OK);
        Map<String, Object> mouser = e.results().get("MOUSER");
        assertThat(mouser).containsEntry("found", false).containsEntry("cache", "miss")
                .containsEntry("error", "timeout").containsEntry("returned", 0);
    }

    @Test
    void theQueryOfALookupIsCutToo() {
        service().lookup(asked(null), Distributor.MOUSER, "9".repeat(1500), 1, "full", false,
                () -> PartLookupResponse.notFound(Distributor.MOUSER, "9", null, null));

        assertThat(written().getFirst().query()).hasSize(1000);
    }

    @Test
    void aDistributorFailureRecordsItsCodeAndRethrows() {
        DistributorException failure = new DistributorException(Distributor.TME,
                DistributorException.Kind.RATE_LIMITED, "429 https://example.invalid/?key=secret");

        assertThatThrownBy(() -> service().search(asked("Amp"), SearchRequest.of("a"), () -> {
            throw failure;
        })).isSameAs(failure);

        AuditEntry e = written().getFirst();
        assertThat(e.outcome()).isEqualTo(AuditEntry.ERROR);
        assertThat(e.error()).isEqualTo("rate_limited");
        assertThat(e.results()).isEmpty();
    }

    @Test
    void anyOtherFailureRecordsTheClassNameAndRethrows() {
        assertThatThrownBy(() -> service().lookup(asked(null), Distributor.TME, "X", 1, "full", false, () -> {
            throw new UnsupportedOperationException("do not store me");
        })).isInstanceOf(UnsupportedOperationException.class);

        AuditEntry e = written().getFirst();
        assertThat(e.outcome()).isEqualTo(AuditEntry.ERROR);
        assertThat(e.error()).isEqualTo("UnsupportedOperationException");
    }

    @Test
    void aRefusedRequestIsRecordedAsRejected() {
        service().rejected(new AuditCaller(USER, TOKEN), AuditChannel.REST, AuditOperation.SEARCH, "  10k ",
                new IllegalArgumentException("project must not contain control characters"));

        AuditEntry e = written().getFirst();
        assertThat(e.outcome()).isEqualTo(AuditEntry.REJECTED);
        assertThat(e.query()).isEqualTo("10k");
        assertThat(e.userId()).isEqualTo(USER);
        assertThat(e.project()).isNull();
        assertThat(e.error()).isEqualTo("IllegalArgumentException");
    }

    @Test
    void disabledWritesNothingButStillAnswers() {
        QueryAuditService service = service("kina.audit.enabled", "false");

        SearchResponse out = service.search(asked("Amp"), SearchRequest.of("a"), () -> response("a"));
        service.rejected(AuditCaller.UNKNOWN, AuditChannel.MCP, AuditOperation.SEARCH, "a",
                new IllegalArgumentException());

        assertThat(out.project()).isEqualTo("Amp");
        verifyNoInteractions(repository, metrics);
    }

    @Test
    void aRepositoryFailureIsSwallowedAndCounted() {
        doThrow(new IllegalStateException("database gone")).when(repository).insert(anyList());

        SearchResponse out = service().search(asked("Amp"), SearchRequest.of("a"), () -> response("a"));

        assertThat(out.project()).isEqualTo("Amp");
        verify(metrics).auditWriteFailed();
        verify(metrics, times(0)).auditRecorded("mcp");
    }

    @Test
    void aRepositoryFailureDoesNotReplaceTheRequestsOwnException() {
        doThrow(new IllegalStateException("database gone")).when(repository).insert(anyList());
        UnsupportedOperationException failure = new UnsupportedOperationException();

        assertThatThrownBy(() -> service().search(asked("Amp"), SearchRequest.of("a"), () -> {
            throw failure;
        })).isSameAs(failure);
    }

    @Test
    void theProjectIsOptionalByDefault() {
        QueryAuditService service = service();

        assertThat(service.projectRequired()).isFalse();
        assertThat(service.project(null)).isNull();
        assertThat(service.project("  ")).isNull();
        assertThat(service.project(" A  b ").display()).isEqualTo("A b");
    }

    @Test
    void requireProjectRefusesNullAndBlank() {
        QueryAuditService service = service("kina.audit.require-project", "true");

        assertThat(service.projectRequired()).isTrue();
        for (String raw : new String[] {null, "", " \t "}) {
            assertThatThrownBy(() -> service.project(raw)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(QueryAuditService.PROJECT_REQUIRED);
        }
        assertThat(service.project("Amp").key()).isEqualTo("amp");
    }
}
