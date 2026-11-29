package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.InsertStatement;
import io.sqm.core.QualifiedStarSelectItem;
import io.sqm.core.StarSelectItem;
import io.sqm.core.Table;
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
    void retainsTheCatalogEntryWhenReportPolicyWithholdsSql() {
        var mysqlAnalyzer = new QueryAnalyzer(MYSQL, PARSERS);
        var original = "SELECT /*+ MAX_EXECUTION_TIME(1000) */ id FROM orders";
        var hinted = pattern(mysqlAnalyzer, original);
        var unhinted = pattern(mysqlAnalyzer, "SELECT id FROM orders");

        assertNotEquals(hinted.id(), unhinted.id());
        assertTrue(renderer.render(hinted).isEmpty());
        assertTrue(renderer.renderOriginal(original).isEmpty());
        var withOriginal = new QueryRenderer(RENDERERS, QueryRenderer.Display.INCLUDE_ORIGINAL);
        assertEquals(original, withOriginal.renderOriginal(original).orElseThrow());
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
}
