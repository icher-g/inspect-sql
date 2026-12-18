package io.github.icherg.inspectsql.core.analysis;

import java.util.List;
import java.util.Objects;

/**
 * The catalog data available for one statement, or a value-free failure reason.
 */
public sealed interface QueryAnalysis {
    enum Reason {
        NO_SQL,
        SQL_TOO_LARGE,
        DIALECT_NOT_REGISTERED,
        UNSUPPORTED_SQL,
        NORMALIZATION_UNAVAILABLE,
        ANALYSIS_FAILED
    }

    record Available(QueryPattern pattern, List<Inspection> inspections, int inspectorFailures) implements QueryAnalysis {
        public Available {
            Objects.requireNonNull(pattern, "pattern");
            inspections = List.copyOf(inspections);
        }

        public Available(QueryPattern pattern) {
            this(pattern, List.of(), 0);
        }
    }

    record Inspection(String inspectorId, InspectionResult result) {
        public Inspection {
            Objects.requireNonNull(inspectorId, "inspectorId");
            Objects.requireNonNull(result, "result");
        }
    }

    record Unavailable(Reason reason) implements QueryAnalysis {
        public Unavailable {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
