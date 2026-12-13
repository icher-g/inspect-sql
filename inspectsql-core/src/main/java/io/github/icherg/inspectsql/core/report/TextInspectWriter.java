package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.observation.QuerySnapshot.CountedInspection;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.InvocationStatistics;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.TreeMap;

/**
 * Formats execution statistics and findings for local inspection in a terminal.
 */
public final class TextInspectWriter implements InspectWriter {
    private static void writePerformance(Lines writer, InvocationStatistics invocations) throws IOException {
        writer.line("Executions | total=" + invocations.count() + " | succeeded=" + invocations.successes() + " | failed=" + invocations.failures());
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

    private static void writeFindings(Lines writer, ExecutionStatistics statistics) throws IOException {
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

    private static void writeFinding(Lines writer, CountedInspection finding) throws IOException {
        var inspection = finding.inspection();
        var result = inspection.result();
        writer.append(result.code()).append(" [").append(result.severity().name().toLowerCase(Locale.ROOT)).append(']');
        var location = result.location();
        if (location != null) {
            writer.append(" at ").append(location.kind().name().toLowerCase(Locale.ROOT))
                .append('[').append(location.index()).append(']');
        }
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
    public void write(OutputStream output, QueryReport... reports) throws IOException {
        var buffer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        var writer = new Lines(buffer).append("InspectSQL");
        if (reports.length == 1) {
            writeSource(writer, reports[0]);
        }
        else {
            writer.newline();
            for (var report : reports) {
                writeSource(writer.newline().append("Snapshot"), report);
            }
        }
        buffer.flush();
    }

    private static void writeSource(Lines writer, QueryReport report) throws IOException {
        writer.attribute("runtime", report.runtimeId());
        var sourceId = report.sourceId();
        if (sourceId != null) {
            writer.attribute("source", sourceId);
        }
        var analysisRevision = report.analysisRevision();
        if (analysisRevision != null) {
            writer.attribute("analysis revision", analysisRevision);
        }
        writer.newline();
        var coverage = report.coverage();
        if (coverage != null) {
            writer.append("Observations").attribute("captured", coverage.capturedAt())
                .attribute("accepted", coverage.delivery().accepted()).attribute("processed", coverage.delivery().processed())
                .attribute("dropped", coverage.delivery().dropped()).attribute("abandoned", coverage.delivery().abandoned())
                .attribute("unavailable", coverage.unavailable()).attribute("overflow", coverage.overflow()).newline();
            writer.append("Notable events").attribute("retained", report.events().size())
                .attribute("evicted", coverage.evictedEvents()).attribute("omitted", report.omittedEvents())
                .attribute("suppressed logs", coverage.suppressedEventLogs()).newline();
            writer.append("Report coverage").attribute("omitted patterns", report.omittedPatterns())
                .attribute("diagnostic write failures", coverage.diagnosticWriteFailures()).newline();
        }
        for (var pattern : report.patterns()) {
            var sql = pattern.sql();
            writer.newline().line("Pattern " + pattern.patternId())
                .line(sql == null ? pattern.sqlStatus() : sql).newline();
            writePerformance(writer, pattern.statistics().invocations());
            writeFindings(writer, pattern.statistics());
        }
    }

    private static final class Lines {
        private final Writer output;
        private String indent = "";
        private boolean lineStart = true;

        Lines(Writer output) {
            this.output = output;
        }

        Lines append(Object value) throws IOException {
            if (lineStart) {
                output.append(indent);
                lineStart = false;
            }
            output.append(String.valueOf(value));
            return this;
        }

        Lines newline() throws IOException {
            output.append('\n');
            lineStart = true;
            return this;
        }

        Lines line(String text) throws IOException {
            return append(text).newline();
        }

        Lines lineIfNonEmpty(String text) throws IOException {
            return text.isEmpty() ? this : line(text);
        }

        Lines attribute(String name, Object value) throws IOException {
            return append(" | ").append(name).append('=').append(value);
        }
    }
}
