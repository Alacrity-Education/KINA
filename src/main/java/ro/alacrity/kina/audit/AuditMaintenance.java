package ro.alacrity.kina.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ro.alacrity.kina.config.KinaProperties;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

/**
 * Purges {@code query_audit} rows older than {@code kina.audit.retention} (DESIGN.md 3.9), every 6 hours. With the
 * default retention {@code forever} nothing is deleted. {@code user_projects} is never purged.
 */
@Slf4j
@Component
public class AuditMaintenance {

    @Autowired private QueryAuditRepository repository;
    @Autowired private KinaProperties properties;
    @Autowired private Clock clock;

    @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT6H")
    public void scheduledPurge() {
        try {
            purge();
        } catch (RuntimeException e) {
            log.warn("Audit purge failed: {}", e.toString());
        }
    }

    /** Rows deleted. */
    public int purge() {
        Optional<Duration> retention = properties.audit().retentionPeriod();
        if (retention.isEmpty()) {
            return 0;
        }
        int deleted = repository.purgeOlderThan(clock.instant().minus(retention.get()));
        if (deleted > 0) {
            log.info("Audit purge deleted {} query_audit rows older than {}", deleted, retention.get());
        }
        return deleted;
    }
}
