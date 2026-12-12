package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.QueryStructure;
import io.github.icherg.inspectsql.core.analysis.RelationUsage;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A source's retained patterns with their display SQL, structure and observed findings.
 */
public record QueryReport(
    UUID runtimeId,
    Optional<String> sourceId,
    Optional<String> analysisRevision,
    List<PatternDetail> patterns,
    Optional<Coverage> coverage
) {
    public QueryReport {
        patterns = List.copyOf(patterns);
    }

    public static QueryReport from(QuerySnapshot snapshot, QueryRenderer renderer) {
        var patterns = snapshot.statistics().entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(entry -> {
                var pattern = snapshot.catalog().get(entry.getKey());
                return new PatternDetail(
                    pattern.id(),
                    pattern.dialect().value(),
                    renderer.render(pattern),
                    QueryStructure.summarize(pattern),
                    entry.getValue(),
                    RelationUsage.collect(pattern));
            })
            .toList();
        var unavailable = snapshot.unavailable().values().stream().mapToLong(ExecutionStatistics::executions).sum();
        var overflow = snapshot.overflow().map(ExecutionStatistics::executions).orElse(0L);
        var coverage = new Coverage(snapshot.capturedAt(), snapshot.delivery(), unavailable, overflow);
        return new QueryReport(snapshot.runtimeId(), snapshot.sourceId(), snapshot.analysisRevision(), patterns, Optional.of(coverage));
    }

    /**
     * Formats execution statistics and findings beside normalized SQL for local inspection.
     */
    public String text() {
        return new TextInspectWriter().write(this);
    }

    /**
     * Renders a self-contained HTML document that can be opened from disk.
     */
    public String html() {
        return new HtmlInspectWriter().write(this);
    }

    public record Coverage(Instant capturedAt, QuerySnapshot.Delivery delivery, long unavailable, long overflow) {
    }

    public record PatternDetail(
        String patternId,
        String dialect,
        Optional<String> sql,
        QueryStructure structure,
        ExecutionStatistics statistics,
        List<RelationUsage> relations
    ) {
        public PatternDetail {
            relations = List.copyOf(relations);
        }
    }
}
