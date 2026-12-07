package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.InspectSqlConfiguration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Selects and configures InspectSQL's built-in query inspectors.
 */
public final class QueryInspectors {
    private static final Map<String, BiFunction<InspectSqlConfiguration, Runnable, QueryInspector>> BUILT_INS = Map.of(
        StructuralQueryInspector.ID, StructuralQueryInspector::new);

    private QueryInspectors() {
    }

    public static List<QueryInspector> configured(InspectSqlConfiguration configuration) {
        return configured(configuration, () -> {
        });
    }

    /**
     * Reports unknown inspector IDs and invalid settings through the supplied callback.
     */
    public static List<QueryInspector> configured(InspectSqlConfiguration configuration, Runnable onInvalidConfiguration) {
        var selection = configuration.find("inspectsql.inspectors").orElse(StructuralQueryInspector.ID);
        var enabled = new LinkedHashSet<String>();
        for (var id : selection.split(",")) {
            if (!id.isBlank()) {
                enabled.add(id.strip());
            }
        }
        var inspectors = new ArrayList<QueryInspector>();
        for (var id : enabled) {
            var factory = BUILT_INS.get(id);
            if (factory == null) {
                onInvalidConfiguration.run();
            }
            else {
                inspectors.add(factory.apply(configuration, onInvalidConfiguration));
            }
        }
        return List.copyOf(inspectors);
    }
}
