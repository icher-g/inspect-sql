package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    @Nullable ExecutionStatistics overflow,
    Delivery delivery,
    long diagnosticWriteFailures,
    @Nullable String sourceId,
    @Nullable String analysisRevision,
    List<ExecutionEvent> events,
    long evictedEvents,
    long suppressedEventLogs,
    PreparedCache preparedCache
) {
    public QuerySnapshot {
        catalog = Map.copyOf(catalog);
        statistics = Map.copyOf(statistics);
        unavailable = Map.copyOf(unavailable);
        events = List.copyOf(events);
    }

    public QuerySnapshot(UUID runtimeId, Instant capturedAt, Map<String, QueryPattern> catalog,
        Map<String, ExecutionStatistics> statistics, Map<QueryAnalysis.Reason, ExecutionStatistics> unavailable,
        @Nullable ExecutionStatistics overflow, Delivery delivery, long diagnosticWriteFailures,
        @Nullable String sourceId, @Nullable String analysisRevision, List<ExecutionEvent> events,
        long evictedEvents) {
        this(runtimeId, capturedAt, catalog, statistics, unavailable, overflow, delivery, diagnosticWriteFailures, sourceId, analysisRevision, events, evictedEvents, 0);
    }

    public QuerySnapshot(
        UUID runtimeId,
        Instant capturedAt,
        Map<String, QueryPattern> catalog,
        Map<String, ExecutionStatistics> statistics,
        Map<QueryAnalysis.Reason, ExecutionStatistics> unavailable,
        @Nullable ExecutionStatistics overflow,
        Delivery delivery,
        long diagnosticWriteFailures,
        @Nullable String sourceId,
        @Nullable String analysisRevision,
        List<ExecutionEvent> events,
        long evictedEvents,
        long suppressedEventLogs
    ) {
        this(
            runtimeId,
            capturedAt,
            catalog,
            statistics,
            unavailable,
            overflow,
            delivery,
            diagnosticWriteFailures,
            sourceId,
            analysisRevision,
            events,
            evictedEvents,
            suppressedEventLogs,
            new PreparedCache(0, 0, 0, 0, 0)
        );
    }

    public record Delivery(long accepted, long processed, long dropped, long abandoned) {
    }

    /**
     * Lookup totals and current retention for exact prepared SQL templates.
     */
    public record PreparedCache(long hits, long misses, long evictions, int retainedEntries, long retainedSqlCharacters) {
    }

    /**
     * One distinct result and the number of executions in which it appeared.
     */
    public record CountedInspection(QueryAnalysis.Inspection inspection, long executions) {
    }

    /**
     * Counts and JDBC call durations for a set of invocations.
     */
    public record InvocationStatistics(long count, long failures, long totalNanos, long minNanos, long maxNanos) {
        public long successes() {
            return count - failures;
        }

        public double averageNanos() {
            return (double) totalNanos / count;
        }
    }

    public record InspectionStatistics(List<CountedInspection> results, long omittedOccurrences) {
        public InspectionStatistics {
            results = List.copyOf(results);
        }
    }

    /**
     * Batch-only results for a statistics group. Unreported entries have no classified driver result.
     */
    public record BatchOutcome(
        InvocationStatistics invocations,
        long entries,
        long unreportedEntries,
        UpdateCounts updateCounts
    ) {
    }

    public record ExecutionStatistics(
        InvocationStatistics invocations,
        Instant firstObservedAt,
        Instant lastObservedAt,
        InspectionStatistics inspectionStatistics,
        UpdateCounts updateCounts,
        @Nullable BatchOutcome batchOutcome
    ) {
        public ExecutionStatistics {
            Objects.requireNonNull(invocations);
            Objects.requireNonNull(inspectionStatistics);
        }

        public long executions() {
            return invocations.count();
        }

        public long failures() {
            return invocations.failures();
        }

        public long successes() {
            return invocations.successes();
        }

        public long totalNanos() {
            return invocations.totalNanos();
        }

        public long minNanos() {
            return invocations.minNanos();
        }

        public long maxNanos() {
            return invocations.maxNanos();
        }

        public double averageNanos() {
            return invocations.averageNanos();
        }

        public List<CountedInspection> inspections() {
            return inspectionStatistics.results();
        }

        public long omittedInspectionOccurrences() {
            return inspectionStatistics.omittedOccurrences();
        }
    }
}
