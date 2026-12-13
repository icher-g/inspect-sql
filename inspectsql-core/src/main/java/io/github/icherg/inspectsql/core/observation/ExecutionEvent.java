package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis.Reason;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.regex.Pattern;

/**
 * The value-free metadata retained for a slow or failed JDBC call.
 */
public record ExecutionEvent(
    Instant completedAt,
    @Nullable String patternId,
    @Nullable Reason analysisUnavailable,
    boolean catalogOverflow,
    long elapsedNanos,
    boolean failed,
    boolean slow,
    ExecutionDetails.Kind executionKind,
    @Nullable String sqlState,
    @Nullable Integer vendorCode
) {
    private static final Pattern SQL_STATE = Pattern.compile("[A-Z0-9]{5}");

    public ExecutionEvent {
        if (sqlState != null && !SQL_STATE.matcher(sqlState).matches()) {
            sqlState = null;
        }
    }
}
