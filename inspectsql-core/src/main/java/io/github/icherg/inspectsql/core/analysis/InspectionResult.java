package io.github.icherg.inspectsql.core.analysis;

import java.util.Map;

/**
 * One finding with a stable code and structured evidence suitable for reports.
 */
public record InspectionResult(String code, Map<String, ?> evidence) {
    public InspectionResult {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Inspection results require a nonblank code");
        }
        evidence = Map.copyOf(evidence);
        for (var value : evidence.values()) {
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof Double number && Double.isFinite(number))) {
                throw new IllegalArgumentException("Inspection evidence requires strings, booleans, or finite numbers");
            }
        }
    }

    public InspectionResult(String code) {
        this(code, Map.of());
    }
}
