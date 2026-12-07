package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.analysis.QueryStructure;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Writes an offline HTML report with searchable query patterns.
 */
public final class HtmlInspectWriter implements InspectWriter {
    private static final String CONTENT = "<!-- report content -->";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static void writePattern(StringBuilder html, QueryReport.PatternDetail pattern) {
        var stats = pattern.statistics();
        var id = pattern.patternId();
        html.append("<details class=\"pattern\" id=\"").append(escape(id)).append("\"><summary>")
            .append("<span class=\"query\"><code class=\"preview\">");
        var sql = pattern.sql();
        var preview = sql.map(value -> WHITESPACE.matcher(value.strip()).replaceAll(" "))
            .orElse("SQL rendering unavailable");
        html.append(escape(preview)).append("</code><code class=\"pattern-id\">")
            .append(escape(id)).append("</code></span>")
            .append("<span class=\"summary-metrics\">");
        metric(html, "Calls", stats.executions());
        metric(html, "Failed", stats.failures());
        metric(html, "Total JDBC time", millis(stats.totalNanos()));
        metric(html, "Findings", stats.inspections().size());
        html.append("</span></summary><div class=\"pattern-body\">")
            .append("<div class=\"detail-heading\"><h3>Parameterized SQL</h3>")
            .append("<a href=\"#").append(URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20"))
            .append("\">Link to pattern</a></div>");
        if (sql.isPresent()) {
            html.append("<pre class=\"parameterized-sql\"><code>").append(escape(sql.get())).append("</code></pre>");
        }
        else {
            html.append("<p>SQL rendering unavailable.</p>");
        }
        html.append("<div class=\"details-grid\">");
        writeStatistics(html, stats);
        writeStructure(html, pattern.dialect(), pattern.structure());
        html.append("</div>");
        writeFindings(html, stats);
        html.append("</div></details>");
    }

    private static void writeStatistics(StringBuilder html, ExecutionStatistics stats) {
        html.append("<div><h3>Execution statistics</h3><dl>");
        field(html, "JDBC execution calls", stats.executions());
        field(html, "Successful", stats.successes());
        field(html, "Failed", stats.failures());
        field(html, "Total JDBC time", millis(stats.totalNanos()));
        if (stats.executions() > 0) {
            field(html, "Average JDBC time", millis(stats.averageNanos()));
            field(html, "Minimum JDBC time", millis(stats.minNanos()));
            field(html, "Maximum JDBC time", millis(stats.maxNanos()));
        }
        stats.batchOutcome().ifPresent(batch -> {
            field(html, "Batch calls", batch.invocations().count());
            field(html, "Batch entries", batch.entries());
        });
        field(html, "First observed", stats.firstObservedAt());
        field(html, "Last observed", stats.lastObservedAt());
        html.append("</dl></div>");
    }

    private static void writeStructure(StringBuilder html, String dialect, QueryStructure structure) {
        html.append("<div><h3>SQL structure</h3><dl>");
        field(html, "Dialect", dialect);
        field(html, "Statement kind", structure.statementKind());
        structure.target().ifPresent(target -> field(html, "Write target", target.displayName()));
        structure.counts().forEach((name, count) -> {
            if (count > 0) {
                field(html, Character.toUpperCase(name.charAt(0)) + name.substring(1).replace('_', ' '), count);
            }
        });
        if (structure.omittedNamedReferences() > 0) {
            field(html, "Omitted named references", structure.omittedNamedReferences());
        }
        html.append("</dl>");
        if (!structure.namedReferences().isEmpty()) {
            html.append("<h4>Named references</h4><ul class=\"references\">");
            structure.namedReferences().forEach(reference ->
                html.append("<li><code>").append(escape(reference.displayName())).append("</code></li>"));
            html.append("</ul>");
        }
        html.append("</div>");
    }

    private static void writeFindings(StringBuilder html, ExecutionStatistics stats) {
        html.append("<h3>Findings</h3>");
        if (stats.inspections().isEmpty()) {
            html.append("<p>No findings retained.</p>");
        }
        else {
            html.append("<ul class=\"findings\">");
            for (var finding : stats.inspections()) {
                var inspection = finding.inspection();
                var result = inspection.result();
                html.append("<li><h4>").append(escape(result.code())).append("</h4><dl>");
                field(html, "Severity", result.severity().name().toLowerCase(Locale.ROOT));
                field(html, "Observed executions", finding.executions());
                field(html, "Inspector", inspection.inspectorId());
                result.location().ifPresent(location -> field(html, "Location",
                    location.kind().name().toLowerCase(Locale.ROOT) + "[" + location.index() + "]"));
                if (!result.evidence().isEmpty()) {
                    field(html, "Evidence", new TreeMap<>(result.evidence()));
                }
                html.append("</dl>");
                paragraph(html, result.explanation());
                paragraph(html, result.suggestedInvestigation());
                html.append("</li>");
            }
            html.append("</ul>");
        }
        if (stats.omittedInspectionOccurrences() > 0) {
            paragraph(html, "Omitted finding occurrences: " + stats.omittedInspectionOccurrences());
        }
    }

    private static void paragraph(StringBuilder html, String text) {
        if (!text.isEmpty()) {
            html.append("<p>").append(escape(text)).append("</p>");
        }
    }

    private static void field(StringBuilder html, String label, Object value) {
        html.append("<div><dt>").append(escape(label)).append("</dt><dd>")
            .append(escape(value.toString())).append("</dd></div>");
    }

    private static void metric(StringBuilder html, String label, Object value) {
        html.append("<span class=\"metric\"><span>").append(escape(label)).append("</span><strong>")
            .append(escape(value.toString())).append("</strong></span>");
    }

    private static String millis(double nanos) {
        return String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }

    @Override
    public String write(QueryReport report) {
        var template = Template.HTML;
        int contentAt = template.indexOf(CONTENT);
        var html = new StringBuilder().append(template, 0, contentAt);
        html.append("<header><h1>InspectSQL</h1><dl class=\"metadata\">");
        field(html, "Runtime", report.runtimeId());
        report.sourceId().ifPresent(source -> field(html, "Source", source));
        report.analysisRevision().ifPresent(revision -> field(html, "Analysis revision", revision));
        html.append("</dl></header><section aria-labelledby=\"patterns-heading\">")
            .append("<h2 id=\"patterns-heading\">Query patterns</h2>");

        if (report.patterns().isEmpty()) {
            html.append("<p>No query patterns were retained.</p>");
        }
        else {
            html.append("""
                <div class="search" hidden>
                  <label for="pattern-search">Search by pattern ID or SQL</label>
                  <input id="pattern-search" type="search" autocomplete="off" spellcheck="false">
                  <p id="search-results" role="status"></p>
                </div>
                <div class="patterns">
                """);
            report.patterns().forEach(pattern -> writePattern(html, pattern));
            html.append("</div>");
        }
        return html.append("</section>").append(template, contentAt + CONTENT.length(), template.length()).toString();
    }

    private static final class Template {
        private static final String HTML = load();

        private static String load() {
            try (var input = HtmlInspectWriter.class.getResourceAsStream("query-report.html")) {
                if (input == null) {
                    throw new IllegalStateException("Missing HTML report template");
                }
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("Could not read HTML report template", e);
            }
        }
    }
}
