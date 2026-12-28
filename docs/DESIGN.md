# KINA design specification

KINA is an MCP server and HTTP API that lets an LLM (Claude) search electronic components across
three distributors: **LCSC** (served from the JLCPCB parts database), **TME** (API v2) and **Mouser**.
This document is the binding contract for the implementation. The original brief that started the project is no longer kept in the repository; where this document is silent, the code is the reference.

## 1. Stack

| Concern | Decision |
|---|---|
| Language / build | Java 21 (`maven.compiler.release=21`), Maven with wrapper (`./mvnw`), single module |
| Framework | Spring Boot **4.1.1** (parent POM), Spring Framework 7, Jackson **3** (`tools.jackson.*`; annotations stay `com.fasterxml.jackson.annotation.*`) |
| MCP | Spring AI **2.0.1** BOM, `spring-ai-starter-mcp-server-webmvc` (MCP Java SDK 2.0.0, Jackson 3), Streamable HTTP transport, **stateless** protocol, endpoint `/mcp`; tool annotations `org.springframework.ai.mcp.annotation.McpTool`/`McpToolParam` |
| Web | Spring MVC, Thymeleaf for the small web UI (Search, MCP and Status tabs), Spring Security, `spring-boot-starter-security-oauth2-client` for OIDC login (Boot 4 deprecates the old `spring-boot-starter-oauth2-client` name) |
| Persistence | PostgreSQL 17, Flyway migrations, `JdbcClient` (no JPA), JSONB for cached payloads |
| JLCPCB data | `org.xerial:sqlite-jdbc` reading the downloaded FTS5 database read-only |
| HTTP clients | Spring `RestClient` on the JDK `HttpClient`, explicit connect/read timeouts everywhere |
| Concurrency | `spring.threads.virtual.enabled=true`; distributor fetches run in parallel on virtual threads |
| Tests | JUnit 5, Mockito, `MockRestServiceServer` / recorded JSON fixtures, Testcontainers 2.x PostgreSQL (`org.testcontainers:testcontainers-postgresql`, class `org.testcontainers.postgresql.PostgreSQLContainer`) for repository and context tests |
| Ranking model | In-process cross-encoder `cross-encoder/ms-marco-MiniLM-L6-v2` (Apache-2.0) on ONNX Runtime for Java `com.microsoft.onnxruntime:onnxruntime:1.30.0` (CPU, bundled native library), own BERT WordPiece tokenizer (section 3.5) |
| Packaging | Multi-stage `Dockerfile`, `compose.yaml` with services `kina`, `postgres` |

Verify every starter artifact name against the Spring Boot 4.1.1 `spring-boot-dependencies` BOM
before writing the POM (Boot 4 renamed several starters, e.g. `spring-boot-starter-webmvc`,
`spring-boot-starter-flyway`, `spring-boot-starter-jdbc`). When an API is uncertain, download the
sources (`./mvnw dependency:sources`) and read them rather than guessing.

Base package: `ro.alacrity.kina`.

```
ro.alacrity.kina
├── KinaApplication
├── config/          KinaProperties (@ConfigurationProperties("kina")), HTTP client beans, Jackson, forwarded headers
├── domain/          Distributor, Part, PriceBreak, ParsedQuery, SearchRequest, SearchResponse DTOs, RankingMode,
│                    ConstraintKind (@Relax, @Match, RelaxStrategy, MatchMode), ComponentFamily, PolicyFamily,
│                    PartFeatures, MatchContext
├── distributor/     DistributorClient, DistributorSearchPage, DistributorException, DistributorRegistry
│   ├── mouser/      MouserClient, MouserProperties, response records, MouserPartMapper
│   ├── tme/         TmeClient, TmeTokenManager, TmeProperties, response records, TmePartMapper
│   └── lcsc/        JlcpcbDatabaseManager (download/refresh), JlcpcbSqliteSearch, LcscClient, JlcpcbPriceParser
├── cache/           PartCacheRepository, SearchCacheRepository, CacheProperties
├── search/          QueryParser, ParametricExtractor, PassiveDetails, DeterministicRanker, ConstraintPolicy,
│   │                SearchMatchContext, PartRanker, RankingService,
│   │                RankingScoreCache, PartSearchService (the sequence), ParallelRetrieval, DistributorRetriever
│   │                (LcscRetriever, CachedDistributorRetriever), PageCollector, StockRefresher, ResponseAssembler,
│   │                CorePhrases, Prepared, Fetched, Progress, PartLookupService, DistributorStatusService
│   └── ce/          CrossEncoderPartRanker, CrossEncoderModel (download/load), ModelDownloader, ModelLayout,
│                    BertTokenizer, ScoringBackend, OnnxScoringBackend
├── mcp/             KinaMcpTools (@McpTool methods)
├── metrics/         KinaMetrics (facade), MetricsStore, MetricsPersistence, MetricsGauges, MetricsController (3.7)
├── api/             PartsController, DistributorsController (/api/v1), ApiExceptionHandler (ProblemDetail)
├── security/        SecurityConfig, SecurityProperties, DevModeAuthenticationFilter, BearerTokenAuthenticationFilter,
│                    AccessTokenService, AccessTokenRepository, UserRepository, OidcUserSynchronizer, KinaPrincipal
├── oauth/           OAuthMetadataController, ClientRegistrationController, AuthorizationController, TokenController,
│                    RevocationController, OAuthClientRepository, AuthorizationCodeRepository, RefreshTokenRepository, Pkce
└── web/             SearchPageController, McpPageController, StatusPageController (Thymeleaf tabs), SearchView,
                     WebTabs, LoginErrorController, PublicUrlResolver
```

## 2. Domain model (exact contracts)

```java
public enum Distributor { LCSC, TME, MOUSER }

public enum RankingMode { BLENDED, FALLBACK }   // JSON "blended" / "fallback"

public record PriceBreak(int quantity, BigDecimal unitPrice, String currency) {}

/** A single in-stock offer from one distributor. Never construct one with stock <= 0, except the stock rule's
 *  exception below: a part requested explicitly by its part number, listed without stock, has stock 0. */
public record Part(
    Distributor distributor,
    String distributorPartNumber,      // LCSC "Cxxxxx", TME symbol, Mouser part number
    String manufacturer,
    String manufacturerPartNumber,
    String description,
    String category,                   // distributor category path, may be null
    String packageName,                // "0805", "SOT-23", may be null
    int stock,                         // quantity that ships now; > 0 (0 only for the exception of the stock rule)
    Integer minimumOrderQuantity,      // null when unknown
    Integer orderMultiple,             // null when unknown
    List<PriceBreak> prices,           // ascending by quantity, complete list as fetched
    String datasheetUrl,
    String photoUrl,                   // null when the distributor gives none (LCSC)
    String productUrl,
    Map<String, String> attributes,    // parametric attributes, insertion-ordered, e.g. "Capacitance" -> "10uF"
    Map<String, Object> extra,         // distributor specific details (lifecycle, RoHS, library type, lead time...)
    Instant fetchedAt
) {}
```

Price breaks are stored complete; they are trimmed to the **3 smallest quantity brackets** only
when building responses (`SearchResponse`/`PartResponse`).

### Distributor client contract

```java
public interface DistributorClient {
    Distributor distributor();
    boolean isConfigured();            // false when credentials/database are missing -> distributor reported as unavailable
    int maxPageSize();                 // Mouser 50, TME = max-results-per-search (default 60, API max 100), LCSC 200
    /** Returns in-stock parts only (stock > 0), in the distributor's own relevance order.
     *  offset is 0-based. totalResults is the distributor-reported total for the query. */
    DistributorSearchPage search(String query, int offset, int limit) throws DistributorException;
    Optional<Part> getPart(String distributorPartNumber) throws DistributorException;
    /** Same, but rate-limited calls may wait and retry within the request deadline (section 3.6).
     *  Defaults delegate to the methods above (LCSC has no rate limits); Mouser and TME override them,
     *  and their deadline-less methods use Deadline.immediate() (rate limits fail fast). */
    default DistributorSearchPage search(String query, int offset, int limit, Deadline deadline) { ... }
    default Optional<Part> getPart(String distributorPartNumber, Deadline deadline) { ... }
    /** get_part and requested part numbers: FOUND (in-stock Part), OUT_OF_STOCK (listed without ships-now stock: its
     *  identity and, when the distributor gives the data, the listed Part with stock 0) or NOT_FOUND. The default
     *  wraps getPart (every miss is NOT_FOUND); Mouser, TME and LCSC override it. */
    default PartLookupResult lookup(String partNumber, Deadline deadline) { ... }
    /** Current stock and prices by part number, as few calls as possible (TME /products/data, 50 per call; Mouser
     *  part-number search, 10 per call); a number missing from the result is unknown. Default (LCSC): empty. */
    default Map<String, StockUpdate> refreshStock(List<String> partNumbers, Deadline deadline) { ... }
}

public record StockUpdate(int stock /* <= 0: sold out */, List<PriceBreak> prices /* empty: keep the cached ones */) {}

public record PartLookupResult(Status status, Part part, Identity identity) {
    public enum Status { FOUND, OUT_OF_STOCK, NOT_FOUND }
    public record Identity(String partNumber, String manufacturer, String mpn, String description) {}
}

/** outOfStock: records of the page dropped for having no ships-now stock (out_of_stock_matches);
 *  relaxed: constraints the distributor's own search dropped (LCSC relaxation), else empty;
 *  droppedKeywords: free-text terms it dropped, as written (part of query_terms_dropped). */
public record DistributorSearchPage(List<Part> parts, int totalResults, boolean hasMore, int outOfStock,
                                    List<String> relaxed, List<String> droppedKeywords) {}

public class DistributorException extends RuntimeException {
    public enum Kind { NOT_CONFIGURED, UNAVAILABLE, RATE_LIMITED, BAD_RESPONSE, TIMEOUT }
    public long rateLimitWaitedMillis();   // time the failed call waited on rate limits (0 if none)
    ...
}
```

Stock rule (all distributors): only quantity that ships now counts. "Expected", "on order",
"factory stock" and lead-time quantities are ignored. Parts with no ships-now stock are **never**
returned, cached or ranked, with one exception (user decision 2026-10-07): a part requested **explicitly by its part
number** (a part-number token in a search query, section 3.4 "Requested part numbers", or `get_part`) that the
distributor lists without ships-now stock is returned anyway, with `stock: 0`, its prices as listed and
`availability.status: "out_of_stock"` (note `Out of stock at MOUSER; shown because the part number was requested
explicitly.`). Only the distributor lookup builds such a part (`PartLookupResult.listed`, the mappers' `mapListed` /
`toListedPart`); search pages never carry it (`PageCollector` keeps dropping stock-0 records, which still count in
`out_of_stock_matches`). In a search it ranks after every part in stock (`RankingService.LISTED_TIER`), is never
counted in `fetched` or the exclusion counts, and takes the last returned place when it would fall outside
`max_results` (with at least 2 places). Its `cached_parts` row carries `in_stock = false`
(`PartCacheRepository.upsertListed`): the metadata is kept, the finders never serve it, so a keyword or parametric
search never sees it.

## 3. Search semantics

### 3.1 Request

```
SearchRequest(String query, int maxResults /*1..50, default 10*/, Set<Distributor> distributors /*default: all configured*/, boolean bypassCache,
              int quantity /*pieces to order, default 1*/, ResponseDetail detail /*compact (default) | full*/,
              boolean allowBelowSpec /*default false, section 3.4 "Below spec"*/)
BatchSearchRequest(List<SearchRequest> queries /*1..20, each with its own maxResults and quantity*/, Set<Distributor> distributors,
                   boolean bypassCache, ResponseDetail detail, boolean allowBelowSpec /*OR the query's own*/)
```

The optional `project` name of a request (section 3.9) is not part of these records. It travels beside the request:
the entry point (MCP tool, REST controller, web Search tab) records it and echoes it on the response. It never reaches
the search: no cache key, parser, ranker, field index or phrase journal sees it.

### 3.2 Per-distributor fetch with cache

Normalised query key: trim, collapse whitespace, lower-case, Unicode NFKC, `µ` -> `u`, `Ω` -> `ohm`.

**Cache model** (user decisions 2026-10-07). KINA is a search engine and aggregator: what a distributor says about a
component is kept, what it says about stock and price expires.

- **Metadata** of a cached part (everything except `stock`, `prices` and `availability`: identity, description,
  category, package, order rules, links, attributes, extra) is kept for the distributor's
  `kina.cache.metadata-retention` after it was last fetched in full (`cached_parts.metadata_fetched_at`). The default
  is `forever` for every distributor. The per-distributor value is the compliance switch: an operator who receives a
  notice from a distributor sets a duration (`MOUSER=3d`) and the purge applies it from then on. The research report
  `docs/research/cache-fill-2026-10-07.md` quotes an excerpt of Mouser's terms that restricts storing its content;
  the operator has decided to store until notified. TME's attribution notice (shown in the web footer) and its rule
  that stored data is deleted when API access ends still apply (OPERATIONS.md "Distributor terms").
- **Search lists** (`cached_searches`) are fresh for `kina.cache.ttl` (default `3d`, was `5d` before 2026-10-07);
  anything younger is fresh. Exception: a list that is **empty** is fresh only for `kina.cache.empty-result-ttl`
  (default `1h`, the shorter of the two applies), so a transient distributor glitch or a newly stocked part is not
  hidden for days. An expired list is searched again normally; the parts it finds are upserted, which replaces the
  payload of a known part (the refetched metadata is current; attributes are not merged, so a value the extractor no
  longer derives cannot survive) and keeps `metadata_fetched_at` current.
- **Derived attributes are never stored.** The payload holds the distributor's attributes only:
  `ParametricExtractor.enrich` lists the keys it adds (`Part.derivedAttributes`, not serialised) and every write stores
  `Part.asStored()`.
  Every read enriches again, so `detail=full` and the ranking always show the values of the running extractor, also
  for a part cached long ago. Rows cached before this rule carried both; migration V11 removed the keys only KINA
  writes (`ParametricExtractor.DERIVED_ONLY_KEYS`: `Family`, `Subtype`, `FormFactor`, `Elements`, `RatedCurrent`,
  `SaturationCurrent`, `MaxTemperature`, `RippleCurrent`, `OperatingTemperature`, `ConnectorType` and the USB keys)
  from them. Derived values under a name a distributor may also send (`Capacitance`, `Mounting`, `Package`...) stay
  in such a row, read as distributor attributes, until the part is fetched again.
- **Stock and prices** carry their own age, `cached_parts.stock_fetched_at` (= `Part.fetchedAt`, reported as
  `stock_as_of`). Older than `kina.cache.stock-ttl` (default `24h`): refreshed before the part is returned (step 5).
  When the refresh fails or the distributor is not configured, the part is returned as it is while its figures are at
  most `kina.cache.ttl` (3 days) old; beyond that it is returned with **`stale: true`** (covers stock and prices),
  `availability.status: "stale"` with a note (`Stock and price were last confirmed on 2026-10-01 (4 days ago) and could
  not be refreshed; check them at the distributor before ordering. Last known stock: 500.`), and it ranks below the
  fresh parts of its group (`StockRefresher.demoteStale`: its score is lowered by `kina.cache.stale-rank-penalty`,
  default 1.0, reported at least 0, and it is placed before the first fresh part of its group that scores lower, or
  before the first part of a later group; with 1.0 every stale part ends up after every fresh part of its group). The
  groups, in order, are the match class first (parts that confirm some stated parameter, then parts that confirm none,
  `match` 0; section 3.3 "Match class"), then meeting the request before below spec: a stale part is demoted only
  within its match class, so a fresh part that confirms nothing never passes a stale exact match (0.15.0 put two fresh
  TE connectors, `match` 0, above stale 4.7k 0603 resistors, `match` 1.0, for `4.7k 1% 0603 resistor`). A stale part that a
  refresh shows as sold out is dropped from the results; its row keeps the metadata with `in_stock = false` and is not
  served until a live fetch finds it in stock again (the stock rule: a part without ships-now stock is never returned).
  LCSC parts are never stale (the local JLCPCB database is the cache).
- **Expired list as a last resort**: when the live search of a query fails (first page, any `DistributorException`)
  and the query has an expired, non-empty cached list (in the field-first flow: when the index has no candidate either), its parts that are still cached in stock are served with cache
  status **`stale`** and the distributor's `error`; their stock is refreshed or marked stale like any cached part. A
  failing distributor without an expired list still reports an empty list with its `error`.
- **Purge** (`CacheMaintenance`, every 6 hours): search lists older than `2 x kina.cache.ttl`, and the parts of a
  distributor whose finite metadata retention expired (by `metadata_fetched_at`). With the default retention parts are
  never purged.

Fetch window per distributor: `window = max(maxResults, kina.search.candidate-window /*default 40*/)`
capped by `kina.distributors.<name>.max-results-per-search` (Mouser default 50 = one API call,
TME default 60, LCSC default 200).

Algorithm (`DistributorRetriever.retrieve`: `CachedDistributorRetriever` for Mouser and TME, `LcscRetriever` for
LCSC). `ParallelRetrieval` runs every requested distributor on its own virtual thread, bounded by
`kina.search.distributor-timeout` of active work; time spent waiting on a rate limit is added to that budget, but never
beyond the request deadline `kina.search.max-request-duration` (section 3.6):

"Meets the request" (`PageCollector.Check`, `RankingService.verdict`): no known attribute contradicts a
hard constraint (section 3.4 "Hard constraints": the primary value, the package except for inductors, crystals and
oscillators, mounting, technology, the type...) and no known rating is below the request. A part with a wrong primary
value is excluded like any other hard conflict (`Verdict.CONSTRAINT`; before 2026-10-07 it was returned; live, TME's
`ferrite 120ohm` returned ferrite cores specified at 25 MHz for a 100 MHz bead request). A part that does not state a
requested rating meets the request but is not **confirmed** (`Verdict.UNVERIFIED_RATING`).

1. `bypassCache == false`: read `cached_searches(distributor, query_key)`. When it is fresh, load its parts from
   `cached_parts` (in-stock rows of any stock age: old figures are refreshed or marked in step 5); if any part is
   missing or sold out, go to step 2 with `offset = 0` (`MISS`).
   - **Safeguard**: when the cached list is not empty but none of its parts could be returned (every one is excluded by
     a hard constraint or below spec; below-spec parts count as returnable with `allow_below_spec`), the hit is
     treated as a miss and the live search of step 2 runs (status `MISS`). A cached search never hides a live result.
   - the list is sufficient (`exhausted`, or `part_numbers.size >= window`, or `part_numbers.size >= maxResults`)
     -> status `HIT`, no distributor call. The `>= maxResults` clause keeps a repeat of the same query from
     re-querying a distributor whose single allowed page held fewer than `window` in-stock parts (Mouser quota).
     The hit reports the stored `fallback_query`, `out_of_stock_matches` and `constraints_relaxed` (a row from before
     V7 derives the last from the ladder step whose phrase equals `fallback_query`).
   - fresh but shorter than `maxResults` and not exhausted ("further querying is needed"): keep the cached list and
     fetch more pages starting at `offset = next_offset` (the raw distributor record offset stored with the list;
     the part count when unknown), append -> status `PARTIAL`.
   - missing or expired -> step 2 with `offset = 0`, status `MISS` (an expired list is kept as the last resort of
     the "Cache model" when the live search fails: status `stale`).
2. Call `DistributorClient.search(query, offset, limit)` page by page with `limit = maxPageSize()` (the first page is
   shortened so pages end on a page boundary) and `offset += limit`, until `window` in-stock parts are collected
   **and at least one of them is confirmed** (meets the request with every requested rating stated and every stated
   hard constraint confirmed, match class complete, section 3.3: a rating is never in the phrase, so the parts that
   satisfy it often sit on later pages; a part that states only a rating is no confirmation), the distributor reports no more results
   (`hasMore == false`), `max-pages-per-search` (Mouser 1, TME 3, LCSC 1) is hit, or the next page would not finish
   before the distributor deadline (estimated from the previous page's active time, rate-limit waits excluded). Paging
   is driven by **raw record offsets**,
   not by the number of parts kept: distributors drop records without ships-now stock (live: TME reported 32 in-stock
   matches for "10uF X7R 0805" of which 26 were kept), so `part_numbers.size` is not a valid resume offset.
   LCSC is queried once with `limit = window`.
   **Relaxation ladder** (Mouser and TME only; LCSC relaxes inside its database search, section 9.3): while the
   fetch has found **nothing that meets the request** (no in-stock part, or every one excluded) and the deadline has
   not passed, the search is repeated with the next step of `DistributorPhraser.ladder`, stopping at the first one
   that finds a part that meets the request. Only **relaxable** constraints are loosened (`ConstraintPolicy`,
   section 3.4 "Hard constraints"), in the order declared on `ConstraintKind`
   (`@Relax(strategy = LADDER, order = n)`: dielectric, package, tolerance, orientation, tcr, esr, dcr; user decisions
   2026-10-06 and 2026-10-07). The parametric core has steps for **the dielectric, then the package (only for
   inductors, crystals and oscillators), then the tolerance**, the connector core leaves out the orientation; **a
   rating or a hard constraint never** (a rating is not in any phrase and the ranker excludes below-spec parts; a hard constraint stays in every
   parametric phrase and the ranker excludes parts that contradict it). Each step carries what it loosens
   (`DistributorPhraser.Relaxation.relaxed`):
   1. the phrase sent without rating values (normally already the case, see "Distributor phrasing"); loosens nothing;
   2. the minimal core, a rewording: connector queries the type words with the positions (TME, `pin strips female
      6`; it leaves the orientation out and reports `["orientation"]` when the request states one) or with the written
      pitch and the orientation (Mouser, `female header right angle`, `male header 2.54mm`; loosens nothing); USB the
      type and gender words (`["orientation"]` when stated); otherwise the parametric core, which loosens nothing (`CorePhrases.corePhrase`):
      the family word as written (`MOSFET`, `MLCC`, `LDO`...), the values that are not ratings (display form; an
      impedance without its test frequency; regulator and Zener voltages stay), the technology in the distributor's
      spelling, the dielectric, the package (imperial; a can size is left out of phrases) and the tolerance, e.g. `"22uF X7R 1206 25V 10% MLCC"` -> `"MLCC 22uF X7R
      1206 10%"`, `"SOT-23 N-channel MOSFET 30V"` -> `"MOSFET SOT-23"`; keyword-only queries (no
      value/dielectric/package/technology): the 3 to 5 most informative tokens in query order
      (`DistributorPhraser.keywordCore`): the family word, recognised values and packages, part-number-like tokens with
      letters and digits, then longer words; filler words (`nice`, `cheap`, `module`, `with`...) never, e.g.
      `"ESP32-WROOM-32 wifi bluetooth module with antenna"` -> `"ESP32-WROOM-32 wifi bluetooth antenna"`;
   3. the parametric core without the dielectric (and the technology, which stays a hard constraint and is not
      reported): `"MLCC 22uF 1206 10%"`, loosens `["dielectric"]`. Verified 2026-10-06 and 2026-10-07: TME has no
      22uF X7R 1206 part rated 25 V or more (only 6.3 to 16 V) while `MLCC 22uF 1206` finds 25 V X5R and X6S parts
      with good stock, all in 1206;
   4. only for inductors, crystals and oscillators (`ConstraintPolicy.isRelaxable(query, "package")`): also without
      the package (`"inductor 47uH 20%"`), loosens `["dielectric", "package"]` (live 2026-10-07: TME has no 47uH 0402
      inductor; `inductor 47uH` returned 1212 and larger parts, reported `["package"]`);
   5. also without the tolerance: `"MLCC 22uF 1206"`, loosens `["dielectric", "tolerance"]` for a capacitor;
      `"inductor 47uH"`, `["dielectric", "package", "tolerance"]` for an inductor.
   A constraint a family configures as hard (`kina.search.hard-constraints`) is never dropped. Steps 3 to 5 exist only
   for constraints the request states and only while the core keeps two terms. A step whose
   words equal what was sent (for TME after its 40-character cut) or an earlier step, in any order, is skipped. The
   result of the first step that finds a part that meets the request is kept and cached under the original query key,
   with its phrase (`cached_searches.fallback_query`) and what it loosened (`cached_searches.constraints_relaxed`); a
   `PARTIAL` extension pages on with that phrase. When no step finds such a part, the least relaxed result that found
   in-stock parts is kept (with its phrase and loosened constraints; with every step empty, the last phrase tried). The
   distributor entry reports the phrase as `fallback_query` (null when the first phrase produced the parts). A failure
   of a relaxed search is reported as the distributor's `error`, keeps the least relaxed parts found before, and caches
   nothing.
   **Out-of-stock matches**: distributors drop records without ships-now stock (TME stock 0 or an excluded status,
   Mouser `AvailabilityInStock` 0; LCSC counts the rows that match every term but have no stock when that step found
   nothing in stock). `PageCollector.collect` adds them up over every phrase tried (`out_of_stock_matches`, stored in
   `cached_searches.out_of_stock_matches` and reported again on a cache hit). While every match so far is out of
   stock, up to `PageCollector.EXTRA_OUT_OF_STOCK_PAGES` (2) pages beyond `max-pages-per-search` are read, then the
   next relaxation step is tried.
   **Terms dropped and constraints relaxed** (two lists; they replace the former `relaxed`):
   `query_terms_dropped` (informational) lists the stated terms that were not part of the phrase that produced the
   parts: those the phrase used (the fallback phrase, else the distributor phrase, else the user's text) does not state
   when parsed again (`voltage`, `current`, `tolerance`, `dielectric`, `package`, `technology`, `mounting`...; Mouser
   and TME never get ratings, so a rated request always lists them there; connector queries, whose phrases are
   rewritten, list none), plus the free-text keywords the LCSC relaxation dropped, as written. The ranker still checks
   every constraint. `constraints_relaxed` lists the constraints actually loosened to obtain the parts: of what the
   relaxation loosened (for Mouser and TME the ladder step, stored as `cached_searches.constraints_relaxed`; for LCSC the
   constraint names of the terms its relaxation dropped, by term kind, every term in `ANY` mode) those the policy lets
   relax for the request's family (`ResponseAssembler.relaxable`: a rating or a hard constraint is never reported, even
   when the LCSC search dropped its term; the ranker excludes the parts that miss it) and **the returned parts really
   miss** (a mismatch or an unverified constraint of that name, `ResponseAssembler.actuallyRelaxed`). A
   step that drops the dielectric and the package may still find parts with the requested dielectric (live: TME
   `10uF 100V X7R 1210 MLCC` relaxed to `MLCC 10uF` and returned a 100 V X7R part in 2220, reported as `["package"]`),
   and the LCSC search drops terms one at a time, so a dropped term is not necessarily the one that failed (the third
   audit saw `voltage` reported when the failing term was a size). Empty when nothing was relaxed or nothing returned
   misses a loosened constraint; a rating or a hard constraint is never loosened.
   **Empty after the hard set** (user decision 2026-10-07): when a distributor has nothing that satisfies the hard
   constraints after the relaxable steps, its `parts` list is empty, `exact_matches` is 0, `excluded_by_constraints`
   and `excluded_by_constraints_detail` count what was left out, and the entry carries a `hint`
   (`ConstraintPolicy.hint`) naming the request (`22uF capacitor in package 1206`), the hard constraints that could not
   be met (those that excluded parts, by count, then the other stated ones), the parts below a stated rating (with the
   advice to pass `allow_below_spec` when it is false) and that no substitutes are returned, e.g. `No in-stock 22uF
   capacitor in package 0201 at TME; capacitance and package are never relaxed. No substitutes are returned; try
   another package or value.` The response-level `hint` says the same for every distributor that came back empty (only
   for an understood query; a distributor with an `error` gets no hint).
   **Unconfirmed parts** (project decision 2026-10-09): when a distributor returns parts but every one of them leaves a
   stated constraint unverified (`exact_matches` 0 and a non-empty `unverified` list on each in-stock part: blank or
   unreadable descriptions, a part that does not state the rating), the parts are returned as they are, flagged, and
   the entry's `hint` (`ConstraintPolicy.unconfirmedHint`, the wording of the hint above) says that none confirms the
   request and names the constraints they leave unverified, most frequent first: `No in-stock 22uF capacitor in package
   0201 at LCSC is confirmed: no part returned states its voltage and package (listed in unverified; check the
   datasheet); capacitance and package are never relaxed. No substitutes are returned; try another package or value.`
   The response-level `hint` says the same when no distributor came back empty and none has a confirmed part. A part
   that states a value contradicting a hard constraint is still left out; only parts that do not state it are kept.
   TME's 40-character phrase limit is applied by the client as for any query.
   Every fetched part gets `fetchedAt = now` and is enriched with `ParametricExtractor.enrich` before it is ranked
   (Mouser and LCSC deliver almost no parametric attributes); the cache stores it without the derived attributes
   ("Cache model").
3. Upsert the newly fetched parts into `cached_parts` (payload = JSON of `Part`, `stock_fetched_at =
   metadata_fetched_at = part.fetchedAt`, `in_stock = true`; an existing row's `metadata_fetched_at` never moves back) and
   the ordered part-number list + `total_results` + `exhausted` + `next_offset` + `fallback_query` +
   `out_of_stock_matches` + `constraints_relaxed` into `cached_searches` (`fetched_at = now`; a `PARTIAL` extension
   keeps the list's original `fetched_at`). A list whose parts **all** fail the request is never stored as a reusable
   search: only its parts are cached, and an existing row for the key is deleted (an empty list is stored as before and
   is fresh only for `empty-result-ttl`). Cache read/write failures are logged and never fail the search.
   `bypassCache == true` skips step 1 but still performs step 3 (status `BYPASSED`).
4. Distributor failures never fail the whole search: the distributor entry carries
   `error` (`"rate_limited"`, `"unavailable"`, `"not_configured"`, `"timeout"`, `"bad_response"` = `DistributorException.Kind.code()`).
   The part list is empty, except that parts already in hand are kept and ranked: the cached list when extending a
   `PARTIAL` search fails, pages fetched before a later page failed, and pages fetched before the timeout. Unexpected
   exceptions map to `unavailable`. A rate limit is not an immediate error: the call waits and retries (section 3.6);
   `rate_limited` is reported only when the next retry would end after the request deadline. Every distributor entry
   reports `rate_limit_waited_ms` (0 when it did not wait, also on a cache hit). A requested distributor without a configured client reports `not_configured` with
   cache status `not_applicable`; with no `distributors` given only configured ones are searched.
5. **Stock refresh** (`StockRefresher.refresh`, after ranking): cached stock and prices can be older than a
   day (a fresh list holds parts of any stock age). For Mouser and TME, the parts about to be returned (the top
   `max_results` of the ranked list) whose `fetchedAt` is older than `kina.cache.stock-ttl` (default `24h`) are
   refreshed with one cheap call per batch (`DistributorClient.refreshStock`: TME `/products/data` with up to 50
   symbols, Mouser `/search/partnumber` with up to 10 part numbers joined by `|`, verified live 2026-10-06;
   quota-aware: only those parts). A refreshed part gets the new stock and prices and `fetchedAt = now` and is written
   back (`PartCacheRepository.updateStock`: payload and `stock_fetched_at`, never `metadata_fetched_at`); a part that
   sold out is dropped from the list and marked sold out (`markSoldOut`: `in_stock = false`, metadata kept), which pulls
   the next part into the top (at most `STOCK_REFRESH_ROUNDS` = 2 rounds). A failed refresh, or a part number missing
   from the answer, keeps the cached figures. Then the stale parts (figures older than `kina.cache.ttl`) are flagged and
   moved below the fresh ones ("Cache model"). LCSC reads its local database anyway. Every part reports `stock_as_of`
   (its `fetchedAt`, to the second). Each refreshed part counts in `kina_cache_stock_refreshes_total` (`ok`,
   `out_of_stock`, `failed`). `get_part` (`PartLookupService`) does the same for a cache hit: a sold-out part is marked
   and looked up live (reported `out_of_stock`, with the listed part at stock 0, section 2); a part whose refresh failed is served as it is within the TTL; beyond
   the TTL it is looked up live and served with `stale: true` only when that lookup fails; with the distributor not
   configured a cached part is served without a refresh (stale beyond the TTL), an uncached one reports
   `not_configured`.

**Counts** of a distributor entry: `fetched` is every in-stock part received from the distributor for the query
(after deduplication, before any exclusion); `excluded_by_constraints` and `excluded_below_spec` are subsets of it
(`excluded_by_constraints_detail` splits the first by the constraint each part contradicts first, so it adds up);
`returned <= fetched - excluded_by_constraints - excluded_below_spec` (and `<= max_results`), plus at most the requested
parts listed without stock (section 2, stock rule; never in `fetched` or the exclusion counts); `out_of_stock_matches`
are records without ships-now stock and are not part of `fetched`; `total_results` is what the distributor reported for
the phrase that produced the parts. The third audit saw `total 55, fetched 6, excluded_by_constraints 40, out_of_stock
9` because `fetched` used to count the parts left after the exclusions.

**Requested part numbers** (`RequestedLookup`, the last step of both retrievers): when the query names part numbers
(section 3.4) and a part number is carried by none of the fetched parts (MPN or distributor part number equal to it or
starting with it), it is looked up directly (`DistributorClient.lookup`, one call per missing part number, within the
distributor's budget; skipped when the retrieval failed). An in-stock part joins the fetched parts (and `cached_parts`;
its number is appended to the cached search list); a part listed without stock joins `Fetched.listed` (section 2, stock
rule); a failed lookup is logged and changes nothing.
**The outcome is part of the cached search** (V10 `cached_searches.requested_parts`, written by
`SearchCacheRepository.recordRequested` on the existing row; `fetched_at` is unchanged, so it is fresh exactly as
long as the list: `kina.cache.ttl`, or `kina.cache.empty-result-ttl` for an empty list). Per part number: `found`
(in stock, number appended to `part_numbers`, so a cache hit holds it), `listed` (stock 0: the number is **not** in
`part_numbers`, whose rows must be in stock; a cache hit reads its `in_stock = false` row with
`PartCacheRepository.findListed`, only for a part number the query names and only when the row is the part that number
requests: the query key contains the part number, so such a hit is always an explicit search) or `not_found` (not
retried). A cache hit (or a `PARTIAL` extension, which keeps the outcomes) therefore makes no lookup call; a live
search (miss, bypass, an expired list) starts without outcomes and looks the part numbers up again; a search that is
not stored (none of its parts meets the request) records nothing. A listed part follows the stock refresh of step 5
like any part (refreshed when older than `kina.cache.stock-ttl`, also outside the top `max_results`): still without
stock, its row gets the new prices and age; back in stock, it is written with `in_stock = true` and served normally. Live 2026-10-07: Mouser's
keyword search for `uP1966E GaN half bridge gate driver` does not return 65-UP1966E (3685 in stock); the lookup does,
and it ranks first. A part number whose outcome a fresh cached search holds costs no call.

LCSC parts are read from the SQLite file and are **not** written to `cached_parts`/`cached_searches`
(the SQLite database is the cache). Only Mouser and TME use the Postgres cache.

**Attributions**: the web UI shows the distributors' data notices in the footer of every page: TME `Data powered by
TME.eu Data – no guarantee of data accuracy` (exact text, required by TME's API terms wherever TME data is shown),
Mouser `Product data provided by Mouser Electronics`, LCSC `LCSC parts from the JLCPCB parts database
(kicad-jlcpcb-tools)` (`Distributor.attribution()` holds the same texts). Search and `get_part` responses (MCP and
REST) do not carry them, and the tool descriptions do not mention them: the notices filled the context of the agents
that call KINA. KINA is an internal application, and the web notice covers relaying the message to users (decision of
2026-10-07).

**Ratings are never part of a keyword phrase.** A voltage, current, saturation current, power, temperature or
lifetime in a request is a minimum rating (section 3.4) and a DCR limit a maximum: a keyword search for `25V` only finds
parts that print `25V` and silently misses the 35 V and 50 V parts that satisfy the request. For every non-connector
query `DistributorPhraser.withoutRatings` removes these values from the user's text (single words such as `25V`,
`105°C`, `2000h`; a number and its unit `25 V`; the labelled forms `Isat 8A`, `DCR < 20mΩ`, `low DCR`, `-40~105°C`;
not when fewer than two words would remain). Regulator and Zener voltages, fuse currents and a fan's supply voltage are
specifications and stay; a fan's current, airflow, static pressure and noise never go into a phrase. A package the user labelled as metric (`2012 metric`, `3216M`) is sent as its imperial code (`0805`, `1206`;
`Recognizers.imperial`). The phrase is sent to all three distributors; LCSC additionally gets the minimum voltage, current and power as
rating terms (`22uF X7R 1206 MLCC >=25V`) that its database checks exactly (section 9.3). Ranking then prefers the
exact rating over higher ones (section 3.4).

**Distributor phrasing** (`search.DistributorPhraser`). A query that `QueryParser` recognises as a connector request
(section 3.4) is not sent verbatim: each distributor gets the wording its search understands, as the primary query of
step 2 (and of a `PARTIAL` extension). A passive request that names a technology (section 3.4) keeps the user's text
but gets the technology words in the distributor's spelling where it has its own: LCSC a quoted JLCPCB phrase
(`"Thin Film"`, `"Thick Film"`, `"Metal Film"`, `"Carbon Film"`, `"Metal Oxide"`, `"Metal Foil"`, `"Current Sense"`,
`"Aluminum Electrolytic"`, `"Polymer Aluminum"`; FTS5 phrase, a free-text term for the relaxation), TME `wirewound`,
`electrolytic` and `polymer` (aluminium polymer), Mouser `aluminum organic polymer` and
(verified live: `wirewound resistor 5W` finds TME's "wire-wound" resistors, `wire-wound resistor 5W` needed the
fallback, `aluminium electrolytic 100uF` found nothing), Mouser `wirewound`, `thin film`, `thick film` (its category
words). E.g. `Thin film resistor, 5.36k 0805 0.1%` -> LCSC `"Thin Film" resistor, 5.36k 0805 0.1%`, TME and Mouser
verbatim; `100uF 16V polymer aluminium capacitor SMD` -> LCSC `100uF "Polymer Aluminum" capacitor SMD >=16V`, TME
`100uF polymer capacitor SMD`, Mouser `100uF aluminum organic polymer capacitor SMD`. Every other query is sent as
written, minus its ratings. The cache key stays
the user's normalised query; the phrase is a pure function of the parsed query, so a cache hit reports it again.

| Distributor | Rules | Example for `90 degree dupont style female pin header 90 degree THT pins 6 position` |
|---|---|---|
| LCSC | quoted category phrase (`"Female Header"`, `"Pin Header"`, `"Header"`, `"IDC Header"`, `"IC Socket"`, `"Terminal Block"`, `"Wire To Board"` + series, `"USB Connectors"` + `Type-C`/`Micro-B`, `"FPC"`, `RJ45`, `"D-Sub"` + gender, `"DC Power"`); positions `RxNP` when the rows are known, else `NP`; `"Right Angle"`; pitch (`2.54mm`, also when implied); mounting `"Through Hole"` (not for right angle: JLCPCB writes only "Right Angle" there) or `"Surface Mount"` (+ `Vertical`); up to 2 free-text keywords last | `"Female Header" 6P "Right Angle" 2.54mm` |
| TME | TME description wording, most informative first, at most 40 characters (a token that does not fit is skipped): type (`pin strips female`, `pin header male`, `IDC male`, `terminal block`, `wire-board XH`, `USB C socket`, `FFC/FPC`, `RJ45 socket`, `D-Sub female`, `DC supply socket`), positions (`6`, or `2x3` for several rows), orientation (`angled`/`straight`; `horizontal`/`vertical` for USB and FFC/FPC), the pitch only when written (not implied), keywords | `pin strips female 6 angled` |
| Mouser | type (`female header`, `male header`, `header`, `shrouded header`, `terminal block`, `JST XH`, `USB type C receptacle`, `micro USB receptacle`, `FPC connector`, `RJ45 jack`, `D-Sub female`, `DC power jack`), positions as `N pos`, pitch only when written, orientation (`right angle`/`vertical`), mounting for non-header types, keywords. Verified live: `female header 6 pos right angle` finds 6-pin right-angle female headers, `... 6 position ...` matched 9 modular jacks | `female header 6 pos right angle` |

**USB connector requests** (`DistributorPhraser.usbPhrase`, any request whose `parsed.connector` is USB, section 3.4)
use their own wording and **never put the pin count into the TME or Mouser phrase**: distributors may list a 16-pin
Type-C receptacle with its shell pins (17P/18P, `PIN: 17`, `17 Positions`), so a count would exclude it; the ranker
sorts by the canonical pin configuration instead. Type, gender, mounting, standard and features stay. The
configuration implied by a standard (`USB 2.0 Type-C` -> 16) is used for ranking only, never in a phrase.

| Distributor | USB rules | `USB-C receptacle 16 pin SMD USB 2.0` |
|---|---|---|
| LCSC | `"USB Connectors"` (category column filter) + the dominant JLCPCB spelling of the type (`Type-C`, `Micro-B`, `Micro-AB`, `Mini-B`, `Type-A`, `Type-B`; `JlcpcbQuery` adds `TypeC`/`MicroB`/... as alternatives), `Male` for plugs, the **stated** pin count as an OR group of the configuration and its shell-counted variants (`16P/17P/18P`, `24P/25P/26P`, `6P/7P/8P`, `5P/6P/7P`; `14P/15P` because 16 is a configuration of its own), the standard (`"USB 2.0"`, `"USB 3"` for any 3.x, `USB4`), `"Through Hole"`/`"Surface Mount"`, `"Right Angle"`/`Vertical`, `mid-mount`, `waterproof`, `"board lock"`, up to 2 keywords | `"USB Connectors" Type-C 16P/17P/18P "USB 2.0" "Surface Mount"` |
| TME | TME `Type of connector` wording + `socket`/`plug` (`USB C socket`, `USB B micro socket`, `USB AB micro`, `USB B mini`, `USB A`, `USB B`), `SMT`/`THT`, `horizontal`/`vertical`, `2.0` (and `3.0` for Type-A/B/Micro-B; Type-C 3.x is left out because TME's `Version` varies between 3.0/3.1/3.2/Gen spellings and live `USB C socket 24 horizontal 3.1` found nothing), `charging` (power only, TME "only for charging (6p)"), `middle` (mid-mount), the IP rating or `waterproof`; 40 characters | `USB C socket SMT 2.0` |
| Mouser | `USB type C`/`micro USB`/`mini USB`/`USB type A`/`USB type B` + `receptacle`/`plug`, orientation, `SMD`/`THT`, the version as written (`2.0`, `3.1`, `3.2 Gen 2x2`, `USB4`), `mid`, `hybrid`, the IP rating or `waterproof`; power-only requests add `6 pos power only` (the one pin count kept: live, `USB type C receptacle 6 pos power only` returned 11 power-only parts, `USB type C receptacle power only` 1) | `USB type C receptacle SMD 2.0` |

USB fallback (TME, Mouser): the type and gender words only (`USB C socket`, `USB type C receptacle`). Verified live on
2026-10-05 through the stack: Mouser `USB type C receptacle SMD 2.0` (18 parts, 16-pin USB 2.0 receptacles first),
`USB type C receptacle right angle SMD 3.1` (50), `USB type C receptacle mid` (15, GCT/Same Sky mid-mounts),
`micro USB receptacle SMD` (50), `USB type C plug` (50; with `24 pos` only 1), TME `USB C socket charging` (50, all
6-pin) and `USB C socket waterproof` (27). The new TME phrases with `SMT`/`THT` and the Mouser `USB type A ...`
phrases could not be sent verbatim through the stack (it runs the previous phraser) and are not verified live.

**Fan requests** (`DistributorPhraser.fanPhrase`, family `fan`, section 3.4 "Fans") are written in each distributor's
fan wording: the type words, the frame size, the supply voltage (exact for fans, so it stays) and the bearing. The
speed never goes in (a 15 % window is no word), nor do the ratings. A request that names neither AC nor DC and asks
for at most 60 V is phrased as a DC fan (AC fans run from mains). The ladder loosens the bearing (and reports the speed
with it); the type, the frame size and the voltage stay in every phrase. Verified live on 2026-10-07 (one search per
distributor and query): every phrase below found fans that meet the request, so no ladder step ran.

| Distributor | Fan rules | `40x40x10 fan 12V` | `radial blower 24V` |
|---|---|---|---|
| LCSC | the JLCPCB category `"Cooling fan"` alone (a few dozen fans are in stock and most have no description: a voltage term found none and the database search relaxed to any part stating `24V`, a varistor among them); the ranker reads the rest | `"Cooling fan"` | `"Cooling fan"` |
| TME | `fan`, `DC`/`AC`, `axial` or `blower` (TME writes `Fan: DC; blower; 24VDC; 75x75x30mm`), the voltage, the frame (`40x40x10`, a bare size as `120x120`), `<bearing> bearing`; 40 characters | `fan DC axial 12V 40x40x10` | `fan DC blower 24V` |
| Mouser | axial: `DC fan` / `AC fan` / `fan`, the frame, the voltage (its categories are `DC Fans`, `AC Fans`, `Blowers & Centrifugal Fans`); radial: `blower`, the voltage, the frame width (`50mm`); `<bearing> bearing` | `DC fan 40x40x10 12V` | `blower 24V` |

**LED requests** (`DistributorPhraser.ledPhrase`, family `led`, section 3.4 "LEDs") are written in each distributor's
LED wording: the type and colour words, the package and the lens. The wavelength goes in for IR and UV emitters only
(their colour word is weak); ratings, the viewing angle and the colour temperature never do. The ladder loosens the
lens; the colour, the type and the package stay in every phrase. LCSC gets the minimum current as a rating term.

| Distributor | LED rules | `0603 red LED 20mA` | `IR LED 940nm 5mm` |
|---|---|---|---|
| LCSC | the JLCPCB category (`"LED Indication - Discrete"`, `"Infrared LED Emitters"`, `"RGB LEDs"`, `"Ultraviolet LEDs"`), the package, the colour | `"LED Indication - Discrete" 0603 Red >=20mA` | `"Infrared LED Emitters" 5mm` |
| TME | `LED` (`IR transmitter` for IR), `RGB`/`UV`, the controller or type word, the package, the colour, the wavelength of IR and UV, the lens; 40 characters | `LED 0603 red` | `IR transmitter 5mm 940nm` |
| Mouser | `LED` (`RGB LED`, `UV LED`, `infrared emitter`), the controller or type word, the package, the colour, the lens | `LED 0603 red` | `infrared emitter 940nm 5mm` |

Verified live on 2026-10-07 (one search per query and distributor; TME paged up to three pages), counts replayed with
the final rules on the recorded parts (`fixtures/leds`): `0603 red LED 20mA` returned 47 LCSC, 41 TME (9 rated below
20 mA) and 45 Mouser LEDs, all red 0603 (2 bi-colour and 2 0201 Mouser parts left out); `IR LED 940nm 5mm` every
fetched part (32, 29, 26); `0805 blue LED 470nm` 48, 20 and 20. Two phrases need a better wording that was not found
yet: TME answered `LED RGB 5050` with LED tapes only (60, all left out, `{"led type": 60}`), and Mouser answered `LED
5mm white diffused` mostly with 5050 white power LEDs (36 left out by the package, 10 returned unverified); its keyword
search does not weigh `5mm`.

**Switch requests** (`DistributorPhraser.switchPhrase`, family `switch`, section 3.4 "Switches") are written in each
distributor's switch wording: the type words, the contacts, the function, the size or (Mouser) the cut-out, the
positions, a panel termination (Mouser) and the mounting. Ratings and the force never go in. The ladder loosens the
force only, which is in no phrase: the type, the contacts, the function and the termination are never loosened.

| Distributor | Switch rules | `tactile switch 6x6 SMD` | `SPDT toggle switch panel mount solder lug` |
|---|---|---|---|
| LCSC | the JLCPCB category (`"Tactile Switches"`, `"Toggle Switches"`, `"Pushbutton Switches"`, `"Slide Switches"`, `"DIP Switches"`, `"Rocker Switches"`, `"Rotary Switches"`, `"Keylock Switches"`, `"Limit Switches"`, `"Reed Switches"`), the contacts, the size, the mounting | `"Tactile Switches" 6x6mm SMD` | `"Toggle Switches" SPDT` |
| TME | `microswitch TACT`, `microswitch SNAP ACTION`, `toggle switch`, `push-button switch`, `slide switch`, `DIP-SWITCH`...; the contacts, a position pattern (`ON-OFF-ON`), the size, the positions, `SMT`/`THT`; 40 characters | `microswitch TACT 6x6 SMT` | `toggle switch SPDT` |
| Mouser | `tactile switch`, `toggle switch`, `pushbutton switch`, `DIP switch`, `snap action switch`...; the contacts, the function, the size or the cut-out (`12mm`), `N position`, `solder lug` / `quick connect` / `wire leads` / `screw`, the mounting | `tactile switch 6x6 SMD` | `toggle switch SPDT solder lug` |

Verified live on 2026-10-07 (one search per query and distributor), counts replayed with the final rules on the
recorded parts (`fixtures/switches`): `toggle switch SPDT solder lug` (Mouser 48 of 50: two keylock and pushbutton
switches left out), `toggle switch SPDT` (TME 26 of 50: 24 PCB, screw or quick connect toggles left out),
`pushbutton switch SPST momentary 12mm` (Mouser 7 of 11), `push-button switch SPST` (TME 24 of 50: termination,
function, cut-out and type), `DIP switch 8 position` (Mouser 45 of 50: five coded rotary switches left out),
`DIP-SWITCH 8` (TME 50, every one 8 switches), `slide switch SPDT THT` (LCSC 50, TME 50, Mouser 47). TME found nothing
for `tactile switch 6x6 SMT`: it writes tactile switches as `Microswitch TACT`, so the phrase is now `microswitch TACT
6x6 SMT` (not verified live). At LCSC the toggle and pushbutton requests return nothing with a hint: JLCPCB's toggles
and pushbuttons are PCB switches, not panel switches with solder lugs. JLCPCB DIP switches state their number of
switches only as a bare number, so it stays unverified.

Each distributor entry reports the phrase as `distributor_query` (null when the user's text was sent verbatim);
`fallback_query` is the relaxed phrase that produced the parts after the first one found nothing that meets the
request.

**Field-first flow** (`kina.search.field-index.mode=on`, `FieldFirstSearch`; the other modes keep the algorithm above).
Mouser and TME are answered from the field index (section 3.8) and the distributor is asked only for what the cache
cannot show. The field query is a recall filter: `PageCollector.Check` and `ConstraintPolicy` still decide which parts
are returned and both rankers still order them.

```
search(request, distributor D):            # D is Mouser or TME
  fallback to the cached-search path (steps 1 to 4 above) when: bypass_cache; the index is not complete for D;
    the request states nothing but its family ("mosfet": the index would return every MOSFET) and
    require-stated-constraint is on (default); an SQL error or a journal read failure before any call. Each is
    counted in kina_field_fallbacks_total{reason}
  steps = [all groups], [without K], [without L1], [without L1, L2] ...    # FieldQuery.steps(); H never dropped,
                                                                           # R (ratings) and S only order
  phrase of a step = DistributorPhraser.phraseFor, the phrase the cached-search path would send at that ladder
    step: all groups: the request's phrase; without K: the minimal core when it words the request differently, else
    the same phrase; without L1..Lk: the ladder step that loosens exactly those kinds, else the first that loosens
    at least them (none: no phrase for the step)
  calls = 0
  for each step (FieldRelaxation.relax, the loop LCSC shares):
      read: the keys of the step's field query (at most max-candidates, the SQL recall limit; skipped when the step
            is not selective and require-stated-constraint is on); their parts loaded, enriched and checked in
            chunks of max(2 x max_results, 20): the first chunk always (the parts cached under other phrasings are
            candidates even when the cached list is enough), the next ones while not enough + the parts of the
            request's fresh cached list (cached_searches, what the cached-search path would serve) + the parts this
            request received live, both when they pass the Java check and the ladder kinds still in the step
      if #(cands that pass the Java check and confirm a stated parameter) >= max_results
         and one of them is confirmed: stop                                                             # enough
      if a call of this request failed: next step                                        # index only, no call
      if the step's phrase was already tried in this request: next step
      if the journal has a fresh row for (D, phrase): count a journal hit, next step                   # asked already
      if calls >= max-live-calls-per-distributor or the deadline is over: stop
      call D with the phrase (page rules, deadline and rate-limit retry of steps 2 and 3.6), calls += 1;
      upsert the parts (the cache write writes the index), write the journal row (unless a later page failed)
      on a failure: no further call; the request's cached list joins the candidates even when it has expired
      read the step again; if enough: stop
  after a failure, when no step had a candidate that passes the Java check: the expired cached list as the
    cached-search path serves it (cache stale, the error), else the index candidates with the error, else the error
  answer with every part received live + the cached list + the index candidates read, in that order (the ranker
    checks at most max-candidates of them, excludes what the request refuses and counts it, reusing the checks the
    flow made: PartChecks)
```

*Enough* is at least `max_results` candidates that pass the Java check (`Check.returnable`: not excluded by a
constraint, not below spec unless `allow_below_spec`) and are not of the none match class (`Check.counts`: they
confirm at least one stated parameter, section 3.3), and at least one confirmed (`Check.confirmed`: meets the request
with every requested rating stated and is of the complete match class, every stated hard constraint confirmed; with
`allow_below_spec` a below-spec part counts). Before v0.17.1 a part only had to state the requested ratings to be
confirmed and every returnable part counted: the field query keeps the rows that do not state a column, so for
`10uF X7R 0805 25V` filament lamps and JFETs of unknown family that state 28 V answered the request from the index
and the distributor was never asked; for `330pF C0G 1206` (no rating) a crimp terminal and lamps did (validation
2026-12-28). Such parts are still returned when they are found, last and flagged (section 3.3 "Match class"), but they
never end a step. The hard constraints (`H`) are in every
step, so only the relaxable kinds are loosened, in the order of the ladder. **Ratings are not filtered in SQL**
(project decision 2026-10-09): the ratings (`R`) are never in a step's filter, they only order the candidates (a part
that states every requested rating and meets it first, section 3.8), so a part below spec reaches the Java check,
which excludes it and counts it in `excluded_below_spec` and `excluded_below_spec_detail` exactly as on the
cached-search path; `allow_below_spec` keeps its meaning there (such parts are returned, flagged `below_spec`, listed
last) and does not change the SQL. A step holds only the stated constraints, free text and part numbers beyond the
stock and the family; a step of the family alone is never read (the parts received live stand in for it).

The request's cached list joins the candidates while it is fresh (`kina.cache.ttl`, the empty-list TTL for an empty
list), so the field path serves at least what the cached-search path serves: the distributor's answer to the request's
phrase can hold parts the field query does not select, such as keyword matches for a part number that is not in the
cache (`lmg2100r026 gan half-bridge`, validation 2026-10-09). It is one primary-key read per request; a read failure
only loses those parts.

**The stated-constraint rule** (`kina.search.field-index.require-stated-constraint`, default true). A step is
*selective* when it holds a free-text word, a part number, or a constraint kind the request names (the family and the
rules the family implies, such as the LED type of every LED request, do not count; a requested rating counts,
`mosfet 60V`: it orders the candidates, the parts that meet it first). One definition for every path
(`FieldRelaxation.selective`, `readable`, `statesConstraint`; review B4): the LCSC typed path runs for a request that
states a constraint (free text alone keeps the FTS5 order) and reads only selective steps, like the field-first flow.
With the rule on, a request whose first step is not selective (`mosfet`, `LED`) never reads the index: `on` takes the
cached-search path with reason `generic`, `augment` adds nothing, and a later step that is not selective is not read
either. The index orders its candidates by key, not by relevance, so for such a request it would return the first
`max-candidates` (100) parts of the family in part-number order, while the distributor's own search ranks them. With the rule off, such
a request reads the index like any other.

A journal read that fails decides nothing: before any call the flow returns to the cached-search path with reason
`sql_error` (the same as an SQL error of the field query), after a call it answers with what it has. It never spends a
distributor call because the journal could not be read. A failed journal write is logged and the answer is kept.

**The phrase journal** (V15 `distributor_phrases`, `PhraseJournalRepository`): one row per distributor and phrase key
(the phrase's normalised words in sorted order, so `10uF X7R 0805` and `0805 X7R 10uF` are one phrase) with the phrase
as sent, `asked_at`, `raw_total` (the distributor's count for the phrase), `next_offset`, `exhausted`, `out_of_stock`,
`empty` (no in-stock part came back), `ladder_step` (0 for the request's phrase, n for the n-th relaxation phrase) and
the `query_key` that asked it. A row is fresh for `kina.cache.ttl` (an empty answer for `empty-result-ttl`, whichever is
shorter); a fresh row means the distributor is not asked that phrase again, whatever the ratings of the request
(ratings are never in a phrase). It is written after every successful call with the parts in the cache, also by the
cached-search path in every mode (so it is warm when the mode changes) and by a `bypass_cache` request; a failed call
writes nothing. `PhraseJournalBackfill` fills it once in the background at startup in `on` mode from the
`cached_searches` younger than `2 x kina.cache.ttl` (a list without a `fallback_query` asked the phrase its query was
sent as, with the row's counts; one with a `fallback_query` also asked every ladder phrase before it, whose counts are
unknown); it only adds rows (`ON CONFLICT DO NOTHING`) and only reads `cached_searches`. `CacheMaintenance` purges rows
older than `2 x kina.cache.ttl` with the cached searches.

**Cached searches stay**: a call also writes `cached_searches` for the request's query key as the cached-search path
does (the list of the last phrase asked, `fallback_query`, `constraints_relaxed`), so the expired-list fallback, the
requested-part outcomes (`requested_parts`, section "Requested part numbers": a search naming a part number gets a
row also when it made no call) and a rollback to the other modes find the history.

**A failed call** (validation 2026-10-09, phase C2): the flow makes no further call to that distributor in the
request, adds the request's cached list (expired or not) to the candidates and reads the remaining relaxed steps
from the index, so a relaxed step the cache can answer still answers (cache `stale`, or `partial` when a call of the
request answered before the failure, with the `error`, `fallback_query` and `constraints_relaxed` of that step). A
later page that fails keeps the parts of the earlier pages (cached), but the phrase is not journaled: it was not
answered, so the next request asks it again. When no step had a part the Java check returns, the expired cached list is
served as the cached-search path serves it (`stale`, the `error`); without one, the index candidates with the error;
without those, the error and an empty list as before. `field_steps_tried` counts every step read.

**What the fields mean in this mode** (`DistributorResult`):

| Field | Meaning |
|---|---|
| `cache` | `hit`: answered from the index and the cache, no distributor call (`fetched_live` false); `miss`: the distributor was asked, and only the request's own phrase; `partial`: asked at a relaxed step (at least one call with a relaxed phrase), or a call failed after a call of the request answered (a later page of the same phrase included), with the `error`; `stale`: a call failed and none answered, the parts come from the index or an expired list, with the `error`; `bypassed` and `not_applicable` as before. The rule (v0.16, docs review C3): any failed call with no successful call is `stale`, a failed call after a successful one is `partial` with `error` |
| `fetched_live` | true when this search called the distributor (`miss`, `partial`, `bypassed`, and `stale` after a failed call); false when no call was made (`hit`, `not_applicable`, LCSC). Always `live_calls > 0`. Present in every mode |
| `live_calls` | the distributor search calls this request made for the distributor: one per page, every phrase (relaxed steps and fallback phrases included), failed calls included; 0 when none and always 0 for LCSC. Stock refreshes and the direct part-number lookups are not search calls and are not counted. Present in every mode |
| `field_steps_tried` | the steps of the field query evaluated before the answer (1: step 0 answered; after a failed call every step is read); 0 on the cached-search path and for LCSC |
| `fallback_query` | the phrase of the step that produced the parts when it differs from the request's phrase (null at step 0 and for a step that only drops free text) |
| `constraints_relaxed` | the kinds the answering step dropped, as before only those the returned parts really miss |
| `fetched` | the parts the search holds before exclusions: the parts received live, the cached list and the field candidates (below-spec parts included: they are excluded and counted by the check) |
| `total_results` | the distributor's count for the phrase: of the last call made in this request; else the journal's `raw_total` for the phrase of the answering step; else the number of index candidates of that step |
| `out_of_stock_matches` | of the calls made in this request; else the journal's count for the answering phrase; null when unknown |

Quota: a search makes at most `max-live-calls-per-distributor` calls per distributor (default 2; Mouser allows 1 000
a day), each with `max-pages-per-search` pages. `kina_field_served_total`, `kina_field_live_calls_total{step}`,
`kina_field_journal_hits_total` and `kina_field_fallbacks_total{reason}` (section 3.7) show how often the index
answers, which steps cost a call and why a search took the old path.

**Augment** (`mode=augment`, `FieldIndexStrategies.Augment`): the algorithm above, unchanged; on a `hit` or
`partial` of the cached list the in-stock parts of the field query's first step that the list does not hold and that
the Java check would return are added to it before the check and the ranking. No distributor call is made, `fetched`
reports the merged set and `total_results` stays the distributor's figure. An incomplete index, a request that states
only its family or an SQL error adds nothing.

### 3.3 Ranking

```java
public interface PartRanker {
    /** Scores candidates for one query. Returns a raw score per candidate key (distributor + ":" +
     *  distributorPartNumber), higher = more relevant; only the order matters. Throws RankingException
     *  (reason TIMEOUT, UNAVAILABLE, BUSY, FAILED, DISABLED) on failure/timeout; the caller falls back. */
    Map<String, Double> rank(ParsedQuery query, List<Part> candidates, Duration budget) throws RankingException;
    String name();   // "cross-encoder"
}
```

The only implementation is `CrossEncoderPartRanker` (section 3.5). The decision behind it is
`docs/research/ranking-evaluation-2026-10-05.md` (section 9): the deterministic ranker stays the primary signal, the
cross-encoder is a second signal in a 50/50 **rank** blend, the deterministic order is the fallback.

`RankingService.rank(ParsedQuery, Map<Distributor, List<Part>> fetched, Duration budget)`:

1. `DeterministicRanker.score(ParsedQuery, Part)` for every part (section 3.4). Sort per distributor.
2. Candidate set: the deterministic top `kina.ranking.cross-encoder.max-candidates` (default 40) across the requested
   distributors, shared proportionally (at least 5 per distributor that has results). Candidates whose raw model score
   is already in `RankingScoreCache` (in-memory, key = normalised query key + part key, TTL
   `kina.ranking.score-cache-ttl` default 1h, max 50 000 entries, cleared when a model is loaded) are not re-scored.
3. Call `PartRanker.rank` for the rest with the remaining budget (`kina.ranking.timeout`, default **5s**; 40 candidates
   take about 0.1 to 0.35 s, so the 20 s requirement holds with a wide margin). The ranker itself bounds concurrency
   (`max-concurrent`, default 2); the wait for a slot counts inside the budget.
4. **Rank-normalise both signals within the candidate set** (dense rank of the score rounded to 4 decimals; best 1.0,
   worst 0.0, linear in between; ties share a value; a single distinct value maps to 1.0):
   `final = (1 - w) * ranknorm(deterministic) + w * ranknorm(crossEncoder)`, `w = kina.ranking.cross-encoder.weight`
   (default **0.5**). Rank-normalising the deterministic side matters: its good candidates sit in a narrow band
   (about 0.7 to 0.95), so adding a rank-normalised model score to the raw deterministic score lets the model reshuffle
   the top (study, section 7). Parts outside the candidate set follow the candidates of their distributor, ordered by
   deterministic score, with score `lowest candidate score of the distributor * deterministic`. Ties: deterministic
   score, then stock desc, then lowest unit price asc. Response `ranking: "blended"`.
5. Whenever the cross-encoder cannot score, order by deterministic score (score = deterministic score) and report
   `RankingMode.FALLBACK` (`ranking: "fallback"`) with a `rankingNote`:
   `"cross-encoder disabled"` (`kina.ranking.cross-encoder.enabled=false`), `"cross-encoder model not loaded yet"`
   (still downloading/loading, or the download failed), `"cross-encoder timeout after 5s"` (names the ranking budget),
   `"cross-encoder timeout: budget exhausted"` (no budget left before the call), `"cross-encoder busy: no free slot
   within 5s"`, `"cross-encoder failed: <reason>"`. Fully cached candidate sets are blended even while the model is
   not loaded.

**Before ranking** (`RankingService.rank(query, fetched, budget, RankOptions(quantity, allowBelowSpec, checks))`;
`checks` are the request's `PartChecks`: a part the retrieval already checked is not checked again): parts whose
known attribute contradicts a hard constraint are removed and counted per distributor (`excluded_by_constraints`, per
constraint `RankedResults.excludedDetail`, section 3.4 "Hard constraints"); parts with a known rating below the request are removed and counted
(`excluded_below_spec`, the five closest per distributor in `excluded_below_spec_detail`) unless `allowBelowSpec`
(section 3.4 "Below spec"). Every remaining part gets a tier: 0 for a
**complete** match (no mismatch, nothing unverified), +1 for a part with a mismatch or an unverified constraint
(including an unstated hard attribute), +4 when its stock is below `quantity`, +8 when it is below spec (only with
`allowBelowSpec`), the **match class** (`DeterministicRanker.MatchClass.tier()`): +16 for the partial class, +32 for
the none class (a query not understood has no classes), and -16 (`RankingService.REQUESTED_TIER`) when the query names
it by part number (section 3.4
"Requested part numbers"): the requested part comes first in its distributor whatever its score, and is reported with
score 1.0; it is still excluded by a hard constraint or a rating below the request like any other part (a rule, not a
weight). The quantity, MOQ, low-stock and lifecycle penalties and the voltage overshoot (section 3.4) are subtracted
from the deterministic score and **again from the final score** (blended or not), so the model cannot hide them. Every ordering
(deterministic, blended, fallback) sorts by tier first, so a part with an unverified constraint or too little stock
never ranks above a complete match with enough stock, whatever the model says; within the below-spec tier the order
is the distance from the target (closest first), never the blend. `score` is then made non-increasing down the list.

**Match class** (product decision; 0.15.1, refined in 0.16). Every graded part is in one of three classes
(`Assessment.matchClass()`), ranked in this order before stock, spec and score:

1. **complete**: every stated hard constraint of the request's family (`ConstraintPolicy`: for a resistor the value,
   package, mounting, technology and type) that the part could confirm is confirmed (none is unverified);
2. **partial**: a stated hard constraint is unverified (the part does not state it); its `match` counts that
   constraint against it (section 3.4 "Match grade": the confirmed share, never 1.0);
3. **none**: the part confirms none of the stated parameters (`match` 0: typically a part of unknown family that a
   keyword search or a NULL-keeping field rule brought in).

A part of a later class never ranks above one of an earlier class, stale or not, whatever its stock, its spec or the
model's score; a requested part (named by part number) keeps its place first. The stale demotion (section 3.2) applies
within a class only (`StockRefresher.demoteStale` groups by class, then below spec). In 0.15.1 the classes were "some
confirmed" and "none": for `4.7k 1% 0603 resistor` two fresh 10 ohm through-hole resistors whose value the extractor
did not read (only the family graded, `match` 1.0) still ranked above the stale 4.7k 0603 exact matches (validation
9.6); now they are partial (and a `Mounting: THT` part contradicts the chip package, section 3.4 "Hard constraints").
Parts of the none class are kept, not dropped, also on the field path when a confirmed part exists: they come last and
are flagged (`match` 0, `unverified`), a hard constraint already removes every part whose known attribute contradicts
the request, and dropping them would change `returned` and would hide the only answer when the extractor misses the
family of a right part. They do not count towards the enough rule of the field index (section 3.2 "Field-first
flow"), and none of them confirms a request.
The match grade, `mismatches`, `unverified` and `below_spec` of every part (section 3.4) come from the same
assessment; when the query was not understood (`ParsedQuery.understood()` false) every match grade is null.

Batch search fetches the queries in parallel (at most 4 queries at a time, to respect distributor rate limits),
then ranks each query independently through the same path, each with `min(kina.ranking.timeout, remaining batch
budget)`. The ranking phase has `kina.ranking.batch-timeout` (default 60s); queries reached after it expired are ranked
with a zero budget (fallback ranking, `ranking_note` `"batch ranking budget of 60s exhausted"`; scores already in
`RankingScoreCache` are still used).

### 3.4 Deterministic ranking and query parsing

`QueryParser.parse(String) -> ParsedQuery` extracts, case-insensitively:

- component family keywords: capacitor/MLCC/cap, resistor/res, inductor, ferrite, diode/rectifier, Schottky,
  Zener, LED, MOSFET/FET/HEMT (TME `N-MOSFET`/`P-MOSFET`, kept as keywords), transistor/BJT/NPN/PNP, LDO/regulator,
  op amp/opamp, comparator, MCU, crystal/xtal/resonator, oscillator/XO/TCXO/VCXO/OCXO/SPXO and TME's `generator`
  (two families, never mixed: `crystal oscillator` is an oscillator, priority decides), connector, fuse, TVS/ESD,
  relay, switch, and `gate driver`: `gate driver`, `MOSFET driver`, `IGBT driver`, `half-bridge driver` (Mouser `Half
  Bridge Gate Dvr`, `HALF BRDG DRVR`, `Iso 1/2 Bridge Drv`), `power stage` / `ePower stage` (EPC), and a `half-bridge`
  whose text also says `driver` (`GaN half-bridge with integrated driver`). The gate driver words win over `MOSFET`,
  `FET` and `transistor` (`MOSFET gate driver` is a gate driver); `driver` alone names no family (`LED driver` stays an
  LED request). Distributor phrases spell the family as `gate driver` / `power stage`. A part's family comes
  from its category, else its description; when the description names a specialisation of the category's family
  (TME category `SMD N channel transistors`, description `Transistor: N-MOSFET`), the specialisation wins (`mosfet`),
  and a description naming a gate driver wins over a transistor category (Mouser lists the TI LMG and Infineon IGI60
  half-bridges with integrated driver under `GaN FETs`). Gate drivers and MOSFETs are different families, so the type
  check excludes gate drivers from a MOSFET request and the reverse (like crystals and oscillators). `fan`, `fans`,
  `blower`, `blowers` name the fan family (`axial fan`, `cooling fan`, `DC fan` included) at the lowest priority, so
  `fan connector` stays a connector and `fan driver mosfet` a MOSFET. `heater`, `heaters` and `heating`
  (`FanVocabulary.HEATER_WORDS`) name the `heater` family one step above the fan words: a fan heater or a heating
  element blows air but is no fan (TME category `Heating Elements`, descriptions `Heating element: blower; heating;
  CIRRUS 40/1` and `fan heater`), and a description naming a heater wins over a fan category. Fans and heaters are
  different families, so the type check excludes heaters from a fan request (counted under `type`), like crystals and
  oscillators
- value with SI prefix and unit, including RKM notation (`4k7`, `4u7`, `10R`, `2R2`):
  capacitance (`pF nF uF µF mF F`), resistance (`Ω ohm R`, `k`, `M`, `m`), inductance (`nH uH mH H`),
  voltage (`V`, `kV`, `mV`; KEMET's truncated `10Volt`, `10Vol`, `6.3Vo` at Mouser), current (`A`, `mA`, `uA`), power
  (`W`, `mW`, `kW`, `watt`, `watts`, `kilowatt`, with or without a space: `300watts`, `50watt`, `150 W`, `1.5 kW`,
  `1/4W`; shown in watts below 1 kW, `250W`, `0.5W`, `0.125W`, and in kilowatts from 1 kW, `1.5kW`), frequency (`Hz kHz MHz`), maximum operating temperature (`105°C`, `℃`, Mouser `105C` for 70..200, the
  upper end of a range `-55℃~+105℃`, `-55...105°C`, `-55÷125°C`), lifetime in hours (`2000h`, `2000hrs`, `5000 hours`,
  `2000hrs@105℃` with its test temperature)
- units are read case-sensitively where the case carries meaning: the prefix `m` is milli and `M` mega for every unit
  (`10mA` and `10MA` differ; `meg` is mega too), with one tolerated spelling, `mhz` = MHz (millihertz never occurs in
  component data); a lower-case `h` after a bare number is hours and an upper-case `H` henry, except in the text of a
  part or query whose family is known and not inductive, where `3000H` (at least 100) is a lifetime (Mouser
  `100UF 63V 105C 3000H`); with an SI prefix (`uH`, `uh`, `mH`) it is always henry. Units whose case means nothing
  (`v`/`V`, `a`/`A`, `w`/`W`, `uf`/`uF`, `hz`/`Hz`) are accepted either way
- values tied to their meaning: for an inductor or ferrite bead an ohm value is never a resistance: a ferrite bead's
  first value of at least 1 Ω (or one written with a test frequency, `120Ω@100MHz`) is its **impedance** (with the
  test frequency taken from the `@` or from a separate frequency, `120 ohm 100MHz` -> `120ohm @100MHz`), a smaller one
  its **DCR**; an inductor's ohm value is its DCR. Labelled forms: `Isat 8A`, `8A Isat`, `saturation current 8A` =
  **saturation current**; `Irated`, `Irms`, `Ioper:` (TME), `rated current` = rated current; `DCR 20mΩ`, `DCR=17.2mOhms`,
  `DCR < 20mΩ`, `DCR 20mΩ max`, `DC resistance` = **DCR** (a maximum). For an inductor an unlabelled current is the rated
  current; of several unlabelled ones (JLCPCB lists rated and saturation current without labels, in no fixed order)
  the lowest, which is conservative. A value with a condition that is not a rating is ignored (`902mA@100kHz` ripple
  current, `16mΩ@100kHz` ESR). `low DCR` is a preference (`ParsedQuery.preferences`), not a keyword
- tolerance (`±5%`, `5%`, `1%`), dielectric (`X7R X5R C0G NP0 Y5V X7S X6S X8R`),
  package (`01005 0201 0402 0603 0805 1206 1210 1808 1812 1825 2010 2220 2225 2512`, `SOT-23 SOT-23-5 SOT-223 SOT-89
  SOD-123 SOD-323 SOD-523 TO-220 TO-252 TO-263 DPAK D2PAK SOIC-8 SOP-8 TSSOP-20 MSOP QFN-32 DFN LQFP-48 TQFP-64 BGA
  ...` via regex), **imperial always** (see "Packages are imperial" below), crystal sizes (`3225`, `2520`, `2016`...)
  for crystals and oscillators, can sizes (`6.3x5.4mm`, `D6.3xL5.4mm`) of aluminium capacitors, mounting (`SMD SMT
  THT through-hole`, JLCPCB `插件` = THT, `卧贴` = SMD)
- transistor polarity (`ComponentTypes.polarity`, `ParsedQuery.polarity`): `N-channel`, `N-CH`, `N-MOSFET`, `NMOS`,
  `NFET` (and P), `NPN`, `PNP`; both polarities, `N+P` or `complementary` are `complementary` (an N+P pair is a type
  of its own). A polarity without a family word makes the family `mosfet` (or `transistor` for NPN/PNP)
- the subtype (`ComponentTypes.subtype`, `ParsedQuery.subtype`): `standard` for a diode request that says
  `rectifier`, `rectifying`, `switching`, `general purpose`, `fast recovery`, `ultrafast`, `high efficiency`,
  `universal`, `small signal`, `SBR`; `fixed` or `adjustable` (`ADJ`, `variable`) for a regulator, `fixed` when the
  request states an output voltage
- connector attributes (`search.ConnectorRecognizer`, `ParsedQuery.Connector`, see below)
- the technology of a passive (`search.TechnologyVocabulary`, `ParsedQuery.technology`, see below)
- the fan attributes of a fan request (`search.FanVocabulary`, `ParsedQuery.Fan`; "Fans" below): type, supply, frame
  size, bearing and features, and the fan units of speed, airflow, static pressure and noise
- remaining tokens are free text keywords.

Tolerances and values also accept a leading-dot decimal (`.1%`, `±.5%`, `.1W`, `.5k`): Mouser writes
`Thin Film Resistors - SMD 5.36Kohms .1% 25ppm`. `JlcpcbQuery` adds the zero (`.1%` -> `0.1%`, JLCPCB's wording).

**Technology** (`search.TechnologyVocabulary`, resistors, capacitors and inductors: the construction; MOSFETs,
transistors and gate drivers: the semiconductor; the family must be known, from a family word or a value). Canonical
values and the wording recognised in queries and parts (mined 2026-10-05 from the JLCPCB database, live TME parameters
and Mouser categories; transistors 2026-10-07 from Mouser):

| Family | Technology | Wording |
|---|---|---|
| resistor | `thin film`, `thick film`, `metal film`, `carbon film`, `carbon composition`, `metal oxide` | the words with a space, a hyphen or none (`thin-film`); JLCPCB `Thin Film Resistor`, TME `Type of resistor: thin film`, Mouser `Thin Film Resistors - SMD` |
| resistor | `wirewound` | `wirewound`, `wire-wound`, `wire wound` (TME `wire-wound`, Mouser `Wirewound Resistors`) |
| resistor | `metal foil`, `metal strip` | `metal foil`, `foil`; `metal strip` (TME) |
| resistor | `current sense` | `current sense`, `current sensing`, `current shunt`, `shunt` (JLCPCB `Current Sense Resistor`, TME `Kind of resistor: current shunt, sensing`, Mouser `Current Sense Resistors`). An application rather than a construction: a construction named anywhere in the same part wins |
| capacitor | `ceramic` | `ceramic`, `multilayer ceramic`, `MLCC` (parts only: in a query `MLCC` is the family word, scored lexically); JLCPCB category `Multilayer Ceramic Capacitors MLCC`, TME `Type of capacitor: ceramic` |
| capacitor | `tantalum`, `tantalum polymer` | `tantalum`; `tantalum-polymer`, `polymer tantalum`, Mouser `Tantalum Capacitors - Polymer` |
| capacitor | `aluminium polymer` | `polymer aluminium`, `aluminium polymer`, `aluminum organic polymer`, `conductive polymer aluminum`, `OS-CON`, `solid polymer`, `solid capacitor` (JLCPCB category `Polymer Aluminum Capacitors`, `Solid Capacitors`, Mouser `Aluminium Organic Polymer Capacitors`); a part that says only `polymer` is aluminium polymer when another of its texts names aluminium or OS-CON (TME `Capacitor: polymer; ... OS-CON SVF`) and tantalum polymer when one names tantalum |
| capacitor | `hybrid polymer` | `hybrid`, `polymer hybrid` (JLCPCB `Hybrid Aluminum Electrolytic Capacitors`) |
| capacitor | `polymer` | `polymer` alone (JLCPCB `Polarized Polymer`, TME `Type of capacitor: polymer`) |
| capacitor | `aluminium electrolytic` | `aluminium electrolytic`, `aluminum electrolytic`, `electrolytic` (TME `Capacitor: electrolytic`) |
| capacitor | `film`, `polypropylene`, `polyester`, `PPS` | `film`; `polypropylene`, `MKP`, `CBB`; `polyester`, `PET`, `polyethylene terephthalate`, `mylar`, `MKT`; `PPS` |
| capacitor | `supercapacitor` | `supercapacitor`, `super capacitor`, `ultracapacitor`, `supercap`, `EDLC` |
| inductor | `wirewound`, `multilayer`, `thin film` | `wire-wound`, TME `Type of inductor: wire`; `multilayer`, `multi-layer`; `thin film` |
| MOSFET, transistor, gate driver | `GaN` | `GaN`, `eGaN`, `CoolGaN`, `GaNFast`, `DrGaN`, `gallium nitride`, `GaN-on-SiC` / `GaN-on-Si` (GaN); Mouser category `GaN FETs`. A part number such as `GAN140-650EBEZ` is no technology word. For a gate driver it names the switches it drives |
| MOSFET, transistor, gate driver | `SiC` | `SiC`, `silicon carbide`; Mouser category `SiC MOSFETs` |
| MOSFET, transistor, gate driver | `silicon` | `silicon`, `Si MOSFET`, `Si FET`, Mouser `Technology: Si`. A plain `MOSFETs` category names no semiconductor (unknown, not silicon) |

"Ferrite" is not a technology: the word names the ferrite-bead family. The recognised words leave the free-text
keywords. TCR is deliberately not parsed. The technology is hard for transistors (the `transistor` policy family:
MOSFETs and transistors) and for the default family (gate drivers among others): a GaN request excludes a known SiC or
silicon part, and a part that names no semiconductor stays, unverified.

**On-resistance of MOSFETs** (`Recognizers.RDS_ON`, MOSFET and transistor families only): `3.2 milliohm`,
`270 mohm`, `120mOhm`, `58mΩ@2.5V` (JLCPCB, the value at its gate voltage), `70-m?` and `170/248-m?` (Mouser prints
`?` where the ohm sign was; of a list the first value) are the part's `Resistance` (R_DS(on)); a bare `m` (`2.6m`,
`185 m`) is too ambiguous and stays unread. Mouser `Rds On - Drain-Source Resistance` is read as an attribute.

**Connectors.** A query is a connector request (`ParsedQuery.isConnector()`, family `connector`) when it contains
connector words (a type below, `connector`, `header`, `socket`, `plug`, `jack`, `receptacle`, `dupont`, `JST`...) and
neither an IC/discrete package (`SOIC-8`, `LQFP-48`, `SOT-23-6`; allowed for IC sockets) nor another explicitly named
family (op amp, LDO, MCU...). So `8 pin SOIC op amp`, `LQFP-48 MCU` and `SOT-23-6 LDO` are not connectors. The
recognised spans are removed before the generic recognisers run, so `90 degree`, `degree(s)`, `style`, `dupont`,
`pins`, `position` do not remain as keywords. `ParsedQuery.Connector` (all fields nullable):

| Field | Recognised wording |
|---|---|
| `type` | `pin header` (male: `pin header`, `male header`, `pin strips`, `terminal strip`), `female header` (`female header`, `socket strip`, `pin socket`, `socket header`, `female pin header`, `dupont female`), `header` (gender unknown: `header`, `dupont`, Mouser "Headers & Wire Housings"), `box header` (`box header`, `shrouded header`, `IDC header`, TME `IDC; male`), `idc socket`, `ic socket` (`IC socket`, `DIP socket`, `IC / Transistor Socket`), `terminal block` (`terminal block`, `screw terminal`), `wire-to-board` (`JST`, `wire to board`, `wire-board`, with series `XH PH GH SH ZH EH VH`), `usb-c`, `micro usb`, `usb`, `fpc` (`FPC`, `FFC`), `rj45` (`RJ45`, `8P8C`, `modular jack`), `d-sub` (`D-sub`, `DB9`, `DE-9`), `barrel jack` (`barrel jack`, `DC jack`, `DC supply`), else `connector` |
| `gender` | `male`/`female` (explicit words win, earliest first; also Mouser `FEM`, `FML`); weak: `receptacle`, `RECEP`, `RCPT`, `socket`, `SKT`, `jack` = female, `plug` = male; else implied by the type (pin/box header male, female header/IC socket female). The type is refined by the gender: `female` + `pin header` = `female header` |
| `positions` | `6-position`, `6 position(s)`, `6 pos`, `6 pin(s)`, `6-pin`, `6P`, `6 way`, `6 circuits`, `6 CKT`, `6 contacts`, `PIN: 6`, `Number of pins: 6`; rows x pins gives the total (`2x3` = 6) |
| `rows` | `1x6`, `2x3`, `1*6`, `2×20`, `single row`, `dual row`, `2 row`, Mouser `SIL`/`DIL` |
| `pitchMm` | `2.54mm`, `2.54 mm pitch`, `P=2.54mm` (LCSC), `0.1"`, `0.1 inch`, `100 mil`, `.100`, a bare `2.54`/`1.27`/`5.08`...; in descriptions only standard pitches count (0.5 ... 10.16 mm, so the `8.5mm` height is ignored); `pitchImplied` for `dupont` (2.54 mm) and JST series (XH 2.5, PH 2.0, GH 1.25, SH 1.0, ZH 1.5 mm) |
| `orientation` | `right angle` for `right angle(d)`, `RA`, `R/A`, `RT ANGL`, `90 degree(s)`, `90°`, `90*`, `angled`, `horizontal`, `HORIZ`, `side entry`, `弯插`; `vertical` for `vertical`, `straight`, `180°`, `top entry`, `直插`, and JLCPCB headers whose description says `插件` without a right-angle word |

**USB connectors** (`search.UsbVocabulary`, shared by parser, extractor, ranker and phraser). A query is a USB connector
request when it names a USB type, or says `USB` together with connector words (`connector`, `receptacle`, `socket`,
`jack`, `plug`, `port`, `female`/`male`); a USB type next to product words that are not board connectors (`IC`, `chip`,
`controller`, `bridge`, `UART`, `hub`, `PHY`, `transceiver`, `ESD`, `TVS`, `protection`, `diode`, `cable`, `adapter`,
`charger`, `power supply`, `module`, `switch`...) is not, so `USB to UART bridge IC`, `USB ESD protection diode`,
`USB 5V 2A power adapter`, `USB-C PD controller`, `USB Type-C cable` stay non-connector queries. Additional
`ParsedQuery.Connector` fields (exposed additively in `parsed.connector` as `usb_type`, `usb_standard`,
`usb_speed_gbps`, `pin_configuration`, `pin_configuration_implied`, `shield_pins_counted`, `mounting_style`,
`features`):

| Field | Recognised wording |
|---|---|
| `usbType` (`type`) | `Type-C` (`USB-C`, `USBC`, `USB Type-C`, `Type C`, `TypeC`, Mouser `C type`; type `usb-c`), `Micro-B` (`micro USB`, `microUSB`, `Micro-USB B`, `Micro B`, `MicroB`, TME `USB B micro`; type `micro usb`), `Micro-AB`, `Mini-B` (`mini USB`, `Mini-B`, TME `USB B mini`), `Mini-AB`, `Type-A` (`USB-A`, `USB A`, `Type A`), `Type-B` (`USB-B`, `USB B`); the last four have type `usb`. A USB4/Thunderbolt part without a type word is Type-C |
| `gender` | as for other connectors; also Mouser `Rec`, `Recpt`, `Rcpt`, `Skt`, `Jack`, `FML` (female), `Plug` (male) |
| `usbStandard`, `usbSpeedGbps` | canonical speed classes: `USB 2.0` (0.48; `USB 2.0`, `USB2.0`, `480 Mbps`, `0.48Gbps`, Mouser `Type C, 2.0`, `USB Jack 2.0`), `USB 3.2 Gen 1` (5; `USB 3.0` = `USB 3.1 Gen 1` = `USB 3.2 Gen 1`, `5Gbps`, Mouser `5G`), `USB 3.x` (5, generation not stated: `USB 3.1`, `USB 3.2`), `USB 3.2 Gen 2` (10; `USB 3.1 Gen 2`, `Gen 2x1`, `10Gbps`), `USB 3.2 Gen 2x2` (20; TME `Gen.2x2`, `20Gbps`), `USB4` (40; `USB4`, `USB 4.0`, `40Gbps`), `Thunderbolt 3`/`Thunderbolt 4` (40), `USB 1.1`. `Gen 2x2` is not read as a 2x2 grid |
| `positions` | the count as written or reported (`17 pin` -> 17) |
| `pinConfiguration`, `shieldPinsCounted` | the canonical signal configuration. Configurations per type: Type-C 6 (power only: VBUS/GND/CC), 12, 14, 16 (USB 2.0 data), 24 (full-featured); Micro-B/Micro-AB 5 and 10 (USB 3.0 Micro-B); Mini-B 5; Type-A/Type-B 4 (USB 2.0) and 9 (USB 3.x). A count N that is not itself a configuration of the type but exceeds one (C) by 1 or 2 is that configuration with `shieldPinsCounted = N - C` (shell / shield / mounting pins counted by the distributor): Type-C 17/18 -> 16, 25/26 -> 24, 7/8 -> 6, 13 -> 12; Micro-B 6/7 -> 5; Type-A 5/6 -> 4, 10/11 -> 9. 14 stays 14 (a real USB 2.0 Type-C configuration); Type-C 2P/4P stay (power only). Explicit sums: `16+2P` -> 18 positions, configuration 16, 2 shield pins; `4P+4P`, `9P+9P` (stacked ports) and `4P+14P` next to two USB types (combo) -> feature `multi-port`, configuration = the largest configuration term; `8P+16P` -> configuration 16; `2P+4J` -> 2 pins and feature `4 legs` (J = 脚, legs). JLCPCB uses `aP+bP` only for several ports, never for shield pins (mined 2026-10-05) |
| `pinConfigurationImplied` | a request without a pin count gets the configuration its standard implies: Type-C `USB 2.0` -> 16, `USB 3.x`/`USB4`/Thunderbolt -> 24, power only -> 6; Micro-B `USB 2.0` -> 5, `USB 3.0` -> 10; Type-A/B `USB 2.0` -> 4, `USB 3.x` -> 9. Used by the ranker at half weight, never in a phrase |
| `mountingStyle` | `mid-mount` (`mid-mount`, `mid mount`, `Mid Mnt`, `MidMt`, `MSMT`, `Mid Surface Mount`, `sunken`, `middle board mount`, JLCPCB `Recessed`, `Sink board`, `Sinking`, `Laminated board` = 沉板), else `hybrid` (`hybrid`, `SMD+THT`, `SMT, THT`, TME `hybrid SMT/THT`, or a through-hole shell: Mouser `SMT & TH stakes`, `W/Shell Stake`), else `top-mount` (`top mount`, TME `top board mount`, Mouser `TOPMNT`, `T.Mt.`) |
| `features` | `power only` (`power only`, `charging only`, Mouser `Charge-Only`, TME `only for charging (6p)`; parts: any Type-C with 2-6 contacts), `PD` (`PD`, `power delivery`), `mid-mount`, `top-mount`, `hybrid`, `through-hole shell`, `fully SMD` (TME `Fully SMT`), `waterproof` (`waterproof`, `sealed`, `O-ring`, `gasket`, any IP rating) plus the rating (`IP67`, `IP68`, `IPX7`...), `board lock` (`board lock`, `locating pins/pegs/posts`, `with post`, `peg`), `straddle-mount` (JLCPCB `Clamping plate`), `N legs`, `multi-port` |
| `orientation` | as for other connectors, plus `horz`, `hrz`, `HZ`, `side insertion` (right angle), `vert`, `upright` (vertical); TME `horizontal` = right angle |

A bare number after the type words (`USB C socket 16`, TME's own wording) is the pin count when it is a configuration
(or shell-counted variant) of the type; not when a unit follows (`5 Vdc`, `20 V`).

`ParsedQuery` holds the original text, normalised key, the extracted constraints (typed, with SI
values normalised to base units as `double`), the free-text tokens and `elements` (the requested array: `array`,
`network` -> `ANY_ELEMENTS`; `4 lines`, `2 elements` -> the count; null for a single element; not for connectors).
`understood()` is false when nothing typed was recognised (section "Keyword-only queries" below).

`ParametricExtractor.extract(Part) -> Map<String,String>` applies the same recognisers to the
part's description and attribute values, so parts from all three distributors expose comparable
`Capacitance`, `Resistance`, `Inductance`, `Voltage`, `Current`, `Power`, `Tolerance`, `Dielectric`,
`Package` (imperial, section "Packages are imperial"), `Mounting` keys, `Technology` for resistors, capacitors and
inductors (the construction) and for MOSFETs, transistors and gate drivers (`GaN`, `SiC`, `silicon`), `Resistance` of a
MOSFET (its on-resistance, above), `Polarity` for transistors (`N-channel`, `P-channel`, `NPN`, `PNP`, `complementary`), `Subtype` (`standard`
for a rectifier or switching diode of the generic diode family, `fixed` or `adjustable` for a regulator), and
`Impedance` (ferrite beads, `120ohm @100MHz`), `SaturationCurrent`, `DCR`, `MaxTemperature` (`105°C`),
`OperatingTemperature` (`-55...155°C`, below), `Lifetime` (`2000h @105°C`) and `FormFactor` (section "Form factor"
below; only when the package does not already say it). A distributor `Power` attribute in another form of the same
value (TME `Power: 0.25kW`) is shown as the canonical `250W` in both detail levels; every other distributor attribute
is kept as given. A crystal's `Capacitance` is its load capacitance (attribute `Load capacitance` too). Inductors
and ferrite beads report their current as `RatedCurrent` instead of `Current` and never carry `Resistance`. Distributor
attributes (TME parameters, Mouser ProductAttributes) take precedence over description parsing. Inductor and ferrite
parameters (verified on TME 2026-10-06): `Resistance` (TME: the DC resistance, BLM31KN121SN1L `9mΩ`), `DC resistance`,
Mouser `Maximum DC Resistance` -> `DCR`; `Impedance at 100MHz` (the frequency from the name), `Impedance` + `Test
Frequency` -> `Impedance`; `Operating current`, `Rated current`, `Maximum DC Current` -> `RatedCurrent`; `Saturation
current` (may be empty: IHLP2525CZER2R2M01), `Isat` -> `SaturationCurrent`. A lifetime attribute (`Service life`,
`Lifetime`, `Load Life`, `Endurance`) is read in hours whatever the case of its `h`, never as inductance (the Samwha
`RC1C107M6L006VR` "1000h" bug); an operating temperature attribute gives its largest number. Mounting also comes from
the package field (LCSC `SMD,D8xL10mm`, `插件,D6.3xL8mm`) and the category (`... - SMD`, `Radial Leaded`, `Leaded`;
`radial`, `axial`, `leaded` mean THT). Extracting again from an enriched (cached) part gives the same values. `Technology` comes from the TME
parameters `Type of resistor`/`Type of capacitor`/`Type of inductor`/`Kind of capacitor`/`Kind of resistor` (or a
`Technology`/`Composition`/`Construction` attribute), then the description, then the category (JLCPCB capacitors say
it only in the category: `Capacitors / Tantalum Capacitors`), then the series or category of a power resistor
(`TechnologyVocabulary.ofPart`, parts only): the Mouser category `Planar Resistors` and Ohmite's `TGH` series
(`TGHG`, `TGHPV`) are thick film. TME's `Type of resistor: power` and its `LPR` / `AHP` series name no technology and
get none, never a guessed one; a technology request against such a part stays unverified.

**Fans** (`search.FanVocabulary`, `ParsedQuery.Fan`, family `fan`, policy family `fan`; 2026-10-07). The vocabulary
is read in texts of the fan family only. In such a text `axial` and `radial` are the fan type and never set the
mounting (`FanVocabulary.claims`); in every other text they stay the through-hole mounting words of capacitor and
diode bodies (Mouser `Radial Leaded`). A fan is neither SMD nor THT: `mounting` stays null unless the request states
it (TME `Mounting: screw` and flange words are ignored).

- **Type** (`fan_type`): `axial` (`axial`, `tube-axial`), `radial` (`radial`, `centrifugal`, `blower`, `squirrel
  cage`). A part whose text says fan and names no radial word is axial (Mouser `DC Fans`, JLCPCB `Cooling fan`, TME
  `Kind of fan: axial`); Mouser `Blowers & Centrifugal Fans` and TME `Kind of fan: blower` are radial. A request's type
  is only what it says: `fan 5V` takes both. **Supply** (`fan_supply`): `DC` (`DC`, `VDC`, `brushless`) or `AC`
  (`AC`, `VAC`); TME `Type of fan: DC`.
- **Frame size** (`frame_size`, `ParsedQuery.Frame`): `40x40x10`, `40x40x10mm`, `40 x 40 x 10 mm`,
  `25mm×25mm×10mm`, `50*50*20mm` (width, length, depth); two equal numbers are width and length, two different ones a
  square frame and its depth (Mouser `120x38mm` is 120x120x38mm, `Blowers 50x15 mm` 50x50x15mm); TME's round blower
  `Ø97x33mm` is 97x97x33mm; a bare `120mm` or `40 mm` (20 to 250 mm, fan requests only) states width and length only.
  The shorthand code of the trade is a square frame and its depth: four digits are a two-digit width and a two-digit
  depth (`2510` is 25x25x10mm, `4010`, `5015`, `8025`, `9225`), five digits a three-digit width and a two-digit depth
  (`12025` is 120x120x25mm, `12038`, `14025`); `4010mm` too. A code counts only with a width of 15 to 300 mm and a
  depth of 4 to 60 mm, as a word of its own (not inside a part number such as `SF4020SH24` or `AK-4010MS`, not
  before a unit such as `rpm` or `h`), and only in texts of the fan family: a fan request, or a part the family
  resolution already calls a fan. `2512 resistor`, `0805 10uF`, `1206 LED` and the `2010` chip package keep their
  meaning. An explicit `40x40x10` wins over a code. Sizes outside 15 to 300 mm are no frame. Width and length match within 0.5 mm (in either order), the depth within
  1 mm when both state one (a nominal 10 mm fan measures 10 to 10.6 mm; `40x40x20mm` is no `40x40x10mm`).
- **Bearing** (`bearing`): `ball` (`dual ball`, `twin ball`, `2Ball`, `BB`, TME `rolling`), `sleeve` (TME `slide`),
  `fluid dynamic` (`FDB`, `hydro`, `hydraulic`, ADDA `Hypro`, TME `HDB` and `FD`), `rifle`, `magnetic` (`maglev`),
  `vapo` (Sunon's Vapo bearing). TME's `EBR` (Akasa) and `MagFix` (SEPA) are not mapped: the part's bearing stays
  unknown.
- **Features** (`fan_features`, the part's `Features`): `PWM`; `tacho` (`tach`, `tachometer`, `FG`, `speed sensor`,
  `speed signal`, `sensor` such as TME `Hall sensor` but not a `lock sensor` or `temperature sensor`, TME `Signal
  output: F type`); `locked rotor` (`lock sensor`, `rotor lock`, `alarm`, TME `R type`); `auto restart` (TME
  `autorestart`); `2-wire`, `3-wire`, `4-wire` (`3 wire`, `4 pin`, TME `leads x3`, Mouser `4x Lead Wires`); the IP
  rating (`IP55`). A wire count implies the signals (`FanVocabulary.WIRES`, a table), on a request and on a part alike:

  | Wires | Implies | Absent |
  |---|---|---|
  | `2-wire` | nothing | PWM, tacho |
  | `3-wire` | `tacho` | PWM |
  | `4-wire` | `PWM`, `tacho` | nothing |

  So `4-wire fan 12V` asks for PWM and tacho, and a TME fan with `Leads: leads x3` states a tacho. A feature the text
  states stays whatever its wire count (distributor data wins: a `3-wire` part that says `PWM` keeps PWM).
- **Not fans**: fan heaters and heating elements are the `heater` family (family words above), so a fan request
  excludes them under `type`; they get no fan attributes.
- **Units** (`@Unit` on `PartAttribute`, fan texts only, so `10pA` stays a current and `80dB` of an op amp no noise):
  speed in rpm (`3000rpm`, `3000 RPM`, `3k rpm`, `r/min`; shown `3000 rpm`); airflow in m³/h from `CFM` (×1.699011),
  `m³/h`, `m3/h`, `m³/min` (×60), `l/min` (×0.06), shown `68 m³/h (40 CFM)`; static pressure in Pa from `Pa`, `kPa`,
  `mmH2O`, `mmH₂O`, `mmAq` (×9.80665), `inH2O` and Mouser `0.25"H2O` (×249.089), shown `24.5 Pa (2.5 mmH2O)`; noise in
  dBA (`25 dBA`, `25dB(A)`, a bare `dB`). A speed range is its upper end, the rated speed (TME `0...2000rpm` of a PWM
  fan). TME writes `13.52m<sup>3</sup>/h`, `4.83mm H<sub>2</sub>O` and `4200
  (±10%)rpm`; the tags and the tolerance are dropped before reading. One display rule whatever unit the text used.

| Attribute | Match | Policy |
|---|---|---|
| fan type (and AC or DC when both state it) | different type or supply: conflict | hard (`fan type`); a part that states neither is unverified |
| frame size | width, length within 0.5 mm, depth within 1 mm when both state it | hard (`frame size`) |
| supply voltage | exact within 2 % (`EXACT_VOLTAGE`: a 24 V fan is no 12 V fan); TME `Supply voltage` before its `Operating voltage` range; a part that states a range only (`10-14VDC`) is unverified | hard (`voltage`) |
| current | a maximum (`MAX_CURRENT`): a fan drawing more is below spec | rating, `allow_below_spec` |
| noise | a maximum | rating |
| airflow, static pressure | minimums | rating |
| speed | within 15 %; outside it a mismatch (`speed: 5000 rpm instead of 3000 rpm`), never an exclusion | relaxable for fans (ladder order 7) |
| bearing | equal; a different one is a mismatch | relaxable for fans (ladder order 8) |
| PWM, tacho | `FEATURE` kinds `FAN_PWM` and `FAN_TACHO` (0.05 each), `absence = PENALIZE`: a part that states it earns the weight; one that does not (a 3-wire fan for PWM, a fan stating no wires) loses it, lists `feature: PWM missing` in `mismatches` and has a lower `match` | soft: a mismatch, never an exclusion |
| other features | share of the requested features the part states (auto restart, locked rotor, wire count, IP rating) | score only (`FAN_FEATURES`, a preference) |

Form factor, package and technology do not apply to fans. `parsed` shows `fan_type`, `fan_supply`, `frame_size`,
`bearing` and `fan_features`, the values as constraints (`speed`, `airflow`, `static_pressure`, `noise` beside
`voltage` and `current`). A part's canonical attributes add `FanType`, `FanSupply`, `FrameSize`, `Bearing`, `Speed`,
`Airflow`, `StaticPressure`, `Noise` and `Features`. Hints describe a fan request by its words
(`ConstraintKind.describes`): `No in-stock 12V DC axial 40x40x10mm fan at MOUSER; frame size, voltage and fan type are
never relaxed.` Not read from distributor data: Mouser's search API sends no fan attributes (everything comes from
the category and the description, which often leaves out the speed and the noise); most in-stock JLCPCB fans have an
empty description, so their voltage and frame are unverified and their type is the axial default of `Cooling fan`.

**LEDs** (`search.LedVocabulary`, `ParsedQuery.Led`, family `led`, policy family `led`; 2026-10-07). An LED is a
specialisation of the diode with a policy row of its own. The vocabulary is read in texts of the LED family only.

- **Colour** (`parsed.led.colour`, the part's `LedColour`): `red`, `green` (`emerald`, `pure`), `blue` (`royal`),
  `yellow`, `amber`, `orange`, `pink`, `purple`, `yellow green`, `white`, `warm white`, `neutral white` (`natural`),
  `cool white` (`cold`, `pure white`, `daylight`), `UV` (`ultraviolet`, `UVA`), `IR` (`infrared`), `RGB` (`full
  colour`), `RGBW`, `bi-colour`, `tri-colour`. A lens colour is no colour of the light: JLCPCB `Blue Frosted White Lens`
  is a blue LED, `White Yellow Lens` a white one. Two colours in a part's text make a bi-colour LED, red, green and
  blue an RGB one (Mouser `Red, Green, Blue`). A wavelength without a colour word implies the colour band: 620 to 645 nm
  red, 585 to 600 nm yellow, 515 to 540 nm green, 460 to 480 nm blue, 395 to 410 nm UV, 840 to 950 nm IR.
- **Lens** (`lens`): `clear` (`water clear`, `transparent`), `diffused` (`milky`, `frosted`), `tinted` (`tinted`, a
  coloured lens such as `Red Lens`). Diffused wins over tinted (`Frosted Red Lens` is diffused).
- **LED type** (`type`, the part's `LedType`): `addressable` (`WS2812`, `SK6812`, `APA102`, `NeoPixel`,
  `programmable`, JLCPCB `RGB LEDs(Built-in IC)`, Mouser `IC Embedded`, `with IC`, `ICLED`, `32bit data`, `SingleWire`),
  `high power` (`high power`, `power LED`, Mouser `HIGH POWR`, `HI PWR`, `1W star`), `blinking` (TME `LED version:
  blinking`, `special effect`), `indicator` (the part default), and no discrete emitter: `strip` (`LED strip`, TME
  `LED tape` and `LED ribbon`, `LED modules`, Mouser `Light Bars & Light Strips`; a programmable tape is a strip, not
  an addressable LED), `accessory` (light pipes, lens caps, holders), `laser`, `receiver` (photodiode, phototransistor,
  IR receiver, optocoupler), `display` (segment display, dot matrix), `driver` (LED driver ICs). A request that names no
  type asks for a plain emitter: indicator and high power LEDs. `indicator`, `status` and `PCB LED` name no type of a
  request.
- **Orientation** (`orientation`): `right angle` (`side view`, `side emitting`), `reverse mount`, `vertical` (`top
  view`, JLCPCB `Top-mount`).
- **Package**: chip codes stay imperial (`0402` to `1206`, section "Packages"). LED package names are never metric chip
  codes: `3528`, `5050`, `2835`, `3014`, `5730`, `5630`, `3030`, `3535`, `2020`, `4014`, `7030`, `1515` (JLCPCB
  `SMD5050-6P` is `5050`, TME `5050,PLCC6` is `5050`), `PLCC-2`, `PLCC-4`, `PLCC-6`. Through-hole lamps: `1.8mm`,
  `3mm`, `5mm`, `8mm`, `10mm` and the rectangular `2x5x7mm`; `T-1 3/4` is `5mm`, `T-1` is `3mm`, JLCPCB `Plugin,D=5mm`
  is `5mm`. A lamp is THT and an LED size code SMD when nothing else gives the mounting. JLCPCB lists the body
  dimensions of SMD LEDs as bare `5mm 5mm`, so a part's description names a lamp only next to a through-hole word
  (`5mm round lamp head`). An LED package name and a `PLCC-n` package are not compared (a `5050` LED is often listed as
  `PLCC-6`): the package is then unverified.
- **Units** (`@Unit` on `PartAttribute`, LED texts only): wavelength in nm (`625nm`, `470 nm`); colour temperature in
  K (`3000K`, `6500 K`, shown `3000 K`); luminous intensity in cd (`200mcd`, `1.25cd`, shown `200mcd`); luminous flux
  in lm (`20lm`); viewing angle in degrees (`120°`, `120 deg`, `30 degrees`, shown `120°`; never a temperature in an LED
  text). A voltage of an LED request is the forward voltage (`2.0V`, `Vf 3.2V`). Ranges: TME `2...2.4V DC`,
  `18...54mcd` and `1.8÷2.6V`, JLCPCB `1.8V~2.4V` and `630mcd~1.25cd` are read as their upper end (the most an LED
  needs, the brightest it is binned at); a wavelength or colour temperature range (`620nm~630nm`, TME `2700-3200K`) as
  its centre (`625nm`, `2950 K`); a half angle (Vishay `+/-17deg.`) as the full viewing angle (`34°`). The radiant
  intensity of an IR emitter (`3mW/sr@IF=20mA`) is dropped, and a 5V in an LED's description is its reverse voltage,
  never the forward voltage (JLCPCB `100mA 150mW 5V 940nm`), nor is a voltage above 60 V (an ESD rating, `2000V`).
- **Family words**: `led`, `leds`; `indicator` at the lowest priority (`panel indicator`); the controllers `WS2812`,
  `WS2812B`, `WS2813`, `WS2815`, `SK6812`, `APA102`, `NeoPixel` (kept as keywords); `IR emitter`, `infrared emitter`
  and `IRED` (Mouser `Infrared Emitters`, `IR EMITTR`, `IREMITTER`). A description that names only the generic family of
  its category's family is read with the category's (JLCPCB `Discrete Diode` in an LED description: `4000K` is then a
  colour temperature, `120°` a viewing angle, not a resistance and a temperature).
- **Distributor data** (verified live 2026-10-07): TME sends `LED colour` (`red`, `white cold`, `white warm`,
  `white/blue`), `LED lens` (`diffused, white`, `transparent`), `Luminosity`, `Wavelength`, `LED current`, `Operating
  voltage` (the forward voltage range), `Viewing angle`, `Colour temperature`, `LED diameter`, `Case - inch`, `Case -
  mm` (`5050`), `LED version` (`blinking`, `bicolour`), `Kind of controller` (`WS2811`). Mouser's search sends no LED
  attributes: its categories (`Single Colour LEDs`, `Multi-Colour LEDs`, `White LEDs`, `Infrared Emitters`, `LED
  Circuit Board Indicators`) and descriptions (`Single Colour LEDs RED 630nm LED 0603 Surface Mount`) say it. JLCPCB
  writes everything unlabelled in the description.

| Attribute | Match | Policy |
|---|---|---|
| LED type | plain (indicator, high power), addressable, or no emitter; a different one is a conflict | hard (`led type`); every LED request states it |
| colour | `white` takes every white, `green` yellow green, `yellow` and `amber` each other; RGB, RGBW, bi-colour and tri-colour only themselves; a warm, neutral or cool white request against a part that says `white` only is unverified | hard (`colour`); a part without a colour is unverified |
| wavelength | within 10 nm | hard (`wavelength`) when the request states it |
| package, mounting | as for every family (LED package names above) | hard |
| forward voltage | a maximum (`FORWARD_VOLTAGE`): an LED that needs more is below spec | rating |
| forward current | a minimum (a 30 mA LED works at 20 mA) | rating |
| luminous intensity, luminous flux | minimums | rating |
| colour temperature | within 300 K; outside it a mismatch, never an exclusion | relaxable for LEDs (ladder order 11) |
| viewing angle | within 15 degrees; outside it a mismatch | relaxable for LEDs (ladder order 10) |
| lens | equal; a different one is a mismatch | relaxable for LEDs (ladder order 9) |
| orientation | equal; a different one is a mismatch (`PART_ORIENTATION`) | soft, never excludes |

`parsed.led` shows `colour`, `lens`, `type` and `orientation`; the values are constraints (`wavelength`,
`colour_temperature`, `forward_voltage`, `current`, `luminous_intensity`, `luminous_flux`, `viewing_angle`). A part's
canonical attributes add `LedColour`, `LensType` (TME sends `Colour` for a housing and `Lens` in its own wording),
`LedType`, `Orientation`, `Wavelength`, `ColourTemperature`,
`ForwardVoltage`, `LuminousIntensity`, `LuminousFlux` and `ViewingAngle`; `Voltage` stays the voltage the part states
(for an LED usually its forward voltage, for an IR emitter sometimes its reverse voltage).

**Switches** (`search.SwitchVocabulary`, `ParsedQuery.Switch`, family `switch`, policy family `switch`;
2026-10-07). The vocabulary is read in texts of the switch family only, except the words of switch ICs and switching
sensors, which any part's text may name (they make a part no mechanical switch).

- **Switch type** (`parsed.switch.type`, the part's `SwitchType`): `tactile` (`tact`, `touch switch`), `pushbutton`
  (`push button`, `push-button`, `push switch`, `momentary button`), `toggle` (`lever`), `slide`, `rocker`, `DIP`
  (`DIP switch`, `DIL`, `piano`), `rotary` (`thumbwheel`, `coded rotary`), `keylock` (`key lock`, `key switch`), `snap
  action` (`micro switch`, `microswitch`, `limit`, `travel switch`), `reed`, `membrane`, `detector` (`door`,
  `interlock`), `navigation` (`joystick`, `multi-directional`, `5-way`). A request that names no type takes every mechanical switch; a pushbutton request
  takes tactile switches too, a tactile request tactile switches only (`panel` narrows a pushbutton request through
  the termination). No mechanical switch, in any family's text: `IC` (analog, load, power distribution, Ethernet, RF,
  signal, video or USB switches, multiplexers), `sensor` (Hall, proximity and thermostat switches), `accessory` (caps,
  keycaps). A switch request never takes them.
- **Contacts** (`contacts`): `SPST`, `SPDT`, `DPST`, `DPDT`, `3PDT`, `4PDT`, `SP3T`; JLCPCB `1P2T` and `2P2T`; `1
  Form A` (SPST-NO), `1 Form B` (SPST-NC), `1 Form C` (SPDT); `1xNO`; `normally open`. SPST-NO and SPST-NC differ when
  the request states NO or NC; a part that does not say is then unverified.
- **Function** (`function`): `momentary` (`non-latching`, `push-to-make`, `spring return`, TME `monostable`),
  `latching` (`maintained`, `self-locking`, `push-push`, `alternate action`, TME `bistable`), or the positions as
  distributors write them (`ON-OFF`, `ON-ON`, `ON-OFF-ON`, `(ON)-OFF-(ON)`, `OFF-(ON)`; brackets mark a momentary
  position; Mouser `ON-NONE-ON` is `ON-ON`). Two position patterns are compared as written; otherwise momentary against
  latching (a pattern whose every ON is bracketed is momentary, one without brackets latching). A tactile switch is
  momentary when nothing says otherwise.
- **Termination class** (`termination`): `PCB` (SMD, SMT, THT, through hole, PC pins, gull wing; an SMD or THT request
  is PCB), `solder lug` (`solder lugs`, `solder terminals`, `solder tags`; `for wire soldering` and a bare `solder` when
  no PCB word is there), `quick connect` (`faston`, `spade`, `6.3mm tabs`), `wire leads` (`with wires`), `screw`
  (`screw terminals`), and `panel` (`panel mount`, `snap-in`) when only the panel mounting is known. A PCB request never
  takes a panel-mount switch and the reverse; a request for one panel class takes that class (a part that says `panel`
  only is then unverified). SMD against THT stays the `mounting` check.
- **Size** (`size`, the part's `SwitchSize`): `6x6`, `6x6x4.3`, `12x12mm`, `3x6`; `4.3mm height` adds the height;
  JLCPCB `SMD-4P,6x6mm`. Width and length within 0.5 mm in either order, the height within 0.5 mm when both state it.
  **Panel cut-out** (`hole_diameter`): `12mm hole`, `Ø16mm`, `M12`, and a bare `12mm` of a panel switch (pushbutton,
  toggle, rocker, keylock, a panel termination); a bare size of a tactile, DIP or slide switch is its body (`tactile
  12mm` is 12x12mm); within 0.1 mm. **Positions** (`positions`): `8 position`, `8 pos`, `8-way`, `8 bit` (DIP and
  rotary switches). TME states a DIP switch's number of switches as `Poles number` (8) and the positions of each as
  `Number of positions` (2): the positions of a DIP part are its `Poles number` (`DIP_SWITCHES`), of any other switch
  its `Number of positions` (2 for ON-ON, 3 for ON-OFF-ON).
- **Illumination**: `illuminated`, `lighted`, `backlit`, `LED`, `LED ring`; `non-illuminated`, `without LED` on a part;
  the colour from `red LED`, `blue ring`, `LED colour: red`, Mouser `Illumination Color`. **Orientation**: `right angle`
  (`side actuated`, `horizontal`, JLCPCB `Push Switches - Horizontal Type`), `vertical` (`top actuated`).
- **Ratings**: current and voltage are minimums; `250VAC`, `30 VDC`, `24V DC` state the supply, and then the part's
  rating of that supply counts (`VOLTAGE_AC`, `VOLTAGE_DC`: Mouser `Voltage Rating AC/DC`, TME `3A/125VAC`,
  `0.05A/12VDC`): a 12 VDC rating never satisfies 250 VAC; a part that states a voltage without AC or DC is compared
  by its value. IP code (`IP67`, `IPX7`; `sealed` and `waterproof` are IP67): a minimum in both digits (IP67 satisfies
  IP65, IP54 does not). Life: `100,000 cycles`, `1,000,000 cycles`, `100k cycles`, `20 thousand cycles`, `10000 times`,
  a minimum. Force: `160gf`, `1.6N`, `250 gf`, shown `1.57 N (160 gf)`, within 20 %.
- **Family words**: `switch` and `switches` (priority 3: `MOSFET to switch a 12V LED strip` stays a MOSFET request,
  the first family word winning a tie; `switch with LED` is a switch); `tactile`, `tact`, `pushbutton`, `push-button`,
  `push button`, `toggle`, `rocker`, `microswitch`, `keylock`, `DIP-switch` at priority 4 (`pushbutton switch with
  red LED` is a switch). `switching`, `switch mode`, `switch-mode` and the IC and sensor phrases (`analog switch`,
  `load switch`, `power distribution switch`, `Ethernet switch`, `Hall switch`...) name no switch: `switching
  regulator` stays a regulator, `analog switch SOT-23-6` is no switch request. `DIP` is a switch type in a switch text,
  never the DIP package.

| Attribute | Match | Policy |
|---|---|---|
| switch type | as above; IC, sensor and accessory parts never match | hard (`switch type`); every switch request states it |
| contacts | poles and throws; NO or NC when the request states it | hard (`contacts`) when stated |
| function | positions when both state them, else momentary against latching | hard (`switch function`) when stated |
| termination class | PCB against panel classes; one panel class against another | hard (`termination`) |
| size | width, length (and height) within 0.5 mm | hard (`switch size`) when stated |
| panel cut-out | within 0.1 mm | hard (`hole diameter`) when stated |
| positions | equal | hard (`switch positions`) when stated |
| illuminated | a part that says it is not illuminated conflicts | hard (`illumination`) when the request asks for it |
| illumination colour | equal | soft (a mismatch, never an exclusion) |
| voltage | a minimum; AC or DC when the request states it (`SWITCH_VOLTAGE`) | rating, `allow_below_spec` |
| current, IP code, life | minimums | rating |
| force | within 20 % | relaxable for switches (ladder order 12) |
| orientation | equal (`PART_ORIENTATION`) | soft, never excludes |

`parsed.switch` shows `type`, `contacts`, `function`, `termination`, `size`, `hole_diameter`, `positions`,
`illuminated`, `illumination_colour`, `orientation` and `voltage_supply`; the values are constraints (`voltage`,
`current`, `force`, `life`, `ip_rating`). A part's canonical attributes add `SwitchType`, `Contacts`,
`SwitchFunction`, `Termination`, `SwitchSize`, `HoleDiameter`, `SwitchPositions`, `Illuminated`,
`IlluminationColour`, `Orientation`, `Force`, `Life`, `IpRating`, `VoltageAC` and `VoltageDC`. Without a stated AC or
DC the voltage of a switch part is its largest contact rating (TME's `Voltage` can be a 1.5kV dielectric strength).

Distributor data (verified live 2026-10-07): TME sends `Type of switch`, `Contacts configuration`, `Switching method`
(`ON-ON`, `OFF-(ON)`, `ON-(OFF)`), `Leads` (`for PCB`, `for soldering`, `connectors`, `M3 screws`, `screw terminals`),
`Mounting` (`THT`, `SMT`, `on panel`), `Body dimensions`, `Number of positions`, `Poles number`, `AC contacts rating
@R` and `DC contacts rating @R` (`2A / 250V AC`), `Mechanical durability`, `Operating Force`, `IP rating`,
`Illumination` (`none`, `LED`); its descriptions add `Cutout: Ø12mm`. Mouser's search sends no switch attributes: its
categories (`Tactile Switches`, `Toggle Switches`, `Pushbutton Switches - Industrial`, `DIP Switches/SIP Switches`,
`Coded Rotary Switches`) and descriptions (`Tactile Switches 6X6X4.3mm 160gF`, `Toggle Switches SPDT Off-None-On
Solder Lug`) say it. JLCPCB has the type in its category and the rest unlabelled in the description; many tactile
switches have no description at all, only the package field `SMD-4P,6x6mm` (SMD, a 6x6mm body: `PackageFieldPrefix`,
`PackageFieldWord`). An SMD or THT switch has a PCB termination when nothing else says, a tactile switch is momentary.
`connectors` with a solder word (TME `connectors, for soldering`, Mouser `Solder Lug QC`) is a solder lug.

**Attribute sources** (`domain.PartAttribute`, the `@Source` and `@Unit` annotations; user decision 2026-10-07).
Every attribute KINA reads from a part is a constant of `PartAttribute`, with its sources declared on it. A source
names the lower-case distributor attribute names (`names`), the distributors and families it applies to
(`distributors`, `families` as exact families, `traits`, `exceptTraits`), its `precedence` (lower first) and its
`logic`. `ParametricExtractor.features` reads every numeric attribute in one loop: the applicable sources in
precedence order, and the first that reads a value wins. The default logic (`AttributeLogic.Simple`) looks the names up
and parses the value in the attribute's unit. Every custom rule is a small named class in `domain.extract`
(`ImpedanceAtFrequency`, `LargestVoltage`, `SeriesPower`, `TemperatureRange`, `ElementsCount`...). These classes use
only domain types and `domain.ExtractionContext`, a narrow interface of nine methods (parse a value, build a value,
the single values of a text, a word of a vocabulary, the connector words of a text, a series power, what the
description says, the part's family, another attribute of the part). `search.SearchExtractionContext` implements it,
so `domain` does not depend on `search`.

The numeric attributes are read with the value family: the family the category or description names. The other
attributes are read with the part's family, which the values decide when no family is named (a capacitance makes a
capacitor). The order that matters is declared as precedence: a regulator's output voltage and a Zener's Zener voltage
come before the voltage ratings; the named attributes come before the scan of any attribute named with `voltage` or
`current`; the attributes come before the description; for a transistor or diode the largest unlabelled voltage of the
description replaces the description's voltage; a resistor series' wattage comes last. Some rules need several sources
or the resolved family at once. They stay in `ParametricExtractor` and read the declared names: the technology merge,
the USB details, a crystal's body size and a can capacitor's size as the package, the connector assembly with the
description and category, a capacitor's current (always its ripple current) and the mounting fallbacks (the category's
wording, the package prefix).

`@Unit` declares the symbols of a value token (`Recognizers` reads them from the declarations), the base unit and
prefixes of the display form, and the display rule (`ValueDisplay`: prefixed by default, `Percent`,
`HoursAtTemperature`). An attribute without symbols is parsed in the unit of the attribute that owns them (`DCR` in ohm)
and keeps its own kind. Add a new distributor spelling to the source's `names`, not to the extractor.
`ExtractionTableDocumentationTest` checks this table against the declarations, and `ExtractionGoldenTest` holds the
extraction of 0.6.0 (every evaluation part, and probe parts for every attribute name alone and in pairs).

| Attribute | Unit | Source (precedence order) | Applies to | Names |
|---|---|---|---|---|
| `CAPACITANCE` | `F` from `f` | `Simple` |  | `capacitance`, `capacitance value`, `nominal capacitance`, `load capacitance`, `load capacitance (cl)` |
|  |  | `Described` |  |  |
| `RESISTANCE` | `ohm` from `ohm`, `ohms`, `r` | `Simple` | not `INDUCTIVE` | `resistance`, `resistance value`, `nominal resistance`, `rds on - drain-source resistance`, `drain-source on resistance`, `on-state resistance`, `rds(on)` |
|  |  | `Described` | not `INDUCTIVE` |  |
| `INDUCTANCE` | `H` from `h` | `Simple` |  | `inductance`, `nominal inductance` |
|  |  | `Described` |  |  |
| `IMPEDANCE` | `ohm` | `ImpedanceAtFrequency` | `ferrite` | `impedance` |
|  |  | `Described` |  |  |
| `FREQUENCY` | `Hz` from `hz` | `Simple` |  | `frequency`, `nominal frequency`, `oscillation frequency` |
|  |  | `Described` |  |  |
| `VOLTAGE` | `V` from `v`, `vdc`, `vac`, `volt`, `volts`, `vol`, `vo` | `Simple` | `regulator` | `output voltage`, `voltage - output`, `voltage - output (min/fixed)`, `output voltage (fixed)`, `fixed output voltage` |
|  |  | `Simple` | `zener` | `vz - zener voltage`, `zener voltage`, `voltage - zener (nom) (vz)`, `zener voltage (vz)`, `voltage - zener` |
|  |  | `Simple` | `fan` | `supply voltage`, `rated voltage`, `nominal voltage`, `voltage rating dc`, `voltage rating`, `voltage` |
|  |  | `Simple` |  | `voltage rating dc`, `voltage rating - dc`, `voltage rating`, `voltage rated`, `rated voltage`, `voltage - rated`, `operating voltage`, `dc voltage rating`, `voltage`, `output voltage`, `voltage - output`, `voltage - output (min/fixed)`, `vr - reverse voltage`, `reverse voltage (vr)`, `vds - drain-source breakdown voltage`, `drain source voltage (vdss)`, `drain to source voltage (vdss)`, `vz - zener voltage`, `voltage - zener (nom) (vz)`, `vrwm - reverse standoff voltage`, `reverse stand-off voltage (vrwm)`, `voltage - reverse standoff (typ)` |
|  |  | `KeyContaining` |  | `voltage`; not `forward`, `clamp`, `breakdown`, `input`, `supply`, `isolation`, `threshold`, `gate`, `ripple`, `dropout`, `temperature`, `coefficient`, `offset` |
|  |  | `LargestVoltage` |  |  |
| `CURRENT` | `A` from `a` | `Simple` | `INDUCTIVE` | `rated current`, `current rating`, `operating current`, `maximum dc current`, `max. dc current`, `dc current`, `current - max`, `current rating (amps)`, `irms`, `i rms`, `rated current (irms)`, `current` |
|  |  | `Simple` |  | `current rating`, `rated current`, `current`, `current - output`, `output current`, `id - continuous drain current`, `continuous drain current (id)`, `if - forward current`, `io - average rectified current`, `current - average rectified (io)`, `average rectified current (io)`, `ic - continuous collector current`, `collector current (ic)`, `current rating (amps)` |
|  |  | `KeyContaining` |  | `current`; not `leakage`, `reverse current`, `surge`, `quiescent`, `supply`, `peak`, `bias`, `offset`, `standby`, `pulse`, `trip`, `saturation`, `ripple` |
|  |  | `Described` |  |  |
| `SATURATION_CURRENT` | `A` | `Simple` | `INDUCTIVE` | `saturation current`, `isat`, `current - saturation`, `current - saturation (isat)`, `saturation current (isat)`, `isat (max)`, `saturation current max.` |
|  |  | `Described` |  |  |
| `DCR` | `ohm` | `Simple` | `INDUCTIVE` | `dc resistance`, `dc resistance (dcr)`, `dcr`, `maximum dc resistance`, `max. dc resistance`, `dc resistance max`, `dc resistance (dcr) (max)`, `resistance - dc`, `resistance`, `dc resistance (max)` |
|  |  | `Described` |  |  |
| `POWER` | `W` from `w`, `watt`, `watts` | `Simple` |  | `power rating`, `power`, `power(watts)`, `power (watts)`, `pd - power dissipation`, `power dissipation (pd)`, `power dissipation` |
|  |  | `Described` |  |  |
|  |  | `SeriesPower` |  |  |
| `TEMPERATURE` | `°C` | `MaxTemperature` |  | `maximum operating temperature`, `max. operating temperature`, `operating temperature`, `operating temperature range`, `temperature range` |
|  |  | `Described` |  |  |
| `LIFETIME` | `h` (HoursAtTemperature) | `LifetimeAtTemperature` |  | `service life`, `lifetime`, `life time`, `load life`, `endurance`, `useful life`, `lifetime @ temp.`, `life`, `operating life` |
|  |  | `Described` |  |  |
| `TOLERANCE` | `%` (Percent) | `Simple` |  | `tolerance`, `resistance tolerance`, `capacitance tolerance`, `inductance tolerance` |
|  |  | `Described` |  |  |
| `SPEED` | `rpm` from `rpm` in `fan` (Spaced) | `Simple` | `fan` | `rotational rate/speed`, `rotational speed`, `speed`, `fan speed`, `rated speed`, `speed (rpm)`, `nominal speed` |
|  |  | `Described` | `fan` |  |
| `AIRFLOW` | `m³/h` from `cfm` ×1.69901, `m3h`, `m3min` ×60, `lmin` ×0.06 in `fan` (WithAlternative, `CFM`) | `Simple` | `fan` | `fan efficiency`, `air flow`, `air flow rate`, `max air flow`, `maximum air flow`, `air volume` |
|  |  | `Described` | `fan` |  |
| `STATIC_PRESSURE` | `Pa` from `pa`, `mmh2o` ×9.80665, `mmaq` ×9.80665, `inh2o` ×249.089 in `fan` (WithAlternative, `mmH2O`) | `Simple` | `fan` | `static pressure`, `max static pressure`, `maximum static pressure`, `static air pressure`, `air pressure` |
|  |  | `Described` | `fan` |  |
| `NOISE` | `dBA` from `dba`, `db` in `fan` (Spaced) | `Simple` | `fan` | `noise level`, `noise`, `acoustic noise`, `sound level`, `sound pressure level`, `noise (dba)` |
|  |  | `Described` | `fan` |  |
| `WAVELENGTH` | `nm` from `nm` in `led` | `Simple` | `led` | `dominant wavelength`, `wavelength`, `wavelength - dominant`, `wavelength/color temperature`, `peak wavelength`, `wavelength - peak`, `peak emission wavelength` |
|  |  | `Described` | `led` |  |
| `COLOUR_TEMPERATURE` | `K` from `k` in `led` (Spaced) | `Simple` | `led` | `colour temperature`, `color temperature`, `cct`, `wavelength/color temperature`, `color temperature - cct` |
|  |  | `Described` | `led` |  |
| `FORWARD_VOLTAGE` | `V` | `Simple` | `led` | `vf - forward voltage`, `forward voltage`, `forward voltage (vf)`, `voltage - forward (vf) (typ)`, `vf`, `forward voltage typ.`, `operating voltage` |
|  |  | `Described` | `led` |  |
| `LUMINOUS_INTENSITY` | `cd` from `cd` in `led` | `Simple` | `led` | `luminous intensity`, `luminosity`, `luminous intensity (iv)`, `millicandela rating`, `luminous intensity iv`, `iv` |
|  |  | `Described` | `led` |  |
| `LUMINOUS_FLUX` | `lm` from `lm` in `led` | `Simple` | `led` | `luminous flux`, `luminous flux @ current/temperature`, `flux @ 25°c, current - test`, `luminous flux (typ)` |
|  |  | `Described` | `led` |  |
| `VIEWING_ANGLE` | `°` from `deg` in `led` | `Simple` | `led` | `viewing angle`, `view angle`, `angle of radiation`, `viewing angle (2θ1/2)`, `beam angle` |
|  |  | `Described` | `led` |  |
| `FORCE` | `N` from `n`, `gf` ×0.00980665 in `switch` (WithAlternative, `gf`) | `Simple` | `switch` | `operating force`, `actuating force`, `actuator force`, `actuation force`, `force`, `operating force (gf)` |
|  |  | `Described` | `switch` |  |
| `LIFE` | `cycles` from `cycles`, `cycle`, `times`, `operations` in `switch` (Spaced) | `Simple` | `switch` | `mechanical life`, `mechanical durability`, `electrical life`, `operating life`, `life cycle`, `durability`, `life` |
|  |  | `Described` | `switch` |  |
| `IP_RATING` | `IP` (IpCode) | `IpCode` | `switch` | `ip rating`, `protection class`, `ingress protection`, `ip code`, `ip protection` |
|  |  | `IpCode` | `switch` |  |
| `VOLTAGE_AC` | `V` | `Simple` | `switch` | `voltage rating ac`, `ac voltage rating`, `rated voltage ac`, `max. voltage ac`, `voltage ac` |
|  |  | `SupplyVoltage` | `switch` |  |
| `VOLTAGE_DC` | `V` | `Simple` | `switch` | `voltage rating dc`, `dc voltage rating`, `rated voltage dc`, `max. voltage dc`, `voltage dc` |
|  |  | `SupplyVoltage` | `switch` |  |
| `TEST_FREQUENCY` |  | `Simple` |  | `test frequency`, `impedance test frequency`, `frequency`, `measuring frequency` |
| `RIPPLE_CURRENT` |  | `Simple` |  | `ripplecurrent`, `ripple current`, `rated ripple current`, `ripple current (max)`, `max ripple current`, `current - ripple`, `ripple current @ high frequency`, `ripple current @ low frequency`, `operating current`, `current rating`, `rated current`, `current` |
|  |  | `KeyContaining` |  | `ripple` |
| `DIELECTRIC` |  | `DielectricCode` |  | `dielectric`, `temperature coefficient`, `temperature characteristic`, `temperature characteristics`, `dielectric material`, `tempco` |
|  |  | `Described` |  |  |
| `PACKAGE` |  | `LedPackage` | `led` | `case - mm`, `led diameter`, `package / case`, `case`, `package`, `case / package`, `lamp size`, `size` |
|  |  | `PackageField` |  |  |
|  |  | `PackageCode` |  | `case code - in`, `case - inch`, `case code (inch)`, `package (inch)`, `imperial size`, `case code - inch` |
|  |  | `MetricPackageCode` |  | `case code - mm`, `case - mm`, `case code (mm)`, `metric size`, `package (mm)` |
|  |  | `PackageCode` |  | `package / case`, `package/case`, `package`, `case`, `supplier device package`, `package type`, `case / package`, `case/package`, `housing` |
|  |  | `DescribedWord` | `led` |  |
|  |  | `Described` |  |  |
|  |  | `RawPackageField` |  |  |
|  |  | `PartNumberPackage` | `PASSIVE` |  |
| `MOUNTING` |  | `MountingWord` |  | `mounting`, `mounting style`, `mounting type`, `mounting method`, `termination style`, `montage`, `electrical mounting` |
|  |  | `Described` |  |  |
|  |  | `PackageFieldMounting` |  |  |
|  |  | `PackageFieldPrefix` | `led`, `switch` |  |
| `TECHNOLOGY` |  | `Simple` |  | `type of resistor`, `type of capacitor`, `type of inductor`, `kind of capacitor`, `kind of resistor`, `technology`, `composition`, `construction`, `resistor type`, `capacitor type`, `inductor type` |
| `SEMICONDUCTOR_TYPE` |  | `Simple` |  | `type of transistor`, `type of diode`, `kind of voltage regulator`, `type of voltage regulator`, `transistor polarity`, `polarity`, `channel type`, `output type`, `regulator type`, `transistor type`, `diode type`, `configuration`, `number of channels`, `technology` |
| `CRYSTAL_BODY` |  | `Simple` |  | `body dimensions`, `dimensions`, `size / dimension`, `size`, `case size`, `body size` |
| `OPERATING_TEMPERATURE` |  | `TemperatureRange` |  | `operating temperature`, `operating temperature range`, `temperature range` |
|  |  | `DescriptionTemperatureRange` |  |  |
| `FAN_TYPE` |  | `VocabularyWord` | `fan` | `kind of fan`, `fan type`, `type of fan`, `product type`, `type` |
|  |  | `DescribedWord` | `fan` |  |
| `FAN_SUPPLY` |  | `VocabularyWord` | `fan` | `type of fan`, `supply voltage`, `fan motor`, `kind of fan` |
|  |  | `DescribedWord` | `fan` |  |
| `FRAME_SIZE` |  | `VocabularyWord` | `fan` | `fan dimensions`, `frame size`, `fan size`, `dimensions`, `size`, `body dimensions` |
|  |  | `DescribedWord` | `fan` |  |
| `BEARING` |  | `VocabularyWord` | `fan` | `kind of bearing`, `bearing`, `bearing type`, `type of bearing` |
|  |  | `DescribedWord` | `fan` |  |
| `FAN_FEATURES` |  | `MergedWords` | `fan` | `additional functions`, `signal output`, `leads`, `ip rating`, `features`, `control`, `output signal` |
| `COLOUR` |  | `VocabularyWord` | `led` | `illumination color`, `led colour`, `led color`, `colour of light`, `colour of led`, `emitted colour`, `emitted color`, `color`, `colour` |
|  |  | `DescribedWord` | `led` |  |
| `LENS` |  | `VocabularyWord` | `led` | `led lens`, `lens`, `lens color/style`, `lens colour`, `lens color`, `lens type`, `lens style`, `lens transparency` |
|  |  | `DescribedWord` | `led` |  |
| `LED_TYPE` |  | `MergedWords` | `led` | `led version`, `kind of controller`, `type of optoelectronic module`, `product`, `product type`, `type of led`, `kind of led`, `led type`, `type` |
| `LED_ORIENTATION` |  | `VocabularyWord` | `led` | `orientation`, `mounting angle`, `emitting direction`, `view` |
|  |  | `DescribedWord` | `led` |  |
| `SWITCH_TYPE` |  | `VocabularyWord` |  | `type of switch`, `switch type`, `kind of switch`, `product`, `product type`, `type` |
|  |  | `DescribedWord` |  |  |
| `CONTACTS` |  | `VocabularyWord` | `switch` | `contacts configuration`, `contact form`, `contact configuration`, `type of contacts`, `switch configuration`, `configuration`, `circuit`, `contact arrangement` |
|  |  | `DescribedWord` | `switch` |  |
| `SWITCH_FUNCTION` |  | `VocabularyWord` | `switch` | `switching method`, `switch function`, `function`, `switch type`, `operation`, `actuator type`, `action`, `switching function` |
|  |  | `DescribedWord` | `switch` |  |
| `TERMINATION` |  | `MergedWords` | `switch` | `termination style`, `termination`, `terminals`, `leads`, `switch leads`, `electrical mounting`, `mounting style`, `mounting`, `connection`, `type of terminals` |
| `SWITCH_SIZE` |  | `VocabularyWord` | `switch` | `dimensions`, `body dimensions`, `size / dimension`, `size`, `switch dimensions`, `body size` |
|  |  | `PackageFieldWord` | `switch` |  |
|  |  | `DescribedWord` | `switch` |  |
| `HOLE_DIAMETER` |  | `VocabularyWord` | `switch` | `mounting hole diameter`, `mounting hole diam.`, `mounting hole dia.`, `hole diameter`, `panel cutout`, `panel cut-out`, `cut-out` |
|  |  | `DescribedWord` | `switch` |  |
| `SWITCH_POSITIONS` |  | `FirstInteger` | `switch` | `number of positions`, `positions` |
|  |  | `DescribedWord` | `switch` |  |
| `DIP_SWITCHES` |  | `FirstInteger` | `switch` | `poles number`, `number of switches`, `number of sections` |
| `ILLUMINATED` |  | `VocabularyWord` | `switch` | `illuminated`, `illumination`, `illumination type`, `lighting`, `backlight`, `backlighting` |
|  |  | `DescribedWord` | `switch` |  |
| `ILLUMINATION_COLOUR` |  | `VocabularyWord` | `switch` | `illumination color`, `illumination colour`, `led colour`, `led color`, `backlight colour`, `colour of backlight` |
|  |  | `DescribedWord` | `switch` |  |
| `SWITCH_ORIENTATION` |  | `VocabularyWord` | `switch` | `orientation`, `actuator orientation`, `mounting angle`, `actuation direction` |
|  |  | `DescribedWord` | `switch` |  |
| `ELEMENTS` |  | `ElementsCount` | `ARRAYS` | `elements`, `number of elements`, `number of resistors`, `number of capacitors`, `number of lines`, `number of channels`, `number of bits` |
| `ESR` |  | `OhmsAtFrequency` |  | `esr`, `esr (equivalent series resistance)`, `equivalent series resistance`, `esr max`, `esr (max)`, `max esr`, `esr max.` |
|  |  | `OhmsAtKeyPrefix` |  | `esr ` |
| `CAPACITOR_IMPEDANCE` |  | `OhmsAtFrequency` |  | `impedance`, `impedance max`, `max. impedance`, `impedance (max)`, `max impedance` |
|  |  | `OhmsAtKeyPrefix` |  | `impedance `; not `tolerance` |
| `DIMENSIONS` |  | `Dimensions` | `PASSIVE` | `dimensions`, `body dimensions`, `size / dimension`, `size`, `case size`, `body size`, `dimension` |
|  |  | `CanDimensions` | `PASSIVE` |  |
|  |  | `PackageFieldDimensions` | `PASSIVE` |  |
|  |  | `DescriptionDimensions` | `PASSIVE` |  |
| `DIAMETER` |  | `Millimetres` |  | `diameter`, `body diameter`, `case diameter` |
| `HEIGHT` |  | `Millimetres` |  | `height`, `body height`, `height - seated (max)`, `case height`, `length` |
| `CONNECTOR_TYPE` |  | `ConnectorTypeWord` |  | `type of connector`, `connector type`, `connector`, `product`, `product type`, `type` |
| `GENDER` |  | `StatedGender` |  |  |
|  |  | `GenderWord` |  | `kind of connector`, `gender`, `contact gender`, `connector gender` |
| `POSITIONS` |  | `FirstInteger` |  | `number of pins`, `number of positions`, `positions`, `no. of positions`, `number of contacts`, `number of ways`, `number of circuits`, `pins` |
|  |  | `LayoutPositions` |  |  |
| `ROWS` |  | `FirstInteger` |  | `number of rows`, `rows`, `no. of rows` |
|  |  | `LayoutRows` |  |  |
| `PINOUT_LAYOUT` |  | `Simple` |  | `connector pinout layout`, `pinout layout`, `layout` |
| `PITCH` |  | `PitchValue` |  | `contacts pitch`, `pitch`, `contact pitch`, `pitch - mating`, `raster` |
| `ORIENTATION` |  | `ConnectorOrientation` |  | `spatial orientation`, `mounting angle`, `orientation`, `angle`, `termination orientation` |
| `SERIES` |  | `ShortSeries` |  | `manufacturer series`, `series` |
| `USB_DETAILS` |  | `Simple` |  | `type of connector`, `version`, `usb version`, `usb standard`, `data transfer rate`, `data rate`, `connector variant`, `connectors application`, `ip rating`, `ingress protection`, `electrical mounting`, `mounting style` |
| `USB_RATE` |  | `Simple` |  | `data transfer rate`, `data rate` |

**Thermal fields** (distributor text only, never datasheets): `MaxTemperature` is the largest number of an operating
temperature attribute (Mouser `Maximum Operating Temperature`, TME `Max. operating temperature`, then TME `Operating
temperature`), else the upper end of a range or a single temperature in the description (LCSC `-55℃~+155℃`, Mouser
`+155C`). `OperatingTemperature` is the range with both ends, normalised to `<min>...<max>°C`: TME `Operating
temperature` (`-55...155°C`), else a range the description prints (LCSC `-55℃~+175℃` -> `-55...175°C`). Mouser's
search API returns no parametric attributes, so Mouser parts carry only what the description says.

**Power resistors** (DESIGN decision 2026-10-07). A power the description or the attributes state always wins. Only
when neither states one, the series of a resistor's part number names it (`ResistorSeries`): Arcol `HS`, `HSA`, `HSC`
(`HS25` 25 W, `HSC100` 100 W; the number must be a series wattage, so `HS254R7J` is 25 W), TE `THS` (`THS25`), Vishay /
Dale `RH` (`RH-50`, `RH0254R700`), Ohmite `TEH70` / `TEH100`, Bourns `PWR220T-20` (20 W) / `PWR263S-35`, Caddock
`MP915`, `MP925`, `MP930`, `MP9100`, and `LPS0300` / `LPS0800` (300 W / 800 W). Ohmite `TGH` names no wattage.

**Descriptive details of passives** (`PassiveDetails` and the `PartAttribute` sources, canonical keys that are reported but not scored, except
`Elements`): `Elements` (arrays and networks, section "Arrays" below); for capacitors `RippleCurrent` (a capacitor's
current is always its ripple current and never `Current`: TME lists it as `Operating current`, 0.24 A on Panasonic
`EEEFK1C101P`, which the second audit's compact view mislabelled `Current: 240mA`; Mouser `Ripple Current`), `ESR` and
`Impedance` in ohm with the test frequency when stated (attributes `ESR`, `Impedance`, `ESR at 100kHz`; the LCSC
description `15mΩ@100kHz` is the ESR of a polymer capacitor or when the text says ESR, else the impedance; TME gives
`Impedance 0.36Ω` without a frequency, so none is added); `Dimensions` from a dimensions attribute (`Body dimensions`
`Ø6.3x5.8mm`), the diameter and height attributes, the package field (LCSC `SMD,D6.3xL5.8mm`) or the description, in
the form `D6.3 x 5.8mm` for a can (diameter x height) and `8.8 x 8.4 x 3.8mm` otherwise; the `Package` of a can
capacitor whose package is not a chip code is its size (`D6.3 x 5.8mm`) and the vendor case code (Panasonic `D`) moves
to `Case`; `Qualification` (`AEC-Q200`, `AEC-Q101`... from any attribute such as TME `Conform to the norm`, or the
description); `Features` for passives (comma-separated, from the description and attributes: `low ESR`, `low
impedance`, `high ripple current`, `long life`, `low DCR`, `high current`, `shielded`, `semi-shielded`,
`unshielded`, `anti-sulfur`, `soft termination`, `low profile`; USB connectors keep their own `Features`).
`get_part` returns the full attribute set by default (`detail=full`: these canonical keys plus every raw distributor
attribute, `photo_url` and `extra`); searches stay compact.

**Package from the part number** (`domain.extract.PartNumberPackage`, the last source of `PACKAGE`). A resistor, capacitor, inductor or ferrite part whose package field, attributes and
description name no package (Mouser keyword results often carry none: `Thin Film Resistors - SMD 5.36Kohms .1% 25ppm`)
gets `Package` from its MPN when the MPN starts with a known series followed by an imperial chip code
(`0201 0402 0603 0805 1206 1210 1812 2010 2512`): Vishay `CRCW`, `TNPW`, `TNPU`, `RCP`, `RCS`, `RCG`, `RCWE`, `MCT`,
`MCS`, `MCU`, `MCA`, `PAT`, `PLT`, `PLTT`, `PTN`, `WSL`, `VJ`; Yageo `RC`, `RT`, `AC`, `AT`, `AA`, `AF`, `AR`, `PE`,
`PT`, `SR`, `RE`, `RL`, `RV`, `CC`, `CQ`; Stackpole `RNCF`, `RMCF`, `RMCS`, `RMCP`, `RMEF`, `RGC`, `RNCS`, `CSR`; TE
`CPF`, `CRG`, `CRGH`, `CRGV`, `CRGCQ`; KEMET `C` (`C0805C106K...`, only when the manufacturer is KEMET). TE `RN73`
size letters after the TCR letter: `1E` 0402, `1J` 0603, `2A` 0805, `2B` 1206, `2E` 1210, `2H` 2010, `3A` 2512 (TE
datasheet 1773270, "How To Order"). Guard rails: every listed prefix agreed with the JLCPCB `Package` column on all of
its chip rows (over 450 000 rows, 2026-10-05), while a generic "letters + code" rule was wrong on 1.4 % of rows;
manufacturers that put **metric** codes after a letter prefix are excluded (Samsung `RC0402...` = 01005, Susumu
`RT0603...` = 0201, TDK `C0603...`/`MLG0603...`, Taiyo Yuden, Sunlord, Murata); Panasonic `ERJ6`/`ERA-6`, Samsung `CL21`
and AVX `08055C...` are not read. A package the distributor states is never overridden, even when it is not recognised
(`-` counts as not stated).

Connector parts additionally get `Family=connector`, `ConnectorType`, `Series`, `Gender`, `Positions`, `Rows`, `Pitch`
(`2.54mm`) and `Orientation` (`right angle`/`vertical`). A part is a connector when its category names one
(`Connectors / Female Headers`, TME `Pin headers`, Mouser `Headers & Wire Housings`, `IC / Transistor Socket`), when it
has connector attributes, or when its description names a specific connector type; never when it has an IC package
(except IC sockets). Precedence: attributes (TME `Type of connector`, `Connector`, `Kind of connector` (gender),
`Number of pins`, `Connector pinout layout` (`1x6`), `Contacts pitch`, `Spatial orientation`, `Electrical mounting`,
`Manufacturer series`, verified on the live API; Mouser `Number of Positions`, `Number of Rows`, `Pitch`, `Gender`,
`Contact Gender`, `Mounting Angle`, `Orientation`), then the description with the package field (LCSC
`1x6P 2.54mm ... Right Angle 弯插,P=2.54mm`, package `Push-Pull,P=2.54mm`; TME `pin strips; socket; female; PIN: 6;
THT; angled 90°`; Mouser `6P RT ANGL PCB RECEP`, `10 POS 2.54MM RA Female Receptacle`), then the last category segment
(`Female Headers` gives `Gender=female`, `ConnectorType=female header`). An explicit gender in the description beats the
category (TME files female sockets under "Pin headers"; Samtec "socket; male" is male). Mounting falls back to the
JLCPCB words `插件`/`Plugin` (THT) and `卧贴` (SMD).

USB connector parts additionally get `UsbType`, `UsbStandard` (canonical name), `UsbSpeedGbps` (`0.48`, `5`, `10`,
`20`, `40`), `PinConfiguration`, `ShieldPinsCounted` (only when non-zero), `MountingStyle` (`mid-mount`, `hybrid`,
`top-mount`, else `SMD`/`THT`), `Waterproof` (the IP rating, or `yes`) and `Features` (comma-separated); `Positions`
stays the count the distributor reports (a 17P part: `Positions=17`, `PinConfiguration=16`, `ShieldPinsCounted=1`).
Precedence: TME parameters (`Type of connector`, `Connector`, `Number of pins`, `Version`, `Data transfer rate` (wins
over `Version`: TME lists `CX90B1-24P/C` as `USB 4.0` with `20Gbps` and `Gen.2x2`), `Connector variant`,
`Connectors application`, `IP rating`, `Electrical mounting`), then the description, then the category; LCSC and Mouser
have only the description (Mouser's keyword search returns no USB `ProductAttributes`, only `Packaging` and
`Standard Pack Qty`). The sealing of JLCPCB parts is often only in the part number (`USBC-0032IPX8-00`): an IP rating
in the MPN adds `waterproof`. Physical consistency rules (distributor labels are kept otherwise): a Type-C part with
12, 14 or 16 contacts is `USB 2.0` (no SuperSpeed pairs; JLCPCB labels 841 Type-C rows "USB 3.1", many of them 16P or
6P, after the Type-C specification generation), one with 2-6 contacts is `power only` with no data standard; an
unlabelled Micro-B 5P / Mini-B 5P / Type-A or B 4P is `USB 2.0`, Micro-B 10P / Type-A or B 9P `USB 3.2 Gen 1`; a
Type-C 24P part without a stated standard keeps none (no pin-based guess: USB 2.0-only 24P parts exist). Connector
parts no longer carry a capacitance/inductance/resistance read from the description (Mouser `Gold plated 3u`, `6.5H`
height). Not connectors: categories naming cables, adapters, power supplies, hubs (`USB cables and adapters`,
`Plug-in Power Supplies`, `Sensor Cables / Actuator Cables`) unless they say "connector", and TME descriptions that start
with the product kind (`Adapter;`, `Cable;`, `Hub USB;`, `Power supply`).

`DeterministicRanker.score(ParsedQuery, Part) -> double in [0,1]` (weights and rules declared on `ConstraintKind`
with `@Match`, see "Declarative constraint model" below; the constant is named in brackets):

| Signal | Weight | Rule |
|---|---|---|
| primary value (C/R/L; ferrite impedance; `VALUE`) | 0.30 | exact match within 1% -> full (an impedance also at the same test frequency when both state one); different -> -0.30 penalty; unknown -> 0 |
| package (`PACKAGE`) | 0.20 | `Recognizers.samePackage` (imperial codes; `SOT-23-3L` == `SOT-23` == `TO-236AB`; can sizes within 0.2 mm); mismatch -> -0.20; a package that cannot be read is unverified |
| polarity (`POLARITY`) | 0.10 | the request's polarity: same -> +0.10, different -> -0.10 (excluded anyway), unknown -> unverified |
| load capacitance (`LOAD_CAPACITANCE`) | 0.10 | a crystal request with a capacitance: same within 1 % -> +0.10, different -> -0.10 (excluded), unknown -> unverified |
| dielectric (`DIELECTRIC`) | 0.15 | exact; `C0G` == `NP0`; mismatch -> -0.15 |
| technology (`TECHNOLOGY`) | 0.15 | the query names a technology: same -> +0.15; a different known technology -> -0.15; unknown -> 0. Compatible (+): a `film` request and a polypropylene/polyester/PPS part, a `tantalum` or `polymer` request and a tantalum polymer part, a `current sense` request and a metal strip/metal foil part. Neutral (0): a polypropylene request and a part that only says `film`, a tantalum polymer request and a `tantalum` part, a `current sense` request and any other construction |
| ratings, group `rating`: voltage, current (an inductor's rated current), saturation current, power, temperature, lifetime; DCR | 0.10 | shared between the stated ratings. Minimums: part >= requested -> full; lower -> -0.10; a higher rating keeps full credit in the match grade but loses up to `DeterministicRanker.W_RATING_EXCESS` (0.05) of score, `0.05 * min(1, log2(part / requested) / 2)`, so 25 V > 35 V > 50 V > 100 V for a 25 V request. A voltage far above the request also pays the **overshoot** penalty (below). DCR is a maximum (part <= requested). Regulator and Zener voltages and fuse currents must match within 2 %. Saturation current is compared with the part's saturation current only: a part that does not state it scores 0 |
| mounting (non-connector requests, `MOUNTING`) | 0.05 | SMD/THT same +0.05, different -0.05 |
| form factor named by the request's words (`FORM_FACTOR`) | 0.10 | `FormFactor.compatible`: +0.10, another known class -0.10 (excluded anyway), unknown -> unverified (`form factor`). A class implied only by the package is not scored again |
| low DCR preference (`LOW_DCR`) | up to 0.04 | `0.04 / (1 + DCR / 10 mΩ)`, score only: lower DCR ranks higher among otherwise equal parts |
| on-resistance preference (`LOW_RDS_ON`, MOSFET and transistor requests) | up to 0.04 | `0.04 / (1 + R_DS(on) / 10 mΩ)`, score only, always on for these families: a lower on-resistance ranks higher among the parts that meet the request; a part that states none earns nothing |
| voltage overshoot (`@Overshoot` on `VOLTAGE_RATING`) | -0.25 per octave, at most -0.50 | a voltage rating above 2x the request (above 3x for capacitors) loses `0.25 * min(2, log2(part / (ratio * requested)))`, score only; see "Rating overshoot" |
| tolerance (`TOLERANCE`) | 0.10 | part tolerance <= requested -> full; looser -> -0.10 |
| family (`TYPE`): the same or a more specific family, or a family word in the part text | 0.05 | a different known family -0.05; the generic family (a `diode` part for a `schottky` request) 0 |
| lexical: share of free-text tokens found in mpn/description/attributes | 0.10 | score only, never part of the match grade |
| tie-break bonuses | up to 0.05 | log10(stock) scaled, has price, JLCPCB "Basic"/"Preferred" library |

Clamp to [0,1].

**Match grade** (`DeterministicRanker.assess`, the `match` field of every search result part): the signals the part
earned (tie-break excluded) divided by what a part matching every stated **and verified** parameter earns: the weights
of the stated typed signals (primary value, package, polarity, load capacitance, dielectric, technology, each rating
with an equal share of 0.10, mounting, form factor, tolerance, family; for connector and USB requests the stated
connector attributes), clamped to [0,1]
and rounded to 2 decimals in responses. It is computed before the blend, is absolute (not rank-normalised) and does
not influence the order. For `Thin film resistor, 5.36k 0805 0.1%` the Mouser parts `TNPW08055K36BEEA` and
`RN73C2A5K36BTDF` grade 1.0 (tolerance `.1%`, package from the MPN, technology from the category).

**Unverified constraints** (`Assessment.unverified`, the `unverified` of every search result part): a stated
constraint the part does not state at all (primary value, package (or a package KINA cannot read), polarity, a
crystal's load capacitance, dielectric, technology, each rating, mounting, tolerance, the element count of an array; for connectors positions, gender, orientation, pitch, connector type and
mounting; for USB requests type, pin configuration, standard, gender, mounting and orientation) is listed by name
(`current`, `saturation current`, `package`...) and left out of **both** sides of the grade, so `match` reflects only
verified constraints, except a **hard** constraint of the request's family (since 0.16): an unverified hard constraint
counts in what the part could earn and earns nothing, so `match` is the confirmed share and never 1.0 while a stated
hard constraint is unverified (`Assessment.hardUnverified`, the partial match class of section 3.3; the policy is the
configured one, `DeterministicRanker.assess(query, part, policy)`). `match` 1.0 with a non-empty `unverified` list
(an unverified rating or relaxable constraint) is therefore still **not** a confirmed fit (the third
audit saw TME `JRPI0804M-2R2M`, which states no current, score 0.67 for an 8 A request because the unknown rating
counted as a match). Such a part ranks below every complete part (tier, section 3.3) and is not counted in
`exact_matches`. A part that states none of the stated constraints has `match` null when none of them is hard, else
0 (the none class). Family words stay in the grade
(an unknown family earns nothing). Free-text keywords never do (since 2026-10-07): they rank (the lexical signal of
the score) but neither lower `match` nor block an exact match. Before, every chassis query (`heatsink`, `housed`,
`chassis`, `mount` missing from the part text) reported `exact_matches` 0 on every distributor although parts met 25 W
and 100 ohm with nothing unverified.

**Mismatches** (`DeterministicRanker.mismatches`, the `mismatches` of every search result part): the stated
parameters the part is known not to satisfy, in plain words (a part with a hard conflict is excluded, so returned
parts show relaxable misses, and ratings with `allow_below_spec`): `capacitance: 10uF instead of 22uF`, `package: 1210
instead of 1206` (an inductor, crystal or oscillator), `polarity: P-channel instead of N-channel`, `load capacitance:
8pF instead of 18pF`, `dielectric: X5R instead of X7R`, `technology: tantalum polymer instead of aluminium polymer`,
`voltage: 16V below 25V`, `dcr: 40mohm above 20mohm`, `tolerance: 10% instead of 1%`, `mounting: THT instead of SMD`,
`family: ...`, `elements: single instead of array` / `elements: array instead of single`, `form factor: chip instead of
chassis`, `feature: PWM missing` (a requested feature declared `absence = PENALIZE` that the part does not state),
and for non-USB connectors positions, gender, pitch and orientation. An attribute the part does not state is not a mismatch (it is unverified).
The distributor entry's `exact_matches` counts the returned parts with `match` 1.0, nothing unverified and not below
spec (null when the query was not understood): every typed constraint of the request (family, value, tolerance,
ratings, package, mounting, technology, dielectric, polarity, subtype, elements, form factor) met and verified.

**Rating overshoot** (`domain.Overshoot`, declared on `ConstraintKind.VOLTAGE_RATING`; user decision 2026-10-07). A
part whose voltage rating is far above the request meets it (ratings are minimums, `match` stays 1.0, the part is
never excluded) but ranks below parts closer to the request: above `ratio` times the requested voltage it loses
`perOctave` (0.25) of score per octave beyond the ratio, up to `maxOctaves` (2) octaves, so at most 0.5. The ratio is
declared per policy family on the kind: `@Overshoot(ratio = 2.0)` for every family and `@Overshoot(ratio = 3.0,
families = CAPACITOR)` (MLCC derating makes 2x to 3x normal practice). The penalty is taken from the deterministic score
(after its clamp) and again from the final score, like the quantity penalties (section 3.3), so the model cannot undo
it: for `GaN FET 100V` the 600 V `IGI60L1111B1MXUMA1` (-0.40) ranks below every 100 V to 200 V part (before, only the
closeness preference, at most 0.05, separated it from the 100 V parts, so the model could lift it above them; the
parts that state no voltage still rank after it, by tier). `Assessment.overshoot` carries it. The small
closeness preference of the ratings (`W_RATING_EXCESS`) stays for every rating.

**Below spec** (`Assessment.belowSpec`, `belowSpecDistance`): every stated rating is a hard limit. A part whose
**known** voltage, current (an inductor's rated current), saturation current, power, maximum temperature or lifetime is
below the request, or whose DCR is above a stated maximum, is below spec. For a fan the current and the noise are
maximums (a fan drawing more or louder than requested is below spec) and the airflow and static pressure minimums. By default it is excluded before ranking and
counted in `excluded_below_spec` (the third audit saw 22uF X7R 1206 parts at 6.3 to 16 V returned for a 25 V request,
and 10 mA to 3 A beads for a 6 A request). With `allow_below_spec` (MCP and REST parameter, default false) it is
returned with `below_spec: true` and its `mismatches`, in the last tier, ordered by its distance from the target:
the sum of `|ln(part / requested)|` over the failed ratings (16 V before 10 V before 6.3 V for 25 V), never by the
blended score. Regulator and Zener voltages must match (a different value is a hard conflict, never below spec), and
so must fuse currents (a mismatch, not excluded: the decision of 2026-10-07 does not name fuses). An impedance is the primary value of a ferrite bead (matched within 1 %), not a minimum: KINA has no syntax for an
impedance minimum, so it is never treated as below spec. A rating the part does not state is unverified, not below spec.

**Declarative constraint model** (`domain.ConstraintKind`). Every attribute a request can state and a
part can match is one constant of the `ConstraintKind` enum. The relaxation policy and the matching rule are declared
on the constant with two annotations, and the policy, the ladder, the check, the score, the grade and the reporting read
them. Change a rule on the constant, not in the ranker.

- `@Relax(strategy, order, cost, families)` (repeatable) declares how a kind may be loosened. `RelaxStrategy`:
  `NEVER` (hard: a known contradicting value excludes the part), `LADDER` (the relaxation ladder may loosen it, in
  `order`; a miss is a mismatch and is reported in `constraints_relaxed`), `SOFT` (ranked and graded, never excludes,
  no ladder step), `BELOW_SPEC` (a rating: never relaxed downward, only `allow_below_spec` returns parts below it, a
  minimum above the request is preferred less the further it is) and `PREFERENCE` (score only, never in the grade, for
  example `low dcr`). `cost` is the score cost of a relaxed miss (-1, the default everywhere, uses the `@Match`
  weight). Each kind has one general declaration without `families`: the strategy when a family does not make the
  kind hard. Family-specific declarations name the `PolicyFamily` constants (`allFamilies = true` for every family).
  Resolution: the family's own declaration, then the `allFamilies` one, then the general one; `kina.search.hard-constraints.<family>` then replaces a
  family's declared table (listed kinds `NEVER`, the others their general strategy). A family may also declare
  `LADDER` for a kind that is soft elsewhere (`ConstraintKind.relaxedStrategy`: the speed and bearing of a fan); the
  ladder holds every kind with a `LADDER` declaration, at most one per kind.
- `@Overshoot(ratio, perOctave, maxOctaves, families)` (repeatable, on an `AT_LEAST` rating) declares a score penalty
  for a rating far above the request ("Rating overshoot" above); resolved like `@Relax`: the family's own declaration,
  then the general one.
- `@Match(mode, tolerance, weight, group, inGrade, scope, order, report, absence)` declares the comparison.
  `MatchMode`: `EQUAL`, `EQUAL_IGNORE_CASE`, `AT_LEAST` and `AT_MOST` (relative `tolerance`), `WITHIN` (relative
  `tolerance`), `FEATURE` (a feature the request names: a part that has it earns the weight; what a part without it
  means is the kind's `absence`, below),
  `COMPATIBLE` (a graded comparison such as the technology) and `CUSTOM` (the constant's own comparator: the type and
  family, the package, form factor, elements, connector and USB rules). A match earns `weight`, a miss loses it, an
  attribute the part does not state is unverified. The ratings form the group `rating`: its weight (0.10) is shared
  equally at run time between the ratings the request states. `inGrade = false` marks a score-only signal. `scope`
  limits a signal to part, connector or USB requests. `order` is the order of the score and of the `unverified` list,
  `report` the order of the `mismatches`; the enum order is the check order (the first conflict names the part's entry
  in `excluded_by_constraints_detail`). `absence` (`domain.Absence`, `FEATURE` kinds only) says what a requested
  feature the part does not state means: `OK` (the default) costs nothing and is no mismatch (the USB features
  `WATERPROOF`, `BOARD_LOCK`, `POWER_ONLY`: the part earns nothing, as before); `PENALIZE` is a mismatch
  (`feature: <name> missing`) that loses the weight in the score and counts in the match grade (the feature is part of
  what the part could have earned). Declared `PENALIZE`: a fan's `PWM` and `tacho` (`FAN_PWM`, `FAN_TACHO`). Neither
  value excludes a part: a `FEATURE` kind is never hard (checked at startup), and the rule lives in the generic
  `FEATURE` handling of `ConstraintKind` only.
- Each constant declares how the wanted value is read from `ParsedQuery` and the actual value from `PartFeatures` (a
  domain interface that `ParametricExtractor.Features` implements), and its comparator when the mode is `CUSTOM` or
  `COMPATIBLE`. The comparators use the component vocabularies of the search package through `MatchContext` (package
  equivalence, technology compatibility, form factor classes, USB standards, connector types), so `domain` does not
  depend on `search`.
- Kinds that share a label are one attribute matched differently by request: `EXACT_VOLTAGE` (the Zener, fixed
  regulator and fan voltage, exact within 2 %, hard for diodes, regulators, fans and the default family) and
  `VOLTAGE_RATING` (a minimum everywhere else); `CURRENT`, `EXACT_CURRENT` (a fuse) and `MAX_CURRENT` (a fan, a
  maximum). A numeric kind declared for some families is that measure's rule for them and the general kind leaves
  them alone; `isExactRating` is true only for an exact one (it stays in a phrase), `isMinimumRating` only where the
  measure is a minimum (LCSC `>=` terms); `MAX_DCR` (the maximum DCR rating), `DCR` (the
  relaxable DCR preference name) and `LOW_DCR` (the "low DCR" score preference); the connector and USB variants of
  gender, orientation and mounting. The policy names are the labels of the kinds that are `NEVER` for some family or
  `LADDER`.
- `describes(query)` gives the words a hint describes the request with for a kind (a fan's `DC axial` and
  `40x40x10mm`); null for the kinds the description names otherwise.

**Component families** (`domain.ComponentFamily`). Every family the parser can name is one constant with its label (the
`family` of a request and the `Family` attribute), its parent (`schottky`, `zener`, `tvs` and `led` specialise `diode`,
`mosfet` specialises `transistor`; `led` has a policy row of its own), its policy family and its traits: `PASSIVE` (resistors, capacitors, inductors,
ferrite beads: chip package codes, form factor classes, dimensions, qualification, features), `ARRAYS` (resistors,
capacitors, ferrite beads), `INDUCTIVE` (inductors, ferrite beads), `FREQUENCY_VALUED` (crystals, oscillators),
`LARGEST_VOLTAGE` and `POLARISED` (transistors and MOSFETs: polarity and on-resistance). `heater` (fan heaters and
heating elements, policy family `default`) has no attributes: it only keeps those parts apart from fans. The words that
name a family stay in `Recognizers` (the heater words are declared in `FanVocabulary.HEATER_WORDS` and registered
there); `ComponentFamilyTest` checks that they name exactly the declared families.

**Hard constraints** (declared on `ConstraintKind` with `@Relax`, read by `search.ConstraintPolicy`; user decision
2026-10-07; they replace the former strict constraints). A hard constraint is never relaxed: when the request states it and the part's **known** value
contradicts it, the part is excluded before ranking and counted in `excluded_by_constraints` and, under the first
constraint it contradicts, in `excluded_by_constraints_detail` (`ConstraintPolicy.check`). A part that does not state
the attribute stays, unverified and ranked below complete matches (section 3.3); a package string KINA cannot read
(`Recognizers.isRecognisedPackage` false, e.g. LCSC `SMD,8.5x8mm`) never contradicts. A relaxable constraint is never a
reason to exclude: the ladder may loosen it (section 3.2), the part lists the miss in `mismatches` and the response the
constraint in `constraints_relaxed`. The decided table (`ConstraintPolicy.DEFAULT_HARD`) is rendered from the
declarations below; `ConstraintTableDocumentationTest` renders it again and fails when this copy differs. The policy
family of a request (`PolicyFamily.of`) is its family, `diode` for Schottky, Zener and TVS, `transistor` for
MOSFETs, `usb` for USB connectors and `default` for any other or unknown family; each `domain.ComponentFamily` declares
its policy family. Hard kinds are listed in check order,
relaxable ones in ladder order. Every other policy kind is soft for the family: it is ranked and graded, a miss is a
mismatch, it never excludes a part and the ladder has no step for it (for example the value of a diode). The notes on
each kind (resistance, capacitance, "a higher USB standard is accepted"...) are in the checks below.

| Family | Hard (never relaxed) | Relaxable (ladder order) |
|---|---|---|
| `resistor` | `type`, `value`, `package`, `mounting`, `technology`, `form factor`, `elements` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `capacitor` | `type`, `value`, `package`, `mounting`, `technology`, `form factor`, `elements` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `inductor` | `type`, `value`, `mounting`, `technology`, `form factor` | `dielectric`, `package`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `ferrite` | `type`, `value`, `package`, `mounting`, `elements` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `crystal` | `type`, `value`, `load capacitance`, `mounting` | `dielectric`, `package`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `oscillator` | `type`, `value`, `mounting` | `dielectric`, `package`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `diode` | `type`, `voltage`, `package`, `mounting` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `led` | `type`, `package`, `mounting`, `led type`, `colour`, `wavelength` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr`, `lens`, `viewing angle`, `colour temperature` |
| `transistor` | `type`, `polarity`, `package`, `mounting`, `technology` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `regulator` | `type`, `voltage`, `package`, `mounting` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `connector` | `type`, `package`, `mounting`, `connector type`, `positions`, `pitch`, `gender` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `usb` | `type`, `mounting`, `usb type`, `pin configuration`, `usb standard`, `gender` | `dielectric`, `package`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |
| `fan` | `type`, `voltage`, `mounting`, `fan type`, `frame size` | `dielectric`, `package`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr`, `speed`, `bearing` |
| `switch` | `type`, `package`, `mounting`, `switch type`, `contacts`, `switch function`, `termination`, `switch size`, `hole diameter`, `switch positions`, `illumination` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr`, `force` |
| `default` | `type`, `polarity`, `value`, `voltage`, `package`, `mounting`, `technology`, `form factor`, `elements` | `dielectric`, `tolerance`, `orientation`, `tcr`, `esr`, `dcr` |

Ratings (minimum voltage, current, saturation current, power, temperature, lifetime; maximum DCR) are not in the
table: they are always hard downward ("Below spec" below) and only `allow_below_spec` returns parts below them.

The checks, in this order (the first conflict names the part's entry in the detail):

- **type**: two known families that are not the same and not a specialisation of one another
  (`Recognizers.compatibleFamilies`: `schottky` fits a `diode` request and the reverse; `crystal` and `oscillator` do
  not fit each other; a resistor never fits a capacitor request), a `standard` diode against a Schottky, Zener, TVS or
  LED (either way), a `fixed` against an `adjustable` regulator. Wording mined on 2026-10-07 (`ComponentTypes`):
  JLCPCB categories `Crystals` and `Crystal Oscillators` (a JLCPCB crystal's description often says "Crystal
  Oscillator": the category decides), `Temperature Compensated Crystal Oscillators (TCXO)`, `Switching Diodes`,
  `Diodes - General Purpose`, `Diodes - Fast Recovery Rectifiers`, descriptions `1 N-channel`, `NPN`, `Fixed`,
  `Adjustable`; TME `Crystal; 16MHz`, `Generator: quartz` (category `Resonators and Generators` names both kinds,
  so the description decides), `Transistor: N-MOSFET`, `SMD P channel transistors`, `Diode: Schottky rectifying`,
  `Diode: rectifying`, `Kind of voltage regulator: fixed, LDO, linear`; Mouser `Crystals`, `MEMS Oscillators`,
  `Standard Clock Oscillators`, `MOSFETs N-Channel`, `N-CH`, `Schottky Diodes & Rectifiers`, `Rectifiers`. The part
  side reads the type attributes (`Type of transistor`, `Type of diode`, `Kind of voltage regulator`...), the category
  and the description, never the MPN.
- **polarity**: both known and different (an N+P pair is `complementary`, a type of its own).
- **value**: the primary value (`ConstraintKind.primaryKind`: the frequency for crystals and oscillators, where a
  capacitance is the load capacitance; else capacitance, resistance, inductance, impedance; the frequency also when
  the family is unknown) within 1 %, an impedance also at the same test frequency when both state one. Reported by its
  kind (`capacitance`, `frequency`...).
- **voltage**: the exact voltage of a Zener diode, a regulator or a fan within 2 %, against the voltages the part states as
  its specification (`Features.voltages`: the output or Zener voltage attribute, else every single voltage of the
  description, because JLCPCB lists values unlabelled and sorted as text, `1.1V@(800mA) 15V 1A 3.3V` for an
  AMS1117-3.3; ranges `25.1V~28.9V`, `1.8V - 3.3V` and conditioned values `100nA@0.8V` are left out). A regulator's
  `Output voltage` and a Zener's `Zener voltage` attribute come before any other voltage attribute.
  **Voltage of transistors and diodes** (the `LARGEST_VOLTAGE` trait of `ComponentFamily`: transistor, MOSFET, diode,
  Schottky): when no attribute states the voltage, the rating (Vds, Vrrm) is the **largest** single voltage of the
  description, not the first. JLCPCB lists a MOSFET's gate threshold before its drain-source rating when that sorts
  first as text (`1.45V 1.4W 30V` for AO3400A, `1 N-channel 1.2V ... 20V` for SI2302, `±20V` after `60V` for 2N7002),
  and a diode's forward voltage likewise. Conditioned values (`1.25V@150mA`, `500uA@40V`) and ranges are left out. A
  largest value below 3 V is a threshold or forward voltage: the voltage is then unknown (unverified), never a wrong
  rating. Before 2026-10-07 the first voltage was used and `SOT-23 N-channel MOSFET 30V` excluded 37 of 40 LCSC parts.
  Zener, TVS, LED and regulator voltages are specifications and keep the rules above.
- **load capacitance**: a crystal's capacitance within 1 %.
- **package**: `Recognizers.samePackage`: the same `packageKey` (`SOT-23-3L` == `SOT-23` == `TO-236AB`), can sizes
  within 0.2 mm in diameter and length; a conflict only when the part's package is recognised.
- **mounting**: SMD vs THT (a hybrid USB part never conflicts). A request that states no mounting but a hard package
  whose form factor class implies one (`FormFactor.MOUNTING`: a chip code or a power SMD package is SMD, a leaded
  body such as `AXIAL-0.6` THT; a package screwed to a heatsink and a chassis part imply none) refuses a part of the
  other known mounting (0.16: a `Mounting: THT` resistor for a `0603` request); a part that does not state its
  mounting stays, and the field index rule keeps the same rows (`ConstraintKind.MOUNTING.indexWanted`). **technology**: `TechnologyVocabulary.compare` = -1.
  **elements**: a resistor, capacitor or ferrite request that does not ask for an array (`ParsedQuery.elements` null)
  excludes arrays and networks (the part's `Elements`, see "Arrays" below), e.g. the 4-line bead array
  `BLA31BD121SN4D` for `120 ohm 100MHz 1206 ferrite bead 6A`.
- **form factor** (reported as `form factor`): the request's class (its package's class when the package is hard and
  has one, else the class its words name) against the part's class, `FormFactor.compatible` false. A part whose class
  cannot be read stays; it is `unverified: ["form factor"]` when the request's words named the class (a class implied
  only by the package adds nothing: the package is already unverified), and ranks below every verified part.
- **fan type**: a known type (axial, radial) or supply (DC, AC) that differs from the request's. **frame size**:
  `ParsedQuery.Frame.matches` false (section "Fans").
- **connector type** (`ConnectorRecognizer.typesMatch` false), **positions**, **pitch** (0.03 mm), **gender**: known
  and different. **usb type**: different USB types, or a non-USB connector; **pin configuration**: a stated (not
  implied) configuration against the part's canonical one (17P is 16); **usb standard**: a lower class or a
  power-only part (`UsbVocabulary.compare` <= 0; a higher class is accepted).
- a family may also make `dielectric`, `tolerance` (looser) or `orientation` hard.

The table is configurable per family (`kina.search.hard-constraints.<family>`: the listed kinds become `NEVER`, every
other kind of that family takes its general strategy, so a ladder kind stays relaxable and any other kind becomes soft;
unknown families and names are ignored with a warning). The deprecated `kina.search.strict-constraints`
(`KINA_STRICT_CONSTRAINTS`) is still read: `mounting`, `technology` or `elements` missing from a non-empty list are
removed from every family, with a warning; empty or unset means the defaults. Distributor data is taken as given: KINA
does not decode part numbers to check a distributor's values and does not compare distributors with each other (user
decision 2026-10-07).

**Form factor** (`search.FormFactor`, decision 2026-10-07; resistors, capacitors, inductors, ferrite beads and
requests without a family). A bounded set of classes, read from distributor text only:

| Class | Part side | Request side |
|---|---|---|
| `chip` | imperial chip package (`0201`..`2512`, also `1225`, `2728`, `4527`, `0612`, `1218` in a resistor's description); for resistors without a body package also `SMD`, `SMT`, surface mount (Mouser `Wirewound Resistors - SMD`) | a chip package (`0805`) |
| `through_hole` | leaded bodies: `axial`, `radial`, `leaded`, LCSC `AXIAL-0.6`. A bare `Through Hole` or `THT` is not enough: Mouser files TO-220 and TO-247 power resistors under `Through Hole` | (none) |
| `chassis` | `chassis`, `heatsink`, `bolt`, `screw` (with or without `mount`; never `screw terminal`), `aluminium housed` / `aluminum housed` / `alum housed`, TME `with heatsink; screw`, LCSC package `Bolt Mount`, Mouser `- Chassis Mount` | the same words |
| `power_package` | `SOT-227`, `TO-220`, `TO-247`, `TO-218`, `TO-126`, `TO-264`, `TO-3P` | the same packages |
| `power_smd` | `TO-263` / `D2PAK`, `TO-252` / `DPAK`, `D3PAK`, `TO-268` | the same packages |

The part's package decides first, then the chassis and leaded-body words of its description, category and package
field, then (resistors only) the chip codes and the SMD words. A request's package with a class wins over its words
(`300W 10 ohm power resistor SOT-227 heatsink` asks for `power_package`); `parsed.form_factor` shows the class the
words name. Compatibility: a `chassis` request accepts `chassis` and `power_package` parts (both are screwed to a
heatsink), a `power_package` request accepts both as well, every other class only itself. A different known class is
a hard conflict for resistors, capacitors, inductors and the default family (never relaxed); for an inductor only the
request's words count (its package is relaxable). The live probe of 2026-10-07 for query B returned Mouser `Wirewound
Resistors - SMD 10 OHMS 5%` and `Thick Film Resistors - SMD 2watt ... 1225` for a SOT-227 request because their package
was unreadable; they are now excluded under `form factor`.

**Packages are imperial** (user decision 2026-10-07). A bare four-digit chip code anywhere (query, description,
attribute, package field) is the imperial code: `0603` is imperial 0603, never metric 0603 (imperial 0201). A metric
code is recognised only where the source labels it as millimetres: TME `Case - mm` (the TME mapper labels a bare value
`1608 mm`, and `ParametricExtractor` reads the `Case - mm` attribute as metric), Mouser `0603 (1608 metric)`, `3216M`,
`0603mm` (`Recognizers.imperial`, applied when a text is prepared), and it is converted to the imperial code
(`1005`->`0402`, `1608`->`0603`, `2012`->`0805`, `3216`->`1206`, `3225`->`1210`, `4532`->`1812`, `5025`->`2010`,
`6332`->`2512`, `0603`->`0201`, `0402`->`01005`; also `4520`->`1808`, `5750`->`2220`, `5764`->`2225`, `2016`->`0806`,
`2520`->`1008`, `4516`->`1806`). `P=2.54mm` is a pitch, not a case code. The canonical `Package` attribute,
`parsed.package`, the ranker comparison and the distributor phrases use the imperial code; a bare metric code in a
query (`10uF 2012 MLCC`) is a free-text keyword, not a package. Crystal and oscillator sizes (`3225`, `2520`,
`2016`...) are their own codes; when TME states only the body (`Body dimensions: 3.2x2.5x0.8mm`) the size code is
derived from it for crystals and oscillators. The package of a can capacitor is its size (`D6.3 x 5.8mm`); a request
states it as `6.3x5.4mm` (aluminium electrolytic or polymer requests) or `D6.3xL5.4mm` / `Ø6.3x5.4mm`, and it matches
within 0.2 mm in diameter and length. Live 2026-10-07: TME lists the Ferrocore `DLG-1005-470` power inductor with
`Case - mm: 1005`, which reads as imperial 0402; distributor data is taken as given. Technology compatibility: `polymer aluminium` /
`aluminium polymer` is aluminium polymer (OS-CON included, THT or SMD); tantalum polymer and plain aluminium
electrolytic contradict it; a part that says only `polymer` is not comparable; a bare `polymer` request accepts
aluminium polymer and tantalum polymer; hybrid polymer neither matches nor contradicts an aluminium request.

**Arrays** (`domain.extract.ElementsCount`, the `Elements` attribute; resistors, capacitors and ferrite beads; never for
common-mode chokes and filters): the count from an attribute (`Number of elements`, `Number of resistors`, `Number of
lines`, `Number of channels`...), from the text (`4 lines`, `4 elements`, `8 resistors`; JLCPCB networks
`0603x4`, `0402x8` in the package or description: the chip code directly followed by `x` and the count, with no letter
after the count, so `0805 X7R` is never a 7-element array), else `array` when a word says so (`array`, `network`, TME `Kind of ferrite:
array`, categories such as `Resistor Networks, Arrays`). A request asks for an array with `array`, `network`
(`ParsedQuery.ANY_ELEMENTS`, `parsed.elements` `"array"`) or a count (`4 lines`, `2 elements`; `parsed.elements` `"4"`);
a different known count is a mismatch, an array of unstated size for a counted request is unverified.

**Quantity, low stock and MOQ** (`quantity`, default 1; `RankingService.penalty`): a part with less stock than the
quantity loses `kina.search.quantity.stock-shortfall-penalty` (0.3) and ranks after every part with enough stock (tier,
section 3.3). A **low-stock** part (`Availability.isLowStock`: stock below `kina.search.low-stock-threshold`, default 10,
or below twice the quantity, but not below the quantity) loses `kina.search.quantity.low-stock-penalty` (0.3) and
reports `availability.status` `low_stock` (the third audit saw `IHLP2525CZER2R2M01` with 2 pieces rank first for an
unstated quantity). A minimum order quantity above the quantity loses up to `kina.search.quantity.moq-penalty` (0.3),
scaled by `min(1, log10(moq / quantity) / 3)`, **also for a quantity of 1**: an MOQ of 10 costs 0.1, 100 costs 0.2,
1000 or more the whole 0.3 (the audit saw `CS3216X7R226K100NRI` with an MOQ of 2000 rank high for one piece; before,
the penalty applied only above a quantity of 1). These penalties and the lifecycle ones are taken from the
deterministic score and again from the final score (section 3.3). Every part gets `ordered_quantity` (the quantity
raised to the minimum order quantity and to the smallest price bracket, rounded up to the order multiple),
`unit_price_at_quantity` (the bracket that applies, from all brackets) and `total_price` when the quantity is above 1
(always with `detail=full`). The `search_parts` description tells the LLM to pass `quantity` for BOM work.

**Lifecycle** (`Availability.lifecycleOf`, the part's `lifecycle`): `active`, `new` (TME `NEW`, Mouser "New Product"),
`supply_constrained` (TME `HARDLY_AVAILABLE`) or `last_time_buy` (TME `AVAILABLE_WHILE_STOCKS_LAST`, Mouser end of life
/ obsolete / not recommended for new designs). It is separate from `availability.status`, which is the stock situation
only (`in_stock`, `low_stock`, `limited`, `last_units`; `special_order` and `external_warehouse` when not excluded):
before, both said `supply_constrained` for TME `HARDLY_AVAILABLE`, which TME uses for limited market availability even
with 150 000 pieces in stock. Weights (configurable):

| `lifecycle` | Penalty | Key |
|---|---|---|
| `active`, `new` | 0 | |
| `supply_constrained` | 0.05 | `kina.search.lifecycle.supply-constrained-penalty` |
| `last_time_buy` | 0.1 | `kina.search.lifecycle.last-time-buy-penalty` |

Before, the penalty only lowered the deterministic score, whose rank-normalised half could be outweighed by the model;
it is now also subtracted from the final score, so a supply-constrained or last-time-buy part always loses score
against an otherwise equal active part (`AuditRoundThreeTest`).

**Requested part numbers** (`search.PartNumbers`, `ParsedQuery.partNumbers`, `parsed.part_numbers`). A free-text
keyword that is part-number shaped is a requested part number, kept as sent (`uP1966E`): letters and digits mixed, at
least 5 characters, at least one letter and two digits, no decimal number, and not a standard, interface or quantity
word (`RS485`, `AEC-Q200`, `IP67`, `USB3`, `DDR4`, `2-channel`, `1000pcs`, `100ppm`, `24AWG`, a range such as
`100-240V`); values, units, packages, dielectrics and family words are already taken by the parser. A part is the
requested one when its MPN or distributor part number equals the token or starts with it, compared on letters and
digits only (`PartLookupResult.normalize`: `EPC2218` requests `EPC2218A`, `ERA-6AEB5361V` and `ERA6AEB5361V` are
equal). It ranks first in its distributor (section 3.3). Each distributor entry reports `requested_part_found`: null
when the query names no part number (or the distributor failed and returned nothing), true when a returned in-stock
part is the requested one for every part number, false otherwise; false comes with a `hint` per missing part number:
`EPC23101 is not listed in stock at MOUSER; the parts below are keyword matches.`, or, when the distributor listed it
but it was left out, why: `EPC2218 is listed at MOUSER (EPC2218A) but was left out: voltage 80V below 100V (pass
"allow_below_spec": true to see it).` (a hard constraint: `... it contradicts the requested type`). The part number
also stays a keyword (lexical score). A query that is only a part number is still not understood (below).

**Keyword-only queries** (`ParsedQuery.understood()`): when the parser recognises no family and no typed constraint
(value, rating, tolerance, dielectric, package, mounting, technology, connector attribute, element count), e.g.
`asdfqwerty zz9` or a bare part number, the response has `query_understood: false` and a `hint`, every part's `match`
is null and every `exact_matches` is null, so "no parametric understanding" is distinguishable from "no matches"
(before, arbitrary parts graded 0.5).

For connector queries (`ParsedQuery.isConnector()`) the primary value signal is replaced by connector signals
(the `CONNECTOR`-scoped kinds of `ConstraintKind`). Each applies only when both the query and the
part know the attribute; an unknown attribute scores 0, never a penalty. Package, dielectric, ratings (e.g. `3A`),
family, lexical and tie-break signals stay as above.

| Signal | Weight | Rule |
|---|---|---|
| positions (`POSITIONS`) | 0.30 | same total -> +0.30; different -> -0.30 |
| rows (`ROWS`) | -0.10 | both known and different (`1x6` vs `2x3`: same positions, -0.10); same -> 0 |
| rows unspecified (`SINGLE_ROW`) | -0.08 | header query with positions but no rows, part with more than one row (a "6 position header" is usually 1x6) |
| gender (`GENDER`) | 0.20 | same -> +0.20; different -> -0.20 |
| orientation (`ORIENTATION`) | 0.15 | right angle vs vertical: same -> +0.15; different -> -0.15 |
| pitch (`PITCH`) | 0.15 | within 0.03 mm (2.54 mm == 0.1") -> +0.15; different -> -0.15 |
| connector type (`CONNECTOR_TYPE`) | 0.10 | same -> +0.10; different (female header vs pin header vs IC socket) -> -0.10; a gender-less `header` is compatible with pin/female/box headers and `connector`/`usb` with anything (0) |
| mounting (`CONNECTOR_MOUNTING`) | 0.05 | query THT/SMD vs part mounting: same -> +0.05; different -> -0.05 |

With these weights, for `female header 1x6 right angle 2.54mm`: 1x6 female right angle (0.90 + family + tie-break) >
2x3 female right angle (-0.10) > 1x6 female straight (-0.30) > 1x10 female right angle (-0.60) = 1x6 male right angle
(-0.60, gender and type) > unrelated parts.

USB connector requests (`ParsedQuery.Connector.isUsb()`) use USB signals instead of the connector signals above
(the `USB`-scoped kinds of `ConstraintKind`; other connectors keep the table above). Unknown attributes score 0.

| Signal | Weight | Rule |
|---|---|---|
| USB type (`USB_TYPE`) | 0.30 | Type-C vs Micro-B vs Type-A...: same +0.30, different -0.30 (a Micro-B never outranks a Type-C for a Type-C request); a non-USB connector (pin header, RJ45) -0.30; a generic `usb` on either side: 0 |
| pin configuration (`PIN_CONFIGURATION`) | 0.20 | canonical configuration on both sides (17P/18P == 16, 25P/26P == 24): same +0.20, different -0.20; half (±0.10) when the request only implies it through the standard |
| USB standard (`USB_STANDARD`) | 0.20 | same speed class +0.20; a higher class than requested +0.10; a lower class or a power-only part -0.20; `USB 3.x` (generation not stated) matches any 3.x class; a Gen 2 request against a `USB 3.x` part is unknown |
| gender (`USB_GENDER`) | 0.15 | receptacle vs plug |
| mounting style (`USB_MOUNTING`) | 0.10 | requested mid-mount/hybrid/top-mount vs the part's style (a part that does not say: 0; hybrid vs `Fully SMT`: -); else SMD/THT vs the part's mounting, a hybrid part counts half (+0.05) |
| orientation (`USB_ORIENTATION`) | 0.05 | horizontal/right angle vs vertical |
| features (`WATERPROOF`, `BOARD_LOCK`, `POWER_ONLY`) | +0.03 each | waterproof, board lock, power only: requested and present |

For `USB-C receptacle 16 pin SMD USB 2.0`: Type-C 16P = 17P = 18P USB 2.0 receptacle SMD (0.95) > 14P USB 2.0 (0.55) >
24P USB 3.1 (0.45: wrong pins, higher class) > 6P power only (0.15) > Micro-B 5P (-0.05). For `USB Type-C 24 pin USB
3.1`: 24P = 25P = 26P USB 3.x (0.70) > 16P/17P (-0.10, also when labelled "USB 3.1"). Scores are clamped to [0,1], so
several complete matches can tie at 1.0 and keep their distributor order.

### 3.5 Cross-encoder ranker (`search/ce`)

**Model.** `cross-encoder/ms-marco-MiniLM-L6-v2` (BERT, 6 layers, 22.7 M parameters, Apache-2.0), run inside the KINA
JVM with ONNX Runtime for Java (CPU). No sidecar, no HTTP hop, part data never leaves the process.

**Measured (study `docs/research/ranking-evaluation-2026-10-05.md`, 32 labelled queries, 1259 candidates, NDCG@10):**

| method | NDCG@10 | ms per query, 40 candidates (8 threads, median / max) |
|---|---|---|
| deterministic ranker alone | 0.892 (0.898 with connector-aware parsing) | < 5 |
| cross-encoder alone, fp32 / int8 | 0.874 / 0.877 | 165 / 335; int8 85 / 200 |
| rank blend 0.5 det / 0.5 cross-encoder (shipped) | **0.913** (+0.021, 95% CI +0.003 to +0.041) | |
| same, cross-encoder fine-tuned on synthetic rubric labels + real labels (2-fold) | 0.917 | |

Largest gains on discretes, ICs and connectors (words the parametric parser does not model: RS-485 vs CAN, `1x4P`,
unidirectional); passives and vague requests are not hurt. The Java implementation reproduces the study exactly
(`CrossEncoderEvaluationTest`, fp32: cross-encoder alone 0.874 with identical per-category numbers).

**Pair text.** Query = the user's text as received (`ParsedQuery.originalText()`). Document = the study's
`candidate_text` (`scripts/research/common.py`): non-empty parts joined with `" | "`:
`manufacturer | mpn | description | category | "package " + packageName | "k: v; k: v"` where the attributes are the
distributor attributes followed by the comparable attributes `ParametricExtractor.enrich` adds. Example:
`YAGEO | CC0805KKX7R7BB106 | 10uF 16V X7R ±10% | Capacitors / Multilayer Ceramic Capacitors MLCC - SMD/SMT | package 0805 | Capacitance: 10uF; Voltage: 16V; Tolerance: 10%; Dielectric: X7R; Package: 0805; Mounting: SMD; Family: capacitor`.

**Tokenizer (`BertTokenizer`).** BERT uncased WordPiece in Java, token-for-token equal to the Hugging Face fast
tokenizer of the model (`BertTokenizerTest`, 143 fixtures from `scripts/ranking/make_tokenizer_fixtures.py` with µ, Ω,
℃, ±, Chinese LCSC descriptions, `1x6P`, `2.54mm`, accents, full-width forms, control characters, literal special
tokens): clean text (drop control/format characters, whitespace to space), spaces around CJK ideographs, NFD and
accent removal, lower-case; split on whitespace and punctuation; greedy longest-match WordPiece with `##`, `[UNK]` for
unknown or over-long (> 100 characters) words. Pairs are `[CLS] query [SEP] document [SEP]` with `token_type_ids`
0/1 and an all-ones `attention_mask`, truncated "longest first" (the document loses tokens first) to
`max-sequence-length` (default 256; the longest pair of the evaluation set is 252 tokens, so this equals the study's
512).

**Inference (`CrossEncoderPartRanker`, `OnnxScoringBackend`).** One shared `OrtSession` (`run` is thread-safe),
`intraOpNumThreads = kina.ranking.cross-encoder.threads` (0 = `min(4, availableProcessors)`), inter-op 1, all graph
optimisations. Pairs are scored in batches of `batch-size` (16), padded to the longest pair of the batch; the single
logit per pair is the raw score. At most `max-concurrent` (2) calls run at once; callers wait for a slot within their
budget. The budget is checked between batches and an inference running past it is terminated
(`RunOptions.setTerminate`). Health: `isReady()`, `status()` (variant, ONNX file, model dir, revision, threads, last
error, average latency); one warm-up pair runs after loading. Each call logs at DEBUG
`cross-encoder scored N candidates in M ms (T threads, <file>)`.

**Model files (`CrossEncoderModel`, `ModelDownloader`, `ModelLayout`).** Two modes:

- **Bundled (Docker image, the default deployment).** The image build fetches and verifies the model (section 11) into
  `/opt/kina/cross-encoder` and sets `KINA_CROSS_ENCODER_MODEL_URL=/opt/kina/cross-encoder` and
  `KINA_CROSS_ENCODER_AUTO_DOWNLOAD=false`. The running container never contacts Hugging Face or any other host for
  the model.
- **Download (local runs).** Directory `kina.ranking.cross-encoder.model-dir` (env `KINA_CROSS_ENCODER_MODEL_DIR`;
  default `${KINA_JLCPCB_DATA_DIR}/../cross-encoder`, i.e. `./data/cross-encoder`), filled from `model-url`.

Layout of the Hugging Face repository (both modes):

```
vocab.txt  config.json  tokenizer_config.json  model.json (KINA manifest)
onnx/model.onnx                     fp32, 91 MB
onnx/model_qint8_avx512_vnni.onnx   int8 (signed), 23 MB; also used on AVX-VNNI and ARM CPUs
onnx/model_quint8_avx2.onnx         int8 (unsigned), 23 MB; AVX2 CPUs without VNNI
```

- Variant `kina.ranking.cross-encoder.variant` = `int8` (default) or `fp32`. int8 tries the file matching the CPU
  (`/proc/cpuinfo` flags), then the other int8 file, then fp32; a file that is missing at the source (404) or fails to
  create a session or run the warm-up is skipped. x86 without AVX2 uses fp32. Measured in Java on the reference host
  (AVX-VNNI, 4 threads, 40 candidates): signed int8 0.878 alone / 0.913 blended, median 125 ms, max 256 ms; unsigned
  int8 0.867 / 0.911, same speed; fp32 0.874 / 0.913, median 256 ms, max 476 ms.
- Startup never blocks: after `ApplicationReadyEvent` KINA logs the model source once
  (`Cross-encoder model: local directory <dir> used in place (read only, no download)`, or the download directory and
  source), then a virtual thread downloads missing files (download mode only) from
  `kina.ranking.cross-encoder.model-url` (default `https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/main/`),
  loads the tokenizer and the session and warms it up. Each file is streamed to `<dir>/tmp/*.part`, its size checked
  against `X-Linked-Size` or `Content-Length`, its SHA-256 against `X-Linked-Etag` (LFS files), then moved atomically
  into place. `model.json` records `source`, `repo`, `revision` (`X-Repo-Commit`), `variant`, `onnx_file`,
  `downloaded_at` and per-file size and SHA-256. Timeouts: connect 10 s, `download-timeout` (10 min) per file.
- Files already present are used as they are (pre-provisioned or offline directory). `auto-download: false`
  (env `KINA_CROSS_ENCODER_AUTO_DOWNLOAD`; false in the image and in the tests) never downloads.
- `model-url` may point to any HTTP(S) directory with the same layout, or to a local directory (absolute path or
  `file:` URI), which is used in place and read only: no `tmp/`, no manifest update, nothing written, so a read-only
  directory works (the bundled one is mode 0555/0444). The int8 choice by CPU flags and the fp32 fallback apply to a
  local directory exactly as to a downloaded one; a file that is not there is skipped.
- Precedence: `KINA_CROSS_ENCODER_MODEL_URL` set by the operator (`.env` or compose `environment`) overrides the image
  default `/opt/kina/cross-encoder`. A local path is used in place. An HTTP(S) URL is downloaded into `model-dir` only
  when the operator also sets `KINA_CROSS_ENCODER_AUTO_DOWNLOAD=true`; otherwise the load fails without a network call.
- A failed attempt is logged once (again only when the reason changes) and retried every `check-interval` (1h): at
  ERROR when no network source is involved (local directory or `auto-download: false`; the files are missing or
  unusable, e.g. `model directory /opt/kina/cross-encoder does not exist (vocab.txt missing)`), at WARN for a failed
  download. Until a model loads, searches report `ranking: "fallback"`, note `"cross-encoder model not loaded yet"`.
- Memory: the int8 session adds roughly 100 to 200 MB of native memory to the JVM process (fp32 about 150 to 250 MB).

**Evaluation.** `CrossEncoderEvaluationTest` (runs only when `KINA_CROSS_ENCODER_TEST_MODEL_DIR` names a model
directory; `KINA_CROSS_ENCODER_TEST_VARIANT` = int8|fp32; `KINA_CROSS_ENCODER_TEST_SCORES_DIR` writes score files
for `scripts/research/evaluate.py`) ranks every query of `docs/research/data/ranking-eval.jsonl` through the
production `RankingService` and asserts blended NDCG@10 >= the deterministic ranker's and >= 0.90.

**Fine-tuned model (optional).** `scripts/ranking/finetune_cross_encoder.sh` (see its README) fine-tunes the model on
the study's rubric labels in a CPU container (about 4 minutes on 16 cores), exports fp32 and both int8 files and
writes `model.json`; point `KINA_CROSS_ENCODER_MODEL_URL` at the resulting directory, or bake it into the image with
the `CROSS_ENCODER_SOURCE` build argument (section 11). Trained on synthetic labels only
(evaluation set unseen): cross-encoder alone 0.890 (int8) / 0.893 (fp32), blend 0.918 / 0.914, against 0.878 / 0.874
and 0.913 zero-shot.

### 3.6 Rate limiting

Distributor APIs that answer with a rate limit are waited for and retried instead of failing the request at once,
within a hard per-request cap.

**Request deadline.** Every incoming request gets one deadline = start + `kina.search.max-request-duration`
(default `2m`): one `search_parts` / `GET /api/v1/parts/search`, one whole `search_parts_batch` /
`POST .../search/batch` (all queries share it), one `get_part` / `GET /api/v1/parts/{distributor}/{partNumber}`. It is a
`ro.alacrity.kina.distributor.Deadline` (`System.nanoTime()`-based); each distributor fetch gets its own `fork()` (same
deadline, separate wait accounting) and passes it to `DistributorClient.search/getPart(..., Deadline)`.

**Budgets.** `kina.search.distributor-timeout` (20 s) still bounds a fetch's *active* work. The distributor deadline is
`min(request deadline, fetch start + distributor-timeout + rate-limit time waited)`: the client records each wait on
its `Deadline` *before* sleeping, and the orchestrator (`DistributorBudget.await`) keeps waiting while a recorded wait
moves the deadline. Overlapping waits of parallel calls of one fetch (TME data/parameters/files) count once. The
ranking budgets (`kina.ranking.timeout` 18 s, `batch-timeout` 60 s) are unchanged and come after the fetch phase, so a
search that waited the full two minutes can still spend up to the ranking budget afterwards.

**Retry policy (`RateLimitRetry`, one per distributor client, around every Mouser and TME HTTP call: Mouser keyword
and part-number search; TME `/auth/token`, `/products/search`, `/products`, `/products/data`, `/products/parameters`,
`/products/files`).**

- Triggers: HTTP 429; HTTP 502, 503 and 504 **only with** a `Retry-After` header (without it they stay `unavailable`,
  an outage is not waited for); Mouser's in-body error `Errors[].Code == "TooManyRequests"` on HTTP 200. TME documents no
  throttling error code (`docs/vendor/tme-api-v2-openapi.json` has none), so TME triggers on the statuses only.
- Wait: `Retry-After` as delta-seconds or HTTP-date (RFC 1123, converted with the wall clock), at least 1 s; without the
  header exponential backoff 2, 4, 8, 16, 30, 30, ... s (cap 30 s), each multiplied by a uniform jitter factor in
  [0.8, 1.2] and never below 1 s.
- Retry while `now + wait <= request deadline`; otherwise fail with `RATE_LIMITED`, message e.g.
  `rate limited by Mouser (/search/keyword returned HTTP 429); waited 84 s, next retry in 30 s would exceed the request deadline`;
  `DistributorException.rateLimitWaitedMillis()` carries the waited time. The retry count is bounded only by the
  deadline.
- Sleeps happen on the calling virtual thread; an interrupt (the orchestrator cancelling a timed-out fetch) stops the
  call with `RATE_LIMITED` and the interrupt flag restored.
- Calls without a deadline (`search(q, o, l)`, `getPart(pn)`) use `Deadline.immediate()`: no waiting, `RATE_LIMITED` at
  once (the pre-3.6 behaviour).

**Shared cool-down (`DistributorCooldown`, in memory, per distributor, thread-safe).** Every rate-limit signal records
`cooldownUntil = now + wait` (extended, never shortened). Before every attempt a call first waits until `cooldownUntil`
when that fits its own deadline, otherwise it fails fast with `RATE_LIMITED` without sending a request. A successful
call clears the cool-down (unless another call recorded a new rate limit meanwhile). This keeps concurrent requests
(and the parallel TME enrichment calls) from hammering a throttled API. One WARN is logged per cool-down episode
(`Mouser rate limited (/search/keyword returned HTTP 429, Retry-After 30 s); cooling down for 30 s`); retries within
it, and new rate limits less than 60 s after it ended, log at DEBUG. API keys and tokens never appear in these
messages (Mouser messages are masked, TME messages contain only paths).

**TME token.** The token request is retried like any other call; a thread waiting for the token lock while another
thread's token request sleeps on a rate limit waits at most until its own deadline (at least 15 s), then fails with
`RATE_LIMITED`.

**Reporting.** `DistributorResult.rate_limit_waited_ms` (snake_case, always present, 0 when none) is the time that
distributor's fetch spent waiting on rate limits (including the cool-down wait). When the budget runs out the entry
reports `error: "rate_limited"` and keeps the parts fetched before (earlier pages; the cached list of a `PARTIAL`
extension). A fetch whose active work exceeds its budget still reports `timeout`.

**Server-side timeouts.** Requests can now take up to two minutes plus ranking. The stateless MCP transport
(`WebMvcStatelessServerTransport`) blocks on the tool call without a timeout; `spring.ai.mcp.server.request-timeout` is
set to `3m` anyway (it is not applied in `STATELESS` mode by spring-ai 2.0.1, but would be by a session-based
protocol). The REST controllers are synchronous (no `spring.mvc.async.request-timeout` involved) and Tomcat's
`connection-timeout` only limits reading the request, not processing it. Clients and reverse proxies in front of KINA
need a read timeout above two minutes (plus the ranking budget) to see such answers.

### 3.7 Observability

KINA exports Prometheus metrics with `micrometer-registry-prometheus`. Spring Boot's actuator runs on its own port,
`management.server.port` (`KINA_METRICS_PORT`, default 9090), and serves `/actuator/health`, `/actuator/info` and
`/actuator/prometheus` there. The main port (8080) has no actuator endpoints at all.

**Security.** The management port has no authentication. `SecurityConfig.managementSecurityFilterChain` (order 0)
matches `EndpointRequest.toAnyEndpoint()`, which with a separate port only matches requests of the management server,
and permits them without authentication, CSRF or session. The machine and web chains still cover the main port, where
`/actuator/**` is a 404 (development) or a login redirect (production). The port must be reachable only from the
monitoring network: compose publishes it on `${KINA_METRICS_BIND:-127.0.0.1}:${KINA_METRICS_PORT:-9090}:9090`. When
`management.server.port` is unset or equal to `server.port`, KINA logs a WARN at startup, because the actuator would
then be public on the main port. The metrics hold no secrets: no tokens, keys, e-mail addresses, queries or part
numbers, only counts with the tags below. The one exception to anonymity is the user and project gauges (section 3.9):
their tags carry user display names (or provider subjects; a name that is an e-mail address is shown as `user` and the
first 8 characters of the user id), user ids and project names. That is deliberate, and one
more reason to keep the port private. Those tags grow with the number of users and projects; every other tag set is
bounded.

**Metrics.** Prefix `kina_`. The distributor tag is the enum name (`LCSC`, `TME`, `MOUSER`). The `type` tag of the
search counters is the component type of the query: the parser family (`ParsedQuery.family()`, section 3.4) in lower
case, one of `resistor`, `capacitor`, `inductor`, `ferrite`, `crystal`, `oscillator`, `diode`, `schottky`, `zener`,
`tvs`, `led`, `transistor`, `mosfet`, `gate driver`, `regulator`, `opamp`, `comparator`, `mcu`, `connector`, `fuse`,
`relay`, `switch`, `fan`, `heater` (the labels of `domain.ComponentFamily`, `QueryParser.families()`), or `unknown` when the parser
recognised no family.
No other value is possible (connector and USB sub-types are not tags), so the tag set stays bounded.

| Metric | Type | Tags | Meaning |
|---|---|---|---|
| `kina_searches_total` | counter | | search requests: one `search_parts`, one REST search, one whole batch |
| `kina_search_queries_total` | counter | `type` | search queries, every query of a batch; `type`: a family or `unknown` |
| `kina_search_duration_seconds` | timer (`_count`, `_sum`) | | time to answer a search request |
| `kina_distributor_calls_total` | counter | `distributor`, `outcome`, `type` | one per distributor and search query: `ok` or the result's `error` (`rate_limited`, `timeout`, `unavailable`, `bad_response`, `not_configured`); `type`: a family or `unknown` |
| `kina_distributor_duration_seconds` | timer | `distributor` | one successful distributor search page, rate-limit waits included |
| `kina_parts_fetched_total` | counter | `distributor`, `type` | in-stock parts received on distributor search pages (not from the cache); `type`: a family or `unknown` |
| `kina_parts_returned_total` | counter | `distributor`, `type` | parts in search responses; `type`: a family or `unknown` |
| `kina_distributor_rate_limited_responses_total` | counter | `distributor` | HTTP calls answered with a rate limit (429, 502/503/504 with `Retry-After`, Mouser `TooManyRequests`), retried or not |
| `kina_distributor_rate_limit_waits_total` | counter | `distributor` | waits before a retry (backoff, `Retry-After` or shared cool-down) |
| `kina_cache_search_lookups_total` | counter | `distributor`, `status`, `type` | Postgres cache use per distributor fetch: `hit`, `miss`, `partial`, `bypassed`, `stale`; `type`: a family or `unknown` |
| `kina_cache_parts_added_total` | counter | `distributor` | new `cached_parts` rows |
| `kina_cache_parts_refreshed_total` | counter | `distributor` | existing `cached_parts` rows fetched again in full and overwritten |
| `kina_cache_stock_refreshes_total` | counter | `distributor`, `outcome` | cached parts whose stock and prices a refresh asked for (section 3.2 step 5, `get_part`): `ok`, `out_of_stock` (marked sold out), `failed` (the call failed or did not answer for the part) |
| `kina_cache_parts` | gauge | `distributor`, `type` | `cached_parts` rows (Mouser, TME) by the row's `type` column; `sum by (distributor)` gives the old total |
| `kina_cache_parts_fresh` | gauge | `distributor` | rows in stock whose stock and prices are younger than `kina.cache.ttl` |
| `kina_cache_parts_stale` | gauge | `distributor` | the other rows, kept for their metadata (stock and prices older than `kina.cache.ttl`, or sold out) |
| `kina_cache_parts_stale_stock` | gauge | `distributor` | rows in stock whose stock and prices are older than `kina.cache.ttl` (returned with `stale: true` unless a refresh succeeds) |
| `kina_cache_searches` | gauge | `distributor`, `type` | `cached_searches` rows by the row's `type` column; `sum by (distributor)` gives the old total |
| `kina_cross_encoder_executions_total` | counter | | cross-encoder (MiniLM) model runs |
| `kina_cross_encoder_candidates_total` | counter | | candidates scored by the model |
| `kina_cross_encoder_duration_seconds` | timer | | time of one model run |
| `kina_ranking_fallback_total` | counter | `reason` | queries ranked with the deterministic fallback: `disabled`, `unavailable` (model not loaded), `busy`, `timeout`, `batch_budget`, `failed` (from `ranking_note`) |
| `kina_tool_calls_total` | counter | `tool` | MCP tool calls (`search_parts`, `search_parts_batch`, `get_part`, `list_distributors`, `ping`) |
| `kina_tool_errors_total` | counter | `tool` | tool calls that ended with an error (for example a blank query) |
| `kina_api_requests_total` | counter | `endpoint` | `/api/**` requests by matched path pattern, e.g. `/api/v1/parts/search` |
| `kina_logins_total` | counter | `outcome` | interactive OIDC logins: `ok`, `denied` |
| `kina_login_denied_total` | counter | `reason` | refused logins: `group`, `email_domain`, `email_unverified`, `email_missing` |
| `kina_oauth_tokens_issued_total` | counter | `grant` | access tokens issued by `/oauth/token`: `authorization_code`, `refresh_token` |
| `kina_membership_rechecks_total` | counter | `outcome` | re-checks that asked the identity provider: `member`, `not_member`, `grant_invalid`, `unavailable`, `no_upstream_token` |
| `kina_users_known` | gauge | | `users` rows that are not blocked |
| `kina_users_revoked` | gauge | | blocked users (`access_revoked_at` set) |
| `kina_tokens_active` | gauge | | access tokens neither revoked nor expired |
| `kina_jlcpcb_database_parts` | gauge | | parts in the JLCPCB database (0 when unknown) |
| `kina_jlcpcb_database_age_seconds` | gauge | | age of the JLCPCB download (0 when unknown) |
| `kina_jlcpcb_downloads_total` | counter | `outcome` | JLCPCB downloads: `ok`, `failed`, `interrupted` |
| `kina_metrics_backfill_runs_total` | counter | `outcome` | metrics backfill runs ("Backfill" below): `ok`, `failed` |
| `kina_metrics_backfill_moved_total` | counter | `name` | counts the backfill moved from `type="unknown"` to a typed series, by counter (`kina.search.queries`, `kina.distributor.calls`, `kina.cache.search.lookups`, `kina.parts.fetched`) |
| `kina_metrics_backfill_last_run_seconds` | gauge | | end of the last successful backfill run as a Unix time (0 when never) |
| `kina_distributor_quota_used` | gauge | `distributor`, `window` | API requests KINA sent to Mouser or TME in the sliding `window` (`minute`: 60 s, `day`: 24 h); in memory, not persisted ("API quota" below) |
| `kina_distributor_quota_limit` | gauge | `distributor`, `window` | the limit of that window (`kina.distributors.<name>.quota`); its own series, so `used / limit` is a ratio in PromQL |
| `kina_distributor_quota_throttled_until_seconds` | gauge | `distributor` | end of the rate limit the distributor last answered with, Unix time (0 when none is running) |
| `kina_field_index_reindexed_total` | counter | `distributor` | `part_index` rows written by the field index re-index job (section 3.8) |
| `kina_field_index_sweep_repaired_total` | counter | `distributor` | `part_index` rows the periodic re-index sweep found not current and rewrote (section 3.8); every cache write keeps its rows current, so it should stay 0 |
| `kina_field_shadow_queries_total` | counter | `distributor`, `outcome` | shadow field queries (`kina.search.field-index.mode=shadow`, section 3.8): `ok`, `dropped`, `incomplete` (index not complete for the distributor), `failed` |
| `kina_field_shadow_candidates_total` | counter | `distributor` | candidates the shadow field queries returned (unrelaxed step) |
| `kina_field_shadow_dropped_total` | counter | `distributor` | returnable parts the most relaxed shadow field query would have dropped; must stay 0 |
| `kina_field_served_total` | counter | `distributor` | searches answered from the field index with no distributor call (`cache: "hit"`, `kina.search.field-index.mode=on`, section 3.2 "Field-first flow") |
| `kina_field_live_calls_total` | counter | `distributor`, `step` | distributor calls of the field-first flow by relaxation step (`0`: the request's phrase, `n`: the n-th relaxed step of the field query) |
| `kina_field_journal_hits_total` | counter | `distributor` | steps whose phrase the journal had already asked within its freshness, so no call was made |
| `kina_field_fallbacks_total` | counter | `distributor`, `reason` | searches that took the cached-search path: `mode` (not `on`), `bypass` (`bypass_cache`), `incomplete` (index not complete for the distributor), `generic` (the request states nothing but its family, section 3.2 "The stated-constraint rule"), `sql_error` (the field query or the journal could not be read; also an `augment` failure) |
| `kina_audit_records_total` | counter | `channel` | rows written to the audit log `query_audit` (section 3.9): `mcp`, `rest`, `web` |
| `kina_audit_write_failures_total` | counter | | audit log writes that failed (the request itself was answered) |
| `kina_project_requests` | gauge | `user_id`, `user`, `project` | audited requests of a user for a project, from `user_projects` |
| `kina_project_last_seen_seconds` | gauge | `user_id`, `user`, `project` | last audited request of that user for that project, as a Unix time |
| `kina_project_users` | gauge | `project` | users who made audited requests for a project |
| `kina_projects` | gauge | | distinct projects in `user_projects` |
| `kina_audit_requests_without_project` | gauge | | `query_audit` rows without a project (rejected requests included) |

The timers (`kina_search_duration_seconds`, `kina_distributor_duration_seconds`) and `kina_searches_total` (a batch
mixes types) have no `type` tag. Counts recorded before 0.5 have no type: migration V9 moved them to `type="unknown"`
(Prometheus refuses two meters of one name with different tag keys), so `sum without (type) (...)` continues across
the upgrade. The daily backfill (below) moves the part of them the database can attribute to a type.

Spring Boot's own JVM, HTTP server, Hikari and process metrics are exported as well. Gauges cannot end in `_total` in
the Prometheus exposition format, so the cache gauges are `kina_cache_parts` and `kina_cache_searches`. These two
carry the `type` column of the rows (section 8; NULL counts as `unknown`), so every series of each name has both tags
(Micrometer allows one tag set per name). Dashboards that showed one value per distributor use
`sum by (distributor) (kina_cache_parts)`. The `unknown` series of each distributor always exists; a type that is no
longer in the table stays at 0. `kina_cache_parts_fresh`, `_stale` and `_stale_stock` keep the `distributor` tag
only.

**Users and projects.** `metrics.ProjectGauges` recomputes the five project gauges from `user_projects` and
`query_audit` every `kina.metrics.save-interval` (30 s). They are not persisted: the tables are the source. The `user`
tag is the user's display name, else the provider subject. `user_id` keeps two users with the same name apart.
`project` is the project name in lower case. A failed read keeps the previous values and logs one WARN.

**API quota.** `ApiQuotaTracker` counts the HTTP requests KINA sends to the Mouser and TME APIs, per distributor in
two sliding windows (60 s and 24 h). Every request is one call: keyword and part-number searches, the TME
`/products/*` calls and the TME `/auth/token` request alike, each retry after a rate limit again, a request that
timed out too. `RateLimitRetry` records every attempt before the response is read (one counting point for both
clients). LCSC reads a local database and has no quota. The numbers are in memory only: they are not in the
`MetricsStore`, not saved to `metrics_counters` and not restored, so a restart starts at 0 and KINA can under-count
what the distributor sees (other users of the same API key, calls before the restart). The windows slide, which is
conservative against fixed-window limits whose reset time KINA does not know: a sliding count is never lower than the
count of a fixed window that ends now. Memory is bounded: a distributor keeps at most its daily limit plus 100 (or
10 %) timestamps, older ones are dropped. When a distributor answers with a rate limit (HTTP 429, `TooManyRequests`),
the end of the wait (`Retry-After`, else the backoff of section 3.6) is kept as `throttled_until` and exported until
it passes. The three gauges are computed on every scrape. The maxima are separate series, and the Status tab joins
them as `used/limit` (`minute 15/30`, `day 165/1000`); `list_distributors` (section 4) and
`/api/v1/metrics/summary` (`distributor_quota`) carry the same numbers.

**Persistence.** Counters and timers live in memory (`MetricsStore`: one `AtomicLong` per name and canonical tag
string, exported as Micrometer `FunctionCounter`s and `FunctionTimer`s). `MetricsPersistence` saves every value that
changed to `metrics_counters` (section 8) every `kina.metrics.save-interval` (30 s) and on graceful shutdown, with one
`INSERT ... SELECT FROM unnest(...) ON CONFLICT DO UPDATE SET value = GREATEST(old, new)` statement. On startup it
adds the stored values to the in-memory ones, so each series continues where the previous run stopped: the counters
only grow across restarts, and `rate()` and `increase()` work without a reset (an unclean stop loses at most the last
30 s). A timer is stored as two rows, `<name>:count` and `<name>:nanos`. Nothing is saved until the restore succeeded,
so a run that could not read the table never overwrites it with smaller values. A database failure never affects a
request: it is logged once at WARN and retried at the next tick. Gauges are not persisted; `MetricsGauges` recomputes
the database gauges every 30 s with a few `count(*)` queries and reads the JLCPCB gauges from memory at every scrape.
Several KINA instances sharing one database would each keep their own counts, and the larger value would win in the
table; run one instance per database.

**Backfill.** The `type` tag arrived in 0.5, and the vocabulary keeps learning after a query was counted, so most
history sits under `type="unknown"`. `MetricsBackfill` moves what the database proves to the right types. It runs
daily at `kina.metrics.backfill.cron` (`0 0 6 * * *`, 06:00 in the JVM time zone), and once in the background after
startup while `metrics_backfill` has no completion marker, so a fresh deploy backfills at once.
`kina.metrics.backfill.enabled=false` turns both off. One run at a time (an `AtomicBoolean`), on the scheduler thread,
never on a request thread; one instance per database, as for the counters. A run:

1. Re-types every row. `cached_searches.type` is `KinaMetrics.typeOfQuery(query_key)` (the parser family of the
   normalised query, through `typeOf`); `cached_parts.type` is `KinaMetrics.typeOfPart` of the stored payload (the
   `Family` that `ParametricExtractor` derives; an unreadable payload is `unknown`). Both are also written on every
   upsert, so the run only changes rows written before V12 (NULL) or typed by an older vocabulary. Rows are read
   `kina.metrics.backfill.batch-size` (2000) at a time in key order, with one UPDATE per batch for the changed ones.
2. Computes a target for each typed series, a lower bound of what it must hold, from the rows whose type is not
   `unknown`: `kina.search.queries{type}` = distinct `query_key` values of that type; `kina.distributor.calls
   {distributor, outcome=ok, type}` and `kina.cache.search.lookups{distributor, status=miss, type}` = cached searches
   of that distributor and type (each was one successful fetch that missed the cache); `kina.parts.fetched
   {distributor, type}` = cached parts of that distributor and type. `kina.parts.returned`, the other outcomes and
   statuses, and LCSC (its searches are not cached in PostgreSQL) cannot be derived and are left alone.
3. For each target, `held = max(current value of the typed series, attributed)`, where `attributed` is what the
   backfill moved into that series before (`metrics_backfill`, section 8). When `target > held`, the typed series
   wants `target - held` from the `type="unknown"` series with the same other tags. Each unknown series gives what
   is wanted from it, but never more than it holds: when it holds less, it is shared in proportion to what each
   typed series wants (`MetricsBackfill.share`, largest remainders first), so no type wins by its name. Counting what the series already holds keeps live counts from being matched twice: a search typed at
   the time it ran already counted its row. A target that shrank (purged rows) moves nothing. Nothing is ever
   subtracted from a typed series, the sum over `type` never changes, and a second run moves nothing.
4. Applies the moves with `MetricsPersistence.transfer`, under the lock of the regular save: `MetricsStore.move`
   (subtracts from the unknown cell, never below zero, and adds the same to the typed cell), then one transaction
   that writes the changed rows of `metrics_counters` with their exact values (the only write that may lower a
   stored value; the regular save keeps `GREATEST`), adds the moved amounts to `metrics_backfill.attributed` and
   counts the run in the completion marker. The written values are recorded as saved, so the next save leaves the
   lowered rows alone. When the transaction fails, the moves are undone in memory.
5. Logs one INFO line: `Metrics backfill: retyped 12 cached_searches and 840 cached_parts rows; moved from
   type=unknown: kina.search.queries 40, kina.distributor.calls 70, kina.cache.search.lookups 70, kina.parts.fetched
   1500; 412 ms`, and counts `kina_metrics_backfill_runs_total{outcome}`, `kina_metrics_backfill_moved_total{name}`
   and `kina_metrics_backfill_last_run_seconds`. A failure is one WARN line and `outcome="failed"`; it never affects
   a request, and the next run tries again.

The result is a lower bound: counts of rows already purged, repeated searches served from the cache, and queries the
parser still does not recognise stay under `unknown`. A part's type is the part's own family, which may differ from
the type of the query that fetched it. When the unknown series drops, Prometheus sees a counter reset on that one
series, so `increase()` over the run time shows the moved amount on the typed series and nothing on the unknown one.

**Instrumentation.** `metrics.Metric` declares every meter once: its Micrometer name, type, help text and tag keys
(`MetricDocumentationTest` checks the table above against it). `KinaMetrics` is the facade; business code makes one
call per event, passes only the tag values (`DISTRIBUTOR_CALLS.key(distributor, outcome, type)`) and never fails
because of a metric. Classes default to `KinaMetrics.NOOP` on their `@Autowired` field, so tests that build them by hand need
no metrics. Points: `PartSearchService` (request and batch, from the assembled response), `PageCollector` (one call
per page), `StockRefresher` (stock refresh outcomes), `RateLimitRetry` (a process-wide `RateLimitRetry.Listener` for
rate-limit responses and waits, because the clients create their retry objects themselves), `CrossEncoderPartRanker` (model runs), `PartCacheRepository.upsertAll`
(counts the existing rows first to tell added from refreshed), `KinaMcpTools` (`KinaMetrics.toolCall`), an
interceptor on `/api/**`, `OidcUserSynchronizer`, `TokenController`, `MembershipVerifier.recheck` and
`JlcpcbDatabaseManager.runDownload`.

**JSON.** `GET /api/v1/metrics/summary` (bearer token like the rest of `/api`) returns `{"summary": {...},
"counters": [{"name", "tags", "value"}]}`: the key counters and every counter and timer in Prometheus naming (timer
sums in seconds). `list_distributors` and `GET /api/v1/distributors` carry the same key counters as `metrics`:
`{"searches", "search_queries", "tool_calls": {tool: n}, "cache_added": {distributor: n}, "rate_limited_calls":
{distributor: n}, "cross_encoder_executions", "search_queries_by_type": {type: n}}` (`search_queries_by_type` is
`kina_search_queries_total` per `type`, sorted). They count since the first start against this database.

### 3.8 Field index

The field index (`part_index`, migration V14, section 8) splits a request into constraints on typed fields and
finds the cached Mouser and TME parts that can meet them with one SQL query. It is the foundation of the field-based
search (research `docs/research/field-search-2026-10-08.md`): it is always built and maintained, `shadow` compares it
with the cached-search path, and `augment` and `on` answer from it (section 3.2 "Field-first flow").

**SQL is a recall filter, Java is the judge.** The SQL of a request must keep every part the Java check keeps
(`PageCollector.Check.returnable`, section 3.2); it may keep more. Every candidate is still enriched, checked and
ranked as before. So every rule is at most as strict as the Java comparison of its kind: values get a slack on top of
the Java tolerance, a part that does not state an attribute is always kept (its column is NULL), a package KINA
cannot read is kept, and a comparator with words of its own (technology, form factor, connector type, LED and switch
words) is turned into the values it refuses over its vocabulary, so a value KINA does not know is kept. Values are
compared as bare columns against constants (`BETWEEN`, `>=`, `<=`, `=`), never as an expression over a value column
(an `abs(col - x)` test cannot use an index: 47 ms against 3.8 ms on 7.1 M rows).

**The rows.** One row per `cached_parts` row, built by `search.PartIndexRows` from the features the Java check reads
(`ParametricExtractor.features` of the enriched stored part): the family and its parent (`family_path`), polarity,
subtype, the package as its normalised key (`Recognizers.packageKey`, imperial; never the raw string), whether it is
readable, LED or PLCC class and can size, mounting (NULL for a hybrid USB part), technology, dielectric (lower
case), form factor, elements, the SI values of the numeric attributes (rounded to 9 significant digits: the extractor's
doubles carry floating-point noise), the specification voltages (`voltages_v`: the part's specification voltages, else
its voltage), the connector and USB fields (`usb_type` as the part states it or as its connector type implies,
`usb_class` the speed class of its standard with `USB 3.x` without a generation as 4, `pin_configuration` as stated),
the fan, LED and switch attributes in `attrs` (JSONB; width and length of a frame or body as `*_min`, `*_max`), the
normalised MPN and `search_text` (the part's normalised text, MPN, manufacturer and distributor part number). Where a
numeric attribute is stored is declared on the `PartAttribute` constant (`@Indexed(column = "capacitance_f")` or
`@Indexed(column = "attrs", keys = "airflow")`), with the column of its condition where it has one
(`@Indexed(column = "impedance_ohm", condition = "impedance_test_hz")`).

**The columns are declared once** (v0.16, review A5). The typed columns are those the `@Indexed` declarations name,
with their `type` (`IndexColumn.declared()`: the rule columns of `ConstraintKind`, the value and condition columns of
`PartAttribute`); `PartIndexSql` lists only the structural ones (identity, `extractor_version`, `indexed_at`,
`in_stock`, `family_path`, `policy_family`, `subtype`, the package's readable flag, class and can size, `attrs`, `mpn`,
`search_text`). `Indexed.ColumnType` names each type in PostgreSQL (the parameter cast) and in SQLite, so the write
statement and the SQLite table of the LCSC sidecar (`SqlitePartIndex`) are derived from the same list; a declared
column is read from the `PartIndexRow` component of its name in camel case (`package_key`: `packageKey()`) or from its
value map. `PartIndexSchemaTest` compares V14 and V16 (`information_schema.columns`, name and type) and the SQLite
table with that list in both directions.

**The rules.** Each `ConstraintKind` that can exclude a part (hard for some family, a rating, or on the ladder)
declares its rule with `@Indexed` next to `@Relax` and `@Match`: the column (empty: the column of the kind's measure,
`ConstraintKind.indexMeasure`), the predicate, the relative `slack` or absolute `margin`, and for `IN_COMPATIBLE` the
`vocabulary` its comparator runs over; or `javaOnly` when the comparison stays in Java. Soft kinds and preferences
have no rule (they rank, they never exclude). `FieldQueryBuilder` dispatches on the declared predicate only (v0.16,
review A4): the request's value of each column of the rule is `ConstraintKind.indexWanted` (by default the stated
value, for a measure its value and condition; a kind whose column holds another form overrides it: the sorted sides of
a frame or body, a USB speed class, a canonical pin configuration, the form factor class of a hard package), and an
`IN_COMPATIBLE` rule runs the kind's own comparator `ConstraintKind.refuses` (by default its `grade` is negative) over
the declared `Indexed.Vocabulary` (`MatchContext.vocabulary`): a closed vocabulary (the families) becomes the values
it accepts, an open one the values it refuses. `everyPredicateIsTheFormOfItsDeclaration` checks that every predicate
the builder emits is the form of its kind's declaration and that every form is reached. The rule of a
rating whose general strategy is `BELOW_SPEC` (`VOLTAGE_RATING`, `CURRENT`, `POWER`, `TEMPERATURE`, `LIFETIME`...)
never filters: it only orders the candidates (group `R` below), so the Java check sees the parts below spec, excludes
them and counts them.
`IndexTableDocumentationTest` checks this table against the declarations and that every kind that can exclude a part
has a rule or is Java only.

| Kind | Column | Type | Rule (NULL always kept) |
|---|---|---|---|
| `TYPE` | `family` | text | IN_COMPATIBLE |
| `POLARITY` | `polarity` | text | EQUAL |
| `VALUE` | `capacitance_f`, `resistance_ohm`, `inductance_h`, `impedance_ohm`, `impedance_test_hz`, `frequency_hz` | float8 | RANGE, slack 0.015 |
| `EXACT_VOLTAGE` | `voltages_v` | float8_array | ARRAY_ANY, slack 0.025 |
| `LOAD_CAPACITANCE` | `capacitance_f` | float8 | RANGE, slack 0.015 |
| `PACKAGE` | `package_key` | text | PACKAGE, margin 0.25 |
| `MOUNTING` | `mounting` | text | EQUAL |
| `TECHNOLOGY` | `technology` | text | IN_COMPATIBLE |
| `FORM_FACTOR` | `form_factor` | text | IN_COMPATIBLE |
| `ELEMENTS` | `elements` | int2 | ABSENT |
| `FAN_TYPE` | `attrs.fan_type`, `attrs.fan_supply` | text | JSONB_CONTAINS |
| `FRAME_SIZE` | `attrs.frame_min`, `attrs.frame_max` | float8 | RANGE, margin 0.55 |
| `LED_TYPE` | `attrs.led_type` | text | IN_COMPATIBLE |
| `COLOUR` | `attrs.colour` | text | IN_COMPATIBLE |
| `WAVELENGTH` | `attrs.wavelength` | float8 | RANGE, margin 10.5 |
| `SWITCH_TYPE` | `attrs.switch_type` | text | IN_COMPATIBLE |
| `CONTACTS` | `attrs.contacts`, `attrs.contacts_form` | text | JSONB_CONTAINS |
| `SWITCH_FUNCTION` | | | Java only |
| `TERMINATION` | `attrs.termination` | text | IN_COMPATIBLE |
| `SWITCH_SIZE` | `attrs.size_min`, `attrs.size_max` | float8 | RANGE, margin 0.55 |
| `HOLE_DIAMETER` | `attrs.hole_diameter` | float8 | RANGE, margin 0.15 |
| `SWITCH_POSITIONS` | `attrs.switch_positions` | int2 | JSONB_CONTAINS |
| `ILLUMINATION` | `attrs.illuminated` | bool | JSONB_CONTAINS |
| `USB_TYPE` | `usb_type` | text | EQUAL |
| `PIN_CONFIGURATION` | `pin_configuration` | int2 | EQUAL |
| `USB_STANDARD` | `usb_class` | int2 | GTE |
| `CONNECTOR_TYPE` | `connector_type` | text | IN_COMPATIBLE |
| `POSITIONS` | `positions` | int2 | EQUAL |
| `PITCH` | `pitch_mm` | float8 | RANGE, margin 0.035 |
| `GENDER` | `gender` | text | EQUAL |
| `ORIENTATION` | `orientation` | text | EQUAL |
| `DIELECTRIC` | `dielectric` | text | EQUAL |
| `TOLERANCE` | `tolerance_pct` | float8 | LTE, margin 0.000001 |
| `TCR` | | | Java only |
| `ESR` | | | Java only |
| `DCR` | | | Java only |
| `SPEED` | `attrs.speed` | float8 | RANGE, slack 0.16 |
| `BEARING` | `attrs.bearing` | text | JSONB_CONTAINS |
| `LENS` | `attrs.lens` | text | JSONB_CONTAINS |
| `VIEWING_ANGLE` | `attrs.viewing_angle` | float8 | RANGE, margin 15.5 |
| `COLOUR_TEMPERATURE` | `attrs.colour_temperature` | float8 | RANGE, margin 300.5 |
| `FORCE` | `attrs.force` | float8 | RANGE, slack 0.21 |
| `VOLTAGE_RATING` | `voltage_v` | float8 | GTE, slack 0.000001 |
| `CURRENT` | `current_a` | float8 | GTE, slack 0.000001 |
| `MAX_CURRENT` | `current_a` | float8 | LTE, slack 0.000001 |
| `SATURATION_CURRENT` | `isat_a` | float8 | GTE, slack 0.000001 |
| `POWER` | `power_w` | float8 | GTE, slack 0.000001 |
| `TEMPERATURE` | `max_temp_c` | float8 | GTE, slack 0.000001 |
| `LIFETIME` | `lifetime_h` | float8 | GTE, slack 0.000001 |
| `MAX_DCR` | `dcr_ohm` | float8 | LTE, slack 0.000001 |
| `AIRFLOW` | `attrs.airflow` | float8 | GTE, slack 0.000001 |
| `STATIC_PRESSURE` | `attrs.static_pressure` | float8 | GTE, slack 0.000001 |
| `NOISE` | `noise_dba` | float8 | LTE, slack 0.000001 |
| `FORWARD_VOLTAGE` | `attrs.forward_voltage` | float8 | LTE, slack 0.000001 |
| `LUMINOUS_INTENSITY` | `attrs.luminous_intensity` | float8 | GTE, slack 0.000001 |
| `LUMINOUS_FLUX` | `attrs.luminous_flux` | float8 | GTE, slack 0.000001 |
| `SWITCH_VOLTAGE` | | | Java only |
| `IP_RATING` | | | Java only |
| `LIFE` | `attrs.life` | float8 | GTE, slack 0.000001 |
| `ROWS` | `rows_count` | int2 | EQUAL |

Predicates: `RANGE` is `col BETWEEN x - |x| (slack + r) - margin AND x + |x| (slack + r) + margin`, where `r` is
`Indexed.ROUNDING_SLACK` (1e-8, relative: the writer rounds every value to `Indexed.SIGNIFICANT_DIGITS`, 9, so a
stored value differs from the part's by at most 5e-9 of it; until 0.15 an absolute 1e-12 widened every range, the
whole of a 1 pF value); `GTE` a minimum
`col >= x (1 - slack)`, for a rating also `OR col <= 0` (a part value of 0 or less is never below spec); `LTE` a maximum
`col <= x (1 + slack) + margin`; `EQUAL` an equality (dielectric in lower case); `IN_COMPATIBLE` the family as a closed
set (`family = ANY(compatible families)`, `ComponentFamily.compatible`), every other kind as the vocabulary values its
comparator refuses (`col <> ALL(refused)`); `ARRAY_ANY` an empty array or one element in the range; `JSONB_CONTAINS` an
`attrs` key absent or equal (`attrs @> {key: x}`); `PACKAGE` `package_key = key(x) OR NOT package_readable`, a can size
within the margin, and an LED size never compared with a PLCC package; `ABSENT` the column NULL (a single-element
request against arrays and networks). The predicates of the ratings (`R`) and of the soft kinds (`S`) are rendered in
the `ORDER BY` only (`CASE WHEN <stated> AND <predicate> THEN 1 ELSE 0 END`, summed), never in the `WHERE` clause.

**The query** (`search.field.FieldQueryBuilder`, `FieldQuery`). From the parsed request and `ConstraintPolicy` the
builder makes ordered groups: `H` (never relaxed: `distributor`, `in_stock`, and every kind whose strategy for the
request's family is `NEVER`, including `elements`), `R` (the stated ratings whose general strategy is `BELOW_SPEC`:
order only, `FieldQuery.ratings()`, `Role.orderOnly()`; the same with and without `allow_below_spec`), `L1..Ln` (one
group per stated ladder kind, in `@Relax(order)`: dielectric, package where
it is not hard, tolerance, orientation, then the fan, LED and switch kinds) and `K` (free text: every keyword must
match; in PostgreSQL every keyword is a substring, `search_text LIKE '%k%'`, served by the trigram GIN index, the way the
ranker's lexical score finds a keyword (a substring of the part's text: `0805` is found in `C0805`; a word prefix on
`search_tsv` would be stricter); in SQLite a keyword of 3 or more letters and digits is an FTS5 `MATCH` on the trigram
table, which has the same substring semantics; the requested part numbers are MPN prefixes, `mpn LIKE 'p%'`, also
served by the trigram index). The relaxation drops whole groups: first `K`, then `L1`, then `L1, L2`... `H` is never
dropped; `R` and `S` are in no step's filter; the last step holds `H` only, the superset of every part the Java check
returns, below-spec parts included. Free text is a ranking signal
(never in the grade): with `K` in the step the superset is required for the parts that state every keyword the way the
lexical score finds it and carry a requested part number as an MPN prefix. The query returns
`distributor, part_number, confirmed` ordered by whether the part states the requested family (`FieldSql.familyKnown`:
a row of unknown family last; it states nothing the request asks for beyond, at most, a rating, and ordered by the
ratings first, 28 V filament lamps filled the 100 rows of `10uF X7R 0805 25V` at TME ahead of every capacitor,
validation 2026-12-28; the stated-only form states the family, so its rows stay first), then by the requested ratings
(`FieldSql.rated`: per rating 2 when the part
states it and meets it, 1 when it does not state it, 0 when it is below spec) descending, then by `confirmed` (the
part states every column the step compares) descending, then by the soft kinds, then by key (the LCSC dialect
orders differently, section 9.3), at most
`kina.search.field-index.max-candidates` (100) rows: confirmed parts first, a part below spec last, so it takes a
place only when the limit leaves room, and it then reaches the Java check, which excludes and counts it (a first
order of `confirmed` with the ratings in it filled the 100 rows of `mosfet 55V SOT23` at TME with 83 parts below
spec, validation C2). **The stated-only form** (`FieldSql.statedOnly`; one renderer, the two forms differ only in the
branch that keeps an unstated column, `FieldSql.orUnstated`; review A9) selects the first tier of the dialect's
order: every predicate of the step stated and matching, the ratings stated (SQLite, whose order counts a stated rating)
or stated and met (PostgreSQL, `PostgresFieldSql.STATED`). It is the form an index can seek: the superset form's
`col IS NULL OR col BETWEEN` cannot use the partial value indexes of V14 (`WHERE col IS NOT NULL`), PostgreSQL reads
the family through `part_index_fam_idx` and filters (review A8, `PartIndexPlanTest`: `EXPLAIN` on 40 000 rows in both
databases). `PartIndexRepository.query` therefore runs the stated-only form first; when it fills the limit, those are
exactly the superset form's first rows in the same order (the first tier sorts first and the rest of the order is the
same), checked by `PartIndexPlanTest` and for every query and step of the superset test; otherwise the superset form
runs. A query with `min-version` rows of an older extractor takes the superset form directly. The SQLite form
(`SqliteFieldSql.CONFIRMED`, section 9.3) is used the same way by the LCSC typed path. The soft kinds the
request states (group `S`, `FieldQuery.soft()`: a `SOFT` kind with a rule in the table below, today only `ROWS`) are
never in a step's filter, so they never exclude a part; a part that states a matching value orders before one that
does not, so a cut at the limit keeps the better parts (validation 2026-10-09: a `2x3` female header with more stock
came before the `1x6` ones a `1x6` request names). `preferencesNeverReachSqlAndSoftKindsNeverFilter` checks it. `PostgresFieldSql` and `SqliteFieldSql`
render the same predicates; SQLite stores arrays and `attrs` as JSON text and matches free-text words with FTS5
`MATCH` on the trigram table of the JLCPCB file joined by `fts_rowid` (`SqlitePartIndex` creates and fills that form;
the LCSC typed table is phase B).

**Candidate cap** (`kina.search.field-index.max-candidates`, default 100, `KINA_FIELD_INDEX_MAX_CANDIDATES`). It is
the SQL recall limit: the number of keys one field query returns, and the ranking stage checks and ranks at most that
many in-stock parts per distributor (`RankingService.capped`, in list order; a requested part listed without stock is
always kept; the parts after the cap are neither checked nor counted). The field paths list the parts received live
and the cached list first (`FieldFirstSearch`, `augment`), so a cut only drops index candidates; the cached-search
lists hold at most a fetch window (50) and are never cut. **Chunked loading** (v0.16, review B2): the keys are cheap,
the parts are not (each one is loaded, enriched, checked and ranked, about 1.6 ms per part on the validation host), so
`FieldFirstSearch` loads, enriches and checks them in chunks of `max(2 x max_results, 20)` in index order
(`FieldRelaxation.chunk`) until the step has enough, the first chunk always: a request whose cached list is enough
still sees the index's first chunk, so the parts cached under other phrasings compete in the ranking (the ranker sees
the cached list and the chunks read).
The checks are made once per request (`PartChecks`, carried by the request and handed to the ranking in
`RankOptions`): a part the retrieval checked is not checked again by the ranker, for the same part instance and query
only (a part received again, with fresh stock, is checked again); the features of a part are read once per request
for the check, the assessment and the ladder test alike. Measured on the production cache (validation 2026-10-09,
Mouser, cached, median of 40 warm runs, `max_results` 10; `docs/research/field-search-validation-2026-10-09.md`
section 10): `10uF X7R 0805` 53 to 58 ms in `on` against 49 ms in `off`, `100nF X7R 0603 50V MLCC` 58 to 64 against
49 ms (the first chunk adds 7 parts the cached list does not hold), `10uH inductor 0805` 42 to 48 against 41 ms
(v0.15.1: 198 against 66 ms, 3 times); a request without a cached list that the index answers (`4.7k 1% 0603
resistor`, one chunk of 20) 28 ms.

**Writing and consistency.** Every write of a payload goes through one method of `PartCacheRepository` (`upsertAll`,
`upsertListed` and `updateStock`, the stock refresh and the part-number lookup): it computes the index rows before its
transaction (extraction is the expensive part) and writes them in the same transaction as the payloads, under a
savepoint: an index failure is logged and never fails the cache write. `markSoldOut` copies `in_stock = false` to the
index row in its transaction (also under a savepoint); a purge deletes the index rows by the foreign key cascade.
The row is inserted from the `cached_parts` row (`INSERT ... SELECT ... FROM cached_parts`), so the index never holds
a part the cache does not; an unchanged row is not rewritten (`IS DISTINCT FROM`, which ignores `indexed_at` and
`payload_md5`).

**When a row is current** (since 0.15.1, migration V16). Both tables carry `metadata_md5`, the hash of the stored
metadata (`cache.PartMetadataHash`: the payload keys `distributor`, `distributorPartNumber`, `manufacturer`,
`manufacturerPartNumber`, `description`, `category`, `packageName`, `attributes` and `extra`, with object keys sorted
and numbers in one form; never stock, prices, minimum order, URLs or `fetchedAt`). The writer of `cached_parts` stores
the hash of the payload it writes; the index row stores the hash of the part it was built from (computed from that
part, never from the cache row at insert time, so a payload written between the build and the write leaves the row
visibly stale). A row is current when it was written by the running extractor (`extractor_version` >=
`ParametricExtractor.INDEX_VERSION`), its `metadata_md5` equals the cache row's, and its `in_stock` equals the cache
row's. A stock refresh rewrites stock, prices and `fetchedAt` only: the hash does not change, so the row stays current
and is not rewritten (only a changed `in_stock`); new metadata from a part-number lookup re-indexes the part in the
same write. `payload_md5` (V14) is kept, informational only: the md5 of the payload when the row last changed. In
0.15.0 a row was current only for `md5(payload::text)`: every stock refresh made its rows stale, `isComplete` turned
false and every `on` search took the cached-search path (`kina_field_fallbacks_total{reason="incomplete"}`) until a
restart.
`INDEX_VERSION` is bumped by hand when extraction changes; `IndexVersionTest` hashes the extraction and the index rows of
the evaluation set and fails when they change without a bump (the expected hash, `INDEX_FINGERPRINT`, sits next to the
version). `kina.search.field-index.min-version` makes rows of an older extractor count as unknown in every rule but the
family.

**Re-index and coverage.** `PartIndexReindexer` runs once in the background after `ApplicationReadyEvent`
(`kina.search.field-index.reindex-enabled`, default true; never blocks startup) and then as a **sweep** every
`kina.search.field-index.reindex-interval` (default `1h`, `KINA_FIELD_INDEX_REINDEX_INTERVAL`; one run at a time). A
run first fills the metadata hashes of rows written before V16: `PartCacheRepository.backfillMetadataHashes` hashes
each payload whose `metadata_md5` is NULL (500 rows at a time, only that column, and only while the payload is the one
hashed), then `PartIndexRepository.backfillMetadataHashes` copies the cache's hash to every index row without one that
was built from the payload the cache holds now (`payload_md5 = md5(payload::text)`): no extraction. Then it reads
`cached_parts` in key order, 500 rows at a time (`reindex-batch-size`), selects the rows whose index row is missing or
not current, in stock or sold out, enriches them and writes their rows; a payload that cannot be read gets a
placeholder row (no attributes), as the cache path never serves it either. It logs one INFO line with the counts and
counts `kina_field_index_reindexed_total`; the rows a sweep rewrites also count
`kina_field_index_sweep_repaired_total`, which should stay 0 (every cache write keeps its rows current; a non-zero
value names a write path that does not). `PartIndexRepository.coverage()` compares, per distributor, the
`cached_parts` rows with the current index rows, from the stored hashes, versions and stock flags only (the covering
indexes `cached_parts_index_state_idx` and `part_index_state_idx` of V16; no payload is read); a distributor is
**complete** when every cached part has one (`isComplete`, recomputed at most every 30 s; a cache write does not drop
the snapshot, as the rows it writes are current by construction; the re-index does). Until then
a caller must not answer from the index for that distributor and keeps the cached-search path, so no cached part
becomes unreachable while the index is built or rebuilt. `list_distributors` reports
`field_index: {mode, rows, stale, version, reindexing, incomplete, journal_rows}` (`journal_rows`: the rows of the
phrase journal `distributor_phrases`, omitted when it cannot be read).

**Modes** (`kina.search.field-index.mode`). Each mode is one `FieldIndexStrategy` bean (`FieldIndexStrategies.Off`,
`Shadow`, `Augment`, `On`; review B3), which `CachedDistributorRetriever` picks by the configured mode; the
cached-search path they share is `CachedSearchPath`. `off` (default): no search reads the index (it is still written and
re-indexed). `shadow`: after each Mouser or TME retrieval, `FieldSearchShadow` runs the field query in the background
and compares it with the parts the cached-search path holds: the candidates of the unrelaxed step, their overlap with
those parts, and the parts the Java check keeps that the most relaxed step would drop (must be 0); logs at DEBUG (WARN
with the part numbers when a part would be dropped) and counts `kina_field_shadow_queries_total{outcome}` (`ok`,
`dropped`, `incomplete`, `failed`), `kina_field_shadow_candidates_total` and `kina_field_shadow_dropped_total`. The
search result never changes. `augment` adds the field candidates to a cached list and `on` is the field-first flow with
the phrase journal (section 3.2 "Field-first flow"); both fall back to the cached-search path whenever the index is
not complete for the distributor (`isComplete`), on any SQL error and for a request the index cannot answer.

**Cache preservation.** V16 only adds the nullable `metadata_md5` columns and two covering indexes; the job after
startup writes only `cached_parts.metadata_md5` (every other column stays byte-identical, checked by
`CachePreservationMigrationTest` without that column). V15 only creates the `distributor_phrases` table and its index (the journal, section 3.2): no
`cached_parts` or `cached_searches` row is read, changed or deleted by it or by the journal backfill, and the
cached-search path keeps writing `cached_searches` in every mode. V14 only creates the `pg_trgm` extension (`CREATE EXTENSION IF NOT EXISTS`), the `part_index`
table (with a foreign key to `cached_parts` that cascades deletes and key changes to the index rows, so it never
blocks a write to the cache) and its indexes;
it never reads, modifies, re-keys or deletes `cached_parts` or `cached_searches` rows. The re-index only reads the
cache. `CachePreservationMigrationTest` loads rows in the V1 and V13 shapes, migrates to V14, re-indexes, and checks
that both tables are byte-identical and every row is covered. A part whose index columns are NULL (a blank LCSC
description, a Mouser part without a package) is kept by every rule and stays reachable through the cached-search
lists as before.

**The superset test.** `FieldQuerySupersetTest` caches and indexes every candidate of the evaluation set and the parts
of the recorded LED, switch, fan and power-resistor searches (3 130 parts, 911 of them read poorly), and checks for
every query (the 41 evaluation queries, the recordings and extra queries) and every step, that every part the Java check
keeps with `allow_below_spec` (a superset of what it keeps without; and that misses no ladder kind still in the step,
and, with free text in the step, states every keyword and a requested part number) is returned, in both dialects, that
both dialects return the same rows, that no step holds a rating predicate, that the SQLite stated-only rows are the
confirmed rows of the superset form, and that the first rows `PartIndexRepository.query` returns (stated-only first)
are the superset form's. The free-text steps (36 of them, 289 expected parts) hold for the substring rule above.

### 3.9 Audit log

KINA records who searched for what, and for which project (package `audit`, migration V17, section 8).

**The project name.** Every search and part lookup on every channel takes an optional `project`: the name of the
project the parts are for. `domain.ProjectName` is the one place with the rule. The value is trimmed and inner
whitespace is collapsed to one space. It has 1 to 100 characters after that. Control and format characters are
refused. A blank value is the same as none. The stored `project` keeps the spelling. `project_key` is its lower case
and is used for grouping. `project` never changes results, cache keys, parsing or ranking (section 3.1).

| Channel | Where `project` is given |
|---|---|
| MCP | `search_parts`, `search_parts_batch` (one per call, for all queries) and `get_part` |
| REST | the query parameter `project` on search, batch search (not in the body) and the three lookup forms |
| Web | the "Project" field of the Search tab |

Responses echo the normalised name as a top-level `project` in `SearchResponse`, `BatchSearchResponse` (and each of
its results) and `PartLookupResponse`. The field is omitted when there is none. The REST lookup body is a
`PartResponse` and has no `project`.

**Configuration** (`kina.audit`, section 10):

- `enabled` (`KINA_AUDIT_ENABLED`, default `true`). `false`: nothing is written.
- `require-project` (`KINA_AUDIT_REQUIRE_PROJECT`, default `false`). `true`: a search or lookup without a `project` is
  refused. MCP returns a tool error that starts with `project is required:`. REST returns 400
  `urn:kina:problem:validation` with the same message. The web form shows the message and does not search. Production
  runs with `true`.
- `retention` (`KINA_AUDIT_RETENTION`, default `forever`). A duration such as `365d`. `audit.AuditMaintenance` deletes
  older `query_audit` rows every 6 hours. `user_projects` is never purged. A malformed, zero or negative value fails
  startup.

**What is recorded.** `QueryAuditService` is the one place that writes. The entry points call it around the search.
`query_audit` gets one row per request. A batch gets one row per query, and the rows share a `batch_id`. A row holds
the time, `user_id`, `token_id`, the OAuth client of the token (`client_id`, looked up in `access_tokens`), `channel`
(`mcp`, `rest`, `web`), `operation` (`search`, `batch`, `lookup`), `project`, `project_key`, the query or part number
(a search query is cut at 1 000 characters), the request options, the duration, and the outcome:

- `ok`: the request ran. A lookup that finds nothing is `ok`, with a `reason`.
- `error`: the request failed. `error` holds a distributor error code or an exception class name, never a message.
- `rejected`: the request was refused before it ran (for example an invalid or missing project, or a bad parameter).
  Such a row has no project.

`results` (JSONB) is keyed by distributor. A search stores `{returned, cache, live_calls, error}`. A lookup stores
`{found, cache, error, reason, returned}`. A row never holds parts, prices, e-mail addresses, tokens or other secrets.
`user_id` and `token_id` have no foreign key, so a row outlives a deleted user or token. Names are read from `users`
by join.

`user_projects` is the register of who worked on what: one row per user and `project_key`, with the last spelling,
`first_seen_at`, `last_seen_at` and the number of requests. Rows of `query_audit` with a user and a project raise it,
in the same transaction. A request without a project is audited but does not touch the register.

The write is synchronous, after the response is built. A failed write never fails the request. It logs the exception
class only and counts `kina_audit_write_failures_total`. No project name or query is logged by the audit code.

**Reading it.** The Status tab (section 6) shows a "Projects" card (the register and the number of requests without a
project) and a "Recent requests" card (the newest 50 audited requests, filtered with `?project=` (case-insensitive)
and `?user=` (the shown name)). Every signed-in user sees them; there is no separate auditor role. A user name that is
an e-mail address is shown as `user` and the first 8 characters of the user id (`QueryAuditRepository.shownUser`, also
used for the gauges); a failed read shows a short message instead of the card. Prometheus gets the user and project gauges (section 3.7). Operators read the tables with SQL
([OPERATIONS.md](OPERATIONS.md#audit-log)). `list_distributors` and `ping` are not audited.

## 4. MCP tools

Server name `kina`, version from the build. Tools (JSON Schema generated from the method
parameters; descriptions are read by the LLM, keep them precise):

| Tool | Parameters | Returns |
|---|---|---|
| `search_parts` | `query` (string, required), `max_results` (int 1..50, default 10, per distributor), `distributors` (array of `LCSC\|TME\|MOUSER`, default all configured), `bypass_cache` (bool, default false: skip cache lookup, still refresh the cache), `quantity` (pieces to order, default 1, section 3.4), `detail` (`compact` default, `full`), `allow_below_spec` (bool, default false, section 3.4 "Below spec"), `project` (string, optional, section 3.9) | `SearchResponse` |
| `search_parts_batch` | `queries` (array of `{query, max_results, quantity}`, 1..20), `distributors`, `bypass_cache`, `detail`, `allow_below_spec`, `project` (one per call) | `{ "project": ..., "results": [SearchResponse...] }` |
| `get_part` | `distributor` (case-insensitive), `part_number` (distributor part number, or the MPN; spaces are tried as hyphens, then removed: `HCMA0703 2R2 R` -> `HCMA0703-2R2-R`, `HCMA07032R2R`; characters a distributor refuses are dropped, and a TME `E_INPUT_PARAMS_VALIDATION_ERROR` on `symbols[]`/`mpns[]` is `not_found`), `bypass_cache`, `quantity`, `detail` (`full` default: every attribute; `compact`), `project` (optional, section 3.9) | `PartLookupResponse` `{project, found, distributor, part_number, cache, error, reason, identity, part}`; `found: false` instead of a tool error with `reason` `not_found` (unknown), or with `error` (and `reason` null) when the lookup failed. `reason` `out_of_stock`: listed without ships-now stock; `identity` `{part_number, manufacturer, mpn, description}`, and, when the distributor gives the part's data, `part` with `stock` 0, prices as listed and `availability.status` `out_of_stock` (`found: true`: the part number was requested explicitly, section 2); a Mouser catalogue part without a Mouser part number (`N/A`) has the identity only (`found: false`). The listed part is cached with `in_stock = false` and never served from the cache. Lookup per distributor: Mouser one `Exact` part-number search, matched by Mouser number then MPN after normalisation (upper case, letters and digits only; Mouser itself answers `ERA6AEB5361V` with `667-ERA-6AEB5361V`); TME `/products?symbols[]=`, on a miss once more with `mpns[]` (as written and normalised; TME matches `manufacturer_symbols` exactly); LCSC `"LCSC Part"`, on a miss the `"MFR.Part"` trigram index with 3-character chunks of the normalised MPN at the three phases, compared after normalisation (most stock first) |
| `list_distributors` | none | `DistributorStatusResponse`: per distributor `configured`, `available`, `detail` (LCSC: JLCPCB file, part count, source date, download state), `uses_cache`, `cached_parts`, `max_results_per_search`, `jlcpcb{..., field_index{enabled, available, version, rows, built_at, building}}` (LCSC, section 9.3); `quota{minute{used, limit}, day{used, limit}, throttled_until}` (Mouser and TME only, omitted for LCSC; section 3.7 "API quota"; `throttled_until` is null when no rate limit is running); `cache{ttl, parts, fresh_parts, searches, oldest_fetch}`; `ranking{mode, cross_encoder_enabled, ready, model, model_variant, model_revision, model_dir, threads, avg_latency_ms, last_error, max_candidates, weight, timeout}`; `metrics{searches, search_queries, tool_calls, cache_added, rate_limited_calls, cross_encoder_executions, search_queries_by_type}` (section 3.7); `field_index{mode, rows, stale, version, reindexing, incomplete, journal_rows}` (section 3.8, omitted when it cannot be read). Never calls the Mouser/TME APIs |
| `ping` | none | `{"status":"ok","version":"<build version>"}` (wiring/health check, already implemented) |

The descriptions are sent to the model on every connection, so they stay short summaries: `search_parts` about
2,700 characters at most (what it does and how to write a query; ratings are minimums, hard constraints are never
relaxed, packages are imperial; an empty list or one where every part is unverified comes with a hint; part numbers in
the query; how to judge a part by `match`, `mismatches` and `unverified`; the per-distributor counts; `quantity`,
`detail`, the 2-minute rate-limit wait and the cache with `live_calls`), the other tools under 1,000. `search_parts` and `get_part` end with "Field reference: docs/API.md in the KINA repository": the field
reference, vocabulary, connector details and status values live in `docs/API.md`, not in the descriptions.
`McpToolsIntegrationTest` and the e2e `mcp` suite check the key phrases and the sizes.

`project` is optional in the schema of the three tools. Its description asks the model to pass it on every call, and
`search_parts` says the same in one sentence. The tool methods also take the MCP transport context to read the caller
(section 6); it is not part of the tool schema.

`SearchResponse` JSON (snake_case):

```json
{
  "query": "10uF X7R 0805",
  "parsed": {"family": "capacitor", "capacitance": "10uF", "dielectric": "X7R", "package": "0805", "keywords": []},
  "query_understood": true,
  "ranking": "blended",
  "ranking_note": null,
  "currencies": ["EUR"],
  "distributors": [
    {
      "distributor": "MOUSER",
      "total_results": 113,
      "fetched": 50,
      "returned": 10,
      "cache": "hit",
      "error": null,
      "parts": [
        {"rank": 1, "match": 1.0, "distributor": "MOUSER", "part_number": "603-CC0805MKX77BB106",
         "manufacturer": "YAGEO", "mpn": "CC0805MKX7R7BB106", "description": "...",
         "stock": 76689, "stock_as_of": "2026-10-06T09:12:44Z", "min_order_qty": 1, "order_multiple": 1,
         "prices": [{"qty": 1, "unit_price": 1.40, "currency": "EUR"}, {"qty": 10, "unit_price": 0.853, "currency": "EUR"}, {"qty": 50, "unit_price": 0.631, "currency": "EUR"}],
         "availability": {"status": "in_stock", "note": "Ships now from stock."}, "lifecycle": "active",
         "datasheet_url": "...", "product_url": "...",
         "attributes": {"Capacitance": "10uF", "Dielectric": "X7R", "Package": "0805", "...": "..."}}
      ],
      "fallback_query": null,
      "rate_limit_waited_ms": 0,
      "distributor_query": null,
      "excluded_by_constraints": 0,
      "excluded_by_constraints_detail": {},
      "excluded_below_spec": 0,
      "excluded_below_spec_detail": [],
      "out_of_stock_matches": 0,
      "query_terms_dropped": [],
      "constraints_relaxed": [],
      "exact_matches": 7,
      "requested_part_found": null
    }
  ]
}
```

Response-level fields: `project` (the request's project, section 3.9; omitted when none), `query_understood` (false when nothing typed was recognised, section 3.4 "Keyword-only
queries"; then `hint` says what to change, every `match` and `exact_matches` is null), `hint` (also, for an understood
query, when distributors returned nothing: which hard constraints could not be met there, section 3.2 "Empty after the
hard set"; omitted otherwise),
`currencies` (the distinct price currencies of the returned parts, sorted; LCSC USD, TME and Mouser EUR; KINA never
converts prices). Responses carry no distributor notices; the web footer shows them (section 3.2 "Attributions").

**Detail** (`ResponseDetail`, `detail`): `compact` (default for the searches; `get_part` and its REST endpoint default
to `full`) returns per part `rank`, `match`, `below_spec` (only when true), `mismatches` and `unverified`
(omitted when empty), `distributor`, `part_number` (the distributor's number), `manufacturer`, `manufacturer_id` (the
distributor's own manufacturer id as it provides it: TME only, omitted when absent), `mpn`, `description`, `stock`,
`stock_as_of` (the part's `fetchedAt` to the second, both levels), `stale` (only when true: stock and prices older
than `kina.cache.ttl` that could not be refreshed, section 3.2 "Cache model"), `min_order_qty`,
`order_multiple`, `prices` (3 brackets), with `quantity` > 1 `ordered_quantity`, `unit_price_at_quantity` and
`total_price`, `availability`, `lifecycle`, `datasheet_url`, `product_url` and only the canonical attributes
(`ParametricExtractor.CANONICAL_KEYS`, computed with `extract`, so raw duplicates such as TME `Operating voltage`,
`Case - inch`, `Case - mm` are left out). `full` adds `score`, `category`, `package`, `photo_url`, every distributor attribute
and `extra` (TME `product_status`, `category_id`, `packing`, `price_type`, `tax_rate`; Mouser compliance and lifecycle
fields; LCSC library type), and always the order fields. Fields a level leaves out are omitted from the JSON (null
`category`, `package` and `photo_url` are omitted in `full` as well).

**Availability** (every part): `{"status", "note"}`, the stock situation only: status `in_stock`, `low_stock` (stock
below `kina.search.low-stock-threshold`, default 10, or below twice the quantity), `limited` (stock below `quantity`),
`last_units` (no restocking: TME `AVAILABLE_WHILE_STOCKS_LAST`, Mouser end of life / obsolete / NRND),
`special_order` (TME `ONLY_FOR_SPECIAL_ORDER`, `CANNOT_BE_ORDERED`), `external_warehouse` (TME), `out_of_stock`
(stock 0: a part requested explicitly by its part number and listed without stock, section 2) or `stale` (stock and
prices older than `kina.cache.ttl`, the part's `stale` flag; the note says when they were last confirmed and the last
known stock, then the other notes); the note is plain
sentences (TME `HARDLY_AVAILABLE` as a supply warning, `MOQ_VALID_WHILE_STOCKS_LAST`, `DANGEROUS`/`OVERSIZED`, the
Mouser maximum order quantity when it is below the quantity; with `full` also TME `NEW`/`PROMOTED`, the Mouser
lifecycle and reel option, the JLCPCB library type Basic/Preferred/Extended). `supply_constrained` is no longer an
availability status: it is a `lifecycle` (section 3.4).

`cache` is `hit`, `partial`, `miss`, `bypassed`, `not_applicable` or `stale` (the live search failed, `error` is set,
and the parts come from the query's expired cached list or the field index, section 3.2 "Cache model" and "Field-first
flow"). `fetched_live` (boolean: this search called the distributor, also when the call failed), `live_calls`
(integer: the distributor search calls this request made for the distributor, one per page and phrase, relaxed steps
and failed calls included, 0 when none and always 0 for LCSC; stock refreshes and direct part-number lookups are not
counted; `fetched_live` is always `live_calls > 0`) and `field_steps_tried` (integer: steps of the field query
evaluated, 0 on the cached-search path and for LCSC) are in every distributor entry; in the field-first
mode `hit` means answered from the cache with no call, `miss` asked the request's own phrase, `partial` a relaxed one.
`fetched`, `excluded_by_constraints`, `excluded_by_constraints_detail` (per hard constraint, each part under its first
conflict, `{"capacitance": 12, "package": 3}`; empty object when nothing was excluded), `excluded_below_spec`,
`excluded_below_spec_detail` (up to 5 of the `excluded_below_spec` parts, closest to the request first, each
`{"part_number", "mpn", "rating", "part_value", "requested"}`, e.g. `{"part_number": "65-EPC2218A", "mpn": "EPC2218A",
"rating": "voltage", "part_value": "80V", "requested": "100V"}`; the first failed rating of each part, the value as KINA
read it from the distributor's data; empty with `allow_below_spec`), `out_of_stock_matches` (null when unknown),
`query_terms_dropped`, `constraints_relaxed` (they replace the former `relaxed`), `exact_matches` (null when the query
was not understood), `requested_part_found` (section 3.4 "Requested part numbers") and `hint` (when the entry has no
parts for an understood query and no `error`, and when a requested part number is not among the parts) are described
in sections 3.2 and 3.4. `parsed` also carries `polarity` and `subtype` when stated or implied, `part_numbers` when
the query names part numbers, for a fan request `fan_type`, `fan_supply`, `frame_size`, `bearing` and
`fan_features` (section 3.4 "Fans"), for an LED request `led` (`colour`, `lens`, `type`, `orientation`; section 3.4
"LEDs") and for a switch request `switch` (`type`, `contacts`, `function`, `termination`, `size`, `hole_diameter`,
`positions`, `illuminated`, `illumination_colour`, `orientation`, `voltage_supply`; section 3.4 "Switches").

`rank` orders the list. `score` is the blend of rank-normalised scores (section 3.3), relative to the other candidates,
so the last of four exact matches can show `0.00`; a reader took that for "does not fit", so `score` is returned with
`detail: "full"` only (omitted in `compact`). `match` (0 to 1) says how well the part satisfies the stated typed
parameters (section 3.4 "Match grade"; 1.0 = every stated parameter matches; free-text words do not count); it is on
every search result part. Both are null (omitted) for `get_part`. `parsed.form_factor` is the form factor the request's
words name (`chassis`), omitted when none. `parsed.technology` is the recognised technology of a passive (omitted when absent); parts carry it as the
`Technology` attribute.
`total_results` is what the distributor reported for the query (in-stock where the API can filter),
`fetched` is every in-stock part KINA received for the query before any exclusion, `returned` is at most `max_results`
and at most `fetched - excluded_by_constraints - excluded_below_spec` (section 3.2 "Counts").
`distributor_query` is the distributor-specific phrase KINA sent instead of the user's text (connector queries,
section 3.2 "Distributor phrasing"), null when the text was sent verbatim. `fallback_query` is the shorter phrase actually
sent to the distributor when the first query found nothing (section 3.2), otherwise null. For a connector query
`parsed` also carries `connector`, e.g. `{"type": "female header", "gender": "female", "positions": 6, "rows": 1,
"pitch": "2.54mm", "orientation": "right angle"}` (unknown attributes omitted; absent for other queries). `rate_limit_waited_ms` is how long the distributor's fetch waited on rate limits
(section 3.6), 0 normally. The `search_parts` tool description tells the LLM that a rate-limited distributor can make
the call take up to two minutes.
`max_results` is clamped to `1..kina.search.max-max-results` (MCP; the REST API rejects out-of-range values with 400).
Tool parameter names are the Java parameter names (`-parameters`), so the tool methods use snake_case parameters.

## 5. HTTP API

| Method & path | Notes |
|---|---|
| `GET /api/v1/parts/search?q=&max_results=&distributors=LCSC,TME&bypass_cache=&quantity=&detail=&project=` | `SearchResponse`; `quantity` 1..10 000 000 (default 1), `detail` `compact` (default) or `full` |
| `POST /api/v1/parts/search/batch?project=` | `project` is a query parameter for the whole batch, not a body field; body `BatchSearchRequest` (snake_case: `queries[{query, max_results, quantity}]`, `distributors`, `bypass_cache`, `detail`), returns `{results: [...]}` |
| `GET /api/v1/parts/{distributor}/{*partNumber}?bypass_cache=&quantity=&detail=&project=`, `GET /api/v1/parts/{distributor}?part_number=&bypass_cache=&quantity=&detail=&project=` and `GET /api/v1/parts/lookup?distributor=&part_number=&bypass_cache=&quantity=&detail=&project=` | `PartResponse` (no `project` field; the name is recorded only); in the path form the part number is the rest of the path, so TME symbols containing `/` work unencoded (`%20` is a space, a `+` in a path is a plus sign); a percent-encoded `%` (`%25`), backslash (`%5C`) or slash (`%2F`) in a path is refused with HTTP 400. The query-parameter forms `?part_number=` and `/lookup` are the documented way for such part numbers (percent-encode the value; `+` as `%2B`, since a `+` in a query string is a space). An MPN works as for `get_part`; a part listed without stock is returned with `stock` 0 and `availability.status` `out_of_stock`; 404 problem with `reason` `not_found` or `out_of_stock` (identity only: then also `identity`) |
| `GET /api/v1/distributors` | same as `list_distributors` |
| `GET /api/v1/metrics/summary` | key counters and every persisted counter and timer as JSON, plus `distributor_quota` (the in-memory API quota usage of Mouser and TME, section 3.7) |
| `GET /actuator/health`, `GET /actuator/info`, `GET /actuator/prometheus` | management port only (`KINA_METRICS_PORT`, 9090), no authentication (section 3.7); not served on the main port |

Distributor names are case-insensitive everywhere (query, path and JSON body). Errors use RFC 9457
`application/problem+json` (`ApiExceptionHandler`, `@RestControllerAdvice(basePackages = "ro.alacrity.kina.api")`), types
`urn:kina:problem:{validation|unknown-distributor|not-found|distributor-error|internal}`: validation 400 (with
`errors[{field, message}]`), unknown distributor 400, not found 404, lookup failures 503 (`not_configured`,
`unavailable`) / 429 / 504 / 502 with an `error` property, anything else 500 without internals.
An invalid `project`, or a missing one with `kina.audit.require-project`, is a 400 `validation` problem (section 3.9).
`/api/**` and `/mcp/**` require a bearer token
(section 6), except in development mode where missing credentials fall back to the dev admin.

**Encoded characters in the part path** (77 cached production parts hold `%` or a backslash). The request firewall is
Spring Security's default `StrictHttpFirewall` on every path and Tomcat keeps its default handling of an encoded slash
and backslash, so a percent-encoded `%`, `\` or `/` in a path gets HTTP 400. Such part numbers are looked up with the
query-parameter forms, which carry any value (v0.16, review B10: the 0.15 relaxation of the firewall and the connector
for `GET /api/v1/parts/**` was removed; the query forms already existed). `PartsApiTest` checks `%`, `\`, `/`, `+` and
spaces in the query forms, ordinary part numbers (a plain `/` included) in the path form, and that every encoded form in
a path stays 400.

## 6. Security

`kina.security.mode = dev | prod` (env `KINA_MODE`, default `dev`).

**Development mode**: every request without credentials is authenticated as the fake admin
(`users` row issuer `dev`, subject `admin`, display name `Development Admin`, created on startup).
Presented bearer tokens are still validated. No login page.

**Production mode**: web pages require OIDC login through `spring-boot-starter-oauth2-client`,
registration id `oidc`, provider configured only by `OIDC_ISSUER_URI`, `OIDC_CLIENT_ID`,
`OIDC_CLIENT_SECRET` (lazy discovery via `/.well-known/openid-configuration`). Scopes: `openid profile email`, plus
`kina.security.oidc.extra-scopes`, plus `offline_access` when membership re-checks are enabled (required groups and an
encryption key, section 7.1) and the provider lists it in `scopes_supported`. A successful discovery is kept for the
life of the process, except while `offline_access` is wanted and the provider does not list it: then discovery runs
again at the first login after 10 minutes (`LazyOidcClientRegistrationRepository.REDISCOVER_AFTER`; a failed
re-discovery keeps the current registration), so the scope added at the provider later takes effect without a
restart. No provider-specific code. Every call to
the provider made by KINA's code (code exchange, userinfo, JWKS, re-checks) has a 5 s connect and read timeout
(`OidcHttp`); ID tokens are verified with the provider's JWKS and the asymmetric algorithms it advertises
(`OidcIdTokenDecoders`, RS256 when it advertises none).
On login `OidcUserSynchronizer` applies the group and e-mail-domain policy (`OidcAccessPolicy`, section 7.1) and then
upserts `users(issuer, subject, email, display_name, last_login_at)`, sets `membership_checked_at` and clears
`access_revoked_at`. A refused identity is not signed in: the login ends on `/login-denied?reason=<code>` (403, one
sentence per reason, section 7.1), and an existing user row is blocked (`access_revoked_at`, all tokens revoked).
The login's authorized client lives in the HTTP session (`UpstreamTokenCapturingClientRepository`), which hands the
provider's refresh token to `MembershipVerifier` (stored encrypted, section 7.1).
`/api/**` and `/mcp/**` accept bearer tokens only. The web UI pages (`/`, `/search`, `/connect`, `/status`, section 6
"Web UI") stay on the web chain: signed-in users only in `prod`, the fake admin in `dev`; none of them is public. The
actuator endpoints are on the management port and need no
authentication (management chain, section 3.7). `RevokedUserSessionFilter` ends the web session of a user blocked
after signing in; the next page view starts a new login (and so a new group check).

**Access tokens** (`AccessTokenService`): plaintext `kina_` + 43 base64url chars from 32 random
bytes; stored as SHA-256 hex in `access_tokens.token_hash`; `token_prefix` = first 12 chars for display;
shown to the user exactly once. Lifetime: `kina.tokens.validity` (default `30d`) for tokens created in the web UI
("static tokens"), `kina.oauth.access-token-validity` (default `1h`) for tokens issued by `/oauth/token`.
`last_used_at` is updated at most once per minute per token. Revocation sets `revoked_at` and, in the same
transaction, revokes every `oauth_refresh_tokens` row whose `access_token_id` is that token
(`AccessTokenRepository.revoke*`): a user revoking an OAuth-issued token in the web UI, or a client revoking its access
token at `/oauth/revoke`, must not leave a refresh token that mints a new one.
`AccessTokenRepository.revokeAllForUser` revokes every access and refresh token of a user (group membership lost).
The same table and service issue the OAuth access tokens (`oauth_client_id` set, name `MCP: <client_name>`).

**Bearer filter**: `Authorization: Bearer <token>` -> lookup by hash -> must be unexpired and
unrevoked -> the user must not be blocked (`users.access_revoked_at` null) -> for a static token under group
authorisation, `MembershipVerifier.allowsStaticToken` (section 7.1; may start a background re-check, never waits for
the provider) -> `KinaPrincipal(userId, displayName, tokenId)` with `ROLE_USER`. Failures return 401 with
`WWW-Authenticate: Bearer realm="kina", resource_metadata="<public>/.well-known/oauth-protected-resource"`
(plus `error="invalid_token"` when a token was presented). This header is what makes Claude's MCP
connector discover the authorization server.

**Caller in MCP tools.** The stateless MCP server runs a tool on a worker thread, where the servlet thread's security
context is not set. `audit.McpAuditContext` replaces the auto-configured `WebMvcStatelessServerTransport` with one that
has the same JSON mapper and endpoint and a context extractor. The extractor reads the `KinaPrincipal` on the servlet
thread, after the security filters, and copies it into the `McpTransportContext`. The tool methods take that context as
a parameter and read the user id and token id for the audit log (section 3.9).

**Public origin**: `server.forward-headers-strategy=framework` so `X-Forwarded-Proto/Host/Port/Prefix` (and
`X-Forwarded-For` for the client address) are honoured; `PublicUrlResolver` returns `kina.public-base-url` when set,
otherwise the request's forwarded origin. All metadata, redirect URIs and `resource_metadata` values use it.

**Web UI** (Thymeleaf, CSRF on for the POST forms): three tabs in the page header, all on the web chain.

- **Search** (`GET /`, alias `/search`, the default): a GET form (bookmarkable, no CSRF) with the query `q` (up to 300
  characters), distributor checkboxes (`distributors`; the configured ones are checked by default, none checked means
  every configured one, as in the API), `max_results` (1, 3, 5, 10, 20, 50, capped by `kina.search.max-max-results`),
  `quantity`, `detail` (`compact` or `full`), `bypass_cache`, `allow_below_spec` and a "Project" field (`project`,
  section 3.9; kept in the URL, marked required with `kina.audit.require-project`). With `q` present it calls
  `PartSearchService.search`, the same path as the MCP tool and the REST API (counted in the metrics like any search),
  and renders the parsed query, the ranking mode and note, the elapsed time, one card per distributor (cache status,
  error, counts, exclusions with their detail, `distributor_query`, hints) and the parts table (rank, match, part
  number linked to `product_url`, MPN, manufacturer, description, stock, the three price brackets, availability,
  lifecycle, datasheet link, attributes; `full` adds the raw attributes and `extra`). A first column shows the
  distributor's product photo (`photo_url`, in both detail levels on this page only, through
  `PartSearchService.search(request, true)`) as a square thumbnail as tall as the row's text, capped at 96 px: the
  `<img>` links the http(s) URL straight from the distributor with `referrerpolicy="no-referrer"` and KINA never
  downloads, proxies or stores it; LCSC has no photo, so its table has no such column. A blank query or a bad value
  renders an error with status 400; a failing search renders a generic error. Every distributor value is escaped
  (`th:text`, never `th:utext`), and links are rendered only for `http`/`https` URLs. A few lines of inline JavaScript
  show "Searching..." on submit; nothing else needs JavaScript.
- **MCP** (`GET /connect`): first explains the main path (Claude's connector with the `/mcp` URL, or `claude mcp add`
  + `/mcp` sign-in in Claude Code), then lists the current user's tokens (name, prefix, created, expires, last used,
  revoked). The tab is not at `/mcp`, which is the MCP endpoint on the machine chain. Static tokens are presented as the
  option for scripts calling the HTTP API and for Claude Code on machines without a browser. `POST /tokens` creates one
  (name required) and renders the plaintext once, `POST /tokens/{id}/revoke` redirects back to `/connect`.
  `kina.tokens.ui-enabled=false` (`KINA_TOKENS_UI_ENABLED`) replaces the tab with a short page explaining that access is
  through Claude's connector and that static tokens are disabled, and makes `POST /tokens` a 404 (existing tokens keep
  working until they expire or are revoked). The Search and Status tabs stay.
- **Status** (`GET /status`): read mostly from the beans that already hold the values: version (as `ping`
  reports it), mode, public URL, uptime and JVM memory; `DistributorStatusService.status()` for the distributors, the
  cache totals and the ranking; `MetricsGauges` for the cache rows per distributor (parts, fresh, stale, stale stock,
  searches) and per type (the `kina_cache_parts` and `kina_cache_searches` series, as of their last refresh every
  `kina.metrics.save-interval`), users and active tokens; `KinaMetrics.summary()` for the counters; and
  `MetricsBackfill.status()` (last completed run, runs by outcome, amounts moved per counter). Reloading refreshes it.
  It also shows the audit log (section 3.9): a "Projects" card (the `user_projects` register as of the last gauge
  refresh, and the requests without a project) and a "Recent requests" card (the newest 50 audited requests, read from
  `query_audit`). Every signed-in user who can open the tab sees user names, project names and queries of all users.

Keep the pages plain and dependency-free (inline CSS).

## 7. OAuth 2.1 authorization server for MCP clients

All endpoints are relative to the public origin. `/.well-known/**`, `/oauth/register`, `/oauth/token` and
`/oauth/revoke` are anonymous and CORS-enabled (as is `/mcp`); `/oauth/authorize` runs in the web chain (signed-in
user).

| Endpoint | Behaviour |
|---|---|
| `GET /.well-known/oauth-protected-resource` and `/.well-known/oauth-protected-resource/mcp` | `{"resource": "<public>/mcp", "authorization_servers": ["<public>"], "bearer_methods_supported": ["header"], "scopes_supported": ["kina"], "resource_name": "KINA"}` |
| `GET /.well-known/oauth-authorization-server`, `/.well-known/oauth-authorization-server/mcp`, `/.well-known/openid-configuration` | `issuer`, `authorization_endpoint=/oauth/authorize`, `token_endpoint=/oauth/token`, `registration_endpoint=/oauth/register`, `revocation_endpoint=/oauth/revoke`, `response_types_supported=["code"]`, `response_modes_supported=["query"]`, `grant_types_supported=["authorization_code","refresh_token"]`, `code_challenge_methods_supported=["S256"]`, `token_endpoint_auth_methods_supported=["none","client_secret_basic","client_secret_post"]`, `scopes_supported=["kina"]`, `client_id_metadata_document_supported` (`true` unless `kina.oauth.trusted-client-metadata-hosts` is empty; section 7.2) |
| `POST /oauth/register` (RFC 7591, anonymous) | Rate-limited per client IP (section 7.3; 429 + `Retry-After`). Accepts `redirect_uris` (required, absolute, no fragment; `https`, `http://localhost`/`127.0.0.1` any port, or custom schemes), `client_name`, `token_endpoint_auth_method` (default `none`), `grant_types` (default `["authorization_code","refresh_token"]`), `response_types` (`["code"]`), `scope`. Returns 201 with `client_id`, `client_secret` (only when auth method is not `none`), `client_id_issued_at`, `client_secret_expires_at: 0` and the echoed metadata. Clients are stored in `oauth_clients`. |
| `GET /oauth/authorize` | Requires `response_type=code`, a known `client_id` (registered, or an `https` metadata document URL on a trusted host, section 7.2), exact `redirect_uri` match (metadata-document clients: loopback redirect URIs may use any port), `code_challenge` + `code_challenge_method=S256` (PKCE mandatory), optional `scope`, `state`, `resource`. Requires an authenticated user who is not blocked (dev: automatic admin; prod: OIDC login with the group check, then return). Renders a consent page (client name, user, token lifetimes, the client's metadata host, a warning for loopback redirects, Approve/Deny); trusted metadata-document clients skip it (section 7.2). Approve -> authorization code (32 random bytes base64url, SHA-256 stored, 10 min validity, bound to client, redirect URI, user, challenge, scope, resource) -> 302 `redirect_uri?code=&state=`. Deny -> `error=access_denied`. Invalid or untrusted client, invalid document, or unregistered redirect URI -> error page, never a redirect. |
| `POST /oauth/token` (form-encoded) | `grant_type=authorization_code`: verify client (secret if registered with one; public clients need none), code unused and unexpired, `redirect_uri` equal, PKCE `S256(code_verifier) == code_challenge`, user not blocked; mark code used; issue access token (`kina.oauth.access-token-validity`, default `1h`, via `AccessTokenService`) and refresh token (`kina.oauth.refresh-token-validity`, default `30d`, `oauth_refresh_tokens`); record `oauth_clients.last_used_at`. Response `{"access_token","token_type":"Bearer","expires_in","refresh_token","scope"}`, `expires_in` is the real lifetime (3600). `grant_type=refresh_token`: the group membership is re-checked first when due (section 7.1; a refusal is `invalid_grant`, which makes Claude ask the user to reconnect), then rotate (revoke old refresh token and its access token, issue new pair). Errors follow RFC 6749 (`invalid_request`, `invalid_client` (401), `invalid_grant`, `unsupported_grant_type`). |
| `POST /oauth/revoke` (RFC 7009) | Revokes an access or refresh token belonging to the authenticated client; always 200. Revoking a refresh token also revokes its current access token; revoking an access token also revokes the refresh token issued with it. |

`resource` (RFC 8707) is stored and echoed; a value outside the public origin is logged, not rejected.

### 7.1 Group authorisation and membership re-checks

KINA stays the authorization server Claude talks to and delegates the login to the organisation's OIDC provider
(Authentik in the reference setup; nothing provider-specific in code). Who may use KINA is decided by the provider's
group membership, checked at three points:

| Point | Where | What |
|---|---|---|
| Login | `OidcUserSynchronizer` + `OidcAccessPolicy` | The groups claim (`kina.security.oidc.groups-claim`, default `groups`) is read from the ID token; only when the ID token does not carry it, from userinfo. The name is looked up literally (namespaced claims such as `https://example.com/groups` work), then as a dotted path (`realm_access.roles`). An array of strings or a single string; group names compare case-insensitively, a leading `/` is ignored. The user must be in at least one of `required-groups`. Optional `allowed-email-domains`: the address must be present, in one of them and, unless `require-verified-email` is `false`, not marked unverified (reasons below). Failure: `/login-denied?reason=<code>`, no session, existing user blocked (`access_revoked_at`, all tokens revoked), logs as below. Success: `membership_checked_at = now`, `access_revoked_at` cleared. |
| Refresh grant | `TokenController` -> `MembershipVerifier.checkRefreshGrant` (synchronous) | When `membership_checked_at` is older than `membership-recheck-interval` (default `1h`), re-check at the provider before rotating. With 1-hour access tokens, a removed member is cut off within about an hour. |
| Static tokens | `BearerTokenAuthenticationFilter` -> `MembershipVerifier.allowsStaticToken` (asynchronous) | Same interval; the re-check runs on a virtual thread (at most one per user), the request is never blocked. OAuth access tokens are only checked for `access_revoked_at` (they live one hour and are re-checked at refresh). |

**Login refusals.** `OidcAccessPolicy.evaluateLogin` checks the e-mail address first (only with
`allowed-email-domains`), then the groups, and returns one of four reasons. The OAuth2 error codes stay
`kina_email_domain_not_allowed` (the three e-mail reasons) and `kina_group_membership_required`.

| Reason code | When | Page text |
|---|---|---|
| `email_missing` | No non-blank string `email` claim in the ID token or userinfo (or one without `@` and domain). With `kina.security.oidc.email-from-preferred-username=true` (default `false`, `OIDC_EMAIL_FROM_PREFERRED_USERNAME`), `preferred_username` and then `upn` count as the address when they contain `@`; `email` always wins. | "Your identity provider did not send an e-mail address for your account, so KINA cannot check it. Ask the administrator to enable the e-mail scope for the KINA application." |
| `email_domain` | The domain after the last `@`, trimmed and lower-cased, is not one of the allowed domains (also lower-cased, a leading `@` ignored). Checked before `email_verified`: a wrong domain is refused either way. | "You signed in with an account from <domain>, but KINA only accepts <allowed domains>." |
| `email_unverified` | `email_verified` (ID token, then userinfo) is `false` or the string `"false"` (any case). A missing flag counts as verified. Only with `kina.security.oidc.require-verified-email=true` (default, `OIDC_REQUIRE_VERIFIED_EMAIL`); with `false` the flag is ignored (DEBUG log with the subject only) and only the domain counts. Authentik's built-in `email` scope mapping (`goauthentik.io/providers/oauth2/scope-email`) always sends `email_verified: false`, so with Authentik defaults every login is unverified: either select a custom `email` mapping that returns `true`, or turn the option off. | "Your e-mail address is marked as unverified by the identity provider." |
| `group` | Not in a required group, or no groups claim. | "Your account is not in a group that may use KINA (required: <groups>)." |

`OidcUserSynchronizer` throws a `LoginDeniedException` (an `OAuth2AuthenticationException`) that carries a
`LoginDenial(reason, domain, existingUserBlocked)`. The failure handler puts the `LoginDenial` in the HTTP session and
redirects to `/login-denied?reason=<code>`. The page shows the domain and the sentence "Tokens you created earlier no
longer work" only from that session attribute (read once, then removed), and the sentence only when the identity
matched an existing user that this refusal blocked. A hand-made URL shows only the generic text of its `reason`
(`email`, the old form, still works). Logs, never with an address, a name or another claim value:

- WARN `OIDC login denied for subject <sub> (issuer <iss>): <detail>`, where the detail is, for example,
  `no e-mail claim in ID token or userinfo (claims present: aud, exp, iat, iss, name, sub); e-mail from
  preferred_username/upn is off`, `e-mail domain example.org not allowed`, `e-mail address not verified
  (email_verified=false)` or `not in a required group [ElectronicsEngineer]`.
- INFO `OIDC login denied for subject <sub>: ID token claims [names]; userinfo claims [names]; granted scopes [scopes]`.
  Instead of the userinfo names it says `userinfo not fetched`, with the cause when the discovery document has no
  `userinfo_endpoint`. Spring Security 7 fetches userinfo whenever the provider has that endpoint, whatever the
  granted scopes. A token response without `scope` is logged as `the token response named no scope`, and granted
  scopes without `email` get the hint `no email scope granted`.
- INFO at startup (production): `OIDC login policy: groups claim 'groups', required groups [...], allowed e-mail
  domains [...], e-mail from preferred_username/upn off`.

**Re-check**: `MembershipVerifier` decrypts the stored upstream refresh token (`UpstreamTokenCipher`, AES-256-GCM, key
`kina.security.oidc.token-encryption-key`, base64 of 32 bytes, user id as associated data; stored as `v1.` +
base64url(IV || ciphertext || tag)), redeems it at the provider's token endpoint from discovery (client
authentication as discovered, 5 s timeouts, HTTP/1.1), stores the rotated refresh token, verifies the new ID token with
the JWKS (same subject), and reads the groups claim from it or, if absent, from userinfo with the new access token
(same subject). Re-checks of one user are serialised (striped locks) so the upstream refresh token is never redeemed
twice concurrently.

| Outcome | Effect |
|---|---|
| Still a member | `membership_checked_at = now`. |
| Not a member, or the provider answers `invalid_grant` (user removed, disabled, grant revoked or expired) | User revoked: `access_revoked_at` set, upstream token deleted, every access and refresh token revoked; the refresh grant fails with `invalid_grant`; the web session ends. A later successful interactive login lifts the block. |
| Provider unreachable (network error, timeout, 5xx, other error responses, unverifiable ID token, discovery failing) | Access continues while `membership_checked_at` is younger than `membership-grace` (default `4h`); after that refresh grants fail with `invalid_grant` ("identity provider unreachable"), nothing is revoked, and the same refresh token works again once the provider is back (the refused attempt does not rotate it). Static tokens: denied once the grace period is over and the latest background re-check found the provider unreachable. |
| No upstream refresh token (no encryption key configured, the provider issued none, or the key changed) | Refresh grants (and static tokens) keep working while the last interactive login is younger than `relogin-interval-without-recheck` (default `24h`); then `invalid_grant` ("sign in again"), which makes Claude ask the user to reconnect, and the new login re-checks the group. A WARN at startup explains this when the key is missing. |

Enforcement is active only in production mode with at least one required group (`KinaProperties.Security.enforcesGroups`);
otherwise only `access_revoked_at` is honoured. After enabling it, existing users must sign in once before their
refresh grants and static tokens work again (they have no `membership_checked_at`). In the reference setup the
provider also denies non-members itself (group binding on the application), so KINA's checks are the second gate and
the only one that acts after the login.

Verified with a real Authentik 2026.8.3 (`scripts/e2e/authentik`): Authentik answers a refresh grant for a user who
was removed from the bound group with new tokens whose `groups` lack the group (the application binding is not
re-evaluated on refresh), so KINA's claim check is what revokes the user.

### 7.2 Client ID metadata documents

MCP authorization 2025-11-25 and draft-ietf-oauth-client-id-metadata-document: a client may use an `https` URL as its
`client_id`; the document at that URL describes it (Claude's "published identity"; Claude Code's is
`https://claude.ai/oauth/claude-code-client-metadata`).

- **Detection**: a `client_id` starting with `https://` is a metadata document URL (`ClientMetadataDocumentResolver`,
  via `OAuthClientLookup`, used by `/oauth/authorize`, `/oauth/token` and `/oauth/revoke`).
- **URL rules**: `https`, a host, a path other than `/`, no user info, no fragment, no `.`/`..` segments.
- **Trust**: the host must match `kina.oauth.trusted-client-metadata-hosts` (default `claude.ai`, `claude.com`,
  `*.anthropic.com`; `*.x` matches subdomains, not the apex). Other hosts are never fetched (SSRF protection):
  `/oauth/authorize` shows an error page, the token endpoint answers `invalid_client`.
- **Fetch**: GET with a 5 s budget for the whole exchange, no redirects, at most 1 MB, HTTP/1.1. 5xx and network errors
  count as unreachable; other statuses reject the client.
- **Validation**: a JSON object whose `client_id` equals the URL exactly; non-empty `redirect_uris` passing the
  registration rules; `token_endpoint_auth_method` absent or `none` (KINA supports no `private_key_jwt`, and shared
  secrets are forbidden, as are `client_secret`/`client_secret_expires_at`); `grant_types` default
  `["authorization_code"]`, must include `authorization_code`, unsupported types are ignored; `response_types` must
  include `code`; `client_name` (falls back to the host).
- **Redirect URI**: exact string match against the document, except that a loopback `http` entry
  (`http://localhost/callback`) matches any port (RFC 8252 section 7.3; Claude Code listens on an ephemeral port).
- **Cache and persistence**: a valid document is cached for `kina.oauth.client-metadata-cache` (default `1h`) and
  upserted into `oauth_clients` (`client_id` = `metadata_url` = the URL; codes and refresh tokens reference it). When the
  cache expired and the host is unreachable, the persisted copy is used, so refreshes survive a short outage.
- **Consent**: with `kina.oauth.auto-approve-trusted-clients=true` (default) the consent page is skipped for these
  clients, but only for non-loopback redirect URIs (for example `https://claude.ai/api/mcp/auth_callback`): any local
  program can listen on a loopback port and claim a trusted client's identity, so loopback redirects keep the consent
  page with a warning. The user must still be signed in and pass the group check.

### 7.3 Registration hygiene

- **Rate limit**: `RegistrationRateLimiter`, an in-memory token bucket per client IP for `POST /oauth/register`:
  `kina.oauth.register-rate-limit-per-minute` (default 30, refilled continuously; 0 disables). The client IP is
  `request.getRemoteAddr()`, which reflects `X-Forwarded-For` because forwarded headers are trusted
  (`server.forward-headers-strategy=framework`; the proxy must overwrite the header). Over the limit: 429,
  `Retry-After` in seconds, body `{"error":"too_many_requests"}`.
- **Usage tracking**: every token issuance sets `oauth_clients.last_used_at`.
- **Cleanup**: `OAuthClientMaintenance`, daily (first run 15 minutes after start), deletes dynamically registered
  clients (`metadata_url IS NULL`) whose `COALESCE(last_used_at, created_at)` is older than
  `kina.oauth.unused-client-retention` (default `90d`) and that have no unrevoked, unexpired access or refresh token.
  Their codes and refresh tokens go with them (`ON DELETE CASCADE`). Claude registers a new client on every fresh
  connection when it uses dynamic registration, so without this the table only grows.

## 8. Database schema (Flyway `V1__init.sql` to `V17__query_audit.sql`)

```sql
CREATE TABLE users (
  id            UUID PRIMARY KEY,
  issuer        TEXT NOT NULL,
  subject       TEXT NOT NULL,
  email         TEXT,
  display_name  TEXT,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_login_at TIMESTAMPTZ,
  UNIQUE (issuer, subject)
);

CREATE TABLE access_tokens (
  id              UUID PRIMARY KEY,
  user_id         UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name            TEXT NOT NULL,
  token_hash      TEXT NOT NULL UNIQUE,
  token_prefix    TEXT NOT NULL,
  scope           TEXT,
  oauth_client_id TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at      TIMESTAMPTZ NOT NULL,
  revoked_at      TIMESTAMPTZ,
  last_used_at    TIMESTAMPTZ
);
CREATE INDEX access_tokens_user_idx ON access_tokens (user_id);

CREATE TABLE oauth_clients (
  client_id                  TEXT PRIMARY KEY,
  client_secret_hash         TEXT,
  client_name                TEXT,
  redirect_uris              JSONB NOT NULL,
  grant_types                JSONB NOT NULL,
  response_types             JSONB NOT NULL,
  token_endpoint_auth_method TEXT NOT NULL,
  scope                      TEXT,
  metadata                   JSONB NOT NULL DEFAULT '{}'::jsonb,
  created_at                 TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE oauth_authorization_codes (
  code_hash             TEXT PRIMARY KEY,
  client_id             TEXT NOT NULL REFERENCES oauth_clients(client_id) ON DELETE CASCADE,
  user_id               UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  redirect_uri          TEXT NOT NULL,
  scope                 TEXT,
  resource              TEXT,
  code_challenge        TEXT NOT NULL,
  code_challenge_method TEXT NOT NULL,
  created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at            TIMESTAMPTZ NOT NULL,
  used_at               TIMESTAMPTZ
);

CREATE TABLE oauth_refresh_tokens (
  token_hash      TEXT PRIMARY KEY,
  client_id       TEXT NOT NULL REFERENCES oauth_clients(client_id) ON DELETE CASCADE,
  user_id         UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  access_token_id UUID REFERENCES access_tokens(id) ON DELETE SET NULL,
  scope           TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at      TIMESTAMPTZ NOT NULL,
  revoked_at      TIMESTAMPTZ
);

CREATE TABLE cached_parts (
  distributor TEXT NOT NULL,
  part_number TEXT NOT NULL,
  payload     JSONB NOT NULL,
  fetched_at  TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (distributor, part_number)
);
CREATE INDEX cached_parts_fetched_idx ON cached_parts (fetched_at);
-- V8__cached_parts_metadata_and_stock.sql (section 3.2 "Cache model"): metadata is kept, stock and prices expire
ALTER TABLE cached_parts RENAME COLUMN fetched_at TO stock_fetched_at;          -- = Part.fetchedAt (stock_as_of)
ALTER INDEX cached_parts_fetched_idx RENAME TO cached_parts_stock_fetched_idx;
ALTER TABLE cached_parts ADD COLUMN metadata_fetched_at TIMESTAMPTZ NOT NULL;   -- last full fetch (retention)
ALTER TABLE cached_parts ADD COLUMN in_stock BOOLEAN NOT NULL DEFAULT true;     -- false: sold out, metadata only
CREATE INDEX cached_parts_metadata_fetched_idx ON cached_parts (distributor, metadata_fetched_at);
CREATE INDEX cached_searches_fetched_idx ON cached_searches (fetched_at);

CREATE TABLE cached_searches (
  distributor   TEXT NOT NULL,
  query_key     TEXT NOT NULL,
  total_results INTEGER,
  part_numbers  JSONB NOT NULL,
  exhausted     BOOLEAN NOT NULL DEFAULT false,
  fetched_at    TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (distributor, query_key)
);
-- V2__cached_search_next_offset.sql: raw distributor offset where the next page starts (NULL = unknown)
ALTER TABLE cached_searches ADD COLUMN next_offset INTEGER;
-- V3__cached_search_fallback_query.sql: core phrase searched instead of the query (phrase fallback), NULL otherwise
ALTER TABLE cached_searches ADD COLUMN fallback_query TEXT;
-- V5__cached_search_out_of_stock.sql: matches without ships-now stock seen while building the list (NULL = unknown)
ALTER TABLE cached_searches ADD COLUMN out_of_stock_matches INTEGER;
-- V7__cached_search_constraints_relaxed.sql: what the relaxation ladder loosened to build the list (a JSON array such
-- as ["dielectric"]), so a cache hit reports the same constraints_relaxed (section 3.2); NULL = unknown (older rows,
-- derived from fallback_query when read)
ALTER TABLE cached_searches ADD COLUMN constraints_relaxed JSONB;
-- V10__cached_search_requested_parts.sql: the outcome of the direct lookup of each part number the query names
-- (section 3.2 "Requested part numbers"), by the part number as sent:
-- {"EPC2302": {"status": "listed", "part_number": "65-EPC2302"}}; status found (in stock, its number is also in
-- part_numbers), listed (no ships-now stock; its cached_parts row has in_stock = false) or not_found. NULL = nothing
-- looked up (older rows, queries without part numbers). It lives as long as the list (fetched_at is unchanged)
ALTER TABLE cached_searches ADD COLUMN requested_parts JSONB;
-- V11__cached_parts_derived_attributes.sql (section 3.2 "Cache model"): payloads hold the distributor's attributes
-- only; the rows written before lose the keys only KINA writes (ParametricExtractor.DERIVED_ONLY_KEYS)
UPDATE cached_parts
   SET payload = jsonb_set(payload, '{attributes}', (payload -> 'attributes') - ARRAY['Family', 'Subtype', ...])
 WHERE jsonb_typeof(payload -> 'attributes') = 'object'
   AND (payload -> 'attributes') <> (payload -> 'attributes') - ARRAY['Family', 'Subtype', ...];
-- V12__cache_type_and_metrics_backfill.sql (section 3.7 "Backfill"): the component type of each row, the value of
-- the metrics type tag (a parser family in lower case, or unknown). Written on every upsert (cached_searches: the
-- parse of query_key; cached_parts: the family ParametricExtractor derives from the stored payload) and recomputed
-- for every row by the daily metrics backfill. NULL (rows written before V12) counts as unknown
ALTER TABLE cached_searches ADD COLUMN type TEXT;
ALTER TABLE cached_parts ADD COLUMN type TEXT;

-- V4__group_authorisation.sql (section 7.1 to 7.3)
ALTER TABLE users
  ADD COLUMN access_revoked_at                 TIMESTAMPTZ,  -- blocked (failed group check / invalid_grant upstream)
  ADD COLUMN membership_checked_at             TIMESTAMPTZ,  -- last successful membership check
  ADD COLUMN upstream_refresh_token            TEXT,         -- provider refresh token, AES-GCM (UpstreamTokenCipher)
  ADD COLUMN upstream_refresh_token_updated_at TIMESTAMPTZ;
ALTER TABLE oauth_clients
  ADD COLUMN metadata_url TEXT,                              -- Client ID Metadata Document URL (= client_id)
  ADD COLUMN last_used_at TIMESTAMPTZ;                       -- last token issuance (cleanup)
CREATE INDEX oauth_refresh_tokens_user_idx ON oauth_refresh_tokens (user_id);
CREATE INDEX oauth_refresh_tokens_client_idx ON oauth_refresh_tokens (client_id);
CREATE INDEX access_tokens_oauth_client_idx ON access_tokens (oauth_client_id) WHERE oauth_client_id IS NOT NULL;

CREATE TABLE jlcpcb_database (
  id            INTEGER PRIMARY KEY CHECK (id = 1),
  library       TEXT NOT NULL,
  file_path     TEXT NOT NULL,
  downloaded_at TIMESTAMPTZ NOT NULL,
  size_bytes    BIGINT,
  part_count    BIGINT,
  source_date   TEXT
);

-- V6__metrics_counters.sql (section 3.7): Prometheus counters kept across restarts
CREATE TABLE metrics_counters (
  name       TEXT        NOT NULL,             -- Micrometer name; a timer is <name>:count and <name>:nanos
  tags       TEXT        NOT NULL DEFAULT '',  -- canonical "key=value,key=value", sorted by key
  value      BIGINT      NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (name, tags)
);
-- V9__metrics_counters_type_tag.sql (section 3.7): the stored rows of kina.search.queries, kina.distributor.calls,
-- kina.parts.returned, kina.parts.fetched and kina.cache.search.lookups get type=unknown ('' becomes type=unknown,
-- otherwise ",type=unknown" is appended, which keeps the sorted order); rows with a type tag are left alone
UPDATE metrics_counters
   SET tags = CASE WHEN tags = '' THEN 'type=unknown' ELSE tags || ',type=unknown' END, updated_at = now()
 WHERE name IN ('kina.search.queries', 'kina.distributor.calls', 'kina.parts.returned', 'kina.parts.fetched',
                'kina.cache.search.lookups')
   AND tags NOT LIKE 'type=%' AND tags NOT LIKE '%,type=%';
-- V12__cache_type_and_metrics_backfill.sql (section 3.7 "Backfill"): what the metrics backfill moved into each typed
-- counter, summed over all runs; the row ('backfill.completed', '') is the completion marker (attributed = completed
-- runs, updated_at = end of the last one)
CREATE TABLE metrics_backfill (
  name       TEXT        NOT NULL,             -- Micrometer name, as in metrics_counters
  tags       TEXT        NOT NULL DEFAULT '',  -- canonical tags, as in metrics_counters
  attributed BIGINT      NOT NULL DEFAULT 0,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (name, tags)
);
-- V14__part_index.sql (section 3.8): the field index, one row per cached_parts row. The migration only adds the
-- pg_trgm extension, this table and its indexes; cached_parts and cached_searches are not touched. NULL = the part does
-- not state the attribute; SI values rounded to 9 significant digits; in_stock is a copy and never indexed.
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE TABLE part_index (
  distributor        TEXT NOT NULL,
  part_number        TEXT NOT NULL,
  extractor_version  INTEGER NOT NULL,             -- ParametricExtractor.INDEX_VERSION of the writer
  indexed_at         TIMESTAMPTZ NOT NULL,
  payload_md5        TEXT NOT NULL,                -- md5(cached_parts.payload::text); informational since V16
  in_stock           BOOLEAN NOT NULL,             -- copy of cached_parts.in_stock
  family TEXT, family_path TEXT[] NOT NULL DEFAULT '{}', policy_family TEXT, subtype TEXT, polarity TEXT,
  package_key TEXT, package_readable BOOLEAN NOT NULL DEFAULT false, package_class TEXT,
  can_d_mm DOUBLE PRECISION, can_l_mm DOUBLE PRECISION,
  mounting TEXT, technology TEXT, dielectric TEXT, form_factor TEXT, elements SMALLINT,
  capacitance_f, resistance_ohm, inductance_h, impedance_ohm, impedance_test_hz, frequency_hz, voltage_v, current_a,
  isat_a, dcr_ohm, power_w, max_temp_c, lifetime_h, tolerance_pct, noise_dba   DOUBLE PRECISION,   -- each a column
  voltages_v DOUBLE PRECISION[] NOT NULL DEFAULT '{}',
  connector_type TEXT, gender TEXT, positions SMALLINT, rows_count SMALLINT, pitch_mm DOUBLE PRECISION,
  orientation TEXT, usb_type TEXT, usb_class SMALLINT, pin_configuration SMALLINT,
  attrs JSONB NOT NULL DEFAULT '{}',               -- fan, LED and switch attributes and SI values
  mpn TEXT NOT NULL DEFAULT '', search_text TEXT NOT NULL DEFAULT '',
  search_tsv TSVECTOR GENERATED ALWAYS AS (to_tsvector('simple', search_text)) STORED,
  PRIMARY KEY (distributor, part_number),
  FOREIGN KEY (distributor, part_number) REFERENCES cached_parts (distributor, part_number)
    ON UPDATE CASCADE ON DELETE CASCADE
) WITH (fillfactor = 90);
-- btrees (distributor, family, <value>) partial on the value IS NOT NULL for capacitance_f, resistance_ohm,
-- inductance_h, impedance_ohm and frequency_hz; (distributor, package_key, family); (distributor, connector_type,
-- positions) and (distributor, usb_type, pin_configuration), partial; (distributor, family); (extractor_version);
-- GIN on search_tsv, on search_text and mpn (gin_trgm_ops) and on attrs (jsonb_path_ops). No index holds in_stock.
-- V15__phrase_journal.sql (section 3.2 "Field-first flow"): the phrases a distributor was already asked. The migration
-- only adds this table; cached_parts and cached_searches are not touched. Filled by the searches and, once at startup
-- in the on mode, from the cached_searches younger than 2 x kina.cache.ttl; purged after 2 x kina.cache.ttl.
CREATE TABLE distributor_phrases (
  distributor   TEXT        NOT NULL,                 -- MOUSER | TME
  phrase_key    TEXT        NOT NULL,                 -- the phrase's normalised words in sorted order
  phrase        TEXT        NOT NULL,                 -- the phrase as sent
  asked_at      TIMESTAMPTZ NOT NULL,
  raw_total     INTEGER,                              -- the distributor's result count for the phrase; NULL: unknown
  next_offset   INTEGER,                              -- raw record offset where the next page starts; NULL: unknown
  exhausted     BOOLEAN     NOT NULL DEFAULT FALSE,   -- the distributor had no more records
  out_of_stock  INTEGER,                              -- records matched without ships-now stock; NULL: unknown
  empty         BOOLEAN     NOT NULL DEFAULT FALSE,   -- no in-stock part came back (fresh for empty-result-ttl only)
  ladder_step   INTEGER     NOT NULL DEFAULT 0,       -- 0: the phrase of the request, n: the n-th relaxation phrase
  query_key     TEXT,                                 -- the query that asked it (informational)
  PRIMARY KEY (distributor, phrase_key)
);
CREATE INDEX distributor_phrases_asked_idx ON distributor_phrases (asked_at);
-- V16__metadata_hash.sql (section 3.8 "When a row is current", 0.15.1): the metadata hash on both sides. The migration
-- only adds two nullable columns and two covering indexes; no row of cached_parts or cached_searches is read, changed
-- or deleted by it. The new columns start NULL (not current); the job after startup fills cached_parts.metadata_md5
-- from each payload (only that column), copies it to the index rows built from the same payload and re-indexes the rest.
ALTER TABLE cached_parts ADD COLUMN metadata_md5 TEXT;   -- PartMetadataHash of the payload; NULL until backfilled
ALTER TABLE part_index   ADD COLUMN metadata_md5 TEXT;   -- PartMetadataHash of the part the row was built from
CREATE INDEX cached_parts_index_state_idx ON cached_parts (distributor, part_number) INCLUDE (in_stock, metadata_md5);
CREATE INDEX part_index_state_idx ON part_index (distributor, part_number)
  INCLUDE (extractor_version, in_stock, metadata_md5);
-- The audit log (DESIGN.md 3.9 "Audit log", 8; v0.17): who asked what, for which project, through which channel. The
-- migration only adds two tables and their indexes; cached_parts and cached_searches are not touched.

-- One row per audited request (a batch writes one row per query, sharing batch_id). user_id and token_id have no
-- foreign key, so a row outlives a deleted user or token. Never holds parts, prices, e-mails or secrets.
CREATE TABLE query_audit (
  id           BIGSERIAL   PRIMARY KEY,
  occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  user_id      UUID,                          -- users.id; null when no user was resolved
  token_id     UUID,                          -- access_tokens.id; null for web sessions and the dev admin
  client_id    TEXT,                          -- OAuth client of the token; null for static tokens and the web
  channel      TEXT        NOT NULL,          -- mcp | rest | web
  operation    TEXT        NOT NULL,          -- search | batch | lookup
  batch_id     UUID,                          -- groups the rows of one batch call
  project      TEXT,                          -- normalised spelling (domain.ProjectName)
  project_key  TEXT,                          -- its lower case, for grouping
  query        TEXT        NOT NULL,          -- the search text, or the part number of a lookup
  distributor  TEXT,                          -- lookup only
  distributors TEXT[]      NOT NULL DEFAULT '{}',  -- requested; empty = every configured distributor
  quantity     INTEGER,
  max_results  INTEGER,
  detail       TEXT,
  bypass_cache BOOLEAN     NOT NULL DEFAULT false,
  outcome      TEXT        NOT NULL,          -- ok | error | rejected
  error        TEXT,                          -- short code or exception class, never a message with secrets
  duration_ms  INTEGER,
  results      JSONB       NOT NULL DEFAULT '{}'::jsonb  -- per distributor {returned, cache, live_calls, error, reason}
);
CREATE INDEX query_audit_user_time_idx    ON query_audit (user_id, occurred_at DESC);
CREATE INDEX query_audit_project_time_idx ON query_audit (project_key, occurred_at DESC);
CREATE INDEX query_audit_time_idx         ON query_audit (occurred_at);

-- The user+project register: one row per user and project, kept forever (the audit purge never touches it).
CREATE TABLE user_projects (
  user_id       UUID        NOT NULL,
  project_key   TEXT        NOT NULL,
  project       TEXT        NOT NULL,         -- the last spelling seen
  first_seen_at TIMESTAMPTZ NOT NULL,
  last_seen_at  TIMESTAMPTZ NOT NULL,
  requests      BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, project_key)
);
CREATE INDEX user_projects_project_idx ON user_projects (project_key);
```

`part_index.payload_md5` is informational since V16 (the md5 of the payload when the row last changed). The covering
indexes let the coverage check (`isComplete`) compare hashes without reading a payload; `in_stock` and `metadata_md5`
are now in an index of `cached_parts`, so an update that changes one of them (a sold-out mark, new metadata) is not a
HOT update; a stock refresh changes neither and stays HOT.

## 9. Distributor details (verified against the live APIs on 2026-10-05)

### 9.1 Mouser (`distributor/mouser`)

- Config: `kina.distributors.mouser.api-key` (`MOUSER_API_KEY`), `base-url=https://api.mouser.com/api/v1`,
  `max-results-per-search=50`, `max-pages-per-search=1` (daily quota is 1 000 calls, 30/min). `quota.per-minute=30` (`MOUSER_QUOTA_PER_MINUTE`) and
  `quota.per-day=1000` (`MOUSER_QUOTA_PER_DAY`) are what the quota gauges and the Status tab measure against
  (section 3.7, "API quota"; sliding windows).
- Keyword search: `POST {base}/search/keyword?apiKey=...` JSON
  `{"SearchByKeywordRequest":{"keyword":q,"records":n (<=50),"startingRecord":offset + 1,"searchOptions":"InStock","searchWithYourSignUpLanguage":"false"}}`
  (`startingRecord` is **1-based**, verified live: 1 returns results #1.., 3 returns #3..).
  Response `{"Errors":[...],"SearchResults":{"NumberOfResult":113,"Parts":[...]}}`.
- Part lookup: `POST {base}/search/partnumber` with `{"SearchByPartRequest":{"mouserPartNumber":pn,"partSearchOptions":"Exact"}}`
  (a number with spaces is sent with hyphens, then without spaces, until the answer matches);
  the answer is matched by `MouserPartNumber`, then `ManufacturerPartNumber`, both normalised (upper case, letters and
  digits only). Verified live 2026-10-05: `Exact` and `None` both answer `ERA6AEB5361V` (TME's spelling) with
  `667-ERA-6AEB5361V` / `ERA-6AEB5361V`, so no keyword retry is needed. A matching part with `AvailabilityInStock` 0 or
  missing is `OUT_OF_STOCK`; so is a catalogue part Mouser does not sell, answered with `MouserPartNumber` `N/A`
  (live: `ERA-6ARB5361V`), whose identity then has no part number.
- Stock refresh (`MouserClient.refreshStock`, section 3.2): the same `/search/partnumber` call with up to 10 Mouser
  part numbers joined by `|` (`"667-ERA-6AEB5361V|652-SRR1260-100M"` with `Exact` returned both, verified live
  2026-10-06), matched by `MouserPartNumber`; a listed part without ships-now stock reports stock 0, a number Mouser
  does not answer for stays unknown. One call per 10 returned parts, only for parts whose cached figures are older than
  `kina.cache.stock-ttl`.
- Keyword recall for parametric passive requests (tested live 2026-10-05, `searchOptions=InStock`): Mouser's keyword
  index drops parts whose record does not carry the package token as an indexed attribute. `5.36k 0805`,
  `5.36Kohm 0805`, `Thin film resistor, 5.36k 0805 0.1%`, `5.36 kOhm 0805 thin film`, `5.36K 0805 thin film resistor`
  and `resistor 5.36k 0805 0.1% thin film` (4 to 18 results) never returned the in-stock Panasonic `ERA-6AEB5361V`
  (description `Thin Film Resistors - SMD 0805 5.36Kohm 0.1% 25ppm`); only phrases without `0805` did (`5.36Kohm 0.1%`:
  41 results, every case size), and `5.36k ohm 0805 thin film 0.1%` matched 11 413 loosely related parts. Dropping the
  package would flood the 50-record window with other sizes for common queries (`4.7k 1% 0603 resistor`), so the phrase
  is unchanged; such a part is still reachable by `get_part` with its MPN.
- Part fields observed: `Availability` ("76689 In Stock"), `AvailabilityInStock` ("76689"), `AvailabilityOnOrder` (ignored),
  `FactoryStock` (ignored), `DataSheetUrl`, `Description`, `ImagePath`, `Category`, `LeadTime`, `LifecycleStatus`,
  `Manufacturer`, `ManufacturerPartNumber`, `Min`, `Mult`, `MouserPartNumber`, `ProductAttributes[{AttributeName,AttributeValue}]`,
  `PriceBreaks[{Quantity, Price:"1,40 €", Currency:"EUR"}]`, `ProductDetailUrl`, `ROHSStatus`, `SuggestedReplacement`,
  `SalesMaximumOrderQty`, `ProductCompliance`, `TradeCompliance`.
- Stock = integer parsed from `AvailabilityInStock` (digits only); drop the part when <= 0 and count it in the page's
  `outOfStock` (`out_of_stock_matches`).
- Prices are locale formatted (`"1,40 €"`, `"0,853 €"`, `"$0.10"`): strip everything except digits, `,` and `.`;
  when both separators appear the last one is the decimal separator; a lone `,` is a decimal separator
  when followed by 1-3 digits at the end. Currency from `Currency`.
- Attributes: `ProductAttributes` by name (repeated names joined with `", "`). Extra: `lifecycle_status`, `rohs`,
  `lead_time`, `factory_stock`, `category`, `suggested_replacement`, `reeling`, `sales_maximum_order_qty`, `availability_on_order`.
- Errors: HTTP 429, HTTP 502/503/504 with `Retry-After`, or `Errors[].Code == "TooManyRequests"` (HTTP 200) are rate
  limits: retried within the request deadline (section 3.6, Mouser allows 30 calls/min), `RATE_LIMITED` when it runs
  out; other non-empty `Errors` -> `BAD_RESPONSE`; other 5xx -> `UNAVAILABLE`.
- USB connectors (category `USB Connectors`, verified 2026-10-05): `ProductAttributes` carry only `Packaging` and
  `Standard Pack Qty`, so type, pins, standard, gender and mounting come from the description, whose wording varies
  by manufacturer: `Type C, 2.0, Horizontal, Gold plated 3u, Mid Surface Mount 1.86mm, 16 pin, T&R`,
  `USB2.0 Type C Rcpt, SMT, Hrz`, `USB Jack 2.0, Type-C, Vertical`, `USB jack 3.1 C type 24pin Horz SMT`,
  `USB 3.2 Type C Gen 1 Receptacle Hybrid 24Pin IP67`, `Type C, USB 3.2 Gen 2x1, 10 Gbps, ... 24 Pins, IP67`,
  `Receptacle, USB4, 24pos., 5A, right angle`, `Mid-Mnt DR SMT 24Ckt Type C Rec.`, `USB C Rec 16P 3u" Mid Mnt`,
  `Type C, Power Only, ... 6 Pins`, `USB Type-C Charge-Only Receptacle,6 Pin`, `USB 2.0 micro B jack 5 pin`,
  `Micro B Skt, Vertical, SMT`, `USB A 3.0 Skt RA ... T Hole W/Shell Stake`, `USB 3.0 TYPE A FML RIGHT ANGLE T/H`,
  `USB C Receptacle Right Angle 8 Positions G/F Sink 0.8mm IPX5`. Many omit the pin count (`480Mbps, 20VDC, 5A
  Type-C USB 2.0 Receptacle`). Keyword search: a pin count in the phrase over-constrains USB searches
  (`USB type C plug 24 pos` 1 result, `USB type C receptacle 16 pos mid` 1) and `17 pos`/`18 pos` return circular
  connectors and headers; no 17/18-position Type-C was found.

### 9.2 TME API v2 (`distributor/tme`)

The account's token only works with **API v2** (OAuth2 client credentials); the legacy HMAC API answers
`E_AUTHORIZATION_FAILED`. The OpenAPI document is vendored at `docs/vendor/tme-api-v2-openapi.json`.

- Config: `kina.distributors.tme.token` (`TME_TOKEN`), `secret` (`TME_APPLICATION_SECRET`), `country` (`COUNTRY`, default `RO`),
  `currency` (default `EUR`), `language` (default `en`), `base-url=https://api.tme.eu`, `max-results-per-search=60`, `max-pages-per-search=3`.
- Quota: TME publishes no request limit. `quota.per-minute=30` (`TME_QUOTA_PER_MINUTE`) and `quota.per-day=2000`
  (`TME_QUOTA_PER_DAY`) are a conservative assumption; set them to the limits of your contract. They only feed the
  quota display (section 3.7, "API quota"; sliding windows); KINA does not refuse calls at the limit, it keeps
  waiting on real 429 answers (section 3.6).
- Token: `POST {base}/auth/token`, header `Authorization: Basic base64(token:secret)`, body `grant_type=client_credentials`
  -> `{"access_token","token_type":"Bearer","expires_in":300,"refresh_token"}`. `TmeTokenManager` caches the token and
  requests a new one when fewer than 30 s remain (ignore the refresh token; client credentials are cheap).
- Search: `GET {base}/products/search?phrase=<q>&scope[]=products&scope[]=counters&filter[in_stock]=true&country=RO&limit=<n>&page=<p>`
  with `Accept-Language: en`. Verified live: `limit` max 100 (101 -> 400), `phrase` must be 2-40 characters (longer
  queries are shortened at a word boundary), `filter[in_stock]=true` makes `counters.count` an in-stock total. Auth
  failures are HTTP 400 `E_AUTH_TOKEN_IS_INVALID` / 403 `E_AUTH_TOKEN_EXPIRED` (not 401): drop the token, retry once. Response
  `data.products.elements[]` with `symbol`, `product_status[]` (e.g. `HARDLY_AVAILABLE`), `category{id,name}`,
  `manufacturer_symbols[]`, `manufacturer{id,name}`, `description`, `multiples`, `minimal_amount`, `unit`, `packing`,
  `assets.primary_photo{prime,thumbnail,high_resolution}` (protocol-relative URLs: prefix `https:`), and
  `data.counters{pages,count,page}`.
- Prices and stock: `GET {base}/products/data?symbols[]=...&scope[]=prices&scope[]=stock&country=RO&currency=EUR`
  (max 50 symbols). Elements: `stock_quantity`, `prices.elements[{amount,price,special}]`, `prices.currency`, `prices.type` ("NET"),
  `prices.tax{type,rate}`. Stock = `stock_quantity`; drop when <= 0.
- Parameters: `GET {base}/products/parameters?symbols[]=...&country=RO` (batch of up to 50) ->
  `data.elements[{symbol, parameters.elements[{id,name,values[{id,value}]}]}]`; map name -> values joined with `", "`.
- `productUrl = https://www.tme.eu/en/details/<segment>/`, where `<segment>` is the symbol in lower case with every `/`
  replaced by `_`, then encoded as a path segment (`DTMSS-20/0.010/20V` gives `.../details/dtmss-20_0.010_20v/`). TME
  resolves this short form; an encoded `%2F` gives a 404 (verified 2026-10-07). The API returns no product page URL,
  so it is built. Migration V13 rewrites TME rows cached with `%2F` (`productUrl`, and `datasheetUrl` when it was the
  product page). `datasheetUrl` = first `/products/files` document with
  `type == "DTE"` (prefer PDF; one call per page, <= 50 symbols), else the first document whose file name or URL says
  `datasheet` / `data sheet`, else the product page (`productUrl`), whose documentation section links the
  manufacturer's files; `extra.datasheet_source` is `dte`, `document` or `product_page`. Verified live 2026-10-06: TME
  has no `DTE` document for Eaton `HCMA0703-2R2-R` and Murata `BLM31KN121SN1L`/`BLA31BD121SN4D`, only an `LNK` text
  file (a link to the manufacturer page, behind a browser challenge for scripts) and `YTB` videos, so they get the
  product page. `photoUrl = https:` + `assets.primary_photo.prime`.
- Extra: `product_status`, `category_id`, `manufacturer_id` (TME's own manufacturer id, also returned as the part's
  `manufacturer_id`; Mouser and LCSC have none), `unit`, `packing`, `price_type`, `tax_rate`, `datasheet_source`.
- Stock refresh (`TmeClient.refreshStock`, section 3.2): `/products/data` (stock and prices) for up to 50 symbols per
  call. Measured 2026-10-06: TME answered `/products/data` in 6 to 11 s even for one symbol (the search, parameter and
  file endpoints in 0.1 s), which makes a TME search with relaxation steps exceed `kina.search.distributor-timeout`
  (20 s); the timeout reports what was collected so far.
- `product_status` meanings (TME API documentation): `HARDLY_AVAILABLE` "limited market availability" (a supply-side
  flag: TME may still hold a large stock, 150k+ pieces seen; never read as low stock; availability
  `supply_constrained`, lifecycle `supply_constrained`); `AVAILABLE_WHILE_STOCKS_LAST` "available for sale while stocks
  last" (no restocking: availability `last_units`, lifecycle `last_time_buy`); `MOQ_VALID_WHILE_STOCKS_LAST` "the MOQ
  may change after the product is sold out" (a note); `NEW` (new in the catalogue, lifecycle `new`); `PROMOTED`
  (promotional, no availability meaning); `DANGEROUS`, `OVERSIZED` (shipping restrictions, a note);
  `CANNOT_BE_ORDERED` (not for sale in your country); `ONLY_FOR_SPECIAL_ORDER`; `EXTERNAL_WAREHOUSE`; `NOT_IN_OFFER`
  (not in the offer any more, no stock or prices); `PRODUCT_BLOCKED` (blocked for sale); `INVALID`;
  `BLOCKED_FOR_ZBL_*` (observed, undocumented; treated as not orderable).
- Products whose `product_status` contains one of `kina.distributors.tme.excluded-statuses` (default
  `CANNOT_BE_ORDERED`, `ONLY_FOR_SPECIAL_ORDER`, `EXTERNAL_WAREHOUSE`, `NOT_IN_OFFER`, `PRODUCT_BLOCKED`, `INVALID`,
  `BLOCKED_FOR_ZBL_*`; compared case-insensitively, a trailing `*` is a prefix) do not ship now and are dropped by
  `TmePartMapper` (counted as out-of-stock matches). `product_status` stays in `extra`.
- Part lookup with spaces: TME answers HTTP 400 `E_INPUT_PARAMS_VALIDATION_ERROR` ("Some characters are not permitted
  in symbols[0]") for `HCMA0703 2R2 R` (verified 2026-10-06), `HCMA0703-2R2-R` resolves and `HCMA07032R2R` finds
  nothing. `TmeClient.lookup` tries `PartLookupResult.variants` (whitespace runs as `-`, then removed; characters outside
  letters, digits and `-_./+#,()` dropped) as symbols, then all of them and the normalised form as `mpns[]`; a
  validation error on these calls counts as "not found", never `bad_response`.
- USB connectors (category `USB & IEEE1394 connectors`, verified 2026-10-05): description
  `Connector: USB C; socket; SMT; PIN: 16; horizontal; USB 2.0; 5A`; parameters `Type of connector` (`USB C`,
  `USB B micro`, `USB A`, `USB B`), `Connector` (`socket`/`plug`), `Number of pins` (4, 5, 6, 9, 10, 16, 24 seen;
  no 17/18), `Version` (`USB 2.0`, `USB 3.0`, `USB 3.1`, `USB 3.1 Gen 1`, `USB 3.1 Gen 2`, `USB 3.2`, `USB 3.2 Gen 2`,
  `USB 4.0`), `Data transfer rate` (`0.48Gbps`, `5Gbps`, `10Gbps`, `20Gbps`), `Connector variant` (`top board mount`,
  `middle board mount`, `bottom board mount`, `Gen.2x2`, `sealed`, `shielded`), `Electrical mounting` (`SMT`, `THT`,
  `SMT, THT`, `hybrid SMT/THT`, `Fully SMT`), `Spatial orientation` (`horizontal`, `vertical`, `angled 90°`,
  `straight`), `Connectors application` (`only for charging (6p)`), `IP rating` (`IP67`, `IP68`, `IPX7`),
  `Mechanical durability`, `Current rating`, `Rated voltage`. `Version` and `Data transfer rate` can disagree
  (`USB 4.0` + `20Gbps`): the rate wins. The search ANDs the phrase words (`USB C socket 24 horizontal 3.1`: 0 results,
  `USB C socket 16 2.0`: 50); cables and adapters (`USB cables and adapters`) and hubs match `USB C socket` too and are
  not connectors.
- Errors: `{"code":"E_INPUT_PARAMS_VALIDATION_ERROR",...}` -> `BAD_RESPONSE`; 401 -> refresh token once and retry;
  429 (and 502/503/504 with `Retry-After`) on any endpoint, the token request included -> retried within the request
  deadline (section 3.6), `RATE_LIMITED` when it runs out. The OpenAPI document defines no throttling `E_*` code.

### 9.3 LCSC via the JLCPCB parts database (`distributor/lcsc`)

- Config: `kina.jlcpcb.data-dir` (default `./data/jlcpcb`, in Docker `/data/jlcpcb`), `library` (default `parts-fts5.db`;
  alternatives `current-parts-fts5.db`, `basic-parts-fts5.db`), `base-url=https://bouni.github.io/kicad-jlcpcb-tools/`,
  `refresh-after=5d`, `check-interval=1h`, `max-results-per-search=200`, `pool-size=4` (read-only connections),
  `pool-wait=10s` (the longest a query waits for a free connection), `field-index.enabled=false` (the typed table, below)
  and `field-index.threads=0` (extraction threads, 0 = `min(16, cores)`).
- Download (same technique as kicad-jlcpcb-tools): read `<base>/chunk_num_fts5.txt` (for `parts-fts5.db`; the sentinel is
  `chunk_num_<name-without-.db>.txt` for the other libraries, e.g. `chunk_num_current_parts_fts5.txt`) -> integer N;
  download `<base>/<library>.zip.001` .. `.NNN` (80 MB chunks, zero-padded to 3 digits) into a temp directory, concatenate
  them into `<library>.zip`, extract the single entry, verify it opens as SQLite and `SELECT count(*) FROM parts` works,
  then atomically move it to `<data-dir>/<library>`; record `jlcpcb_database(id=1, downloaded_at=now, ...)`; delete temp files.
- Refresh policy: at startup, download in the background when the file is missing or `downloaded_at` is older than
  `refresh-after`. A file that exists without a `jlcpcb_database` row (pre-seeded or restored volume, fresh Postgres) is
  **adopted**: validated (`SELECT count(*) FROM parts`, about 20 s for the full 7.1 M-part file), registered with
  `downloaded_at` = the file's mtime, logged as `Adopted existing JLCPCB database ... (N parts, modified ...)`; an
  unusable file is re-downloaded.
  The data directory must be writable by uid 10001 for later refreshes (the image creates `/data/jlcpcb` owned by
  `kina`, so a new named volume inherits that; a file copied in as root only needs to be readable if the directory is
  writable). A scheduled task (`check-interval`) re-checks. While no database is available the LCSC client reports
  `UNAVAILABLE` ("JLCPCB database not downloaded yet"); searches on other distributors proceed. Swapping the file takes a
  write lock; queries take read locks.
- Connection pool (`JlcpcbSqliteSearch`): `pool-size` read-only connections, each opened
  `jdbc:sqlite:file:<path>?mode=ro&immutable=1` (the file is never modified in place, only replaced by a rename, so
  SQLite needs no file locking and no change checks) with the `kina_value` and `kina_at_least` functions registered per
  connection. A query takes the read lock, borrows a connection (a queue; at most `pool-wait`, else the query fails with
  `UNAVAILABLE`) and returns it. The swap and `reopen` take the write lock, which waits for the running queries, close
  every connection and open the new set, so a connection never reads a replaced inode. Measured on the full file (7.1 M
  rows, 24 cores, 8 threads x 20 searches of 8 different queries, FTS path): 1 connection 7.8 searches/s, 2: 15.8,
  4: 28.1, 8: 53.8; the typed field query: 88, 183, 395 and 750 searches/s.
- Typed in-stock table (`kina.jlcpcb.field-index.enabled`, field search phase B, DESIGN.md 3.8; study 9.4 and 9.5): the
  in-stock rows (`CAST("Stock" AS INTEGER) > 0`, about 724 000 of 7.1 M) are also kept as a typed table `part_index`
  (the SQLite form of the Postgres table of section 8: the same columns, arrays and `attrs` as JSON text, booleans as 0
  and 1, plus `fts_rowid` (the rowid of the row in the FTS5 table `parts`) and `stock`).
  - **Sidecar file, not the main file.** The table lives in `<data-dir>/<library without .db>.index.db`
    (`parts-fts5.index.db`), next to the main file. The main file stays read-only and `immutable`; nothing is ever written
    to it. Building the table inside a copy of the 5.3 GB file would copy 5.3 GB on every refresh and on every extractor
    version change. Readers `ATTACH DATABASE 'file:<sidecar>?mode=ro&immutable=1' AS idx` on every pooled connection; the
    table is read as `part_index` (no other table of that name exists) and joins the FTS5 table by `fts_rowid`.
  - **Contents.** `part_index` (built by `JlcpcbFieldIndexBuilder`: the in-stock rows are streamed from the main file in
    batches of 4096, mapped with `LcscPartMapper`, enriched and turned into index rows by `PartIndexRows` on
    `field-index.threads` threads, inserted in order by a writer thread) with its indexes (`(family, capacitance_f)`,
    `(family, resistance_ohm)`, `(family, inductance_h)`, `(family, positions)`, `(family, usb_type)` (all partial on
    the value `IS NOT NULL`), `(package_key, family)`, `(family)`, `(fts_rowid)`), `ANALYZE`, and `kina_meta(key,
    value)` with `index_version` (`ParametricExtractor.INDEX_VERSION`), `rows`, `built_at` and `source` (the
    fingerprint of the main file: its size and its `meta` row, part count, date and last update; no scan).
  - **Build, fresh download.** After download and validation and before the rename, the manager builds the sidecar
    from the file in `<data-dir>/tmp` as `<data-dir>/tmp/<library without .db>.index.db`, then warms both files (typed
    counts, the biggest families, a few FTS5 matches: the page cache is warm before the swap, study 12.2), then, under
    the search write lock, renames the **main file first, then the sidecar** (each one an atomic rename), and reopens
    the pool. The full file measured (validation 2026-10-09, 16 threads): 723 865 rows extracted and inserted in
    52.5 s (the extraction alone ran at about 33 000 rows/s in the study), indexes and `ANALYZE` 2.9 s, warm-up 5.9 s,
    sidecar 402 MB. A failed build is logged (`last_error`), the new file is installed without a sidecar
    and the FTS path serves until the next check builds it. A failed rename of the sidecar after the main file was
    installed is the sidecar's failure only: the download is recorded (`jlcpcb_database`, the status shows the new
    file), `last_error` names the typed table, the built sidecar is deleted and the FTS path serves until the next
    check builds it (v0.16, review B8).
  - **Build, adoption.** A main file without a current sidecar (a pre-seeded volume, an older `INDEX_VERSION`, a new
    extractor, a refresh that was interrupted between the two renames) is detected by `check()`; the sidecar is built in
    the background from the file in use (while the FTS path serves), warmed, and swapped in under the write lock. One
    build at a time, never next to a download (a download builds its own). With `kina.jlcpcb.auto-download=false` a
    file older than `refresh-after` is not replaced but keeps serving, so it is typed the same way.
  - **Version check.** A sidecar is attached only when `kina_meta.index_version` equals the running
    `ParametricExtractor.INDEX_VERSION` and `kina_meta.source` equals the fingerprint of the main file open on the same
    connection. A missing, older or foreign sidecar (a new main file with an old sidecar, which a crash between the two
    renames leaves) means "no typed table": every search takes today's FTS path, and `field_index.available` is false.
    The sidecar is attached to every connection of the pool or to none: when it cannot be attached to a later
    connection (it vanished or was replaced after the first one read it), it is detached from all of them and the FTS
    path serves; the pool itself stays open (v0.16, review B7; `JlcpcbSqlitePoolTest`).
  - **Status.** `list_distributors` `jlcpcb.field_index`: `{enabled, available, version, rows, built_at, building}`
    (`version`, `rows`, `built_at` null unless available).
- Field query (`LcscRetriever`, `LcscFieldSearch`, `SqliteFieldSql`): with the typed table attached, a request that
  states a constraint (`FieldRelaxation.statesConstraint`: a value, package, rating, connector attribute... beyond
  the family) runs as a `FieldQuery` (`FieldQueryBuilder`, distributor LCSC; the ratings only order, section 3.8, so
  the query is the same with and without `allow_below_spec`) instead of the FTS5 search; a free-text-only request
  (`RP2040`) and a request of the family alone (`resistor`) keep the FTS5 path, whose BM25 order is what they need.
  The steps run in the relaxation loop the field-first flow uses (`FieldRelaxation`, review B4).
  1. **Confirmed rows first.** `SqliteFieldSql.CONFIRMED` renders the stated-only form of a step (section 3.8): every
     value predicate demands a stated, matching value (`capacitance_f BETWEEN ? AND ?` instead of `IS NULL OR ...`),
     and every requested rating is stated (`NOT voltage_v IS NULL`, never compared: a part below spec stays a
     candidate). These are exactly the rows the full statement orders first (every requested attribute stated,
     ratings included; `LcscFieldIndexTest`). SQLite can seek this form (the planner lesson of
     study 12.2: the `IS NULL OR` form is a residual filter that reads every row of the family), so the plan is
     `SEARCH part_index USING INDEX part_index_cap (family=? AND capacitance_f>? AND capacitance_f<?)` (resistors:
     `_res`; connectors: `_pos`; USB: `_usb`), checked with `EXPLAIN QUERY PLAN` in `LcscFieldIndexTest` and
     `PartIndexPlanTest`. A chunk of candidates that lies within the confirmed rows (`LcscFieldSearch.candidates`
     with its offset; `total_results` is then their count) is read with this form.
  2. **Superset.** Otherwise `SqliteFieldSql.INSTANCE` (a part that does not state an attribute is kept, and a part
     below spec too: ratings are not filtered, section 3.8): the parts that state the most requested attributes
     (ratings included: confirmed first) first, then the highest stock, one pass with
     `count(*) OVER ()` for `total_results`. When the request names a family, only rows of a known family are
     candidates: a row of unknown family (about 76 000 in-stock rows of the full file: blank descriptions, families
     the parser does not know) would fill the window with whatever states a requested rating (12 V buck converters and
     buzzers for `40x40x10 fan 12V`, validation 2026-10-09) and the ranker cannot tell it from the request. Those rows
     are left to the FTS5 search of step 4, which fills the window as it did before the typed table existed.
     `SqliteFieldSql.select` (the superset of section 3.8) still keeps them. It scans the family (about 50 to 110 ms warm on the full file).
     A step is read in chunks of `max(2 x window, 20)` rows (`FieldRelaxation.chunk` of the window: one statement for
     the usual window, at most `max-candidates` rows) until the window is full, and keeps, in order, the candidates
     the Java check returns (`Check.returnable`), at most the window: the SQL ranges are wider than the Java check (a
     4.75k row is in the range of a 4.7k request and is left out by the check), and such rows must not take places the
     FTS search would otherwise fill (validation 2026-10-09: `4.7k 1% 0603 resistor` returned 38 parts where the FTS
     path returned 44).
     A candidate whose known rating is below the request (and `allow_below_spec` is false) takes no place either; it
     is handed to the ranker after the window, which excludes it and counts it in `excluded_below_spec` and
     `excluded_below_spec_detail`, as for the below-spec parts of an FTS window (project decision 2026-10-09). Unlike
     the PostgreSQL order (section 3.8: below spec last), the LCSC order does not put such parts last: they take their
     place by stock among the rows that state the ratings, as in an FTS window, so the counts tell the caller that
     `allow_below_spec` would find parts (e2e: `electrolytic capacitor 470uF 35V 105°C 5000h THT`). LCSC has no quota
     and the FTS search fills the places they leave.
  3. **Relaxation.** A step that has not *enough* (fewer than `max_results` candidates that pass the Java check and
     confirm a stated parameter, or none confirmed: the rule of the field-first flow, `FieldRelaxation.enough`) is followed by the next step of
     `FieldQuery.steps()` (free text first, then the ladder kinds in `@Relax` order), read the same way; a step that
     has enough ends the loop, also when the window is not full (the FTS search fills it). Until v0.15 the loop
     stopped on the rows the SQL matched (`total >= window`) and fetched twice the window as a patch for the rows the
     check then refused. The constraints and keywords the step used left out are reported as `constraints_relaxed`
     and `query_terms_dropped`. The pool wait of a typed query is `kina.jlcpcb.pool-wait`, at most what is left of
     the deadline.
  4. **Fallback and merge.** When the ladder is exhausted with fewer candidates than the window, or none of the
     candidates meets the request with its ratings verified, today's search (`JlcpcbQuery`, section above) runs and
     fills the rest of the window; the parts are merged (one per LCSC number) and `total_results` is the FTS count then.
     When the typed table is missing or not current, the request has no typed constraint, or the typed query fails
     (logged), the FTS search serves alone, exactly as with `field-index.enabled=false`. The typed table never reduces
     what a search can return.
  5. **Answers that differ from the FTS path, by the declared semantics** (validation 2026-10-09, phase C2). An
     impossible request (`22uF X7R 0201 100V`) comes back empty on the FTS path, whose phrase matches no row; the
     typed path also finds the rows that do not state the attributes (blank descriptions, an unreadable package such
     as `SMD,6.1x5.3mm`) and returns them as unverified parts with the hint that none confirms the request (section
     3.2 "Unconfirmed parts"). This is an improvement of the typed path, not a regression: such a part is kept on
     every path when it is found, as the superset rule requires, and the hint says that nothing is confirmed. A
     `tactile switch 6x6 SMD` request may return 6.2 x 6.2 mm and 6.3 x 6 mm switches, which the Java check accepts
     as 6x6 within the declared tolerance of 0.5 mm (section 3.4 "Switches"); the FTS phrase `6x6mm` never fetched
     them.
  Measured on the full file (window 40, warm / first run on a cold page cache): `10uF X7R 0805 25V` 53 ms (superset:
  fewer than 40 confirmed parts) / 760 ms, `4.7k 1% 0603` 2.4 ms / 75 ms, `female header 1x6 right angle` 12 ms / 76 ms,
  `USB-C receptacle 16 pin` 2.8 ms / 24 ms; the FTS path for the same queries 32, 33, 72, 23 ms warm and 400 to 1 025 ms
  cold.
- Schema (SQLite): `parts` is an **FTS5 virtual table with the trigram tokenizer** and columns
  `"LCSC Part", "First Category", "Second Category", "MFR.Part", "Package", "Solder Joint", "Manufacturer", "Library Type",
  "Description", "Datasheet", "Price", "Stock"` (`Solder Joint`, `Datasheet`, `Price`, `Stock` are unindexed). Also tables
  `categories("First Category","Second Category")`, `meta(filename,size,partcount,date,last_update)`, `mapping`.
- Query (`JlcpcbQuery`): tokens of 3+ characters go into `parts MATCH '"tok1" AND "tok2" ...'` (escape embedded double
  quotes by doubling); shorter tokens (`1k`, `5%`, `6P`, `XH`) become `"Description" LIKE '%tok%'` clauses; values,
  positions and pitches must also occur at a number boundary (`kina_value`: `10k` not in `510kΩ`, `6P` not in `16P`;
  positions also in `MFR.Part`, pitches also in `Package`); always `CAST("Stock" AS INTEGER) > 0`;
  `ORDER BY rank, CAST("Stock" AS INTEGER) DESC LIMIT <window>`. `totalResults` = `COUNT(*)` of the same predicate.
  Part lookup: `WHERE "LCSC Part" = ?`.
- Vocabulary mapping before querying: a double-quoted phrase is one term. Connector category phrases (quoted, or the
  words `female header(s)`, `female pin header`, `pin header(s)`, `terminal block`, `screw terminal`, `IC socket`) are
  matched as a column filter, e.g. `"Second Category" : "Female Header"` (matches `Female Headers` and
  `Pin Header & Female Header`), `"Second Category" : ("IC Socket" OR "Transistor Socket")`; the fan phrase
  `"Cooling fan"` matches the `Industrial Control Electrical / Cooling fan` rows (45, 26 in stock on 2026-10-07; the
  158 `Cooling Fan` rows had no stock); the LED phrases `"LED Indication - Discrete"` (also `Light Emitting Diodes
  (LED)`), `"Infrared LED Emitters"` (`Infrared (IR) LEDs`), `"RGB LEDs"` (also matches `RGB LEDs(Built-in IC)`) and
  `"Ultraviolet LEDs"`, and the switch phrases `"Tactile Switches"`, `"Pushbutton Switches"` (`Push Switches`), `"Toggle
  Switches"`, `"Slide Switches"`, `"Rocker Switches"`, `"DIP Switches"`, `"Rotary Switches"` (`Rotary Coding Switch`),
  `"Keylock Switches"`, `"Limit Switches"` (`Microswitches`), `"Reed Switches"` and `"Navigation Switches"` match the
  in-stock JLCPCB categories of the same names (6 611 `LED Indication - Discrete`, 13 496 `Tactile Switches` rows in
  stock on 2026-10-07). Mounting:
  `THT`, `PTH`, `through hole` -> `("Through Hole" OR "Plugin" OR "THT")`; `SMD`, `SMT`, `surface mount` ->
  `("SMD" OR "SMT" OR "Surface Mount")`. Orientation: `right angle`, `90°`, `90 degree`, `angled`, `horizontal` ->
  `"Right Angle"` (a THT term is then dropped: JLCPCB right-angle THT headers never say "Through Hole");
  `vertical`, `straight` -> `("Vertical" OR "Straight")`. Positions: `1x6`, `2*3`, `1x6P` -> `1x6P`; `6P` (upper-case),
  `6 pin`, `6-pos`, `6 position` -> `6P` (a lower-case `22p` stays a capacitance). `2.54 mm` -> `2.54mm`. Stop words
  include `dupont`, `style`, `degree(s)`, `pins`, `position(s)`. The 2-character CJK words (`弯插`, `插件`) cannot be
  trigram-matched and are only used by the extractor.
- USB vocabulary (mined from the 8 606 `Connectors / USB Connectors` rows, 6 503 in stock, 2026-10-05): descriptions
  only (no parametric columns), e.g. `-40℃~+85℃ 1 16P 20V 3,000 Cycles 3A 7.35mm Black Female Surface Mount, Right
  Angle Type-C USB 2.0 With Locating Pins`; the lone `1`/`2` is the port count. Types `Type-C` (2 739 rows), `TypeC`
  (131), `Type-A` (1 663), `TypeA` (64), `Type-B` (119), `Micro-B` (668), `MicroB` (15), `Micro-AB` (16), `Mini-B`
  (115), `Mini-AB` (19); Type-C positions `16P` (1 119), `24P` (804), `6P` (480), `14P` (107), `12P` (48), `2P`, `8P`,
  no 17P/18P (the only shell-counted Type-C is `TYPE-C-24` with package `SMD-26P`, out of stock); standards `USB 2.0`,
  `USB 3.0`, `USB 3.1` (841 Type-C rows, including 16P and 6P parts), `USB 3.2`, `USB4`/`USB 4`; `Female`/`Male`;
  `Surface Mount`, `Through Hole`, package `SMD`/`Plugin`/`插件`; `Right Angle`, `Vertical`, `Vertical, Flag`,
  `Side insertion`; mid-mount `Recessed`, `Sink board`, `Sinking`, `Laminated board`; `Clamping plate` (straddle-mount
  plugs); `With Locating Pins`, `with Post`; waterproof only in the part number (`IPX7`, `IPX8`) or `with O-ring`; no
  power-only or PD wording; `aP+bP` = several ports (`4P+4P`, `9P+9P`, `4P+14P` Type-A + Type-C).
  `JlcpcbQuery` maps `Type-C`/`TypeC`/`USB-C`/`USBC` -> `("Type-C" OR "TypeC")` (likewise `Micro-B`, `Micro-AB`,
  `Mini-B`, `Type-A`, `Type-B`; kind `FAMILY`), and, as kind `FEATURE` (dropped right after free-text keywords in the
  relaxation), `"USB 2.0"` -> `("USB 2.0" OR "USB2.0")`, `"USB 3"` -> `("USB 3" OR "USB3")`, `USB4` ->
  `("USB4" OR "USB 4")`, `mid-mount` -> `("Recessed" OR "Sink board" OR "Sinking" OR "Laminated board" OR "Mid-mount")`,
  `waterproof` -> `("IPX" OR "IP67" OR "IP68" OR "Waterproof" OR "O-ring")`, `"board lock"` -> `("Locating" OR
  "with Post" OR "Board Lock")`. A positions group `16P/17P/18P` is one `POSITIONS` term matched as an OR of its
  alternatives, each checked at a number boundary (`6P/7P/8P` never matches `16P`). `24P` is a positions token as before;
  the hyphen in `Type-C` is kept (trigram phrase).
- Minimum ratings (`JlcpcbQuery.Kind.RATING`, DESIGN 3.2): a query token `>=25V`, `>=6A`, `>=125mW` (units V, A, W with
  an optional `m`/`k` prefix) is not matched as text but checked by the SQLite function
  `kina_at_least("Description", unit, minimum)`: the description must state a value of that unit (at a number
  boundary, `m` milli, `M` mega, `k` kilo, `u` micro) at least that high, so `>=25V` matches `25V`, `35V` and `50V`
  parts. A rating is dropped after the dielectric, the package and the tolerance (it never counts towards the two terms
  a relaxation step keeps); a rating alone is no query.
- Out-of-stock count: when `ALL` finds nothing in stock, the same predicate without the stock filter is counted
  (`Result.outOfStock`, reported as `out_of_stock_matches`). The terms the relaxation dropped are reported as
  constraint names by term kind (`LcscClient.relaxed`; the response keeps those the returned parts really miss in
  `constraints_relaxed`, section 3.2) and the dropped free-text keywords as written (`LcscClient.droppedKeywords`, part
  of `query_terms_dropped`).
- Relaxation (`JlcpcbSqliteSearch`): `ALL` (every term) first. When it has no in-stock match, `RELAXED`: (1) remove
  the dead terms, i.e. terms that occur nowhere in the database (one `MATCH ... LIMIT 1` probe per matchable term,
  stock ignored, so it stops at the first hit; e.g. `dupont`, misspellings), and retry; (2) drop the least informative
  remaining term and retry, one term at a time, while at least 2 terms that are not ratings remain. Drop order by kind
  (the relaxation order of section 3.2): free-text keyword, feature, mounting, orientation, pitch, dielectric, package,
  tolerance (a value ending in `%`), rating, value, positions, family word, category; within a kind the last term of
  the query first; (3) when that finds nothing either, the same once more without the ratings (the ranker excludes
  the parts below them, or flags them with `allow_below_spec`; the closest parts beat an `ANY` match). A step whose
  predicate has no MATCH (LIKE-only, a full scan) is skipped. A step whose
  terms are exactly the parametric terms is reported as `PARAMETRIC`. Then `PARAMETRIC` (values, packages,
  dielectrics, family and connector terms) when not tried yet, then `ANY` (every matchable term OR-ed, no
  value-boundary check, BM25 order). The first step with a non-zero count defines both `totalResults` and the page,
  so paging is stable; the result carries the mode and the dropped terms (debug log).
- Mapping: `distributorPartNumber = "LCSC Part"`, `manufacturer`, `manufacturerPartNumber = "MFR.Part"`, `description`,
  `category = "First Category" + " / " + "Second Category"`, `packageName = "Package"`, `stock = int("Stock")`,
  `prices` parsed from `"Price"` strings like `1-199:0.0068,200-999:0.0056,1000-:0.0043` (`qty = lower bound`, USD),
  `datasheetUrl = "Datasheet"`, `photoUrl = null`, `productUrl = https://www.lcsc.com/product-detail/<LCSC>.html`,
  `attributes` via `ParametricExtractor` on the description, `extra = {library_type, solder_joints, second_category, jlcpcb_url: https://jlcpcb.com/partdetail/<LCSC>}`.
  `minimumOrderQuantity`/`orderMultiple` are null (not in the database).

## 10. Configuration (`application.yml`, environment-driven)

```yaml
spring:
  application.name: kina
  threads.virtual.enabled: true
  datasource:
    url: ${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/kina}
    username: ${SPRING_DATASOURCE_USERNAME:kina}
    password: ${SPRING_DATASOURCE_PASSWORD:kina}
  flyway.enabled: true
  ai.mcp.server:                 # property names verified against spring-ai-autoconfigure-mcp-server-common 2.0.1
    name: kina
    version: "@project.version@"  # Maven resource filtering
    type: SYNC
    protocol: STATELESS           # SSE | STREAMABLE | STATELESS
    streamable-http.mcp-endpoint: /mcp
    request-timeout: 3m           # above kina.search.max-request-duration (unused by STATELESS, set defensively)
server:
  port: ${PORT:8080}
  forward-headers-strategy: framework
management:                    # section 3.7: actuator on its own port, no authentication there
  server.port: ${KINA_METRICS_PORT:9090}
  endpoints.web.exposure.include: health,info,prometheus
  prometheus.metrics.export.enabled: true
kina:
  public-base-url: ${KINA_PUBLIC_BASE_URL:}
  security.mode: ${KINA_MODE:dev}
  security.oidc:                 # production only (section 6, 7.1)
    issuer-uri: "${OIDC_ISSUER_URI:}"
    client-id: "${OIDC_CLIENT_ID:}"
    client-secret: "${OIDC_CLIENT_SECRET:}"
    groups-claim: "${OIDC_GROUPS_CLAIM:groups}"                 # ID token first, then userinfo; dotted path for nested claims
    required-groups: "${OIDC_REQUIRED_GROUPS:}"                 # comma separated, any of them; empty = no group check
    allowed-email-domains: "${OIDC_ALLOWED_EMAIL_DOMAINS:}"     # comma separated; empty = any domain
    email-from-preferred-username: ${OIDC_EMAIL_FROM_PREFERRED_USERNAME:false}  # no email claim: preferred_username/upn with @
    require-verified-email: ${OIDC_REQUIRE_VERIFIED_EMAIL:true}  # false: email_verified=false ignored, domain still checked
    extra-scopes: "${OIDC_EXTRA_SCOPES:}"                       # besides openid profile email; offline_access is automatic
    token-encryption-key: "${KINA_TOKEN_ENCRYPTION_KEY:}"       # base64 of 32 bytes; unset = no upstream refresh tokens
    membership-recheck-interval: ${KINA_MEMBERSHIP_RECHECK_INTERVAL:1h}
    membership-grace: ${KINA_MEMBERSHIP_GRACE:4h}               # provider unreachable: access continues this long
    relogin-interval-without-recheck: ${KINA_RELOGIN_INTERVAL_WITHOUT_RECHECK:24h}
  tokens:
    validity: 30d                                               # static tokens created in the web UI
    ui-enabled: ${KINA_TOKENS_UI_ENABLED:true}
  oauth:                         # section 7
    access-token-validity: ${KINA_OAUTH_ACCESS_TOKEN_VALIDITY:1h}
    refresh-token-validity: ${KINA_OAUTH_REFRESH_TOKEN_VALIDITY:30d}
    trusted-client-metadata-hosts: "${KINA_OAUTH_TRUSTED_CLIENT_HOSTS:claude.ai,claude.com,*.anthropic.com}"
    client-metadata-cache: 1h
    auto-approve-trusted-clients: ${KINA_OAUTH_AUTO_APPROVE_TRUSTED_CLIENTS:true}
    unused-client-retention: 90d
    register-rate-limit-per-minute: ${KINA_OAUTH_REGISTER_RATE_LIMIT_PER_MINUTE:30}   # very high in src/test/resources
  cache:                       # section 3.2 "Cache model"
    ttl: ${KINA_CACHE_TTL:3d}  # search lists; stock/prices older than this that cannot be refreshed are stale
    empty-result-ttl: 1h       # cached searches with no in-stock part
    stock-ttl: ${KINA_CACHE_STOCK_TTL:24h}   # older cached stock/prices of returned parts are refreshed (section 3.2)
    metadata-retention:        # per distributor: forever (default) or a duration; purge by metadata_fetched_at
      TME: ${KINA_CACHE_METADATA_RETENTION_TME:forever}
      MOUSER: ${KINA_CACHE_METADATA_RETENTION_MOUSER:forever}
    stale-rank-penalty: ${KINA_CACHE_STALE_RANK_PENALTY:1.0}   # 1.0: every stale part ranks below every fresh one
  search:
    candidate-window: 40
    default-max-results: 10
    max-max-results: 50
    distributor-timeout: 20s     # active work per distributor fetch; rate-limit waits do not count
    max-request-duration: 2m     # hard cap per request (search, whole batch, get_part) incl. rate-limit waits
    strict-constraints: ${KINA_STRICT_CONSTRAINTS:}   # deprecated, section 3.4; empty = unset
    # hard-constraints: { inductor: "type,value,package,mounting,technology" }   # section 3.4; unset = the decided table
    low-stock-threshold: ${KINA_LOW_STOCK_THRESHOLD:10}   # low_stock: stock below this or below 2 x quantity
    quantity: { stock-shortfall-penalty: 0.3, moq-penalty: 0.3, low-stock-penalty: 0.3 }   # section 3.4 "Quantity"
    lifecycle: { last-time-buy-penalty: 0.1, supply-constrained-penalty: 0.05 }
    field-index:                 # section 3.8; written and re-indexed in every mode
      mode: ${KINA_FIELD_INDEX_MODE:off}           # off | shadow (log and count only) | augment | on (section 3.2)
      min-version: ${KINA_FIELD_INDEX_MIN_VERSION:0}   # older rows count as unknown in every rule but the family
      max-candidates: ${KINA_FIELD_INDEX_MAX_CANDIDATES:100}   # SQL recall limit (keys); parts ranked per distributor (3.8 "Candidate cap")
      max-live-calls-per-distributor: ${KINA_FIELD_INDEX_MAX_LIVE_CALLS:2}   # on: distributor calls one search may make
      reindex-batch-size: 500    # rows the re-index reads and writes at a time
      reindex-enabled: ${KINA_FIELD_INDEX_REINDEX_ENABLED:true}   # false in src/test/resources/config/application.yml
      reindex-interval: ${KINA_FIELD_INDEX_REINDEX_INTERVAL:1h}   # the sweep of rows not current (3.8 "Re-index and coverage")
      require-stated-constraint: ${KINA_FIELD_INDEX_REQUIRE_STATED_CONSTRAINT:true}   # section 3.2 "The stated-constraint rule"
  ranking:
    timeout: 5s                  # per query (deterministic + cross-encoder)
    batch-timeout: 60s
    score-cache-ttl: 1h
    cross-encoder:               # section 3.5
      enabled: ${KINA_CROSS_ENCODER_ENABLED:true}
      variant: ${KINA_CROSS_ENCODER_VARIANT:int8}          # int8 | fp32
      model-dir: "${KINA_CROSS_ENCODER_MODEL_DIR:${KINA_JLCPCB_DATA_DIR:./data/jlcpcb}/../cross-encoder}"
      model-url: "${KINA_CROSS_ENCODER_MODEL_URL:https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/main/}"
      threads: ${KINA_CROSS_ENCODER_THREADS:0}              # 0 = min(4, available processors)
      max-concurrent: 2
      batch-size: 16
      max-sequence-length: 256
      max-candidates: 40
      weight: 0.5
      check-interval: 1h
      download-timeout: 10m
      auto-download: ${KINA_CROSS_ENCODER_AUTO_DOWNLOAD:true}   # false in the image and in src/test/resources/config/application.yml
  distributors:
    mouser: { api-key: "${MOUSER_API_KEY:}", base-url: https://api.mouser.com/api/v1, max-results-per-search: 50, max-pages-per-search: 1,
              quota: { per-minute: "${MOUSER_QUOTA_PER_MINUTE:30}", per-day: "${MOUSER_QUOTA_PER_DAY:1000}" } }  # section 3.7 "API quota"
    tme:    { token: "${TME_TOKEN:}", secret: "${TME_APPLICATION_SECRET:}", country: "${COUNTRY:RO}", currency: EUR, language: en, base-url: https://api.tme.eu, max-results-per-search: 60, max-pages-per-search: 3,
              excluded-statuses: [CANNOT_BE_ORDERED, ONLY_FOR_SPECIAL_ORDER, EXTERNAL_WAREHOUSE, NOT_IN_OFFER, PRODUCT_BLOCKED,
                                  INVALID, "BLOCKED_FOR_ZBL_*"],
              quota: { per-minute: "${TME_QUOTA_PER_MINUTE:30}", per-day: "${TME_QUOTA_PER_DAY:2000}" } }  # assumed, TME publishes no limit
  metrics:
    save-interval: 30s           # section 3.7: counters saved to metrics_counters, database gauges recomputed
    backfill:                    # section 3.7 "Backfill"
      cron: "${KINA_METRICS_BACKFILL_CRON:0 0 6 * * *}"     # daily at 06:00, JVM time zone; also once at the first start
      enabled: ${KINA_METRICS_BACKFILL_ENABLED:true}       # false in src/test/resources/config/application.yml
      batch-size: 2000           # rows re-typed per UPDATE
  audit:                         # section 3.9: query_audit and user_projects
    enabled: ${KINA_AUDIT_ENABLED:true}
    require-project: ${KINA_AUDIT_REQUIRE_PROJECT:false}   # true: requests without a project are refused
    retention: ${KINA_AUDIT_RETENTION:forever}             # query_audit rows; user_projects is kept forever
  jlcpcb: { data-dir: "${KINA_JLCPCB_DATA_DIR:./data/jlcpcb}", library: "${KINA_JLCPCB_LIBRARY:parts-fts5.db}", base-url: https://bouni.github.io/kicad-jlcpcb-tools/, refresh-after: 5d, check-interval: 1h, max-results-per-search: 200,
            auto-download: true,    # false in src/test/resources/config/application.yml
            pool-size: "${KINA_JLCPCB_POOL_SIZE:4}", pool-wait: "${KINA_JLCPCB_POOL_WAIT:10s}",   # section 9.3
            field-index: { enabled: "${KINA_JLCPCB_FIELD_INDEX_ENABLED:false}", threads: "${KINA_JLCPCB_FIELD_INDEX_THREADS:0}" } }   # section 9.3
```

Production OIDC is configured only through `kina.security.oidc.*` (read when `kina.security.mode=prod`), not through
`spring.security.oauth2.client.*`: `OidcLoginConfiguration` (conditional on prod mode) builds the single registration
`oidc` lazily from the issuer's discovery document (`LazyOidcClientRegistrationRepository`, redirect URI
`{baseUrl}/login/oauth2/code/oidc`), so development mode needs no OIDC settings and production starts while the
provider is unreachable. A malformed `token-encryption-key` fails startup with a message saying how to generate one.
Comma-separated environment values bind to the list settings; leave unused duration and boolean variables unset (an
empty value is not a valid duration or boolean).

## 11. Docker

- `Dockerfile`: stage `build` `maven:3.9-eclipse-temurin-21` (copy `pom.xml`, `./mvnw`, `.mvn`, run
  `dependency:go-offline`, then copy `src`, `package -DskipTests`); stage `model` `alpine:3.22` with `curl` runs
  `docker/model/fetch-model.sh` (the only build-time dependency on Hugging Face); stage `runtime` `eclipse-temurin:21-jre`,
  non-root user `kina` (uid 10001), the model copied to `/opt/kina/cross-encoder` (owned by uid 10001, directories
  0555, files 0444), `ENV KINA_JLCPCB_DATA_DIR=/data/jlcpcb KINA_CROSS_ENCODER_MODEL_URL=/opt/kina/cross-encoder
  KINA_CROSS_ENCODER_AUTO_DOWNLOAD=false`, `/data` volume (JLCPCB database only), `EXPOSE 8080 9090`, `HEALTHCHECK` on
  `http://localhost:${KINA_METRICS_PORT:-9090}/actuator/health` (curl, management port), `ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED",
  "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/kina.jar"]` (native access for sqlite-jdbc;
  heap sized from the container memory limit; extra flags via `JAVA_TOOL_OPTIONS`). The ONNX Runtime jar bundles its
  native library (linux-x64/aarch64), extracted to the temp directory at first use; it loads in `eclipse-temurin:21-jre`
  as the non-root user.
- Model stage (`docker/model/fetch-model.sh`): downloads `config.json`, `tokenizer_config.json`, `vocab.txt` and the
  ONNX files of the requested variants from `CROSS_ENCODER_SOURCE`, checks each against the committed sha256sum file
  (`docker/model/ms-marco-MiniLM-L6-v2.sha256`; ONNX values equal the Hugging Face LFS ids) and fails the build on a
  mismatch, then writes `model.json` (`source`, `repo`, `revision`, `variant` = first requested, `variants`,
  `provisioned_by`, `downloaded_at`, per-file `size` and `sha256`; unknown fields are ignored by
  `ModelDownloader.Manifest`). Build arguments:
  - `CROSS_ENCODER_SOURCE`: default
    `https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/233902d25c440f23af6f7d6e94d2946bac0bee0a/`
    (pinned revision); any HTTP(S) directory with the same layout, e.g. a fine-tuned model served during the build.
  - `CROSS_ENCODER_VARIANTS`: `int8,fp32` (default, 138 MB layer) or `int8` (both int8 files, 46 MB) or `fp32`.
  - `CROSS_ENCODER_SHA256_FILE`: hash file name in `docker/model/`; a custom source needs its own.
  - `CROSS_ENCODER_SKIP_VERIFY=1`: skip the hash check (custom sources only; logged as a warning in the build).
  - `CROSS_ENCODER_REVISION`: revision for `model.json`; default taken from a Hugging Face `resolve/<rev>/` URL.
  The same script pre-fetches the pinned files for local runs (`docs/DEVELOPMENT.md`).
- Offline guarantee: with the image defaults, no code path downloads the model at runtime. A missing or invalid
  bundled directory logs one ERROR and ranking falls back to the deterministic order (3.5).
- `compose.yaml`: top-level `name: kina` (volumes are `kina_kina-data`, `kina_pgdata`, network `kina_default`; a
  pre-seeded JLCPCB file in `kina_kina-data` is adopted at startup, see 9.3; the volume no longer holds the model).
  Services:
  - `kina`: build `.`, ports `${KINA_PORT:-8080}:8080` and `${KINA_METRICS_BIND:-127.0.0.1}:${KINA_METRICS_PORT:-9090}:9090`
    (management port without authentication, localhost only by default, section 3.7), `env_file: .env` (optional),
    environment for the datasource, `KINA_JLCPCB_DATA_DIR=/data/jlcpcb` and `KINA_METRICS_PORT=9090` (the container
    always listens on 9090; the `.env` value only picks the host port), volume `kina-data:/data`,
    `mem_limit: ${KINA_MEM_LIMIT:-2g}` (heap = 75%; the ONNX Runtime session lives outside the heap),
    `depends_on: postgres (healthy)`.
  - `postgres`: `postgres:17-alpine`, `POSTGRES_DB/USER/PASSWORD=kina`, volume `pgdata`, healthcheck `pg_isready`.
- `.env.example` documenting every variable; `.env` is git-ignored.

## 12. Quality bar

- `./mvnw -q verify` must pass: unit tests for the query parser, parametric extractor, deterministic ranker, Mouser price
  parsing and mapping (JSON fixtures), TME mapping and token refresh (`MockRestServiceServer`), JLCPCB price parsing and
  SQLite search (build a tiny FTS5 database in the test), the cross-encoder tokenizer (fixtures from the Hugging Face
  tokenizer), ranker batching/timeouts, model download/verification and the rank blend with its fallbacks, PKCE, token hashing,
  OAuth metadata/register/authorize/token flow (MockMvc), bearer filter; group-claim evaluation, upstream token
  cipher, Client ID Metadata Document parsing and host allowlist, registration rate limit; a production-mode
  integration test against an in-process OIDC provider (`FakeOidcProvider`: login gate, refresh re-checks, grace,
  fallback without upstream token, static-token background re-check); Testcontainers-backed repository tests;
  metrics: the counter store (canonical tags, timers, restore), persistence round trip with Testcontainers (save,
  restore in a new store, never decreasing), a production-mode `@SpringBootTest` on random ports that scrapes
  `/actuator/prometheus` on the management port without credentials and checks the main port does not serve it, and
  the MCP integration test counting searches and tool calls, and the metrics backfill against Testcontainers
  (lower bounds moved and totals kept, the lowered rows survive the next save, idempotent across runs and restarts,
  re-typing after a vocabulary change, purged rows, the cap at the unknown value, the run at the first start only).
- No secrets in code, logs or test fixtures. Never log bearer tokens or API keys.
- Every external call has a timeout. Every distributor error is isolated per distributor.
