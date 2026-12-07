package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.observation.QuerySnapshot.CountedInspection;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.InvocationStatistics;

import java.util.Locale;
import java.util.TreeMap;

/**
 * Formats execution statistics and findings for local inspection in a terminal.
 */
public final class TextInspectWriter implements InspectWriter {
    private static void writePerformance(Lines writer, InvocationStatistics invocations) {
        writer.line("Executions | total=" + invocations.count() + " | succeeded=" + invocations.successes()
            + " | failed=" + invocations.failures());
        writer.append("JDBC time").attribute("total", formatMillis(invocations.totalNanos()));
        if (invocations.count() > 0) {
            writer.attribute("avg", formatMillis(invocations.averageNanos()))
                .attribute("min", formatMillis(invocations.minNanos()))
                .attribute("max", formatMillis(invocations.maxNanos()));
        }
        writer.newline();
    }

    static String formatMillis(double nanos) {
        return String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000);
    }

    private static void writeFindings(Lines writer, ExecutionStatistics statistics) {
        var findings = statistics.inspections();
        writer.line(findings.isEmpty() ? "Findings: none retained" : "Findings:");
        writer.indent = "  ";
        for (var finding : findings) {
            writeFinding(writer, finding);
        }
        if (statistics.omittedInspectionOccurrences() > 0) {
            writer.line("Omitted finding occurrences: " + statistics.omittedInspectionOccurrences());
        }
        writer.indent = "";
    }

    private static void writeFinding(Lines writer, CountedInspection finding) {
        var inspection = finding.inspection();
        var result = inspection.result();
        writer.append(result.code()).append(" [").append(result.severity().name().toLowerCase(Locale.ROOT)).append(']');
        result.location().ifPresent(location -> writer.append(" at ")
            .append(location.kind().name().toLowerCase(Locale.ROOT)).append('[').append(location.index()).append(']'));
        writer.append(" | observed in ").append(finding.executions()).append(" executions")
            .attribute("inspector", inspection.inspectorId()).newline();
        writer.indent = "    ";
        if (!result.evidence().isEmpty()) {
            writer.line("Evidence: " + new TreeMap<>(result.evidence()));
        }
        writer.lineIfNonEmpty(result.explanation()).lineIfNonEmpty(result.suggestedInvestigation());
        writer.indent = "  ";
    }

    @Override
    public String write(QueryReport report) {
        var writer = new Lines().append("InspectSQL").attribute("runtime", report.runtimeId());
        report.sourceId().ifPresent(source -> writer.attribute("source", source));
        report.analysisRevision().ifPresent(revision -> writer.attribute("analysis revision", revision));
        writer.newline();
        for (var pattern : report.patterns()) {
            writer.newline().line("Pattern " + pattern.patternId())
                .line(pattern.sql().orElse("SQL rendering unavailable")).newline();
            writePerformance(writer, pattern.statistics().invocations());
            writeFindings(writer, pattern.statistics());
        }
        return writer.toString();
    }

    private static final class Lines {
        private final StringBuilder output = new StringBuilder();
        private String indent = "";
        private boolean lineStart = true;

        Lines append(Object value) {
            if (lineStart) {
                output.append(indent);
                lineStart = false;
            }
            output.append(value);
            return this;
        }

        Lines newline() {
            output.append('\n');
            lineStart = true;
            return this;
        }

        Lines line(String text) {
            return append(text).newline();
        }

        Lines lineIfNonEmpty(String text) {
            return text.isEmpty() ? this : line(text);
        }

        Lines attribute(String name, Object value) {
            return append(" | ").append(name).append('=').append(value);
        }

        @Override
        public String toString() {
            return output.toString();
        }
    }
}
