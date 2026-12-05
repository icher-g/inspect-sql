package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.InsertStatement;
import io.sqm.core.QualifiedStarSelectItem;
import io.sqm.core.SelectQuery;
import io.sqm.core.StarSelectItem;
import io.sqm.core.Statement;
import io.sqm.core.Table;
import io.sqm.core.ValuesTable;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.mysql.spi.MySqlSpecs;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import io.sqm.render.mysql.spi.MySqlDialect;
import io.sqm.render.postgresql.spi.PostgresDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.github.icherg.inspectsql.core.analysis.QueryAnalysis.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

class QueryAnalyzerTest {
    private static final DialectProfile POSTGRES = new DialectProfile(SqlDialectId.POSTGRESQL, "18.0");
    private static final DialectProfile MYSQL = new DialectProfile(SqlDialectId.MYSQL, "8.0.14");
    private static final Parsers PARSERS = new Parsers(Map.of(
        SqlDialectId.POSTGRESQL, PostgresSpecs::new,
        SqlDialectId.MYSQL, MySqlSpecs::new));
    private static final Renderers RENDERERS = new Renderers(Map.of(
        SqlDialectId.POSTGRESQL, PostgresDialect::new,
        SqlDialectId.MYSQL, MySqlDialect::new));
    private final QueryAnalyzer analyzer = new QueryAnalyzer(POSTGRES, PARSERS);
    private final QueryRenderer renderer = new QueryRenderer(RENDERERS);

    @Test
    void groupsLiteralVariantsAndJdbcPlaceholders() {
        var pattern = pattern(analyzer, "SELECT name FROM customers WHERE balance = -2048 AND status = 'private'");
        var variant = pattern(analyzer, "select name from customers where balance=250 and status='other';");
        var prepared = pattern(analyzer, "SELECT name FROM customers WHERE balance = ? AND status = ?");

        assertEquals(pattern, variant);
        assertEquals(pattern, prepared);
        assertEquals(SqlDialectId.POSTGRESQL, pattern.dialect());
        assertTrue(pattern.id().matches("postgresql:v1:[0-9a-f]{64}"));
        assertTrue(render(pattern).contains("balance = ? AND status = ?"));
    }

    @Test
    void preservesMeaningfulDifferencesAndListLength() {
        assertEquals(id("SELECT id FROM orders WHERE id IN (12, 34)"),
            id("SELECT id FROM orders WHERE id IN (56, ?)"));
        assertNotEquals(id("SELECT id FROM orders WHERE id IN (12, 34)"),
            id("SELECT id FROM orders WHERE id IN (12, 34, 56)"));
        assertNotEquals(id("SELECT id FROM orders WHERE id > 12"), id("SELECT id FROM orders WHERE id < 12"));
        assertNotEquals(id("SELECT id FROM orders WHERE id IS NULL"), id("SELECT id FROM orders WHERE id IS NOT NULL"));
        assertNotEquals(id("SELECT id, amount FROM orders ORDER BY 1"),
            id("SELECT id, amount FROM orders ORDER BY 2"));
    }

    @Test
    void fingerprintsParameterReuseFromTheTreeWithoutRendering() {
        var reused = pattern(analyzer, "SELECT id FROM orders WHERE id = $1 OR related_id = $1");
        var distinct = pattern(analyzer, "SELECT id FROM orders WHERE id = $1 OR related_id = $2");

        assertNotEquals(reused.id(), distinct.id());
    }

    @Test
    void usesSqmForBothDialectProfiles() {
        var mysqlAnalyzer = new QueryAnalyzer(MYSQL, PARSERS);
        var mysql = pattern(mysqlAnalyzer, "SELECT `Display Name` FROM `Order Details` WHERE id = 123");

        assertEquals(SqlDialectId.MYSQL, mysql.dialect());
        assertTrue(render(mysql).contains("`Order Details`"));
        assertFalse(render(mysql).contains("123"));
        assertEquals(mysql.id(), pattern(mysqlAnalyzer,
            "SELECT `Display Name` FROM `Order Details` WHERE id = 456").id());
        assertNotEquals(id("SELECT id FROM orders"), pattern(mysqlAnalyzer, "SELECT id FROM orders").id());
        assertNotEquals(id("SELECT id FROM orders"), pattern(new QueryAnalyzer(new DialectProfile(
            SqlDialectId.POSTGRESQL, "different-parser-profile"), PARSERS),
            "SELECT id FROM orders").id());
    }

    @Test
    void distinguishesMissingRegistrationsFromUnsupportedSql() {
        var unregisteredAnalyzer = new QueryAnalyzer(new DialectProfile(SqlDialectId.ORACLE, "default"), PARSERS);
        assertEquals(new QueryAnalysis.Unavailable(DIALECT_NOT_REGISTERED), unregisteredAnalyzer.analyze("SELECT 1"));

        var postgres = pattern(analyzer, "SELECT id FROM orders");
        var mysqlOnlyRenderer = new QueryRenderer(new Renderers(Map.of(SqlDialectId.MYSQL, MySqlDialect::new)));
        assertTrue(mysqlOnlyRenderer.render(postgres).isEmpty());
    }

    @Test
    void runsInspectorsOnOneParsedStatementAndContinuesAfterAnInspectorFails() {
        var parserRequests = new AtomicInteger();
        var parsers = new Parsers(Map.of(SqlDialectId.POSTGRESQL, () -> {
            parserRequests.incrementAndGet();
            return new PostgresSpecs();
        }));
        var original = new AtomicReference<Statement>();
        var firstFinding = new InspectionResult("first-finding", Map.of("count", 3L));
        var secondFinding = new InspectionResult("second-finding");
        var lastFinding = new InspectionResult("last-finding", Map.of("present", true));
        var inspectingAnalyzer = new QueryAnalyzer(POSTGRES, parsers, List.of(
            new TestInspector("first", statement -> {
                original.set(statement);
                return List.of(firstFinding, secondFinding);
            }),
            new TestInspector("broken", statement -> {
                throw new IllegalStateException("private exception text");
            }),
            new TestInspector("last", statement -> {
                assertSame(original.get(), statement);
                return List.of(lastFinding);
            })));

        var result = assertInstanceOf(QueryAnalysis.Available.class, inspectingAnalyzer.analyze("SELECT 123456"));
        assertEquals(1, parserRequests.get());
        assertEquals(List.of(new QueryAnalysis.Inspection("first", firstFinding),
            new QueryAnalysis.Inspection("first", secondFinding), new QueryAnalysis.Inspection("last", lastFinding)),
            result.inspections());
        assertEquals(1, result.inspectorFailures());
        assertEquals(pattern(analyzer, "SELECT ?"), result.pattern());

        original.set(null);
        assertEquals(new QueryAnalysis.Unavailable(UNSUPPORTED_SQL), inspectingAnalyzer.analyze("SELECT 'unterminated"));
        assertNull(original.get());
    }

    @Test
    void runsRegisteredCountersAcrossNestedQueryBlocks() {
        var pattern = pattern(analyzer, """
            WITH recent AS (SELECT * FROM sales.orders)
            SELECT r.*, (SELECT count(*) FROM sales.accounts) FROM recent AS r
            """);
        var collector = new StructureCollector(List.of(
            new CounterCollector("wildcard_projections", node ->
                node instanceof StarSelectItem || node instanceof QualifiedStarSelectItem),
            new CounterCollector("relation_references", Table.class::isInstance)));

        assertEquals(Map.of("wildcard_projections", 2L, "relation_references", 3L),
            collector.collect(pattern.statement()));
        assertEquals(Map.of("wildcard_projections", 0L, "relation_references", 1L),
            collector.collect(pattern(analyzer, "SELECT COUNT(*) FROM sales.orders").statement()));
    }

    @Test
    void preservesQuotedIdentifiersButRemovesCommentsAndValuesFromTheReport() {
        var pattern = pattern(analyzer, """
            -- omitted-line-comment
            SELECT "Display Name" FROM /* omitted-block-comment */ "Sales"."Order Details" AS "O"
            WHERE "O".note = $tag$omitted-dollar-value$tag$ AND "O".id = 987654
            """);
        var sql = render(pattern);

        assertTrue(sql.contains("\"Sales\".\"Order Details\""));
        assertFalse(sql.contains("omitted-"));
        assertFalse(sql.contains("987654"));
        assertEquals(pattern.id(), id("""
            SELECT "Display Name" FROM "Sales"."Order Details" AS "O"
            WHERE "O".note = ? AND "O".id = ?
            """));
    }

    @Test
    void retainsSqmStatementsForDataModifications() {
        var insert = pattern(analyzer, "INSERT INTO orders (id, status) VALUES (123, 'private') RETURNING id");
        assertInstanceOf(InsertStatement.class, insert.statement());
        assertTrue(render(insert).contains("VALUES (?, ?)"));
        assertFalse(render(insert).contains("private"));
    }

    @Test
    void rendersStatementHintsAccordingToTheSelectedPolicy() {
        var mysqlAnalyzer = new QueryAnalyzer(MYSQL, PARSERS);
        var original = "SELECT /*+ MAX_EXECUTION_TIME(1000) */ id FROM orders WHERE id = 123456";
        var hinted = pattern(mysqlAnalyzer, original);
        var unhinted = pattern(mysqlAnalyzer, "SELECT id FROM orders WHERE id = 123456");
        var withoutHint = render(unhinted);
        var removeHints = new QueryRenderer(RENDERERS, QueryRenderer.HintDisplay.REMOVE);
        var preserveHints = new QueryRenderer(RENDERERS, QueryRenderer.HintDisplay.PRESERVE);

        assertNotEquals(hinted.id(), unhinted.id());
        assertTrue(hinted.id().matches("mysql:v2:[0-9a-f]{64}"));
        assertNotEquals(hinted.id(), pattern(mysqlAnalyzer, original.replace("1000", "2000")).id());
        assertEquals(hinted.id(), pattern(mysqlAnalyzer, original.replace("123456", "654321")).id());
        assertEquals(withoutHint, removeHints.render(hinted).orElseThrow());
        assertEquals(withoutHint.replace("SELECT ", "SELECT /* hint removed */ "), render(hinted));
        var withHint = preserveHints.render(hinted).orElseThrow();
        assertTrue(withHint.contains("/*+ MAX_EXECUTION_TIME(1000) */"), withHint);
        assertTrue(withHint.contains("id = ?"), withHint);
        assertFalse(withHint.contains("123456"), withHint);
        assertTrue(renderer.renderOriginal(original).isEmpty());
        var withOriginal = new QueryRenderer(RENDERERS, QueryRenderer.Display.INCLUDE_ORIGINAL, QueryRenderer.HintDisplay.REMOVE);
        assertEquals(original, withOriginal.renderOriginal(original).orElseThrow());
    }

    @Test
    void removesNestedStatementAndTableHintsWithoutChangingIdentifiers() {
        var mysqlAnalyzer = new QueryAnalyzer(MYSQL, PARSERS);
        var hinted = pattern(mysqlAnalyzer, """
            SELECT t.`use index` FROM (
                SELECT /*+ MAX_EXECUTION_TIME(2000) BKA(orders) */ `use index`
                FROM orders USE INDEX (private_index) WHERE id = 54321
            ) AS t
            """);
        var unhinted = pattern(mysqlAnalyzer, """
            SELECT t.`use index` FROM (SELECT `use index` FROM orders WHERE id = ?) AS t
            """);
        var removeHints = new QueryRenderer(RENDERERS, QueryRenderer.HintDisplay.REMOVE);
        var preserveHints = new QueryRenderer(RENDERERS, QueryRenderer.HintDisplay.PRESERVE);

        assertEquals(render(unhinted), removeHints.render(hinted).orElseThrow());
        assertEquals(render(unhinted)
            .replace("SELECT `use index`", "SELECT /* hint removed */ /* hint removed */ `use index`")
            .replace("FROM orders", "FROM orders /* hint removed */"), render(hinted));
        var withHints = preserveHints.render(hinted).orElseThrow();
        assertTrue(withHints.contains("MAX_EXECUTION_TIME(2000)"), withHints);
        assertTrue(withHints.contains("USE INDEX (private_index)"), withHints);
        assertTrue(withHints.contains("t.`use index`"), withHints);
        assertTrue(withHints.contains("AS t"), withHints);
        assertTrue(withHints.contains("id = ?"), withHints);
    }

    @Test
    void marksTableHintsOnlyAtTheTablesTheyBelongTo() {
        var mysqlAnalyzer = new QueryAnalyzer(MYSQL, PARSERS);
        var hinted = pattern(mysqlAnalyzer, """
            SELECT o.id FROM orders AS o USE INDEX (private_index)
            JOIN customers AS c ON o.id = c.id
            """);
        var unhinted = pattern(mysqlAnalyzer, "SELECT o.id FROM orders AS o JOIN customers AS c ON o.id = c.id");

        assertEquals(render(unhinted).replace("orders AS o", "orders AS o /* hint removed */"), render(hinted));
    }

    @Test
    void keepsValuesTableAliasesWhenReplacingLiterals() {
        var pattern = pattern(analyzer, "SELECT t.id FROM (VALUES (42)) AS t(id)");
        var query = assertInstanceOf(SelectQuery.class, pattern.statement());
        var values = assertInstanceOf(ValuesTable.class, query.from());
        assertEquals("t", values.alias().value());
        assertEquals("id", values.columnAliases().getFirst().value());
        assertEquals(pattern.id(), pattern(analyzer, "SELECT t.id FROM (VALUES (99)) AS t(id)").id());
    }

    @Test
    void canDisplayExactOriginalTextBesideASharedPattern() {
        var first = "  select id FROM orders WHERE note = 'first value';\n";
        var second = "SELECT id FROM orders WHERE note = 'second value'";
        var pattern = pattern(analyzer, first);
        var withOriginal = new QueryRenderer(RENDERERS, QueryRenderer.Display.INCLUDE_ORIGINAL);

        assertEquals(pattern, pattern(analyzer, second));
        assertEquals(render(pattern), withOriginal.render(pattern).orElseThrow());
        assertEquals(first, withOriginal.renderOriginal(first).orElseThrow());
        assertEquals(second, withOriginal.renderOriginal(second).orElseThrow());
        assertTrue(withOriginal.renderOriginal(null).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "CREATE TABLE undisclosed_name (id INTEGER)",
        "SELECT id FROM orders WHERE status = 'undisclosed_value",
        "SELECT 1; SELECT 'undisclosed_value'",
        "/*+ SeqScan(orders) */ SELECT id FROM orders"
    })
    void unsupportedSqmInputReturnsOnlyAReason(String sql) {
        assertEquals(new QueryAnalysis.Unavailable(UNSUPPORTED_SQL), analyzer.analyze(sql));
    }

    @Test
    void evaluatesAdmittedQueriesRegardlessOfLength() {
        assertEquals(new QueryAnalysis.Unavailable(NO_SQL), analyzer.analyze(null));
        assertEquals(new QueryAnalysis.Unavailable(NO_SQL), analyzer.analyze("  "));
        assertEquals(id("SELECT ?"), id("SELECT '" + "x".repeat(20_000) + "'"));
    }

    private String id(String sql) {
        return pattern(analyzer, sql).id();
    }

    private static QueryPattern pattern(QueryAnalyzer analyzer, String sql) {
        var result = analyzer.analyze(sql);
        return assertInstanceOf(QueryAnalysis.Available.class, result, () -> "Fixture result: " + result).pattern();
    }

    private String render(QueryPattern pattern) {
        return renderer.render(pattern).orElseThrow();
    }

    private record TestInspector(String id, Function<Statement, List<InspectionResult>> test) implements QueryInspector {
        @Override
        public List<InspectionResult> inspect(Statement statement) {
            return test.apply(statement);
        }
    }
}
