package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryInspector;
import io.github.icherg.inspectsql.core.observation.ObservationLog;

import java.util.*;

/**
 * Selects the query inspector providers enabled for a new JDBC monitor.
 */
final class JdbcInspectors {
    private JdbcInspectors() {
    }

    static List<QueryInspector> configured(ObservationLog diagnostics) {
        var enabled = new LinkedHashSet<String>();
        try {
            for (var value : System.getProperty("inspectsql.inspectors", "").split(",")) {
                if (!value.isBlank()) {
                    enabled.add(value.strip());
                }
            }
        } catch (SecurityException e) {
            diagnostics.recordInspectorConfigurationFailure();
        }
        if (enabled.isEmpty()) {
            return List.of();
        }

        Map<String, QueryInspector> providersById = new HashMap<>();
        try {
            var providers = ServiceLoader.load(QueryInspector.class).iterator();
            while (providers.hasNext()) {
                try {
                    var provider = providers.next();
                    var id = provider.id();
                    if (enabled.contains(id) && providersById.putIfAbsent(id, provider) != null) {
                        diagnostics.recordInspectorConfigurationFailure();
                    }
                } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
                    diagnostics.recordInspectorConfigurationFailure();
                }
            }
        } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
            diagnostics.recordInspectorConfigurationFailure();
        }

        List<QueryInspector> selected = new ArrayList<>();
        for (var id : enabled) {
            var provider = providersById.get(id);
            if (provider == null) {
                diagnostics.recordInspectorConfigurationFailure();
            }
            else {
                selected.add(provider);
            }
        }
        return selected;
    }
}
