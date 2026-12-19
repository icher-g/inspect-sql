package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.configuration.Configuration;

import java.time.Duration;

/**
 * Bounds for one source's SQL observation and analysis.
 */
public record ObservationLimits(
    int queueCapacity,
    int maxQueryGroups,
    Duration shutdownTimeout,
    int maxSqlCharacters,
    int maxCachedSqlCharacters,
    int maxCacheEntries,
    int maxInspectionsPerPattern,
    int maxPreparedCacheEntries
) {
    public ObservationLimits(int queueCapacity, int maxQueryGroups, Duration shutdownTimeout) {
        this(queueCapacity, maxQueryGroups, shutdownTimeout, Configuration.defaults().getObservationLimits());
    }

    private ObservationLimits(int queueCapacity, int maxQueryGroups, Duration shutdownTimeout, ObservationLimits defaults) {
        this(
            queueCapacity,
            maxQueryGroups,
            shutdownTimeout,
            defaults.maxSqlCharacters(),
            defaults.maxCachedSqlCharacters(),
            defaults.maxCacheEntries(),
            defaults.maxInspectionsPerPattern(),
            defaults.maxPreparedCacheEntries()
        );
    }

    public ObservationLimits(int queueCapacity, int maxQueryGroups, Duration shutdownTimeout, int maxSqlCharacters, int maxCachedSqlCharacters, int maxCacheEntries, int maxInspectionsPerPattern) {
        this(
            queueCapacity,
            maxQueryGroups,
            shutdownTimeout,
            maxSqlCharacters,
            maxCachedSqlCharacters,
            maxCacheEntries,
            maxInspectionsPerPattern,
            Configuration.defaults().getObservationLimits().maxPreparedCacheEntries()
        );
    }

    boolean isValid() {
        return queueCapacity > 0 && maxQueryGroups > 0 && Configuration.isPositiveNanosecondDuration(shutdownTimeout)
            && maxSqlCharacters > 0 && maxCachedSqlCharacters > 0 && maxCacheEntries >= 0 && maxInspectionsPerPattern > 0 && maxPreparedCacheEntries >= 0;
    }
}
