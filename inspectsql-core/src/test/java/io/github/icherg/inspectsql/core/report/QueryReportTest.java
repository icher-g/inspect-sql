package io.github.icherg.inspectsql.core.report;

import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.icherg.inspectsql.core.analysis.*;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.EventLimits;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails;
import io.github.icherg.inspectsql.core.observation.ObservationLimits;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.mysql.spi.MySqlSpecs;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import io.sqm.render.mysql.spi.MySqlDialect;
import io.sqm.render.postgresql.spi.PostgresDialect;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QueryReportTest {
    private static final DialectProfile POSTGRES = new DialectProfile(SqlDialectId.POSTGRESQL, "18.0");
    private static final Parsers PARSERS = new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new));
    private static final QueryRenderer RENDERER =
        new QueryRenderer(new Renderers(Map.of(SqlDialectId.POSTGRESQL, PostgresDialect::new)));
    private static final int SQL_LIMIT = Configuration.defaults().getReportMaxSqlCharacters();
    private static final ExecutionDetails QUERY_DETAILS =
        new ExecutionDetails(ExecutionDetails.Kind.QUERY, null, null, 0, UpdateCounts.NONE);

    @Test
    void streamsLargeSqlWhenDisplayLimitIsRaisedOrDisabled(@TempDir Path directory) throws IOException {
        var analyzer = new QueryAnalyzer(POSTGRES, PARSERS);
        var alias = "long_identifier_".repeat(5_000);
        try (var monitor = QueryMonitor.builder(log(null, directory.resolve("diagnostics.log")), analyzer).build()) {
            assertTrue(monitor.recordExecution("SELECT 'private_literal_marker' AS \"" + alias + "\"", 10, false, QUERY_DETAILS));
            monitor.closeWithin(Duration.ofSeconds(5));
            var snapshot = monitor.snapshot();

            var defaultReport = QueryReport.from(snapshot, RENDERER, SQL_LIMIT);
            var omitted = defaultReport.patterns().getFirst();
            assertTrue(omitted.sqlOmitted());
            assertNull(omitted.sql());
            var source = new JsonMapper().readTree(write(new JsonInspectWriter(), defaultReport)).path("sources").get(0);
            assertTrue(source.path("sourceId").isNull());
            var entry = source.path("catalog").get(0);
            assertEquals("OMITTED_SIZE_LIMIT", entry.path("sqlStatus").asText());
            assertTrue(entry.path("sql").isNull());

            var unlimited = QueryReport.from(snapshot, RENDERER, 0);
            var pattern = unlimited.patterns().getFirst();
            var sql = pattern.sql();
            assertNotNull(sql);
            assertEquals(omitted.patternId(), pattern.patternId());
            assertTrue(sql.length() > SQL_LIMIT);
            assertEquals(pattern, QueryReport.from(snapshot, RENDERER, sql.length()).patterns().getFirst());
            assertTrue(QueryReport.from(snapshot, RENDERER, sql.length() - 1).patterns().getFirst().sqlOmitted());
            assertThrows(IllegalArgumentException.class, () -> QueryReport.from(snapshot, RENDERER, -1));
            for (var writer : List.of(new TextInspectWriter(), new HtmlInspectWriter(), new JsonInspectWriter())) {
                var stream = new ByteArrayOutputStream() {
                    @Override
                    public synchronized void write(byte @NonNull [] bytes, int offset, int length) {
                        assertTrue(length <= 16 * 1024, "Report bytes should arrive in bounded chunks");
                        super.write(bytes, offset, length);
                    }

                    @Override
                    public void close() {
                        fail("The report writer must leave the stream open");
                    }
                };
                writer.write(stream, unlimited);
                var output = stream.toString(StandardCharsets.UTF_8);
                assertTrue(output.contains(alias));
                assertFalse(output.contains("private_literal_marker"));
            }
        }
    }

    @Test
    void exportsOnlySafeJoinedDataAfterRetentionAndSelection(@TempDir Path directory) throws Exception {
        var mysql = new QueryAnalyzer(new DialectProfile(SqlDialectId.MYSQL, "8.0"),
            new Parsers(Map.of(SqlDialectId.MYSQL, MySqlSpecs::new)));
        var renderer = new QueryRenderer(new Renderers(Map.of(SqlDialectId.MYSQL, MySqlDialect::new)));
        var limits = new ObservationLimits(10, 1, Duration.ofSeconds(5));
        var eventLimits = new EventLimits(3, Duration.ofNanos(10));
        var hinted = "SELECT /*+ MAX_EXECUTION_TIME(837461) */ id FROM orders WHERE code = 'unique_literal_marker'";
        try (var monitor = QueryMonitor.builder(log("mysql", directory.resolve("mysql.log")), mysql).observationLimits(limits).eventLimits(eventLimits).build()) {
            var failed = new ExecutionDetails(ExecutionDetails.Kind.QUERY, "22P02", 17, 0, UpdateCounts.NONE);
            var invalidState = new ExecutionDetails(ExecutionDetails.Kind.QUERY, "<script>driver_marker</script>",
                null, 0, UpdateCounts.NONE);
            assertTrue(monitor.recordExecution(hinted, 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution(hinted, 15, true, failed));
            assertTrue(monitor.recordExecution("SELECT id FROM customers", 3, true, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("invalid SQL containing parser_marker", 3, true, invalidState));
            monitor.closeWithin(Duration.ofSeconds(5));

            var snapshot = monitor.snapshot();
            assertEquals(1, snapshot.evictedEvents());
            assertEquals(3, snapshot.events().size());
            var report = QueryReport.from(snapshot, renderer, SQL_LIMIT);
            var id = report.patterns().getFirst().patternId();
            var html = write(new HtmlInspectWriter(), report);
            var json = write(new JsonInspectWriter(), report);
            var tree = new JsonMapper().readTree(json);
            var source = tree.path("sources").get(0);
            assertEquals(1, tree.path("schemaVersion").asInt());
            assertEquals("nanoseconds", tree.path("units").path("duration").asText());
            assertEquals(id, source.path("catalog").get(0).path("patternId").asText());
            assertTrue(source.path("catalog").get(0).path("structure").path("target").isNull());
            assertEquals(id, source.path("statistics").get(0).path("patternId").asText());
            assertEquals(25, source.path("statistics").get(0).path("execution").path("invocations").path("totalNanos").asInt());
            assertTrue(source.path("statistics").get(0).path("execution").path("batchOutcome").isNull());
            assertEquals(id, source.path("events").get(0).path("patternId").asText());
            assertEquals("22P02", source.path("events").get(0).path("sqlState").asText());
            assertTrue(source.path("events").get(1).path("catalogOverflow").asBoolean());
            assertTrue(source.path("events").get(1).path("patternId").isNull());
            assertEquals("UNSUPPORTED_SQL", source.path("events").get(2).path("analysisUnavailable").asText());
            assertTrue(source.path("events").get(2).path("sqlState").isNull());
            assertEquals(1, source.path("coverage").path("evictedEvents").asInt());
            assertTrue(html.contains("hint removed"));
            assertTrue(html.contains("22P02"));
            assertTrue(html.contains("Recent events without a retained pattern"));
            for (var output : List.of(html, json, write(new TextInspectWriter(), report))) {
                for (var marker : List.of("837461", "unique_literal_marker", "parser_marker", "driver_marker")) {
                    assertFalse(output.contains(marker), marker);
                }
            }

            var filtered = report.filterPatterns(pattern -> false);
            var selected = new JsonMapper().readTree(write(new JsonInspectWriter(), filtered)).path("sources").get(0);
            assertEquals(0, selected.path("catalog").size());
            assertEquals(0, selected.path("statistics").size());
            assertEquals(2, selected.path("events").size());
            assertEquals(1, selected.path("omittedPatterns").asInt());
            assertEquals(1, selected.path("omittedEvents").asInt());
            assertFalse(write(new HtmlInspectWriter(), filtered).contains(id));
        }
    }

    @Test
    void reportsVariantCountsAndOneRevisionPerSourceSnapshot(@TempDir Path directory) throws IOException {
        var defaults = analyzer(Configuration.defaults());
        var tunedConfig = Configuration.of(Map.of("inspectsql.inspectors.inspectsql.structure.inListThreshold", "1"));
        var tuned = analyzer(tunedConfig);
        var explicit = "SELECT a.id FROM orders a CROSS JOIN customers b WHERE a.id IN (12345, 67890)";
        var implicit = "SELECT a.id FROM orders a, customers b WHERE a.id IN (23456, 78901)";
        try (var writer = QueryMonitor.builder(log("writer", directory.resolve("writer.log")), tuned).cacheAnalysis(true).build();
             var reader = QueryMonitor.builder(log("reader", directory.resolve("reader.log")), defaults).cacheAnalysis(true).build()) {
            var initialRevision = writer.snapshot().analysisRevision();
            assertNotNull(initialRevision);
            assertTrue(writer.recordExecution(explicit, 1_500_000, false, QUERY_DETAILS));
            assertTrue(writer.recordExecution(implicit, 2_250_000, true, QUERY_DETAILS));
            assertTrue(writer.recordExecution(explicit, 2_500_000, false, QUERY_DETAILS));
            assertTrue(reader.recordExecution(implicit, 10, false, QUERY_DETAILS));
            writer.closeWithin(Duration.ofSeconds(5));
            reader.closeWithin(Duration.ofSeconds(5));

            var report = QueryReport.from(writer.snapshot(), RENDERER, SQL_LIMIT);
            var readerReport = QueryReport.from(reader.snapshot(), RENDERER, SQL_LIMIT);
            assertEquals("writer", report.sourceId());
            assertEquals("reader", readerReport.sourceId());
            assertEquals(initialRevision, report.analysisRevision());
            assertTrue(initialRevision.matches("[1-9][0-9]*"));
            assertEquals(initialRevision, readerReport.analysisRevision());
            assertEquals(1, report.patterns().size());
            assertEquals(1, readerReport.patterns().size());
            var pattern = report.patterns().getFirst();
            assertEquals(3, pattern.statistics().executions());
            assertEquals(pattern.patternId(), readerReport.patterns().getFirst().patternId());
            var findings = pattern.statistics().inspections();
            assertEquals(List.of(3L, 3L), findings.stream().map(QuerySnapshot.CountedInspection::executions).toList());
            assertEquals("LARGE_IN_LIST", findings.getLast().inspection().result().code());
            var readerFinding = readerReport.patterns().getFirst().statistics().inspections().getFirst();
            assertEquals(findings.getFirst().inspection(), readerFinding.inspection());
            assertEquals(1, readerFinding.executions());
            var sql = pattern.sql();
            assertNotNull(sql);
            assertTrue(sql.contains("IN (?, ?)"));
            var coverage = report.coverage();
            assertNotNull(coverage);
            assertEquals("""
                InspectSQL | runtime=%s | source=writer | analysis revision=%s
                Observations | captured=%s | accepted=3 | processed=3 | dropped=0 | abandoned=0 | unavailable=0 | overflow=0
                Notable events | retained=1 | evicted=0 | omitted=0 | suppressed logs=0
                Report coverage | omitted patterns=0 | diagnostic write failures=0

                Pattern %s
                %s

                Executions | total=3 | succeeded=2 | failed=1
                JDBC time | total=6.250 ms | avg=2.083 ms | min=1.500 ms | max=2.500 ms
                Findings:
                  ROW_MULTIPLICATION [warning] at join[0] | observed in 3 executions | inspector=inspectsql.structure
                    Evidence: {hasJoinPredicate=false}
                    The join can form a Cartesian product before filters are applied.
                    Check which filters constrain the row combinations and whether the expected row count is intentional.
                  LARGE_IN_LIST [warning] at in_predicate[0] | observed in 3 executions | inspector=inspectsql.structure
                    Evidence: {entries=2, negated=false, threshold=1}
                    The explicit list exceeds the configured number of entries.
                    Check typical list sizes and compare plans for a table-based lookup if this query is costly.
                """.formatted(report.runtimeId(), initialRevision, coverage.capturedAt(),
                pattern.patternId(), sql), write(new TextInspectWriter(), report));
            assertFalse(sql.contains("12345"));
            assertFalse(sql.contains("67890"));

            var html = write(new HtmlInspectWriter(), report);
            assertTrue(html.contains("id=\"" + pattern.patternId() + "\""));
            assertTrue(html.contains("id=\"pattern-search\""));
            assertTrue(html.contains("<dt>Failed</dt><dd>1</dd>"));
            assertTrue(html.contains("<dt>Total JDBC time</dt><dd>6.250 ms</dd>"));
            assertTrue(html.contains("<h4>LARGE_IN_LIST</h4>"));
            assertFalse(html.contains("67890"));
            assertEquals(3, coverage.delivery().processed());

            var multiSource = write(new HtmlInspectWriter(), report, readerReport);
            assertTrue(multiSource.contains("<option value=\"0\">writer</option>"));
            assertTrue(multiSource.contains("<option value=\"1\">reader</option>"));
            assertTrue(multiSource.contains("id=\"source-" + report.runtimeId() + ":writer:" + pattern.patternId() + "\""));
            assertTrue(multiSource.contains("id=\"source-" + readerReport.runtimeId() + ":reader:" + pattern.patternId() + "\""));

            var json = new JsonMapper().readTree(write(new JsonInspectWriter(), report, readerReport));
            var sources = json.path("sources");
            assertEquals(2, sources.size());
            assertEquals("writer", sources.get(0).path("sourceId").asText());
            assertEquals("reader", sources.get(1).path("sourceId").asText());
            var text = write(new TextInspectWriter(), report, readerReport);
            assertEquals(2, text.lines().filter(line -> line.startsWith("Snapshot |")).count());
        }
    }

    @Test
    void distinguishesRelationRolesAndResolvesCtesInTheirOwnScope() {
        var analyzer = new QueryAnalyzer(POSTGRES, PARSERS);
        assertRelations(analyzer, """
            INSERT INTO public.archive (id)
            SELECT a.id FROM sales.orders a JOIN SALES.ORDERS b ON a.id = b.id
            """, relation("public", "archive", RelationUsage.Access.WRITE),
            relation("sales", "orders", RelationUsage.Access.READ));
        assertRelations(analyzer, """
            UPDATE public.orders AS o SET id = src.id
            FROM public.orders AS src WHERE o.id = src.id
            """, relation("public", "orders", RelationUsage.Access.READ_AND_WRITE));
        assertRelations(analyzer, """
            DELETE FROM public.orders USING sales.archive WHERE orders.id = archive.id
            """, relation("public", "orders", RelationUsage.Access.WRITE),
            relation("sales", "archive", RelationUsage.Access.READ));
        assertRelations(analyzer, """
            MERGE INTO public.orders o USING sales.archive a ON o.id = a.id WHEN MATCHED THEN DELETE
            """, relation("public", "orders", RelationUsage.Access.WRITE),
            relation("sales", "archive", RelationUsage.Access.READ));
        assertRelations(analyzer, """
            WITH orders AS (SELECT id FROM orders), archive AS (SELECT id FROM orders)
            SELECT a.id FROM archive a
            JOIN (WITH orders AS (SELECT id FROM sales.orders) SELECT id FROM orders) nested ON a.id = nested.id
            JOIN public.orders real_orders ON a.id = real_orders.id
            """, relation(null, "orders", RelationUsage.Access.READ),
            relation("public", "orders", RelationUsage.Access.READ),
            relation("sales", "orders", RelationUsage.Access.READ));
        assertRelations(analyzer, """
            WITH RECURSIVE chain AS (
                SELECT id FROM ops.nodes
                UNION ALL
                SELECT n.id FROM ops.nodes n JOIN chain c ON n.id = c.id
            )
            SELECT id FROM chain
            """, relation("ops", "nodes", RelationUsage.Access.READ));
    }

    private static RelationUsage relation(String schema, String name, RelationUsage.Access access) {
        return new RelationUsage(schema, name, access);
    }

    private static void assertRelations(QueryAnalyzer analyzer, String sql, RelationUsage... expected) {
        var analysis = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(sql), sql);
        assertEquals(List.of(expected), RelationUsage.collect(analysis.pattern()), sql);
    }

    @Test
    void keepsReadableSqlAndStructureWhenThereAreZeroFindings(@TempDir Path directory) throws IOException {
        var analyzer = analyzer(Configuration.defaults());
        try (var monitor = QueryMonitor.builder(log("postgresql", directory.resolve("postgresql.log")), analyzer).build()) {
            assertTrue(monitor.recordExecution("""
                WITH recent AS (SELECT id FROM sales.orders)
                SELECT COUNT(*) FROM recent AS r JOIN sales.customers c ON c.id = r.id
                JOIN sales."orders<&>" escaped ON escaped.id = r.id
                WHERE r.id > 812345
                """, 20, false, QUERY_DETAILS));
            monitor.closeWithin(Duration.ofSeconds(5));

            var report = QueryReport.from(monitor.snapshot(), RENDERER, SQL_LIMIT);
            var pattern = report.patterns().getFirst();
            assertTrue(pattern.statistics().inspections().isEmpty());
            var sql = pattern.sql();
            assertNotNull(sql);
            assertTrue(sql.contains("COUNT(*)"));
            assertEquals(QueryStructure.StatementKind.SELECT, pattern.structure().statementKind());
            assertEquals(2L, pattern.structure().counts().get("query_blocks"));
            assertEquals(1L, pattern.structure().counts().get("ctes"));
            assertEquals(2L, pattern.structure().counts().get("joins_with_on"));
            assertEquals(1L, pattern.structure().counts().get("where_clauses"));
            assertTrue(pattern.structure().namedReferences().contains(new QueryStructure.TableReference("sales", "customers", "c")));
            var text = write(new TextInspectWriter(), report);
            assertTrue(text.contains("Findings: none retained"));
            assertFalse(text.contains("812345"));
            var reportWithMarkupInSource = new QueryReport(report.runtimeId(), "<script>source</script>",
                report.analysisRevision(), report.patterns(), report.coverage(), report.events(),
                report.omittedPatterns(), report.omittedEvents());
            var html = write(new HtmlInspectWriter(), reportWithMarkupInSource);
            assertTrue(html.contains("&lt;script&gt;source&lt;/script&gt;"));
            assertTrue(html.contains("sales.orders&lt;&amp;&gt;"));
            assertTrue(html.contains("No findings retained."));
            assertFalse(html.contains("orders<&>"));
            assertFalse(html.contains("<script>source</script>"));
            assertFalse(html.contains("812345"));

            var unavailable = QueryReport.from(monitor.snapshot(), new QueryRenderer(new Renderers(Map.of())), SQL_LIMIT);
            assertEquals(pattern.structure(), unavailable.patterns().getFirst().structure());
            assertTrue(write(new TextInspectWriter(), unavailable).contains("SQL rendering unavailable"));
            assertTrue(write(new HtmlInspectWriter(), unavailable).contains("SQL rendering unavailable."));
        }
    }

    private static ObservationLog log(String sourceId, Path path) {
        return new ObservationLog(UUID.randomUUID(), sourceId, path);
    }

    private static QueryAnalyzer analyzer(Configuration configuration) {
        return new QueryAnalyzer(POSTGRES, PARSERS,
            QueryInspectors.configured(configuration, () -> fail("Invalid inspector configuration")));
    }

    private static String write(InspectWriter writer, QueryReport... reports) throws IOException {
        var stream = new ByteArrayOutputStream();
        writer.write(stream, reports);
        return stream.toString(StandardCharsets.UTF_8);
    }
}
