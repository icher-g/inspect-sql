package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Selects and configures InspectSQL's built-in query inspectors.
 */
public final class QueryInspectors {
    private static final Map<String, BiFunction<Configuration, Runnable, QueryInspector>> BUILT_INS = Map.of(
        StructuralQueryInspector.ID, StructuralQueryInspector::new);

    private QueryInspectors() {
    }

    /**
     * Reports unknown inspector IDs and invalid settings through the supplied callback.
     */
    public static List<QueryInspector> configured(Configuration configuration, Runnable onInvalidConfiguration) {
        var inspectors = new ArrayList<QueryInspector>();
        for (var id : configuration.getInspectorIds()) {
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
