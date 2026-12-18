package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.configuration.Configuration;

import java.time.Duration;

/**
 * Retention capacity and slow-execution threshold for notable events.
 */
public record EventLimits(int capacity, Duration slowThreshold) {
    public EventLimits {
        if (capacity <= 0 || !Configuration.isPositiveNanosecondDuration(slowThreshold)) {
            throw new IllegalArgumentException("Invalid notable event retention settings");
        }
    }
}
