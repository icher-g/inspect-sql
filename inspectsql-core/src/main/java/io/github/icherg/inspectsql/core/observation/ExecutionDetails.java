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

    /**
     * Counts classified from driver results. Zero known counts means no known row count.
     */
    public record UpdateCounts(long affectedRows, long known, long unknownSuccess, long failed) {
        public static final UpdateCounts NONE = new UpdateCounts(0, 0, 0, 0);

        /**
         * Adds nonnegative row counts, saturating when the sum exceeds the range of a long.
         */
        public static long addRows(long left, long right) {
            return right > Long.MAX_VALUE - left ? Long.MAX_VALUE : left + right;
        }

        UpdateCounts plus(UpdateCounts other) {
            return new UpdateCounts(addRows(affectedRows, other.affectedRows), known + other.known,
                unknownSuccess + other.unknownSuccess, failed + other.failed);
        }
    }
}
