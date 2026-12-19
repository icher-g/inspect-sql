package io.github.icherg.inspectsql.core.configuration;

import io.github.icherg.inspectsql.core.observation.EventLimits;
import io.github.icherg.inspectsql.core.observation.ObservationLimits;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Immutable snapshot of InspectSQL deployment properties with typed accessors.
 */
public final class Configuration {
    public static final String PREFIX = "inspectsql.";
    public static final String STRUCTURAL_INSPECTOR_ID = PREFIX + "structure";
    public static final String REPORT_PREFIX = PREFIX + "report.";
    public static final String REPORT_DESTINATION_PROPERTY = REPORT_PREFIX + "destination";
    public static final String REPORT_FILE_PROPERTY = REPORT_PREFIX + "file";
    public static final String REPORT_FORMAT_PROPERTY = REPORT_PREFIX + "format";
    public static final String OBSERVATION_PREFIX = PREFIX + "observation.";
    public static final String EVENTS_PREFIX = PREFIX + "events.";
    public static final String INSPECTORS = PREFIX + "inspectors";
    public static final String STRUCTURE_PREFIX = INSPECTORS + "." + STRUCTURAL_INSPECTOR_ID + ".";

    private static final int DEFAULT_REPORT_MAX_SQL_CHARACTERS = 64 * 1024;
    private static final Duration MAX_NANOSECOND_DURATION = Duration.ofNanos(Long.MAX_VALUE);
    private static final ObservationLimits DEFAULT_OBSERVATION_LIMITS = new ObservationLimits(256, 1024, Duration.ofSeconds(5), 128 * 1024, 4096, 256, 64, 256);
    private static final EventLimits DEFAULT_EVENT_LIMITS = new EventLimits(100, Duration.ofSeconds(1));
    private static final Configuration DEFAULTS = new Configuration(Map.of());
    private final Map<String, String> properties;
    private final ObservationLimits observationLimits;
    private final @Nullable String observationLimitsError;
    private final EventLimits eventLimits;
    private final @Nullable String eventLimitsError;

    private Configuration(Map<String, String> properties) {
        this.properties = Map.copyOf(properties);
        var defaults = DEFAULT_OBSERVATION_LIMITS;
        ObservationLimits observation;
        String observationError = null;
        try {
            observation = new ObservationLimits(
                integerProperty(OBSERVATION_PREFIX + "queue-capacity", 1, defaults.queueCapacity()),
                integerProperty(OBSERVATION_PREFIX + "max-query-groups", 1, defaults.maxQueryGroups()),
                durationProperty(OBSERVATION_PREFIX + "shutdown-timeout", defaults.shutdownTimeout()),
                integerProperty(OBSERVATION_PREFIX + "max-sql-characters", 1, defaults.maxSqlCharacters()),
                integerProperty(OBSERVATION_PREFIX + "max-cached-sql-characters", 1, defaults.maxCachedSqlCharacters()),
                integerProperty(OBSERVATION_PREFIX + "max-cache-entries", 0, defaults.maxCacheEntries()),
                integerProperty(OBSERVATION_PREFIX + "max-inspections-per-pattern", 1, defaults.maxInspectionsPerPattern()),
                integerProperty(OBSERVATION_PREFIX + "max-prepared-cache-entries", 0, defaults.maxPreparedCacheEntries())
            );
        } catch (InvalidSetting e) {
            observation = defaults;
            observationError = e.getMessage();
        }
        this.observationLimits = observation;
        this.observationLimitsError = observationError;

        EventLimits limits;
        String error = null;
        try {
            limits = new EventLimits(
                integerProperty(EVENTS_PREFIX + "capacity", 1, DEFAULT_EVENT_LIMITS.capacity()),
                durationProperty(EVENTS_PREFIX + "slow-threshold", DEFAULT_EVENT_LIMITS.slowThreshold()));
        } catch (InvalidSetting e) {
            limits = DEFAULT_EVENT_LIMITS;
            error = e.getMessage();
        }
        this.eventLimits = limits;
        this.eventLimitsError = error;
    }

    public static Configuration defaults() {
        return DEFAULTS;
    }

    public static Configuration of(Map<String, String> properties) {
        return new Configuration(properties);
    }

    /**
     * Reads the InspectSQL namespace from JVM system properties.
     */
    public static Configuration fromSystemProperties() {
        var systemProperties = System.getProperties();
        var values = new HashMap<String, String>();
        synchronized (systemProperties) {
            for (var key : systemProperties.stringPropertyNames()) {
                if (key.startsWith(PREFIX)) {
                    values.put(key, systemProperties.getProperty(key));
                }
            }
        }
        return of(values);
    }

    private static <T> T withFallback(Supplier<T> read, T fallback, Consumer<String> onInvalidConfiguration) {
        try {
            return read.get();
        } catch (InvalidSetting e) {
            onInvalidConfiguration.accept(e.getMessage());
            return fallback;
        }
    }

    public static boolean isPositiveNanosecondDuration(@Nullable Duration duration) {
        return duration != null && !duration.isNegative() && !duration.isZero() && duration.compareTo(MAX_NANOSECOND_DURATION) <= 0;
    }

    public boolean isReportEnabled() {
        return booleanProperty(REPORT_PREFIX + "enabled", true);
    }

    public Destination getDestination() {
        return read(REPORT_DESTINATION_PROPERTY, "must be one of stdout, stderr, or file", value -> Destination.valueOf(value.strip().toUpperCase(Locale.ROOT)), Destination.STDOUT);
    }

    public Format getFormat() {
        var format = read(REPORT_FORMAT_PROPERTY, "must be one of text, html, or json", value -> Format.valueOf(value.strip().toUpperCase(Locale.ROOT)), Format.TEXT);
        if (format == Format.HTML && getDestination() != Destination.FILE) {
            throw new InvalidSetting(REPORT_FORMAT_PROPERTY, "requires " + REPORT_DESTINATION_PROPERTY + "=file when set to html");
        }
        return format;
    }

    public @Nullable Path getReportFile() {
        if (getDestination() != Destination.FILE) {
            return null;
        }
        String requirement = "must name a report file when " + REPORT_DESTINATION_PROPERTY + "=file";
        var file = read(REPORT_FILE_PROPERTY, requirement, value -> {
            if (value.isBlank()) {
                throw new IllegalArgumentException();
            }
            return Path.of(value).toAbsolutePath().normalize();
        }, null);
        if (file == null || file.getParent() == null) {
            throw new InvalidSetting(REPORT_FILE_PROPERTY, requirement);
        }
        return file;
    }

    public long getReportIntervalNanos() {
        return durationProperty(REPORT_PREFIX + "interval", Duration.ZERO).toNanos();
    }

    public long getReportFileWindowNanos() {
        String key = REPORT_PREFIX + "file-window";
        long nanos = durationProperty(key, Duration.ZERO).toNanos();
        if (nanos > 0 && getDestination() != Destination.FILE) {
            throw new InvalidSetting(key, "requires " + REPORT_DESTINATION_PROPERTY + "=file");
        }
        return nanos;
    }

    public boolean isReportOnClose() {
        return booleanProperty(REPORT_PREFIX + "on-close", true);
    }

    public int getReportPatternLimit() {
        return integerProperty(REPORT_PREFIX + "pattern-limit", 1, Integer.MAX_VALUE);
    }

    public int getReportMaxSqlCharacters() {
        return integerProperty(REPORT_PREFIX + "max-sql-characters", 0, DEFAULT_REPORT_MAX_SQL_CHARACTERS);
    }

    /**
     * Validates enabled reporting and checks whether it has a publication trigger.
     */
    public boolean shouldStartReporting() {
        if (!isReportEnabled()) {
            return false;
        }
        getDestination();
        getFormat();
        getReportFile();
        long intervalNanos = getReportIntervalNanos();
        long fileWindowNanos = getReportFileWindowNanos();
        getReportPatternLimit();
        getReportMaxSqlCharacters();
        return isReportOnClose() || intervalNanos > 0 || fileWindowNanos > 0;
    }

    public @Nullable Path getDiagnosticsFile() {
        var value = properties.get(PREFIX + "diagnostics.file");
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    /**
     * Supplies the observation limits, falling back to defaults if a setting is invalid.
     */
    public ObservationLimits getObservationLimits() {
        return observationLimits;
    }

    public @Nullable String getObservationLimitsError() {
        return observationLimitsError;
    }

    /**
     * Supplies the configured event limits, falling back to defaults for an invalid pair.
     */
    public EventLimits getEventLimits() {
        return eventLimits;
    }

    public @Nullable String getEventLimitsError() {
        return eventLimitsError;
    }

    public boolean isEventLogEnabled() {
        return booleanProperty(EVENTS_PREFIX + "log.enabled", false);
    }

    public int getEventLogMaxPerMinute() {
        return integerProperty(EVENTS_PREFIX + "log.max-per-minute", 1, 10);
    }

    public List<String> getInspectorIds() {
        var selection = properties.getOrDefault(INSPECTORS, STRUCTURAL_INSPECTOR_ID);
        return Arrays.stream(selection.split(",")).map(String::strip).filter(id -> !id.isEmpty()).distinct().toList();
    }

    public boolean isWildcardProjectionEnabled(Consumer<String> onInvalidConfiguration) {
        return inspectorFlag("wildcardProjection", onInvalidConfiguration);
    }

    public boolean isRowMultiplicationEnabled(Consumer<String> onInvalidConfiguration) {
        return inspectorFlag("rowMultiplication", onInvalidConfiguration);
    }

    public boolean isLargeInListEnabled(Consumer<String> onInvalidConfiguration) {
        return inspectorFlag("largeInList", onInvalidConfiguration);
    }

    public int getInListThreshold(Consumer<String> onInvalidConfiguration) {
        int fallback = 100;
        return withFallback(() -> integerProperty(STRUCTURE_PREFIX + "inListThreshold", 0, fallback), fallback, onInvalidConfiguration);
    }

    private boolean inspectorFlag(String key, Consumer<String> onInvalidConfiguration) {
        boolean fallback = true;
        return withFallback(() -> booleanProperty(STRUCTURE_PREFIX + key, fallback), fallback, onInvalidConfiguration);
    }

    private boolean booleanProperty(String key, boolean fallback) {
        return read(key, "must be true or false", value -> switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException();
        }, fallback);
    }

    private int integerProperty(String key, int minimum, int fallback) {
        return read(key, "must be an integer from " + minimum + " to " + Integer.MAX_VALUE, value -> {
            int number = Integer.parseInt(value.strip());
            if (number < minimum) {
                throw new IllegalArgumentException();
            }
            return number;
        }, fallback);
    }

    private Duration durationProperty(String key, Duration fallback) {
        return read(key, "must be a positive ISO-8601 duration that fits in a 64-bit nanosecond count", value -> {
            var duration = Duration.parse(value.strip());
            if (!isPositiveNanosecondDuration(duration)) {
                throw new IllegalArgumentException();
            }
            return duration;
        }, fallback);
    }

    private <T> T read(String key, String requirement, Function<String, T> parse, T fallback) {
        var value = properties.get(key);
        if (value == null) {
            return fallback;
        }
        try {
            return parse.apply(value);
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException | SecurityException e) {
            throw new InvalidSetting(key, requirement);
        }
    }

    public enum Destination {STDOUT, STDERR, FILE}

    public enum Format {TEXT, HTML, JSON}

    /**
     * A validation failure whose message names the property and its requirement.
     */
    public static final class InvalidSetting extends IllegalArgumentException {
        private InvalidSetting(String key, String requirement) {
            super(key + " " + requirement);
        }
    }
}
