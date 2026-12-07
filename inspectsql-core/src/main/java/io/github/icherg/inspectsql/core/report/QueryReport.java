package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.QueryStructure;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.CountedInspection;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.InvocationStatistics;

import java.util.*;

/**
 * A source's retained patterns with their display SQL, structure and observed findings.
 */
public record QueryReport(UUID runtimeId, Optional<String> sourceId, Optional<String> analysisRevision, List<PatternDetail> patterns) {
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
                    entry.getValue());
            })
            .toList();
        return new QueryReport(snapshot.runtimeId(), snapshot.sourceId(), snapshot.analysisRevision(), patterns);
    }

    /**
     * Formats execution statistics and findings beside normalized SQL for local inspection.
     */
    public String text() {
        var writer = new InspectWriter().append("InspectSQL").attribute("runtime", runtimeId);
        sourceId.ifPresent(source -> writer.attribute("source", source));
        analysisRevision.ifPresent(revision -> writer.attribute("analysis revision", revision));
        writer.newline();
        for (var pattern : patterns) {
            writer.newline().line("Pattern " + pattern.patternId())
                .line(pattern.sql().orElse("SQL rendering unavailable")).newline();
            writePerformance(writer, pattern.statistics().invocations());
            writeFindings(writer, pattern.statistics());
        }
        return writer.toString();
    }

    private static void writePerformance(InspectWriter writer, InvocationStatistics invocations) {
        writer.append("Executions").attribute("total", invocations.count())
            .attribute("succeeded", invocations.successes())
            .attribute("failed", invocations.failures()).newline();
        writer.append("JDBC time").attribute("total", formatMillis(invocations.totalNanos()));
        if (invocations.count() > 0) {
            writer.attribute("avg", formatMillis(invocations.averageNanos()))
                .attribute("min", formatMillis(invocations.minNanos()))
                .attribute("max", formatMillis(invocations.maxNanos()));
        }
        writer.newline();
    }

    private static String formatMillis(double nanos) {
        return String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000);
    }

    private static void writeFindings(InspectWriter writer, ExecutionStatistics statistics) {
        var findings = statistics.inspections();
        if (findings.isEmpty()) {
            writer.field("Findings", "none retained");
        } else {
            writer.line("Findings:");
        }
        writer.indent();
        for (var finding : findings) {
            writeFinding(writer, finding);
        }
        if (statistics.omittedInspectionOccurrences() > 0) {
            writer.field("Omitted finding occurrences", statistics.omittedInspectionOccurrences());
        }
        writer.outdent();
    }

    private static void writeFinding(InspectWriter writer, CountedInspection finding) {
        var inspection = finding.inspection();
        var result = inspection.result();
        writer.append(result.code()).append(" [").append(result.severity().name().toLowerCase(Locale.ROOT)).append(']');
        result.location().ifPresent(location -> writer.append(" at ")
            .append(location.kind().name().toLowerCase(Locale.ROOT)).append('[').append(location.index()).append(']'));
        writer.column("observed in " + finding.executions() + " executions")
            .attribute("inspector", inspection.inspectorId()).newline()
            .indent();
        if (!result.evidence().isEmpty()) {
            writer.field("Evidence", new TreeMap<>(result.evidence()));
        }
        writer.lineIfNonEmpty(result.explanation())
            .lineIfNonEmpty(result.suggestedInvestigation())
            .outdent();
    }

    public record PatternDetail(
        String patternId,
        String dialect,
        Optional<String> sql,
        QueryStructure structure,
        ExecutionStatistics statistics
    ) {
    }
}
