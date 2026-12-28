package ro.alacrity.kina.web;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;
import ro.alacrity.kina.audit.QueryAuditRepository;
import ro.alacrity.kina.audit.QueryAuditRepository.RecentRequest;
import ro.alacrity.kina.audit.QueryAuditRepository.UserProject;
import ro.alacrity.kina.config.KinaProperties;
import ro.alacrity.kina.distributor.ApiQuotaTracker;
import ro.alacrity.kina.domain.Distributor;
import ro.alacrity.kina.domain.DistributorStatusResponse;
import ro.alacrity.kina.domain.MetricsSummary;
import ro.alacrity.kina.domain.ProjectName;
import ro.alacrity.kina.metrics.KinaMetrics;
import ro.alacrity.kina.metrics.MetricsBackfill;
import ro.alacrity.kina.metrics.MetricsGauges;
import ro.alacrity.kina.metrics.MetricsGauges.CacheCounts;
import ro.alacrity.kina.metrics.ProjectGauges;
import ro.alacrity.kina.search.DistributorStatusService;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The Status tab of the web UI (DESIGN.md section 6, "Web UI"): {@code GET /status}. Server-rendered from the beans
 * that already hold the values: {@link DistributorStatusService} (distributors, cache totals, ranking),
 * {@link MetricsGauges} (cache rows per distributor and type, users, tokens; as of their last refresh),
 * {@link KinaMetrics#summary()} (counters) and {@link MetricsBackfill#status()}. Reloading the page refreshes it.
 *
 * <p>The audit cards are visible to every signed-in user: the user+project register ({@link ProjectGauges#register()},
 * as of its last refresh) and the newest audited requests, read from {@code query_audit} on each request and optionally
 * filtered by {@code ?project=} and {@code ?user=}. A user name that is an e-mail address is never shown.
 */
@Slf4j
@Controller
public class StatusPageController {

    @Autowired private KinaProperties properties;
    @Autowired private PublicUrlResolver urls;
    @Autowired private DistributorStatusService distributorStatus;
    @Autowired private KinaMetrics metrics;
    @Autowired private MetricsGauges gauges;
    @Autowired private MetricsBackfill backfill;
    @Autowired private ApiQuotaTracker quota;
    @Autowired private ProjectGauges projects;
    @Autowired private QueryAuditRepository audit;
    @Value("${spring.ai.mcp.server.version:dev}") private String version;
    private volatile boolean auditFailing;

    private static final int RECENT_REQUESTS = 50;

    /** The system card. */
    public record SystemInfo(String version, String mode, String baseUrl, String uptime, long memoryUsedMb,
                             long memoryMaxMb) {
    }

    /** One row of the cache table. */
    public record CacheRow(String distributor, CacheCounts counts) {
    }

    /** One row of the cache-by-type table: parts and searches per cached distributor, in {@code columns} order. */
    public record TypeRow(String type, List<Long> values) {
    }

    /** One small counter table: a title and its values by tag. */
    public record CounterGroup(String title, Map<String, Long> values) {
    }

    /** Users and tokens. */
    public record Users(long known, long revoked, long activeTokens) {
    }

    /** One row of the API quota table: {@code minute 15/30}, {@code day 165/1000}, the end of a running rate limit. */
    public record QuotaRow(String distributor, String minute, String day, Instant throttledUntil) {
    }

    /** One row of the Projects card. */
    public record ProjectRow(String user, String project, long requests, Instant firstSeen, Instant lastSeen) {
    }

    @GetMapping("/status")
    public ModelAndView status(Authentication authentication,
                               @RequestParam(name = "project", required = false) String project,
                               @RequestParam(name = "user", required = false) String user) {
        ModelAndView view = WebTabs.view("status", WebTabs.STATUS, WebTabs.user(authentication));
        view.addObject("system", system());
        DistributorStatusResponse status = distributorStatus.status();
        view.addObject("distributors", status.distributors());
        view.addObject("cache", status.cache());
        view.addObject("ranking", status.ranking());
        view.addObject("ttl", duration(properties.cache().ttl()));
        Map<Distributor, CacheCounts> counts = gauges.cacheCounts();
        view.addObject("cacheRows", counts.entrySet().stream()
                .map(e -> new CacheRow(e.getKey().name(), e.getValue())).toList());
        view.addObject("typeColumns", counts.keySet().stream().map(Distributor::name).toList());
        view.addObject("typeRows", typeRows(counts));
        MetricsSummary summary = metrics.summary();
        MetricsBackfill.Status backfillStatus = backfill.status();
        view.addObject("summary", summary);
        view.addObject("backfill", backfillStatus);
        view.addObject("counterGroups", List.of(
                new CounterGroup("Tool calls", summary.toolCalls()),
                new CounterGroup("Search queries by type", summary.searchQueriesByType()),
                new CounterGroup("Parts added to the cache", summary.cacheAdded()),
                new CounterGroup("Rate-limited calls", summary.rateLimitedCalls()),
                new CounterGroup("Backfill runs", backfillStatus.runs()),
                new CounterGroup("Moved by the backfill", backfillStatus.moved())));
        view.addObject("quotaRows", quota.snapshot().entrySet().stream()
                .map(e -> new QuotaRow(e.getKey().name(), e.getValue().minute().text(), e.getValue().day().text(),
                        e.getValue().throttledUntil())).toList());
        view.addObject("users", new Users(gauges.usersKnown(), gauges.usersRevoked(), gauges.tokensActive()));
        view.addObject("projectRows", projects.register().stream().map(StatusPageController::projectRow).toList());
        view.addObject("withoutProject", projects.withoutProject());
        String projectFilter = blankToNull(project);
        String userFilter = blankToNull(user);
        view.addObject("projectFilter", projectFilter);
        view.addObject("userFilter", userFilter);
        view.addObject("recentRequests", recentRequests(projectFilter, userFilter));
        view.addObject("now", Instant.now());
        return view;
    }

    /** The newest audited requests, null when the audit log cannot be read (the page is still shown). */
    private List<RecentRequest> recentRequests(String project, String user) {
        try {
            List<RecentRequest> rows = audit.recent(RECENT_REQUESTS, projectKey(project), user).stream()
                    .map(r -> new RecentRequest(r.at(), r.userId(), shownUser(r.user(), r.userId()), r.project(),
                            r.channel(), r.operation(), r.query(), r.distributor(), r.outcome(), r.durationMs(),
                            r.returned()))
                    .toList();
            auditFailing = false;
            return rows;
        } catch (RuntimeException e) {
            if (!auditFailing) {
                auditFailing = true;
                // the class only: the message can hold the filter values
                log.warn("Reading the audit log for the Status tab failed: {}", e.getClass().getSimpleName());
            }
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** The grouping key of a project filter; a value that is no project name matches nothing. */
    private static String projectKey(String project) {
        if (project == null) {
            return null;
        }
        try {
            ProjectName name = ProjectName.parse(project);
            return name == null ? null : name.key();
        } catch (IllegalArgumentException e) {
            return project.toLowerCase(Locale.ROOT);
        }
    }

    private static ProjectRow projectRow(UserProject p) {
        return new ProjectRow(shownUser(p.user(), p.userId()), p.project(), p.requests(), p.firstSeen(),
                p.lastSeen());
    }

    /** The display name; a name that is an e-mail address (the login's last resorts) becomes a short user id. */
    static String shownUser(String name, UUID userId) {
        if (name != null && !name.contains("@")) {
            return name;
        }
        return userId == null ? "unknown" : "user " + userId.toString().substring(0, 8);
    }

    /** Every type with cached parts or searches, sorted; per distributor its parts then its searches. */
    static List<TypeRow> typeRows(Map<Distributor, CacheCounts> counts) {
        TreeSet<String> types = new TreeSet<>();
        counts.values().forEach(c -> {
            types.addAll(c.partsByType().keySet());
            types.addAll(c.searchesByType().keySet());
        });
        List<TypeRow> rows = new ArrayList<>();
        for (String type : types) {
            List<Long> values = new ArrayList<>();
            counts.values().forEach(c -> {
                values.add(c.partsByType().getOrDefault(type, 0L));
                values.add(c.searchesByType().getOrDefault(type, 0L));
            });
            rows.add(new TypeRow(type, values));
        }
        return rows;
    }

    private SystemInfo system() {
        Runtime runtime = Runtime.getRuntime();
        long mb = 1024L * 1024L;
        return new SystemInfo(version, properties.security().mode().name().toLowerCase(Locale.ROOT), urls.baseUrl(),
                duration(Duration.ofMillis(ManagementFactory.getRuntimeMXBean().getUptime())),
                (runtime.totalMemory() - runtime.freeMemory()) / mb, runtime.maxMemory() / mb);
    }

    /** {@code 2d 3h 4m}, {@code 3h 4m}, {@code 4m 5s}. */
    static String duration(Duration d) {
        if (d.toDays() > 0) {
            return d.toDays() + "d " + d.toHoursPart() + "h " + d.toMinutesPart() + "m";
        }
        if (d.toHours() > 0) {
            return d.toHours() + "h " + d.toMinutesPart() + "m";
        }
        return d.toMinutes() + "m " + d.toSecondsPart() + "s";
    }
}
