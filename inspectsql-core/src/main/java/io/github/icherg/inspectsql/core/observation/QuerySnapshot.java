package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * An immutable view of the observations processed by one monitor.
 */
public record QuerySnapshot(
    UUID runtimeId,
    Instant capturedAt,
    Map<String, QueryPattern> catalog,
    Map<String, ExecutionStatistics> statistics,
    Map<QueryAnalysis.Reason, ExecutionStatistics> unavailable,
    Optional<ExecutionStatistics> overflow,
    Delivery delivery,
    long diagnosticWriteFailures
) {
    public QuerySnapshot {
        catalog = Map.copyOf(catalog);
        statistics = Map.copyOf(statistics);
        unavailable = Map.copyOf(unavailable);
    }

    public record Delivery(long accepted, long processed, long dropped, long abandoned) {
    }

    /**
     * One distinct result and the number of executions in which it appeared.
     */
    public record CountedInspection(QueryAnalysis.Inspection inspection, long executions) {
    }

    public record ExecutionStatistics(
        long executions,
        long failures,
        long totalNanos,
        long minNanos,
        long maxNanos,
        Instant firstObservedAt,
        Instant lastObservedAt,
        List<CountedInspection> inspections,
        long omittedInspectionOccurrences,
        long batchExecutions,
        long batchEntries,
        ExecutionDetails.UpdateCounts updateCounts
    ) {
        public ExecutionStatistics {
            inspections = List.copyOf(inspections);
        }

        public long successes() {
            return executions - failures;
        }

        public double averageNanos() {
            return (double) totalNanos / executions;
        }
    }
}
