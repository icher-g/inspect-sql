package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Comparator;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Writes an offline HTML report with searchable query patterns.
 */
public final class HtmlInspectWriter implements InspectWriter {
    private static final String CONTENT = "<!-- report content -->";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static void writePattern(StringBuilder html, QueryReport.PatternDetail pattern, String id,
                                     int source, String sourceLabel, boolean multipleSources) {
        var stats = pattern.statistics();
        var severity = stats.inspections().stream().map(finding -> finding.inspection().result().severity())
            .max(Comparator.naturalOrder());
        html.append("<details class=\"pattern\" id=\"").append(escape(id))
            .append("\" data-source=\"").append(source)
            .append("\" data-calls=\"").append(stats.executions())
            .append("\" data-failures=\"").append(stats.failures())
            .append("\" data-nanos=\"").append(stats.totalNanos())
            .append("\" data-severity=\"").append(severity.map(value -> value.ordinal() + 1).orElse(0))
            .append("\"><summary>")
            .append("<span class=\"query\"><code class=\"preview\">");
        var sql = pattern.sql();
        var preview = sql.map(value -> WHITESPACE.matcher(value.strip()).replaceAll(" "))
            .orElse("SQL rendering unavailable");
        html.append(escape(preview)).append("</code><code class=\"pattern-id\">")
            .append(escape(pattern.patternId())).append("</code>");
        if (multipleSources) {
            html.append("<span class=\"pattern-source\">").append(escape(sourceLabel)).append("</span>");
        }
        html.append("</span><span class=\"summary-metrics\">");
        metric(html, "Calls", stats.executions());
        metric(html, "Failed", stats.failures());
        metric(html, "Total JDBC time", millis(stats.totalNanos()));
        metric(html, "Avg. JDBC time", stats.executions() == 0 ? "—" : millis(stats.averageNanos()));
        metric(html, "Top finding", severity.map(value -> value.name().toLowerCase(Locale.ROOT)).orElse("None"));
        html.append("</span></summary><div class=\"pattern-body\">")
            .append("<div class=\"detail-heading\"><h3>Parameterized SQL</h3>")
            .append("<a class=\"permalink\" href=\"#").append(fragment(id))
            .append("\">Link to pattern</a></div>");
        if (sql.isPresent()) {
            html.append("<pre class=\"parameterized-sql\"><code>").append(escape(sql.get())).append("</code></pre>");
        }
        else {
            html.append("<p>SQL rendering unavailable.</p>");
        }
        html.append("<div class=\"details-grid\">");
        writeStatistics(html, stats);
        writeStructure(html, pattern);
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

    private static void writeStructure(StringBuilder html, QueryReport.PatternDetail pattern) {
        var structure = pattern.structure();
        html.append("<div><h3>SQL structure</h3><dl>");
        field(html, "Dialect", pattern.dialect());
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
        if (!pattern.relations().isEmpty()) {
            html.append("<h4>Relation usage</h4><ul class=\"references\">");
            for (var relation : pattern.relations()) {
                var role = switch (relation.access()) {
                    case READ -> "Read";
                    case WRITE -> "Write";
                    case READ_AND_WRITE -> "Read and write";
                };
                html.append("<li><code class=\"pattern-relation\" data-access=\"").append(role).append("\">")
                    .append(escape(relation.displayName())).append("</code> ").append(role).append("</li>");
            }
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

    private static String fragment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public String write(QueryReport report) {
        return writeSources(List.of(report));
    }

    /** Renders snapshots with independently selectable source statistics and relations. */
    public String writeSources(List<QueryReport> reports) {
        var template = Template.HTML;
        int contentAt = template.indexOf(CONTENT);
        var html = new StringBuilder().append(template, 0, contentAt);
        html.append("<header><h1>InspectSQL</h1>");
        for (int index = 0; index < reports.size(); index++) {
            writeMetadata(html, reports.get(index), index);
        }
        html.append("</header><section aria-labelledby=\"patterns-heading\">")
            .append("<h2 id=\"patterns-heading\">Query patterns</h2>");
        if (reports.stream().allMatch(report -> report.patterns().isEmpty())) {
            html.append("<p>No query patterns were retained.</p>");
        }
        else {
            writeControls(html, reports);
            html.append("<div class=\"patterns\">");
            for (int index = 0; index < reports.size(); index++) {
                var report = reports.get(index);
                var sourceLabel = sourceLabel(report);
                var prefix = reports.size() == 1 ? "" : "source-" + report.runtimeId() + ":" + fragment(sourceLabel) + ":";
                for (var pattern : report.patterns()) {
                    writePattern(html, pattern, prefix + pattern.patternId(), index, sourceLabel, reports.size() > 1);
                }
            }
            html.append("""
                </div></section>
                <section id="relations" aria-labelledby="relations-heading" hidden>
                  <h2 id="relations-heading">Relation inventory</h2>
                  <p class="scope">Totals cover matching retained patterns in each source, including patterns hidden by the display limit. Each relation receives the full JDBC execution call time of each pattern once. Adding relation totals can count the same time more than once.</p>
                  <label for="relation-search">Find a relation</label>
                  <input id="relation-search" type="search" autocomplete="off" spellcheck="false">
                  <div id="relation-results"></div>
                """);
        }
        return html.append("</section>").append(template, contentAt + CONTENT.length(), template.length()).toString();
    }

    private static void writeMetadata(StringBuilder html, QueryReport report, int index) {
        html.append("<div data-snapshot-source=\"").append(index).append("\"><dl class=\"metadata\">");
        field(html, "Runtime", report.runtimeId());
        field(html, "Source", sourceLabel(report));
        report.analysisRevision().ifPresent(revision -> field(html, "Analysis revision", revision));
        html.append("</dl>");
        report.coverage().ifPresent(coverage -> {
            html.append("<details class=\"scope\"><summary>Snapshot scope and observation counts</summary><dl>");
            field(html, "Captured at", coverage.capturedAt());
            field(html, "Accepted calls", coverage.delivery().accepted());
            field(html, "Processed calls", coverage.delivery().processed());
            field(html, "Dropped calls", coverage.delivery().dropped());
            field(html, "Abandoned calls", coverage.delivery().abandoned());
            field(html, "Calls with unavailable analysis", coverage.unavailable());
            field(html, "Overflow calls without retained patterns", coverage.overflow());
            html.append("</dl></details>");
        });
        html.append("</div>");
    }

    private static String sourceLabel(QueryReport report) {
        return report.sourceId().orElse("Unnamed source");
    }

    private static void writeControls(StringBuilder html, List<QueryReport> reports) {
        html.append("""
            <div class="report-controls" hidden>
              <label>Search by pattern ID, SQL, or relation
                <input id="pattern-search" type="search" autocomplete="off" spellcheck="false">
              </label>
              <label%s>Source <select id="source-filter"><option value="">All sources</option>
            """.formatted(reports.size() > 1 ? "" : " hidden"));
        for (int index = 0; index < reports.size(); index++) {
            html.append("<option value=\"").append(index).append("\">")
                .append(escape(sourceLabel(reports.get(index)))).append("</option>");
        }
        html.append("""
              </select></label>
              <label>Sort by <select id="pattern-sort">
                <option value="nanos">Total JDBC time</option>
                <option value="calls">Execution calls</option>
                <option value="average">Average JDBC time</option>
                <option value="failures">Failures</option>
                <option value="severity">Finding severity</option>
              </select></label>
              <label>Show <select id="pattern-limit">
                <option value="50">Top 50</option><option value="10">Top 10</option>
                <option value="100">Top 100</option><option value="all">All matches</option>
              </select></label>
            </div>
            <p id="search-results" role="status"></p>
            <p class="scope report-scope">Rankings cover processed calls from retained patterns. <a href="#relations" hidden>Jump to relation inventory</a></p>
            """);
    }

    private static final class Template {
        private static final String HTML = load();

        private static String load() {
            try (var input = HtmlInspectWriter.class.getResourceAsStream("query-report-template.html")) {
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
