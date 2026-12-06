package io.github.icherg.inspectsql.core.observation;

import java.util.Objects;

/**
 * Metadata captured from one execution without retaining JDBC objects or exceptions.
 */
public record ExecutionDetails(Kind kind, String sqlState, Integer vendorCode, long batchEntries, UpdateCounts updateCounts) {
    static final ExecutionDetails UNSPECIFIED = new ExecutionDetails(Kind.UNSPECIFIED, null, null, 0, UpdateCounts.NONE);

    public ExecutionDetails {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(updateCounts);
    }

    public enum Kind {
        UNSPECIFIED, QUERY, EXECUTE, UPDATE, LARGE_UPDATE, BATCH, LARGE_BATCH;

        public boolean isBatch() {
            return this == BATCH || this == LARGE_BATCH;
        }
    }
}
