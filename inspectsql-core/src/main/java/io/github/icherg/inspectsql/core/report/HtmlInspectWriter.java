package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.observation.ExecutionEvent;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;

import java.io.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Writes an offline HTML report with searchable query patterns.
 */
public final class HtmlInspectWriter implements InspectWriter {
    private static final String CONTENT = "<!-- report content -->";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final int PREVIEW_CHARACTERS = 240;

    private static void writePattern(Writer html, QueryReport.PatternDetail pattern, String id,
        int source, String sourceLabel, boolean multipleSources, List<ExecutionEvent> events) throws IOException {
        var stats = pattern.statistics();
        var severity = stats.inspections().stream().map(finding -> finding.inspection().result().severity())
            .max(Comparator.naturalOrder());
        html.append("<details class=\"pattern\" id=\"");
        writeEscaped(html, id);
        html.append("\" data-source=\"").append(Integer.toString(source))
            .append("\" data-calls=\"").append(Long.toString(stats.executions()))
            .append("\" data-failures=\"").append(Long.toString(stats.failures()))
            .append("\" data-nanos=\"").append(Long.toString(stats.totalNanos()))
            .append("\" data-severity=\"").append(severity.map(value -> Integer.toString(value.ordinal() + 1)).orElse("0"))
            .append("\"><summary>")
            .append("<span class=\"query\"><code class=\"preview\">");
        var sql = pattern.sql();
        writeEscaped(html, sql == null ? pattern.sqlStatus() : preview(sql));
        html.append("</code><code class=\"pattern-id\">");
        writeEscaped(html, pattern.patternId());
        html.append("</code>");
        if (multipleSources) {
            html.append("<span class=\"pattern-source\">");
            writeEscaped(html, sourceLabel);
            html.append("</span>");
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
        if (sql != null) {
            html.append("<pre class=\"parameterized-sql\"><code>");
            writeEscaped(html, sql);
            html.append("</code></pre>");
        }
        else {
            paragraph(html, pattern.sqlStatus() + ".");
        }
        html.append("<div class=\"details-grid\">");
        writeStatistics(html, stats);
        writeStructure(html, pattern);
        html.append("</div>");
        writeFindings(html, stats);
        html.append("<h3>Recent notable events</h3>");
        writeEvents(html, events);
        html.append("</div></details>");
    }

    private static String preview(String sql) {
        if (sql.length() <= PREVIEW_CHARACTERS) {
            return WHITESPACE.matcher(sql.strip()).replaceAll(" ");
        }
        int end = Character.isHighSurrogate(sql.charAt(PREVIEW_CHARACTERS - 1)) ? PREVIEW_CHARACTERS - 1 : PREVIEW_CHARACTERS;
        return WHITESPACE.matcher(sql.substring(0, end).strip()).replaceAll(" ") + "…";
    }

    private static void writeStatistics(Writer html, ExecutionStatistics stats) throws IOException {
        html.append("<div><h3>Execution statistics</h3>");
        writeStatisticsDetails(html, stats);
        html.append("</div>");
    }

    private static void writeStatisticsDetails(Writer html, ExecutionStatistics stats) throws IOException {
        html.append("<dl>");
        field(html, "JDBC execution calls", stats.executions());
        field(html, "Successful", stats.successes());
        field(html, "Failed", stats.failures());
        field(html, "Total JDBC time", millis(stats.totalNanos()));
        if (stats.executions() > 0) {
            field(html, "Average JDBC time", millis(stats.averageNanos()));
            field(html, "Minimum JDBC time", millis(stats.minNanos()));
            field(html, "Maximum JDBC time", millis(stats.maxNanos()));
        }
        var batch = stats.batchOutcome();
        if (batch != null) {
            field(html, "Batch calls", batch.invocations().count());
            field(html, "Failed batch calls", batch.invocations().failures());
            field(html, "Total batch JDBC time", millis(batch.invocations().totalNanos()));
            field(html, "Batch entries", batch.entries());
            field(html, "Unreported batch entries", batch.unreportedEntries());
            writeUpdateCounts(html, "Batch ", batch.updateCounts());
        }
        writeUpdateCounts(html, "", stats.updateCounts());
        field(html, "First observed", stats.firstObservedAt());
        field(html, "Last observed", stats.lastObservedAt());
        html.append("</dl>");
    }

    private static void writeUpdateCounts(Writer html, String prefix, UpdateCounts counts) throws IOException {
        if (counts.known() > 0) {
            field(html, prefix + "Affected rows (known counts)", counts.affectedRows());
            field(html, prefix + "Known update counts", counts.known());
        }
        if (counts.unknownSuccess() > 0) {
            field(html, prefix + "Updates with unknown row count", counts.unknownSuccess());
        }
        if (counts.failed() > 0) {
            field(html, prefix + "Failed update counts", counts.failed());
        }
    }

    private static void writeEvents(Writer html, List<ExecutionEvent> events) throws IOException {
        if (events.isEmpty()) {
            paragraph(html, "No notable events retained.");
            return;
        }
        html.append("<ul class=\"findings\">");
        for (var event : events.reversed()) {
            html.append("<li><dl>");
            field(html, "Completed at", event.completedAt());
            field(html, "Outcome", event.failed() ? "Failed" : "Succeeded");
            field(html, "Slow call", event.slow() ? "Yes" : "No");
            field(html, "Execution kind", event.executionKind());
            field(html, "JDBC time", millis(event.elapsedNanos()));
            var sqlState = event.sqlState();
            if (sqlState != null) {
                field(html, "SQLState", sqlState);
            }
            var vendorCode = event.vendorCode();
            if (vendorCode != null) {
                field(html, "Vendor code", vendorCode);
            }
            var analysisUnavailable = event.analysisUnavailable();
            if (analysisUnavailable != null) {
                field(html, "Analysis unavailable", analysisUnavailable);
            }
            if (event.catalogOverflow()) {
                field(html, "Pattern detail", "Catalog capacity reached");
            }
            html.append("</dl></li>");
        }
        html.append("</ul>");
    }

    private static void writeStructure(Writer html, QueryReport.PatternDetail pattern) throws IOException {
        var structure = pattern.structure();
        html.append("<div><h3>SQL structure</h3><dl>");
        field(html, "Dialect", pattern.dialect());
        field(html, "Statement kind", structure.statementKind());
        var target = structure.target();
        if (target != null) {
            field(html, "Write target", target.displayName());
        }
        for (var entry : structure.counts().entrySet()) {
            var name = entry.getKey();
            long count = entry.getValue();
            if (count > 0) {
                field(html, Character.toUpperCase(name.charAt(0)) + name.substring(1).replace('_', ' '), count);
            }
        }
        if (structure.omittedNamedReferences() > 0) {
            field(html, "Omitted named references", structure.omittedNamedReferences());
        }
        html.append("</dl>");
        if (!structure.namedReferences().isEmpty()) {
            html.append("<h4>Named references</h4><ul class=\"references\">");
            for (var reference : structure.namedReferences()) {
                html.append("<li><code>");
                writeEscaped(html, reference.displayName());
                html.append("</code></li>");
            }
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
                html.append("<li><code class=\"pattern-relation\" data-access=\"").append(role).append("\">");
                writeEscaped(html, relation.displayName());
                html.append("</code> ").append(role).append("</li>");
            }
            html.append("</ul>");
        }
        html.append("</div>");
    }

    private static void writeFindings(Writer html, ExecutionStatistics stats) throws IOException {
        html.append("<h3>Findings</h3>");
        if (stats.inspections().isEmpty()) {
            html.append("<p>No findings retained.</p>");
        }
        else {
            html.append("<ul class=\"findings\">");
            for (var finding : stats.inspections()) {
                var inspection = finding.inspection();
                var result = inspection.result();
                html.append("<li><h4>");
                writeEscaped(html, result.code());
                html.append("</h4><dl>");
                field(html, "Severity", result.severity().name().toLowerCase(Locale.ROOT));
                field(html, "Observed executions", finding.executions());
                field(html, "Inspector", inspection.inspectorId());
                var location = result.location();
                if (location != null) {
                    field(html, "Location", location.kind().name().toLowerCase(Locale.ROOT) + "[" + location.index() + "]");
                }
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

    private static void paragraph(Writer html, String text) throws IOException {
        if (!text.isEmpty()) {
            html.append("<p>");
            writeEscaped(html, text);
            html.append("</p>");
        }
    }

    private static void field(Writer html, String label, Object value) throws IOException {
        html.append("<div><dt>");
        writeEscaped(html, label);
        html.append("</dt><dd>");
        writeEscaped(html, value.toString());
        html.append("</dd></div>");
    }

    private static void metric(Writer html, String label, Object value) throws IOException {
        html.append("<span class=\"metric\"><span>");
        writeEscaped(html, label);
        html.append("</span><strong>");
        writeEscaped(html, value.toString());
        html.append("</strong></span>");
    }

    private static String millis(double nanos) {
        return String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000);
    }

    private static void writeEscaped(Writer html, String value) throws IOException {
        int start = 0;
        for (int index = 0; index < value.length(); index++) {
            var entity = switch (value.charAt(index)) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                default -> null;
            };
            if (entity != null) {
                html.write(value, start, index - start);
                html.write(entity);
                start = index + 1;
            }
        }
        html.write(value, start, value.length() - start);
    }

    private static String fragment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void writeMetadata(Writer html, QueryReport report, int index) throws IOException {
        html.append("<div data-snapshot-source=\"").append(Integer.toString(index)).append("\"><dl class=\"metadata\">");
        field(html, "Runtime", report.runtimeId());
        field(html, "Source", sourceLabel(report));
        var analysisRevision = report.analysisRevision();
        if (analysisRevision != null) {
            field(html, "Analysis revision", analysisRevision);
        }
        html.append("</dl>");
        var coverage = report.coverage();
        if (coverage != null) {
            html.append("<details class=\"scope\"><summary>Snapshot scope and observation counts</summary><dl>");
            field(html, "Captured at", coverage.capturedAt());
            field(html, "Accepted calls", coverage.delivery().accepted());
            field(html, "Processed calls", coverage.delivery().processed());
            field(html, "Dropped calls", coverage.delivery().dropped());
            field(html, "Abandoned calls", coverage.delivery().abandoned());
            field(html, "Calls with unavailable analysis", coverage.unavailable());
            field(html, "Overflow calls without retained patterns", coverage.overflow());
            field(html, "Diagnostic write failures", coverage.diagnosticWriteFailures());
            field(html, "Evicted notable events", coverage.evictedEvents());
            field(html, "Suppressed notable-event logs", coverage.suppressedEventLogs());
            field(html, "Retained notable events in this report", report.events().size());
            field(html, "Omitted patterns and their statistics", report.omittedPatterns());
            field(html, "Omitted linked events", report.omittedEvents());
            html.append("</dl>");
            for (var entry : new TreeMap<>(coverage.unavailableStatistics()).entrySet()) {
                html.append("<details><summary>Analysis unavailable (");
                writeEscaped(html, entry.getKey().name());
                html.append(")</summary>");
                writeStatisticsDetails(html, entry.getValue());
                html.append("</details>");
            }
            var overflow = coverage.overflowStatistics();
            if (overflow != null) {
                html.append("<details><summary>Catalog overflow statistics</summary>");
                writeStatisticsDetails(html, overflow);
                html.append("</details>");
            }
            html.append("</details>");
        }
        var unlinked = report.events().stream().filter(event -> event.patternId() == null).toList();
        if (!unlinked.isEmpty()) {
            html.append("<details class=\"scope\"><summary>Recent events without a retained pattern</summary>");
            writeEvents(html, unlinked);
            html.append("</details>");
        }
        html.append("</div>");
    }

    private static String sourceLabel(QueryReport report) {
        var sourceId = report.sourceId();
        return sourceId == null ? "Unnamed source" : sourceId;
    }

    private static void writeControls(Writer html, QueryReport[] reports) throws IOException {
        html.append("""
            <div class="report-controls" hidden>
              <label>Search by pattern ID, SQL, or relation
                <input id="pattern-search" type="search" autocomplete="off" spellcheck="false">
              </label>
              <label%s>Source <select id="source-filter"><option value="">All sources</option>
            """.formatted(reports.length > 1 ? "" : " hidden"));
        for (int index = 0; index < reports.length; index++) {
            html.append("<option value=\"").append(Integer.toString(index)).append("\">");
            writeEscaped(html, sourceLabel(reports[index]));
            html.append("</option>");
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

    /**
     * Renders snapshots with independently selectable source statistics and relations.
     */
    @Override
    public void write(OutputStream output, QueryReport... reports) throws IOException {
        var template = Template.HTML;
        int contentAt = template.indexOf(CONTENT);
        var html = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        html.write(template, 0, contentAt);
        html.append("<header><h1>InspectSQL</h1>");
        for (int index = 0; index < reports.length; index++) {
            writeMetadata(html, reports[index], index);
        }
        html.append("</header><section aria-labelledby=\"patterns-heading\">")
            .append("<h2 id=\"patterns-heading\">Query patterns</h2>");
        if (Arrays.stream(reports).allMatch(report -> report.patterns().isEmpty())) {
            html.append("<p>No query patterns were retained.</p>");
        }
        else {
            writeControls(html, reports);
            html.append("<div class=\"patterns\">");
            for (int index = 0; index < reports.length; index++) {
                var report = reports[index];
                var sourceLabel = sourceLabel(report);
                var events = report.events().stream().filter(event -> event.patternId() != null)
                    .collect(Collectors.groupingBy(ExecutionEvent::patternId));
                var prefix = reports.length == 1 ? "" : "source-" + report.runtimeId() + ":" + fragment(sourceLabel) + ":";
                for (var pattern : report.patterns()) {
                    writePattern(html, pattern, prefix + pattern.patternId(), index, sourceLabel, reports.length > 1,
                        events.getOrDefault(pattern.patternId(), List.of()));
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
        html.append("</section>");
        int footerAt = contentAt + CONTENT.length();
        html.write(template, footerAt, template.length() - footerAt);
        html.flush();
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
