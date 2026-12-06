package io.github.icherg.inspectsql.core.observation;

/**
 * Counts classified from driver results for one execution or a group of executions.
 * Zero known counts means no known row count.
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
