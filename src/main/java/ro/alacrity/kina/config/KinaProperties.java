package ro.alacrity.kina.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.convert.DurationStyle;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Every {@code kina.*} setting (DESIGN.md section 10). Defaults here mirror {@code application.yml} so tests
 * and partial configurations still bind. Records holding secrets mask them in {@code toString()}.
 */
@ConfigurationProperties("kina")
public record KinaProperties(
        String publicBaseUrl,
        @DefaultValue Security security,
        @DefaultValue Tokens tokens,
        @DefaultValue OAuth oauth,
        @DefaultValue Cache cache,
        @DefaultValue Search search,
        @DefaultValue Ranking ranking,
        @DefaultValue Distributors distributors,
        @DefaultValue Jlcpcb jlcpcb,
        @DefaultValue Metrics metrics,
        @DefaultValue Audit audit
) {

    @ConstructorBinding
    public KinaProperties {
        metrics = metrics == null ? new Metrics(Duration.ofSeconds(30), null) : metrics;
        audit = audit == null ? new Audit(true, false, null) : audit;
    }

    /** Without {@code audit} (tests that build the tree by hand): the defaults. */
    public KinaProperties(String publicBaseUrl, Security security, Tokens tokens, OAuth oauth, Cache cache,
                          Search search, Ranking ranking, Distributors distributors, Jlcpcb jlcpcb, Metrics metrics) {
        this(publicBaseUrl, security, tokens, oauth, cache, search, ranking, distributors, jlcpcb, metrics, null);
    }

    /** Without {@code metrics} (tests that build the tree by hand): the defaults. */
    public KinaProperties(String publicBaseUrl, Security security, Tokens tokens, OAuth oauth, Cache cache,
                          Search search, Ranking ranking, Distributors distributors, Jlcpcb jlcpcb) {
        this(publicBaseUrl, security, tokens, oauth, cache, search, ranking, distributors, jlcpcb, null, null);
    }

    /** {@code kina.public-base-url} if non-blank. */
    public boolean hasPublicBaseUrl() {
        return publicBaseUrl != null && !publicBaseUrl.isBlank();
    }

    public enum Mode { DEV, PROD }

    public record Security(@DefaultValue("dev") Mode mode, @DefaultValue Oidc oidc) {

        @ConstructorBinding
        public Security {
        }

        /** Convenience for tests and code that only cares about the mode. */
        public Security(Mode mode) {
            this(mode, new Oidc(null, null, null));
        }

        /**
         * True when group authorisation is enforced: production mode and at least one required group. Development
         * mode never enforces it (the development admin has no groups).
         */
        public boolean enforcesGroups() {
            return mode == Mode.PROD && oidc != null && !oidc.requiredGroups().isEmpty();
        }
    }

    /**
     * {@code kina.security.oidc.*}: generic OIDC provider used for web login in production mode, plus the group
     * authorisation settings (DESIGN.md 7.1).
     *
     * @param groupsClaim                    claim holding the user's groups; read from the ID token first, then from
     *                                       userinfo; a dotted path ({@code realm_access.roles}) reaches nested claims
     * @param requiredGroups                 a user must be in at least one of these groups (case-insensitive); empty
     *                                       disables the group check
     * @param allowedEmailDomains            optional: the {@code email} claim must end in one of these domains
     * @param emailFromPreferredUsername     when no {@code email} claim is present, take the address from
     *                                       {@code preferred_username} or {@code upn} if it contains {@code @}
     * @param requireVerifiedEmail           with allowed e-mail domains: refuse an address the provider marks as
     *                                       unverified ({@code email_verified=false}); false trusts the provider's
     *                                       domain-restricted login and only checks the domain
     * @param extraScopes                    scopes requested in addition to {@code openid profile email}
     * @param tokenEncryptionKey             base64 of 32 bytes; AES-GCM key for stored upstream refresh tokens; unset:
     *                                       upstream refresh tokens are not stored (fallback: periodic re-login)
     * @param membershipRecheckInterval      maximum age of a membership check before it is repeated
     * @param membershipGrace                how long after the last successful check access continues while the
     *                                       provider is unreachable
     * @param reloginIntervalWithoutRecheck  without a stored upstream refresh token: how long after the last
     *                                       interactive login refresh grants (and static tokens) keep working
     */
    public record Oidc(String issuerUri, String clientId, String clientSecret,
                       @DefaultValue("groups") String groupsClaim,
                       @DefaultValue List<String> requiredGroups,
                       @DefaultValue List<String> allowedEmailDomains,
                       @DefaultValue("false") boolean emailFromPreferredUsername,
                       @DefaultValue List<String> extraScopes,
                       String tokenEncryptionKey,
                       @DefaultValue("1h") Duration membershipRecheckInterval,
                       @DefaultValue("4h") Duration membershipGrace,
                       @DefaultValue("24h") Duration reloginIntervalWithoutRecheck,
                       @DefaultValue("true") boolean requireVerifiedEmail) {

        @ConstructorBinding
        public Oidc {
            groupsClaim = groupsClaim == null || groupsClaim.isBlank() ? "groups" : groupsClaim.strip();
            requiredGroups = cleaned(requiredGroups);
            allowedEmailDomains = cleaned(allowedEmailDomains);
            extraScopes = cleaned(extraScopes);
            membershipRecheckInterval = membershipRecheckInterval == null ? Duration.ofHours(1)
                    : membershipRecheckInterval;
            membershipGrace = membershipGrace == null ? Duration.ofHours(4) : membershipGrace;
            reloginIntervalWithoutRecheck = reloginIntervalWithoutRecheck == null ? Duration.ofHours(24)
                    : reloginIntervalWithoutRecheck;
        }

        /** Issuer and client only; every group-authorisation setting at its default (no group check). */
        public Oidc(String issuerUri, String clientId, String clientSecret) {
            this(issuerUri, clientId, clientSecret, null, null, null, false, null, null, null, null, null, true);
        }

        /** Every setting except {@code requireVerifiedEmail}, which is on (the default). */
        public Oidc(String issuerUri, String clientId, String clientSecret, String groupsClaim,
                    List<String> requiredGroups, List<String> allowedEmailDomains, boolean emailFromPreferredUsername,
                    List<String> extraScopes, String tokenEncryptionKey, Duration membershipRecheckInterval,
                    Duration membershipGrace, Duration reloginIntervalWithoutRecheck) {
            this(issuerUri, clientId, clientSecret, groupsClaim, requiredGroups, allowedEmailDomains,
                    emailFromPreferredUsername, extraScopes, tokenEncryptionKey, membershipRecheckInterval,
                    membershipGrace, reloginIntervalWithoutRecheck, true);
        }

        public boolean isConfigured() {
            return issuerUri != null && !issuerUri.isBlank() && clientId != null && !clientId.isBlank();
        }

        public boolean hasTokenEncryptionKey() {
            return tokenEncryptionKey != null && !tokenEncryptionKey.isBlank();
        }

        private static List<String> cleaned(List<String> values) {
            return values == null ? List.of()
                    : values.stream().filter(v -> v != null && !v.isBlank()).map(String::strip).toList();
        }

        @Override
        public String toString() {
            return "Oidc[issuerUri=" + issuerUri + ", clientId=" + clientId + ", clientSecret="
                    + (clientSecret == null || clientSecret.isBlank() ? "" : "***") + ", groupsClaim=" + groupsClaim
                    + ", requiredGroups=" + requiredGroups + ", allowedEmailDomains=" + allowedEmailDomains
                    + ", emailFromPreferredUsername=" + emailFromPreferredUsername + ", extraScopes=" + extraScopes
                    + ", tokenEncryptionKey=" + (hasTokenEncryptionKey() ? "***" : "")
                    + ", membershipRecheckInterval=" + membershipRecheckInterval + ", membershipGrace="
                    + membershipGrace + ", reloginIntervalWithoutRecheck=" + reloginIntervalWithoutRecheck
                    + ", requireVerifiedEmail=" + requireVerifiedEmail + "]";
        }
    }

    /**
     * {@code kina.tokens.*}: personal (static) access tokens created in the web UI.
     *
     * @param validity  lifetime of a token created in the web UI
     * @param uiEnabled false: {@code /} only explains that access goes through Claude's connector and
     *                  {@code POST /tokens} is 404
     */
    public record Tokens(@DefaultValue("30d") Duration validity, @DefaultValue("true") boolean uiEnabled) {
    }

    /**
     * {@code kina.oauth.*}: the OAuth authorization server for MCP clients (DESIGN.md 7).
     *
     * @param refreshTokenValidity           lifetime of a refresh token (rotated on every use)
     * @param accessTokenValidity            lifetime of an access token issued by {@code /oauth/token}
     * @param trustedClientMetadataHosts     hosts whose {@code https://} client IDs are accepted as Client ID
     *                                       Metadata Documents; {@code *.example.com} matches every subdomain
     * @param clientMetadataCache            how long a fetched metadata document is reused
     * @param autoApproveTrustedClients      skip the consent page for metadata-document clients (non-loopback
     *                                       redirect URIs only)
     * @param unusedClientRetention          dynamically registered clients unused for this long and without live
     *                                       tokens are deleted
     * @param registerRateLimitPerMinute     {@code POST /oauth/register} requests per client IP and minute; 0 or
     *                                       less disables the limit
     */
    public record OAuth(@DefaultValue("30d") Duration refreshTokenValidity,
                        @DefaultValue("1h") Duration accessTokenValidity,
                        @DefaultValue({"claude.ai", "claude.com", "*.anthropic.com"})
                        List<String> trustedClientMetadataHosts,
                        @DefaultValue("1h") Duration clientMetadataCache,
                        @DefaultValue("true") boolean autoApproveTrustedClients,
                        @DefaultValue("90d") Duration unusedClientRetention,
                        @DefaultValue("30") int registerRateLimitPerMinute) {

        public static final List<String> DEFAULT_TRUSTED_HOSTS = List.of("claude.ai", "claude.com", "*.anthropic.com");

        @ConstructorBinding
        public OAuth {
            refreshTokenValidity = refreshTokenValidity == null ? Duration.ofDays(30) : refreshTokenValidity;
            accessTokenValidity = accessTokenValidity == null ? Duration.ofHours(1) : accessTokenValidity;
            trustedClientMetadataHosts = trustedClientMetadataHosts == null ? DEFAULT_TRUSTED_HOSTS
                    : trustedClientMetadataHosts.stream().filter(h -> h != null && !h.isBlank()).map(String::strip)
                    .toList();
            clientMetadataCache = clientMetadataCache == null ? Duration.ofHours(1) : clientMetadataCache;
            unusedClientRetention = unusedClientRetention == null ? Duration.ofDays(90) : unusedClientRetention;
        }
    }

    /**
     * {@code kina.cache.*} (DESIGN.md 3.2 "Cache model").
     *
     * @param ttl               freshness of cached Mouser/TME search lists and of a cached part's stock and prices
     *                          (default 3 days): a list older than this is searched again; a part whose stock and prices
     *                          are older and cannot be refreshed is returned with {@code stale: true}. Search lists are
     *                          purged after {@code 2 x ttl}
     * @param emptyResultTtl    freshness of a cached search that found no in-stock part (a transient distributor glitch
     *                          or a new listing should not hide parts for the whole {@code ttl})
     * @param stockTtl          age after which the stock and prices of a cached part about to be returned are refreshed
     *                          with a cheap distributor call (TME {@code /products/data}, Mouser part-number search;
     *                          DESIGN.md 3.2 "Stock refresh")
     * @param metadataRetention per distributor ({@code TME}, {@code MOUSER}) how long a cached part's metadata (everything
     *                          but stock, prices and availability) is kept after it was last fetched: {@code forever}
     *                          (the default for every distributor) or a duration ({@code 3d}); the purge deletes rows
     *                          older than a finite retention. The switch exists to honour a distributor's notice
     * @param staleRankPenalty  subtracted from the score of a part whose stock and prices are stale (older than
     *                          {@code ttl}) before the list is re-sorted; the default 1.0 puts every stale part below every
     *                          fresh one (scores are in [0, 1])
     */
    public record Cache(@DefaultValue("3d") Duration ttl, @DefaultValue("1h") Duration emptyResultTtl,
                        @DefaultValue("24h") Duration stockTtl, Map<String, String> metadataRetention,
                        @DefaultValue("1.0") double staleRankPenalty) {

        /** The value of {@code metadataRetention} that keeps metadata without a time limit. */
        public static final String FOREVER = "forever";

        @ConstructorBinding
        public Cache {
            ttl = ttl == null ? Duration.ofDays(3) : ttl;
            emptyResultTtl = emptyResultTtl == null ? Duration.ofHours(1) : emptyResultTtl;
            stockTtl = stockTtl == null ? Duration.ofHours(24) : stockTtl;
            Map<String, String> retention = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            if (metadataRetention != null) {
                metadataRetention.forEach((k, v) -> {
                    if (k != null && v != null && !v.isBlank()) {
                        retention.put(k.strip(), v.strip());
                        parseRetention(k, v);   // a malformed value fails startup
                    }
                });
            }
            metadataRetention = Collections.unmodifiableMap(retention);
        }

        /** Without {@code stockTtl} (tests): 24 hours. */
        public Cache(Duration ttl, Duration emptyResultTtl) {
            this(ttl, emptyResultTtl, null, null, 1.0);
        }

        /**
         * How long the metadata of {@code distributor}'s cached parts is kept; empty for {@code forever} (the default
         * when nothing is configured).
         */
        public Optional<Duration> metadataRetention(String distributor) {
            String value = metadataRetention.get(distributor);
            return value == null ? Optional.empty() : parseRetention(distributor, value);
        }

        private static Optional<Duration> parseRetention(String distributor, String value) {
            String v = value.strip();
            if (FOREVER.equalsIgnoreCase(v)) {
                return Optional.empty();
            }
            try {
                Duration d = DurationStyle.detectAndParse(v);
                if (d.isNegative() || d.isZero()) {
                    throw new IllegalArgumentException("must be positive");
                }
                return Optional.of(d);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("kina.cache.metadata-retention." + distributor
                        + " must be 'forever' or a positive duration such as 3d, not '" + value + "'", e);
            }
        }
    }

    /**
     * {@code kina.metrics.*} (DESIGN.md 3.7).
     *
     * @param saveInterval how often the counters are saved to {@code metrics_counters} and the database gauges are
     *                     recomputed (read by the {@code @Scheduled} methods through the same property)
     * @param backfill     the daily metrics backfill ({@code MetricsBackfill})
     */
    public record Metrics(@DefaultValue("30s") Duration saveInterval, @DefaultValue Backfill backfill) {

        public Metrics {
            backfill = backfill == null ? new Backfill(null, true, 2000) : backfill;
        }
    }

    /**
     * {@code kina.audit.*} (DESIGN.md 3.9 "Audit log").
     *
     * @param enabled        false: nothing is written to {@code query_audit} or {@code user_projects}
     * @param requireProject true: a search or lookup without a {@code project} is refused (MCP tool error, REST 400,
     *                       a form message on the web)
     * @param retention      how long {@code query_audit} rows are kept; empty or {@code forever} (the default): forever.
     *                       {@code user_projects} is never purged
     */
    public record Audit(@DefaultValue("true") boolean enabled, @DefaultValue("false") boolean requireProject,
                        String retention) {

        public Audit {
            period(retention);   // a malformed retention fails startup
        }

        /** The retention as a duration, empty for {@code forever}. */
        public Optional<Duration> retentionPeriod() {
            return period(retention);
        }

        private static Optional<Duration> period(String retention) {
            if (retention == null || retention.isBlank() || retention.strip().equalsIgnoreCase("forever")) {
                return Optional.empty();
            }
            Duration d = DurationStyle.detectAndParse(retention.strip());
            if (d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("kina.audit.retention must be positive or forever, not "
                        + retention);
            }
            return Optional.of(d);
        }
    }

    /**
     * {@code kina.metrics.backfill.*} (DESIGN.md 3.7 "Backfill").
     *
     * @param cron      when the backfill runs, a Spring cron expression in the JVM's default time zone (read by the
     *                  {@code @Scheduled} method through the same property)
     * @param enabled   false: neither the daily run nor the run at startup
     * @param batchSize rows read and re-typed per UPDATE
     */
    public record Backfill(@DefaultValue("0 0 6 * * *") String cron, @DefaultValue("true") boolean enabled,
                           @DefaultValue("2000") int batchSize) {

        public Backfill {
            cron = cron == null || cron.isBlank() ? "0 0 6 * * *" : cron;
            if (batchSize <= 0) {
                throw new IllegalArgumentException("kina.metrics.backfill.batch-size must be positive, not "
                        + batchSize);
            }
        }
    }

    /**
     * {@code kina.search.*}.
     *
     * @param distributorTimeout active-work budget of one distributor fetch; time spent waiting on a rate limit does
     *                           not count (DESIGN.md 3.6)
     * @param maxRequestDuration hard cap on one incoming request ({@code search_parts}, a whole batch, {@code get_part})
     *                           within which rate-limited distributor calls may wait and retry
     * @param strictConstraints  deprecated ({@code KINA_STRICT_CONSTRAINTS}): {@code mounting}, {@code technology} or
     *                           {@code elements} missing from a non-empty list are removed from every family's hard
     *                           constraints, with a warning; null (or empty) when not set. Use {@code hardConstraints}
     * @param hardConstraints    per family ({@code resistor}, {@code capacitor}, {@code inductor}, {@code ferrite},
     *                           {@code crystal}, {@code oscillator}, {@code diode}, {@code transistor},
     *                           {@code regulator}, {@code connector}, {@code usb}, {@code default}) the constraints that
     *                           are never relaxed; a family listed here replaces the code default
     *                           ({@code search.ConstraintPolicy}, DESIGN.md 3.4 "Hard constraints")
     * @param quantity           ranking penalties for the order quantity, low stock and the minimum order quantity
     * @param lifecycle          ranking penalties for last-time-buy and supply-constrained parts
     * @param lowStockThreshold  a part with less stock than this (or less than twice the quantity) is
     *                           {@code low_stock} (DESIGN.md 3.4 "Quantity")
     * @param fieldIndex         the field index of the cache ({@code part_index}, DESIGN.md 3.8)
     */
    public record Search(
            @DefaultValue("40") int candidateWindow,
            @DefaultValue("10") int defaultMaxResults,
            @DefaultValue("50") int maxMaxResults,
            @DefaultValue("12s") Duration distributorTimeout,
            @DefaultValue("2m") Duration maxRequestDuration,
            List<String> strictConstraints,
            Map<String, List<String>> hardConstraints,
            @DefaultValue Quantity quantity,
            @DefaultValue Lifecycle lifecycle,
            @DefaultValue("10") int lowStockThreshold,
            @DefaultValue FieldIndex fieldIndex) {

        public static final int DEFAULT_LOW_STOCK_THRESHOLD = 10;

        @ConstructorBinding
        public Search {
            strictConstraints = strictConstraints == null ? null : strictConstraints.stream()
                    .filter(c -> c != null && !c.isBlank())
                    .map(c -> c.strip().toLowerCase(java.util.Locale.ROOT)).toList();
            if (strictConstraints != null && strictConstraints.isEmpty()) {
                strictConstraints = null;   // KINA_STRICT_CONSTRAINTS unset (application.yml maps it to "")
            }
            Map<String, List<String>> hard = new java.util.LinkedHashMap<>();
            if (hardConstraints != null) {
                hardConstraints.forEach((family, names) -> {
                    if (family != null) {
                        hard.put(family, names == null ? List.of() : List.copyOf(names));
                    }
                });
            }
            hardConstraints = Collections.unmodifiableMap(hard);
            quantity = quantity == null ? Quantity.DEFAULTS : quantity;
            lifecycle = lifecycle == null ? Lifecycle.DEFAULTS : lifecycle;
            lowStockThreshold = lowStockThreshold <= 0 ? DEFAULT_LOW_STOCK_THRESHOLD : lowStockThreshold;
            fieldIndex = fieldIndex == null ? FieldIndex.DEFAULTS : fieldIndex;
        }

        /** Without the field index settings (its defaults). */
        public Search(int candidateWindow, int defaultMaxResults, int maxMaxResults, Duration distributorTimeout,
                      Duration maxRequestDuration, List<String> strictConstraints,
                      Map<String, List<String>> hardConstraints, Quantity quantity, Lifecycle lifecycle,
                      int lowStockThreshold) {
            this(candidateWindow, defaultMaxResults, maxMaxResults, distributorTimeout, maxRequestDuration,
                    strictConstraints, hardConstraints, quantity, lifecycle, lowStockThreshold, null);
        }

        /** With the default hard constraints, penalties and low-stock threshold (tests). */
        public Search(int candidateWindow, int defaultMaxResults, int maxMaxResults, Duration distributorTimeout,
                      Duration maxRequestDuration) {
            this(candidateWindow, defaultMaxResults, maxMaxResults, distributorTimeout, maxRequestDuration, null, null,
                    null, null, DEFAULT_LOW_STOCK_THRESHOLD, null);
        }
    }

    /**
     * {@code kina.search.field-index.*}: the field index of the Mouser and TME cache ({@code part_index}, DESIGN.md
     * 3.8). The index is written with every cache write and re-indexed in the background in every mode; the mode only
     * decides what a search does with it.
     *
     * @param mode            {@code off} (default): searches never read it; {@code shadow}: the field query runs next to
     *                        the cached-search path and only logs and counts (no behaviour change); {@code augment} and
     *                        {@code on}: the flows of phase B
     * @param minVersion      rows indexed by an extractor older than this are kept by every rule but the family; 0:
     *                        {@code ParametricExtractor.INDEX_VERSION} while older rows exist
     * @param maxCandidates   rows one field query returns at most (default 100), and the most parts per distributor
     *                        the ranking stage checks and ranks (the parts in front of the list first)
     * @param reindexBatchSize rows the re-index job reads and writes at a time
     * @param reindexEnabled  false: no re-index job at startup (the writer still writes)
     * @param maxLiveCallsPerDistributor distributor calls (one per phrase, paging included) a search of the
     *                        {@code on} mode may make at most per distributor (Mouser's quota is 1 000 calls a day)
     * @param requireStatedConstraint true (default): a request whose field query holds nothing the request states
     *                        (no free text, no part number, no constraint beyond the family: {@code mosfet}) never
     *                        reads the index ({@code augment} adds nothing, {@code on} takes the cached-search path
     *                        with reason {@code generic}); false: such a request reads the index too, which then
     *                        returns the first {@code max-candidates} in-stock parts of the family
     * @param reindexInterval how often the re-index sweep runs after the startup run (default 1 hour; read by the
     *                        {@code @Scheduled} method through the same property): it re-indexes the rows that are not
     *                        current, which every cache write should have kept current (a safety net)
     */
    public record FieldIndex(@DefaultValue("off") FieldIndexMode mode, @DefaultValue("0") int minVersion,
                             @DefaultValue("100") int maxCandidates, @DefaultValue("500") int reindexBatchSize,
                             @DefaultValue("true") boolean reindexEnabled,
                             @DefaultValue("2") int maxLiveCallsPerDistributor,
                             @DefaultValue("true") boolean requireStatedConstraint,
                             @DefaultValue("1h") Duration reindexInterval) {

        /** The default of {@code max-candidates}: 100 (DESIGN.md 3.8 "Candidate cap"). */
        public static final int DEFAULT_MAX_CANDIDATES = 100;

        /** The default of {@code reindex-interval}: 1 hour. */
        public static final Duration DEFAULT_REINDEX_INTERVAL = Duration.ofHours(1);

        public static final FieldIndex DEFAULTS = new FieldIndex(FieldIndexMode.OFF, 0, DEFAULT_MAX_CANDIDATES, 500,
                true, 2, true, DEFAULT_REINDEX_INTERVAL);

        @ConstructorBinding
        public FieldIndex {
            mode = mode == null ? FieldIndexMode.OFF : mode;
            minVersion = Math.max(0, minVersion);
            maxCandidates = maxCandidates <= 0 ? DEFAULT_MAX_CANDIDATES : maxCandidates;
            reindexBatchSize = reindexBatchSize <= 0 ? 500 : reindexBatchSize;
            maxLiveCallsPerDistributor = maxLiveCallsPerDistributor <= 0 ? 2 : maxLiveCallsPerDistributor;
            reindexInterval = reindexInterval == null || reindexInterval.isNegative() || reindexInterval.isZero()
                    ? DEFAULT_REINDEX_INTERVAL : reindexInterval;
        }

        /** With the re-index interval at its default. */
        public FieldIndex(FieldIndexMode mode, int minVersion, int maxCandidates, int reindexBatchSize,
                          boolean reindexEnabled, int maxLiveCallsPerDistributor, boolean requireStatedConstraint) {
            this(mode, minVersion, maxCandidates, reindexBatchSize, reindexEnabled, maxLiveCallsPerDistributor,
                    requireStatedConstraint, DEFAULT_REINDEX_INTERVAL);
        }

        /** Without the live-call cap (its default). */
        public FieldIndex(FieldIndexMode mode, int minVersion, int maxCandidates, int reindexBatchSize,
                          boolean reindexEnabled) {
            this(mode, minVersion, maxCandidates, reindexBatchSize, reindexEnabled, 2, true);
        }

        /** With the live-call cap and the stated-constraint rule at its default. */
        public FieldIndex(FieldIndexMode mode, int minVersion, int maxCandidates, int reindexBatchSize,
                          boolean reindexEnabled, int maxLiveCallsPerDistributor) {
            this(mode, minVersion, maxCandidates, reindexBatchSize, reindexEnabled, maxLiveCallsPerDistributor, true);
        }
    }

    /** What a search does with the field index ({@code kina.search.field-index.mode}). */
    public enum FieldIndexMode {
        /** Never read by a search. */
        OFF,
        /** Read next to the cached-search path, logged and counted only. */
        SHADOW,
        /** The field query's candidates are added to a cached list (no new distributor calls). */
        AUGMENT,
        /** Field-first search with the phrase journal (DESIGN.md 3.2 "Field-first flow"). */
        ON
    }

    /**
     * {@code kina.search.quantity.*}: deterministic-score deductions for the order quantity (DESIGN.md 3.4
     * "Quantity"). They are subtracted from the deterministic score and again from the final (blended) score.
     *
     * @param stockShortfallPenalty deduction for a part with fewer pieces in stock than the quantity (such a part also
     *                              ranks below every part that has enough)
     * @param moqPenalty            largest deduction for a minimum order quantity above the quantity, also for a
     *                              quantity of 1 ({@code moqPenalty * min(1, log10(moq / quantity) / 3)}: complete at
     *                              1000x, so a 2000-piece MOQ for a 1-piece request loses all of it)
     * @param lowStockPenalty       deduction for a {@code low_stock} part that can still supply the quantity
     */
    public record Quantity(@DefaultValue("0.3") double stockShortfallPenalty, @DefaultValue("0.3") double moqPenalty,
                           @DefaultValue("0.3") double lowStockPenalty) {

        public static final Quantity DEFAULTS = new Quantity(0.3, 0.3, 0.3);

        @ConstructorBinding
        public Quantity {
        }

        /** Without the low-stock penalty (tests): 0.3. */
        public Quantity(double stockShortfallPenalty, double moqPenalty) {
            this(stockShortfallPenalty, moqPenalty, 0.3);
        }
    }

    /**
     * {@code kina.search.lifecycle.*}: deductions by the part's {@code lifecycle} (DESIGN.md 3.4), subtracted from the
     * deterministic score and again from the final (blended) score.
     *
     * @param lastTimeBuyPenalty       {@code last_time_buy}: TME {@code AVAILABLE_WHILE_STOCKS_LAST}, Mouser end of
     *                                 life, obsolete, not recommended for new designs
     * @param supplyConstrainedPenalty {@code supply_constrained}: TME {@code HARDLY_AVAILABLE}
     */
    public record Lifecycle(@DefaultValue("0.1") double lastTimeBuyPenalty,
                            @DefaultValue("0.05") double supplyConstrainedPenalty) {

        public static final Lifecycle DEFAULTS = new Lifecycle(0.1, 0.05);
    }

    /**
     * {@code kina.ranking.*} (DESIGN.md 3.3).
     *
     * @param timeout       budget for ranking one query (deterministic + cross-encoder); 40 candidates take about
     *                      0.1 to 0.35 s, so the default leaves a wide margin inside the 20 s requirement
     * @param batchTimeout  overall ranking budget of one {@code search_parts_batch}
     * @param scoreCacheTtl lifetime of cached raw cross-encoder scores (normalised query + part key)
     */
    public record Ranking(
            @DefaultValue("5s") Duration timeout,
            @DefaultValue("60s") Duration batchTimeout,
            @DefaultValue("1h") Duration scoreCacheTtl,
            @DefaultValue CrossEncoder crossEncoder) {
    }

    /**
     * {@code kina.ranking.cross-encoder.*}: the in-process MiniLM cross-encoder blended with the deterministic ranker
     * (DESIGN.md 3.5).
     *
     * @param enabled           false: deterministic ranking only ({@code ranking: "fallback"})
     * @param variant           {@code int8} (quantised, about 2x faster, CPU-specific file) or {@code fp32}
     * @param modelDir          where the model files live / are downloaded to
     * @param modelUrl          base of the model files: a Hugging Face {@code resolve/<revision>/} URL or any HTTP(S)
     *                          directory with the same layout, or a local directory (used in place, no download)
     * @param threads           ONNX Runtime intra-op threads; 0 = {@code min(4, availableProcessors)}
     * @param maxConcurrent     concurrent scoring calls; further calls wait within their ranking budget
     * @param batchSize         pairs per inference call
     * @param maxSequenceLength tokens per pair, {@code [CLS] query [SEP] document [SEP]} (the document is cut first)
     * @param maxCandidates     candidates scored per query, shared proportionally between distributors
     * @param weight            {@code final = (1 - weight) * ranknorm(deterministic) + weight * ranknorm(model)}
     * @param checkInterval     how often a missing or failed model is retried
     * @param downloadTimeout   upper bound for downloading one model file
     * @param autoDownload      false: never download, only use files already present (tests, air-gapped hosts)
     */
    public record CrossEncoder(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("int8") Variant variant,
            @DefaultValue("./data/cross-encoder") Path modelDir,
            @DefaultValue(DEFAULT_MODEL_URL) String modelUrl,
            @DefaultValue("0") int threads,
            @DefaultValue("2") int maxConcurrent,
            @DefaultValue("16") int batchSize,
            @DefaultValue("256") int maxSequenceLength,
            @DefaultValue("40") int maxCandidates,
            @DefaultValue("0.5") double weight,
            @DefaultValue("1h") Duration checkInterval,
            @DefaultValue("10m") Duration downloadTimeout,
            @DefaultValue("true") boolean autoDownload) {

        public static final String DEFAULT_MODEL_URL =
                "https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/main/";

        public enum Variant { FP32, INT8 }

        /** Configured threads, or {@code min(4, availableProcessors)} when 0 or negative. */
        public int effectiveThreads() {
            return threads > 0 ? threads : Math.min(4, Runtime.getRuntime().availableProcessors());
        }

        /** {@link #modelDir()} made absolute and normalised ({@code /data/jlcpcb/../cross-encoder} -&gt; {@code /data/cross-encoder}). */
        public Path resolvedModelDir() {
            return modelDir.toAbsolutePath().normalize();
        }
    }

    public record Distributors(@DefaultValue Mouser mouser, @DefaultValue Tme tme) {
    }

    /**
     * {@code kina.distributors.<name>.quota}: the API limits the quota tracker shows as {@code used/limit}
     * (DESIGN.md 3.7, 9.1, 9.2). Both windows slide. Unset or non-positive values take the distributor's default.
     *
     * @param perMinute requests per 60 seconds (Mouser 30; TME assumed 30, it publishes no limit)
     * @param perDay    requests per 24 hours (Mouser 1000; TME assumed 2000)
     */
    public record Quota(Integer perMinute, Integer perDay) {

        public static final Quota MOUSER_DEFAULT = new Quota(30, 1000);
        public static final Quota TME_DEFAULT = new Quota(30, 2000);

        static Quota orDefault(Quota quota, Quota defaults) {
            if (quota == null) {
                return defaults;
            }
            return new Quota(quota.perMinute == null || quota.perMinute <= 0 ? defaults.perMinute : quota.perMinute,
                    quota.perDay == null || quota.perDay <= 0 ? defaults.perDay : quota.perDay);
        }
    }

    public record Mouser(
            String apiKey,
            @DefaultValue("https://api.mouser.com/api/v1") String baseUrl,
            @DefaultValue("50") int maxResultsPerSearch,
            @DefaultValue("1") int maxPagesPerSearch,
            @DefaultValue Quota quota) {

        @ConstructorBinding
        public Mouser {
            quota = Quota.orDefault(quota, Quota.MOUSER_DEFAULT);
        }

        public Mouser(String apiKey, String baseUrl, int maxResultsPerSearch, int maxPagesPerSearch) {
            this(apiKey, baseUrl, maxResultsPerSearch, maxPagesPerSearch, null);
        }

        public boolean isConfigured() {
            return apiKey != null && !apiKey.isBlank();
        }

        @Override
        public String toString() {
            return "Mouser[apiKey=" + (isConfigured() ? "***" : "") + ", baseUrl=" + baseUrl
                    + ", maxResultsPerSearch=" + maxResultsPerSearch + ", maxPagesPerSearch=" + maxPagesPerSearch + "]";
        }
    }

    public record Tme(
            String token,
            String secret,
            @DefaultValue("RO") String country,
            @DefaultValue("EUR") String currency,
            @DefaultValue("en") String language,
            @DefaultValue("https://api.tme.eu") String baseUrl,
            @DefaultValue("60") int maxResultsPerSearch,
            @DefaultValue("3") int maxPagesPerSearch,
            @DefaultValue({"CANNOT_BE_ORDERED", "ONLY_FOR_SPECIAL_ORDER", "EXTERNAL_WAREHOUSE", "NOT_IN_OFFER",
                    "PRODUCT_BLOCKED", "INVALID", "BLOCKED_FOR_ZBL_*"})
            List<String> excludedStatuses,
            @DefaultValue Quota quota) {

        /** {@code product_status} values that mean the part does not ship now; such parts are dropped. */
        public static final List<String> DEFAULT_EXCLUDED_STATUSES =
                List.of("CANNOT_BE_ORDERED", "ONLY_FOR_SPECIAL_ORDER", "EXTERNAL_WAREHOUSE", "NOT_IN_OFFER",
                        "PRODUCT_BLOCKED", "INVALID", "BLOCKED_FOR_ZBL_*");

        @ConstructorBinding
        public Tme {
            excludedStatuses = excludedStatuses == null ? DEFAULT_EXCLUDED_STATUSES : List.copyOf(excludedStatuses);
            quota = Quota.orDefault(quota, Quota.TME_DEFAULT);
        }

        public Tme(String token, String secret, String country, String currency, String language, String baseUrl,
                   int maxResultsPerSearch, int maxPagesPerSearch, List<String> excludedStatuses) {
            this(token, secret, country, currency, language, baseUrl, maxResultsPerSearch, maxPagesPerSearch,
                    excludedStatuses, null);
        }

        public boolean isConfigured() {
            return token != null && !token.isBlank() && secret != null && !secret.isBlank();
        }

        @Override
        public String toString() {
            return "Tme[token=" + (token == null || token.isBlank() ? "" : "***") + ", secret="
                    + (secret == null || secret.isBlank() ? "" : "***") + ", country=" + country + ", currency="
                    + currency + ", language=" + language + ", baseUrl=" + baseUrl + ", maxResultsPerSearch="
                    + maxResultsPerSearch + ", maxPagesPerSearch=" + maxPagesPerSearch + ", excludedStatuses="
                    + excludedStatuses + "]";
        }
    }

    /**
     * {@code kina.jlcpcb.*}.
     *
     * @param fieldIndex the typed table of the in-stock rows, in a sidecar file next to the JLCPCB file (DESIGN.md 9.3)
     * @param poolSize   read-only connections to the JLCPCB file (default 4)
     * @param poolWait   the longest a query waits for a free connection (default 10 s)
     */
    public record Jlcpcb(
            @DefaultValue("./data/jlcpcb") Path dataDir,
            @DefaultValue("parts-fts5.db") String library,
            @DefaultValue("https://bouni.github.io/kicad-jlcpcb-tools/") String baseUrl,
            @DefaultValue("5d") Duration refreshAfter,
            @DefaultValue("1h") Duration checkInterval,
            @DefaultValue("200") int maxResultsPerSearch,
            @DefaultValue("true") boolean autoDownload,
            @DefaultValue JlcpcbFieldIndex fieldIndex,
            @DefaultValue("4") int poolSize,
            @DefaultValue("10s") Duration poolWait) {

        @ConstructorBinding
        public Jlcpcb {
            fieldIndex = fieldIndex == null ? new JlcpcbFieldIndex(false, 0) : fieldIndex;
            poolSize = poolSize <= 0 ? 4 : poolSize;
            poolWait = poolWait == null || poolWait.isNegative() || poolWait.isZero() ? Duration.ofSeconds(10) : poolWait;
        }

        /** Without the phase B settings (their defaults). */
        public Jlcpcb(Path dataDir, String library, String baseUrl, Duration refreshAfter, Duration checkInterval,
                      int maxResultsPerSearch, boolean autoDownload) {
            this(dataDir, library, baseUrl, refreshAfter, checkInterval, maxResultsPerSearch, autoDownload, null, 4, null);
        }

        /** {@code <data-dir>/<library>}. */
        public Path databaseFile() {
            return dataDir.resolve(library);
        }
    }

    /**
     * {@code kina.jlcpcb.field-index.*}.
     *
     * @param enabled build and use the typed table of the in-stock rows (phase B, DESIGN.md 9.3); false by default
     * @param threads threads that extract the rows while the table is built; 0 (default): {@code min(16, cores)}
     */
    public record JlcpcbFieldIndex(@DefaultValue("false") boolean enabled, @DefaultValue("0") int threads) {

        /** The thread count: {@code threads}, else {@code min(16, cores)}. */
        public int effectiveThreads() {
            return threads > 0 ? threads : Math.clamp(Runtime.getRuntime().availableProcessors(), 1, 16);
        }
    }
}
