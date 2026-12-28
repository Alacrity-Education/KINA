package ro.alacrity.kina.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import ro.alacrity.kina.TestWiring;
import ro.alacrity.kina.TestcontainersConfiguration;
import ro.alacrity.kina.distributor.DistributorClient;
import ro.alacrity.kina.distributor.DistributorRegistry;
import ro.alacrity.kina.distributor.DistributorSearchPage;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.domain.Part;
import ro.alacrity.kina.domain.PriceBreak;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The project is recorded only (DESIGN.md 3.9): two projects asking the same thing share one cached search. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
class ProjectCacheIsolationTest {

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

    static final class FakeMouser implements DistributorClient {
        final AtomicInteger searches = new AtomicInteger();
        private final Part part = new Part(Distributor.MOUSER, "603-CC0805KRX7R", "YAGEO", "CC0805KRX7R",
                "MLCC 10uF 25V X7R 0805 10%", "Ceramic Capacitors", null, 1000, 1, 1,
                List.of(new PriceBreak(1, new BigDecimal("0.10"), "EUR")), null, null,
                "https://example.invalid/p", Map.of(), Map.of(), Instant.now());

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
            return new DistributorSearchPage(offset == 0 ? List.of(part) : List.of(), 1, false);
        }

        @Override
        public Optional<Part> getPart(String partNumber) {
            return Optional.empty();
        }
    }

    @Test
    void theSameQueryOfTwoProjectsIsOneCacheEntry() {
        String first = search("Alpha");
        int calls = MOUSER.searches.get();
        String second = search("Beta");

        assertThat(first).contains("\"project\":\"Alpha\"", "\"cache\":\"miss\"");
        assertThat(second).contains("\"project\":\"Beta\"", "\"cache\":\"hit\"");
        assertThat(MOUSER.searches.get()).isEqualTo(calls);
        assertThat(jdbc.sql("SELECT count(*) FROM cached_searches").query(Long.class).single()).isEqualTo(1);
    }

    private String search(String project) {
        return client.get().uri("/api/v1/parts/search?q=10uF X7R 0805&project={p}", project)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseBody();
    }
}
