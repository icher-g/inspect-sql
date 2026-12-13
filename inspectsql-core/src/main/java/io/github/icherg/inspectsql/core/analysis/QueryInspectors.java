package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Selects and configures InspectSQL's built-in query inspectors.
 */
public final class QueryInspectors {
    private static final Map<String, BiFunction<Configuration, Consumer<String>, QueryInspector>> BUILT_INS = Map.of(
        StructuralQueryInspector.ID, StructuralQueryInspector::new);

    private QueryInspectors() {
    }

    /**
     * Reports unknown inspector IDs and invalid settings through the supplied callback.
     */
    public static List<QueryInspector> configured(Configuration configuration, Runnable onInvalidConfiguration) {
        return configuredWithDiagnostics(configuration, message -> onInvalidConfiguration.run());
    }

    /**
     * Reports validation details without including supplied configuration values.
     */
    public static List<QueryInspector> configuredWithDiagnostics(Configuration configuration, Consumer<String> onInvalidConfiguration) {
        var inspectors = new ArrayList<QueryInspector>();
        for (var id : configuration.getInspectorIds()) {
            var factory = BUILT_INS.get(id);
            if (factory == null) {
                onInvalidConfiguration.accept(Configuration.INSPECTORS + " contains an unknown inspector ID");
            }
            else {
                inspectors.add(factory.apply(configuration, onInvalidConfiguration));
            }
        }
        return List.copyOf(inspectors);
    }
}
