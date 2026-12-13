package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.QueryStructure;
import io.github.icherg.inspectsql.core.analysis.RelationUsage;
import io.github.icherg.inspectsql.core.observation.ExecutionEvent;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * A source's retained patterns with their display SQL, structure and observed findings.
 */
public record QueryReport(
    UUID runtimeId,
    @Nullable String sourceId,
    @Nullable String analysisRevision,
    List<PatternDetail> patterns,
    @Nullable Coverage coverage,
    List<ExecutionEvent> events,
    long omittedPatterns,
    long omittedEvents
) {
    public QueryReport {
        patterns = List.copyOf(patterns);
        var ids = patterns.stream().map(PatternDetail::patternId).collect(Collectors.toSet());
        var retained = events.stream().filter(event -> event.patternId() == null || ids.contains(event.patternId())).toList();
        omittedEvents += events.size() - retained.size();
        events = retained;
    }

    /**
     * Builds a report with a per-pattern limit on rendered SQL in UTF-16 code units.
     * A limit of zero includes the full normalized SQL whenever rendering succeeds.
     */
    public static QueryReport from(QuerySnapshot snapshot, QueryRenderer renderer, int maxSqlCharacters) {
        if (maxSqlCharacters < 0) {
            throw new IllegalArgumentException("maxSqlCharacters must be nonnegative");
        }
        var patterns = snapshot.statistics().entrySet().stream()
            .filter(entry -> snapshot.catalog().containsKey(entry.getKey()))
            .sorted(Map.Entry.comparingByKey())
            .map(entry -> {
                var pattern = snapshot.catalog().get(entry.getKey());
                var sql = renderer.render(pattern).orElse(null);
                boolean omitted = sql != null && maxSqlCharacters > 0 && sql.length() > maxSqlCharacters;
                return new PatternDetail(
                    pattern.id(),
                    pattern.dialect().value(),
                    omitted ? null : sql,
                    QueryStructure.summarize(pattern),
                    entry.getValue(),
                    RelationUsage.collect(pattern),
                    omitted);
            })
            .toList();
        var unavailable = snapshot.unavailable().values().stream().mapToLong(ExecutionStatistics::executions).sum();
        var overflow = snapshot.overflow();
        var coverage = new Coverage(snapshot.capturedAt(), snapshot.delivery(), unavailable, overflow == null ? 0L : overflow.executions(),
            snapshot.unavailable(), overflow, snapshot.diagnosticWriteFailures(), snapshot.evictedEvents(), snapshot.suppressedEventLogs());
        return new QueryReport(snapshot.runtimeId(), snapshot.sourceId(), snapshot.analysisRevision(), patterns,
            coverage, snapshot.events(), snapshot.statistics().size() - patterns.size(), 0);
    }

    /**
     * Selects patterns and their linked statistics and events from this report.
     */
    public QueryReport filterPatterns(Predicate<? super PatternDetail> filter) {
        var selected = patterns.stream().filter(filter).toList();
        return new QueryReport(runtimeId, sourceId, analysisRevision, selected, coverage, events, omittedPatterns + patterns.size() - selected.size(), omittedEvents);
    }

    public record Coverage(
        Instant capturedAt,
        QuerySnapshot.Delivery delivery,
        long unavailable,
        long overflow,
        Map<QueryAnalysis.Reason, ExecutionStatistics> unavailableStatistics,
        @Nullable ExecutionStatistics overflowStatistics,
        long diagnosticWriteFailures,
        long evictedEvents,
        long suppressedEventLogs
    ) {
        public Coverage {
            unavailableStatistics = Map.copyOf(unavailableStatistics);
        }

        public Coverage(Instant capturedAt, QuerySnapshot.Delivery delivery, long unavailable, long overflow,
                        Map<QueryAnalysis.Reason, ExecutionStatistics> unavailableStatistics,
                        @Nullable ExecutionStatistics overflowStatistics, long diagnosticWriteFailures, long evictedEvents) {
            this(capturedAt, delivery, unavailable, overflow, unavailableStatistics, overflowStatistics, diagnosticWriteFailures, evictedEvents, 0);
        }
    }

    public record PatternDetail(
        String patternId,
        String dialect,
        @Nullable String sql,
        QueryStructure structure,
        ExecutionStatistics statistics,
        List<RelationUsage> relations,
        boolean sqlOmitted
    ) {
        public PatternDetail {
            relations = List.copyOf(relations);
        }

        public String sqlStatus() {
            if (sqlOmitted) {
                return "SQL display omitted because it exceeds the report limit";
            }
            return "SQL rendering unavailable";
        }
    }
}
