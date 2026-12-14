package dev.justapie.kurumi.infrastructure.common.openbao;

import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

// Only fixed operation labels and counters are retained, never an exception or a response body.
record FailureWindow(Instant started, long attempts) {
    static FailureWindow record(@Nullable FailureWindow previous, Instant now, Logger log, String operation, String action) {
        if (previous == null) {
            log.warn("{} failed. {}", operation, action);
            return new FailureWindow(now, 1);
        }
        return new FailureWindow(previous.started, previous.attempts + 1);
    }

    void recovered(Instant now, Logger log, String operation) {
        log.info("{} recovered after {} failed attempts in {} ms", operation, this.attempts,
                Math.max(0, Duration.between(this.started, now).toMillis()));
    }
}
