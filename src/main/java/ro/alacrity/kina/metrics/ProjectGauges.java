package ro.alacrity.kina.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.alacrity.kina.audit.QueryAuditRepository;
import ro.alacrity.kina.audit.QueryAuditRepository.UserProject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static ro.alacrity.kina.metrics.Metric.AUDIT_REQUESTS_WITHOUT_PROJECT;
import static ro.alacrity.kina.metrics.Metric.PROJECTS;
import static ro.alacrity.kina.metrics.Metric.PROJECT_LAST_SEEN;
import static ro.alacrity.kina.metrics.Metric.PROJECT_REQUESTS;
import static ro.alacrity.kina.metrics.Metric.PROJECT_USERS;

/**
 * The user+project gauges (DESIGN.md 3.7, 3.9), not persisted: per user and project the audited requests and the last
 * one, per project its users, the number of projects and the audited requests without a project. Recomputed from
 * {@code user_projects} and {@code query_audit} every {@code kina.metrics.save-interval}; a failed refresh keeps the
 * previous values and is logged once at WARN. The {@code user} tag is the user's display name (else the provider
 * subject; never an e-mail address, {@link QueryAuditRepository#shownUser}), {@code user_id} keeps two users of
 * the same name apart, {@code project} is the project in lower case.
 */
@Slf4j
@Component
public class ProjectGauges {

    @Autowired private QueryAuditRepository repository;
    @Autowired private MeterRegistry registry;

    private MultiGauge requests;
    private MultiGauge lastSeen;
    private MultiGauge users;
    private final AtomicLong projects = new AtomicLong();
    private final AtomicLong withoutProject = new AtomicLong();
    private final AtomicReference<List<UserProject>> register = new AtomicReference<>(List.of());
    private boolean failing;

    @PostConstruct
    void registerGauges() {
        requests = MultiGauge.builder(PROJECT_REQUESTS.meterName()).description(PROJECT_REQUESTS.help())
                .register(registry);
        lastSeen = MultiGauge.builder(PROJECT_LAST_SEEN.meterName()).description(PROJECT_LAST_SEEN.help())
                .baseUnit(PROJECT_LAST_SEEN.baseUnit()).register(registry);
        users = MultiGauge.builder(PROJECT_USERS.meterName()).description(PROJECT_USERS.help()).register(registry);
        Gauge.builder(PROJECTS.meterName(), projects, AtomicLong::doubleValue).description(PROJECTS.help())
                .register(registry);
        Gauge.builder(AUDIT_REQUESTS_WITHOUT_PROJECT.meterName(), withoutProject, AtomicLong::doubleValue)
                .description(AUDIT_REQUESTS_WITHOUT_PROJECT.help()).register(registry);
    }

    /** Recomputes every gauge. Never throws. */
    @Scheduled(fixedDelayString = "${kina.metrics.save-interval:30s}")
    public void refresh() {
        try {
            List<UserProject> rows = repository.userProjects();
            long missing = repository.withoutProject();
            List<MultiGauge.Row<?>> requestRows = new ArrayList<>();
            List<MultiGauge.Row<?>> lastSeenRows = new ArrayList<>();
            Map<String, Long> usersPerProject = new TreeMap<>();
            for (UserProject p : rows) {
                Tags tags = PROJECT_REQUESTS.key(String.valueOf(p.userId()),
                        QueryAuditRepository.shownUser(p.user(), p.userId()),
                        p.projectKey()).micrometerTags();
                requestRows.add(MultiGauge.Row.of(tags, p.requests()));
                lastSeenRows.add(MultiGauge.Row.of(tags, p.lastSeen() == null ? 0 : p.lastSeen().getEpochSecond()));
                usersPerProject.merge(p.projectKey(), 1L, Long::sum);
            }
            requests.register(requestRows, true);
            lastSeen.register(lastSeenRows, true);
            users.register(usersPerProject.entrySet().stream()
                    .<MultiGauge.Row<?>>map(e -> MultiGauge.Row.of(PROJECT_USERS.key(e.getKey()).micrometerTags(),
                            e.getValue()))
                    .toList(), true);
            projects.set(usersPerProject.size());
            withoutProject.set(missing);
            register.set(List.copyOf(rows));
            if (failing) {
                failing = false;
                log.info("Project gauges are read again");
            }
        } catch (RuntimeException e) {
            if (!failing) {
                failing = true;
                log.warn("Reading the project gauges failed, keeping the previous values: {}", e.toString());
            }
        }
    }

    /** The user+project register as of the last refresh (the Status tab), most recently active first. */
    public List<UserProject> register() {
        return register.get();
    }

    /** {@code kina_audit_requests_without_project}, as of the last refresh. */
    public long withoutProject() {
        return withoutProject.get();
    }
}
