package io.github.icherg.inspectsql.core.report;

import io.github.icherg.inspectsql.core.analysis.*;
import io.github.icherg.inspectsql.core.configuration.InspectSqlConfiguration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import io.sqm.render.postgresql.spi.PostgresDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class QueryReportTest {
    private static final DialectProfile POSTGRES = new DialectProfile(SqlDialectId.POSTGRESQL, "18.0");
    private static final Parsers PARSERS = new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new));
    private static final QueryRenderer RENDERER =
        new QueryRenderer(new Renderers(Map.of(SqlDialectId.POSTGRESQL, PostgresDialect::new)));

    @Test
    void reportsVariantCountsAndOneRevisionPerSourceSnapshot(@TempDir Path directory) {
        var defaults = new QueryAnalyzer(POSTGRES, PARSERS, List.of(new StructuralQueryInspector()));
        var tunedConfig = InspectSqlConfiguration.of(Map.of("inspectsql.inspectors.inspectsql.structure.inListThreshold", "1"));
        var tuned = new QueryAnalyzer(POSTGRES, PARSERS, List.of(new StructuralQueryInspector(tunedConfig)));
        var explicit = "SELECT a.id FROM orders a CROSS JOIN customers b WHERE a.id IN (12345, 67890)";
        var implicit = "SELECT a.id FROM orders a, customers b WHERE a.id IN (23456, 78901)";
        try (var writer = new QueryMonitor(new ObservationLog("writer", directory.resolve("writer.log")), tuned);
             var reader = new QueryMonitor(new ObservationLog("reader", directory.resolve("reader.log")), defaults)) {
            var initialRevision = writer.snapshot().analysisRevision().orElseThrow();
            assertTrue(writer.recordExecution(explicit, 1_500_000, false));
            assertTrue(writer.recordExecution(implicit, 2_250_000, true));
            assertTrue(writer.recordExecution(explicit, 2_500_000, false));
            assertTrue(reader.recordExecution(implicit, 10, false));
            assertTrue(writer.awaitProcessed(Duration.ofSeconds(5)));
            assertTrue(reader.awaitProcessed(Duration.ofSeconds(5)));

            var report = QueryReport.from(writer.snapshot(), RENDERER);
            var readerReport = QueryReport.from(reader.snapshot(), RENDERER);
            assertEquals("writer", report.sourceId().orElseThrow());
            assertEquals("reader", readerReport.sourceId().orElseThrow());
            assertEquals(initialRevision, report.analysisRevision().orElseThrow());
            assertTrue(initialRevision.matches("[1-9][0-9]*"));
            assertEquals(initialRevision, readerReport.analysisRevision().orElseThrow());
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
            var sql = pattern.sql().orElseThrow();
            assertTrue(sql.contains("IN (?, ?)"));
            assertEquals("""
                InspectSQL | runtime=%s | source=writer | analysis revision=%s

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
                """.formatted(report.runtimeId(), initialRevision, pattern.patternId(), sql), report.text());
            assertFalse(sql.contains("12345"));
            assertFalse(sql.contains("67890"));

            var html = report.html();
            assertTrue(html.contains("id=\"" + pattern.patternId() + "\""));
            assertTrue(html.contains("id=\"pattern-search\""));
            assertTrue(html.contains("<dt>Failed</dt><dd>1</dd>"));
            assertTrue(html.contains("<dt>Total JDBC time</dt><dd>6.250 ms</dd>"));
            assertTrue(html.contains("<h4>LARGE_IN_LIST</h4>"));
            assertFalse(html.contains("67890"));
            assertEquals(3, report.coverage().orElseThrow().delivery().processed());

            var multiSource = new HtmlInspectWriter().writeSources(List.of(report, readerReport));
            assertTrue(multiSource.contains("<option value=\"0\">writer</option>"));
            assertTrue(multiSource.contains("<option value=\"1\">reader</option>"));
            assertTrue(multiSource.contains("id=\"source-" + report.runtimeId() + ":writer:" + pattern.patternId() + "\""));
            assertTrue(multiSource.contains("id=\"source-" + readerReport.runtimeId() + ":reader:" + pattern.patternId() + "\""));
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
    void keepsReadableSqlAndStructureWhenThereAreZeroFindings(@TempDir Path directory) {
        var analyzer = new QueryAnalyzer(POSTGRES, PARSERS, List.of(new StructuralQueryInspector()));
        try (var monitor = new QueryMonitor(new ObservationLog("postgresql", directory.resolve("postgresql.log")), analyzer)) {
            assertTrue(monitor.recordExecution("""
                WITH recent AS (SELECT id FROM sales.orders)
                SELECT COUNT(*) FROM recent AS r JOIN sales.customers c ON c.id = r.id
                JOIN sales."orders<&>" escaped ON escaped.id = r.id
                WHERE r.id > 812345
                """, 20, false));
            assertTrue(monitor.awaitProcessed(Duration.ofSeconds(5)));

            var report = QueryReport.from(monitor.snapshot(), RENDERER);
            var pattern = report.patterns().getFirst();
            assertTrue(pattern.statistics().inspections().isEmpty());
            assertTrue(pattern.sql().orElseThrow().contains("COUNT(*)"));
            assertEquals(QueryStructure.StatementKind.SELECT, pattern.structure().statementKind());
            assertEquals(2L, pattern.structure().counts().get("query_blocks"));
            assertEquals(1L, pattern.structure().counts().get("ctes"));
            assertEquals(2L, pattern.structure().counts().get("joins_with_on"));
            assertEquals(1L, pattern.structure().counts().get("where_clauses"));
            assertTrue(pattern.structure().namedReferences().contains(new QueryStructure.TableReference("sales", "customers", "c")));
            assertTrue(report.text().contains("Findings: none retained"));
            assertFalse(report.text().contains("812345"));
            var reportWithMarkupInSource = new QueryReport(report.runtimeId(), Optional.of("<script>source</script>"),
                report.analysisRevision(), report.patterns(), Optional.empty());
            var html = reportWithMarkupInSource.html();
            assertTrue(html.contains("&lt;script&gt;source&lt;/script&gt;"));
            assertTrue(html.contains("sales.orders&lt;&amp;&gt;"));
            assertTrue(html.contains("No findings retained."));
            assertFalse(html.contains("orders<&>"));
            assertFalse(html.contains("<script>source</script>"));
            assertFalse(html.contains("812345"));

            var unavailable = QueryReport.from(monitor.snapshot(), new QueryRenderer(new Renderers(Map.of())));
            assertEquals(pattern.structure(), unavailable.patterns().getFirst().structure());
            assertTrue(unavailable.text().contains("SQL rendering unavailable"));
            assertTrue(unavailable.html().contains("SQL rendering unavailable."));
        }
    }
}
