package io.github.icherg.inspectsql.core.analysis;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One finding with a stable code and structured evidence suitable for reports.
 */
public record InspectionResult(
    String code,
    Map<String, ?> evidence,
    Severity severity,
    Optional<Location> location,
    String explanation,
    String suggestedInvestigation
) {
    public InspectionResult {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Inspection results require a nonblank code");
        }
        evidence = Map.copyOf(evidence);
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(explanation, "explanation");
        Objects.requireNonNull(suggestedInvestigation, "suggestedInvestigation");
        for (var value : evidence.values()) {
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof Double number && Double.isFinite(number))) {
                throw new IllegalArgumentException("Inspection evidence requires strings, booleans, or finite numbers");
            }
        }
    }

    public InspectionResult(String code, Map<String, ?> evidence) {
        this(code, evidence, Severity.INFO, Optional.empty(), "", "");
    }

    public InspectionResult(String code) {
        this(code, Map.of());
    }

    public enum Severity {
        INFO, WARNING
    }

    /**
     * Zero-based occurrence of this kind in SQM traversal order, excluding hints.
     */
    public record Location(Kind kind, int index) {
        public Location {
            Objects.requireNonNull(kind, "kind");
            if (index < 0) {
                throw new IllegalArgumentException("Structural location index must be nonnegative");
            }
        }

        public enum Kind {
            PROJECTION, JOIN, IN_PREDICATE
        }
    }
}
