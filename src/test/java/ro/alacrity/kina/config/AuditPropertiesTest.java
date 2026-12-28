package ro.alacrity.kina.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import ro.alacrity.kina.TestWiring;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code kina.audit.*}: defaults and the retention value. */
class AuditPropertiesTest {

    @Test
    void defaultsAreEnabledOptionalProjectAndForever() {
        KinaProperties.Audit audit = TestWiring.properties().audit();

        assertThat(audit.enabled()).isTrue();
        assertThat(audit.requireProject()).isFalse();
        assertThat(audit.retentionPeriod()).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "forever", " Forever "})
    void foreverBlankAndNullMeanForever(String retention) {
        assertThat(new KinaProperties.Audit(true, false, retention).retentionPeriod()).isEmpty();
    }

    @Test
    void aDurationIsRead() {
        assertThat(TestWiring.properties("kina.audit.retention", "30d").audit().retentionPeriod())
                .contains(Duration.ofDays(30));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "-1d", "0s"})
    void aMalformedOrNonPositiveRetentionFails(String retention) {
        assertThatThrownBy(() -> new KinaProperties.Audit(true, false, retention))
                .isInstanceOf(IllegalArgumentException.class);
        // and so does binding it, which is what stops startup
        assertThatThrownBy(() -> TestWiring.properties("kina.audit.retention", retention))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
