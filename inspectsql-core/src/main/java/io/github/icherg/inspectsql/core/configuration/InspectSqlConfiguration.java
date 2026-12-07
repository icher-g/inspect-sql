package io.github.icherg.inspectsql.core.configuration;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A snapshot of settings supplied to InspectSQL.
 */
public final class InspectSqlConfiguration {
    private final Map<String, String> settings;

    private InspectSqlConfiguration(Map<String, String> settings) {
        this.settings = Map.copyOf(settings);
    }

    public static InspectSqlConfiguration of(Map<String, String> settings) {
        return new InspectSqlConfiguration(settings);
    }

    /**
     * Reads JVM properties in the InspectSQL namespace.
     */
    public static InspectSqlConfiguration fromSystemProperties() {
        var properties = System.getProperties();
        var settings = new HashMap<String, String>();
        synchronized (properties) {
            for (var key : properties.stringPropertyNames()) {
                if (key.startsWith("inspectsql.")) {
                    settings.put(key, properties.getProperty(key));
                }
            }
        }
        return of(settings);
    }

    public Optional<String> find(String key) {
        return Optional.ofNullable(settings.get(key));
    }
}
