package io.github.icherg.inspectsql.core.analysis;

import java.util.Objects;

/**
 * The catalog data available for one statement, or a value-free failure reason.
 */
public sealed interface QueryAnalysis {
    enum Reason {
        NO_SQL,
        DIALECT_NOT_REGISTERED,
        UNSUPPORTED_SQL,
        NORMALIZATION_UNAVAILABLE
    }

    record Available(QueryPattern pattern) implements QueryAnalysis {
        public Available {
            Objects.requireNonNull(pattern, "pattern");
        }
    }

    record Unavailable(Reason reason) implements QueryAnalysis {
        public Unavailable {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
