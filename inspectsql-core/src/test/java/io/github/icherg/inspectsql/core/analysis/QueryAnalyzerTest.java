package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.sqm.core.AnonymousParamExpr;
import io.sqm.core.InsertStatement;
import io.sqm.core.LiteralExpr;
import io.sqm.core.QualifiedStarSelectItem;
import io.sqm.core.RowListExpr;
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

import java.util.ArrayList;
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
        assertEquals("postgresql:v1:8c8ced8577f8a198fc417720679fc6c1a6078191038a9f3eff899c40b40b89dc", pattern.id());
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
    void runsBuiltInAndProvidedInspectorsOnOneParseAndContinuesAfterAnInspectorFails() {
        var parserRequests = new AtomicInteger();
        var parsers = new Parsers(Map.of(SqlDialectId.POSTGRESQL, () -> {
            parserRequests.incrementAndGet();
            return new PostgresSpecs();
        }));
        var original = new AtomicReference<Statement>();
        var firstFinding = new InspectionResult("first-finding", Map.of("count", 3L), InspectionResult.Severity.INFO, null, "", "");
        var secondFinding = new InspectionResult("second-finding", Map.of(), InspectionResult.Severity.INFO, null, "", "");
        var lastFinding = new InspectionResult("last-finding", Map.of("present", true), InspectionResult.Severity.INFO, null, "", "");
        var inspectors = new ArrayList<>(builtInInspectors(Configuration.defaults()));
        inspectors.addAll(List.of(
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
        var inspectingAnalyzer = new QueryAnalyzer(POSTGRES, parsers, inspectors);

        var result = assertInstanceOf(QueryAnalysis.Available.class,
            inspectingAnalyzer.analyze("SELECT 123456 FROM orders CROSS JOIN customers"));
        assertEquals(1, parserRequests.get());
        var builtIn = result.inspections().getFirst();
        assertEquals("inspectsql.structure", builtIn.inspectorId());
        assertEquals("ROW_MULTIPLICATION", builtIn.result().code());
        assertEquals(List.of(new QueryAnalysis.Inspection("first", firstFinding),
            new QueryAnalysis.Inspection("first", secondFinding), new QueryAnalysis.Inspection("last", lastFinding)),
            result.inspections().subList(1, result.inspections().size()));
        assertEquals(1, result.inspectorFailures());
        assertEquals(pattern(analyzer, "SELECT ? FROM orders CROSS JOIN customers"), result.pattern());

        original.set(null);
        assertEquals(new QueryAnalysis.Unavailable(UNSUPPORTED_SQL), inspectingAnalyzer.analyze("SELECT 'unterminated"));
        assertNull(original.get());
    }

    @Test
    void reusesSuccessfulNormalizedFindingsAcrossLiteralsAndRetriesFailedInspections() {
        var parserRequests = new AtomicInteger();
        var parsers = new Parsers(Map.of(SqlDialectId.POSTGRESQL, () -> {
            parserRequests.incrementAndGet();
            return new PostgresSpecs();
        }));
        var originalValues = new StructureCollector(List.of(new CounterCollector("large", node ->
            node instanceof LiteralExpr literal && literal.value() instanceof Number number && number.longValue() > 50)));
        var parameters = new StructureCollector(List.of(new CounterCollector("parameters", AnonymousParamExpr.class::isInstance)));
        var original = new TestInspector("original", statement -> List.of(
            new InspectionResult("large-literal", Map.of("present", originalValues.collect(statement).get("large") > 0), InspectionResult.Severity.INFO, null, "", "")));
        var normalizedCalls = new AtomicInteger();
        var normalized = new TestInspector("normalized", statement -> {
            if (normalizedCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("Temporary inspection failure");
            }
            return List.of(new InspectionResult("parameters", parameters.collect(statement), InspectionResult.Severity.INFO, null, "", ""));
        }, true);
        var cachedAnalyzer = new QueryAnalyzer(POSTGRES, parsers, List.of(original, normalized))
            .withCache(2, 100, () -> fail("Unexpected eviction"));

        var first = assertInstanceOf(QueryAnalysis.Available.class, cachedAnalyzer.analyze("SELECT 10"));
        var second = assertInstanceOf(QueryAnalysis.Available.class, cachedAnalyzer.analyze("SELECT 90"));
        var third = assertInstanceOf(QueryAnalysis.Available.class, cachedAnalyzer.analyze("SELECT 20"));

        assertEquals(3, parserRequests.get());
        assertEquals(2, normalizedCalls.get());
        assertEquals(first.pattern().id(), second.pattern().id());
        assertEquals(first.pattern().id(), third.pattern().id());
        assertEquals(1, first.inspectorFailures());
        assertEquals(0, second.inspectorFailures());
        assertEquals(0, third.inspectorFailures());
        assertEquals(Map.of("present", false), first.inspections().getFirst().result().evidence());
        assertEquals(Map.of("present", true), second.inspections().getFirst().result().evidence());
        assertEquals(first.inspections().getFirst(), third.inspections().getFirst());
        assertEquals(Map.of("parameters", 1L), second.inspections().getLast().result().evidence());
        assertEquals(second.inspections().getLast(), third.inspections().getLast());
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
    void countsTheRootAndTheRowListInsideAValuesTable() {
        var pattern = pattern(analyzer, "SELECT t.id FROM (VALUES (42), (43)) AS t(id)");
        var collector = new StructureCollector(List.of(
            new CounterCollector("queries", SelectQuery.class::isInstance),
            new CounterCollector("row_lists", RowListExpr.class::isInstance),
            new CounterCollector("parameters", AnonymousParamExpr.class::isInstance)));

        assertEquals(Map.of("queries", 1L, "row_lists", 1L, "parameters", 2L), collector.collect(pattern.statement()));
    }

    @Test
    void findsWildcardProjectionsAndCartesianJoinsAcrossQueryBlocks() {
        var inspectingAnalyzer = new QueryAnalyzer(POSTGRES, PARSERS,
            builtInInspectors(Configuration.defaults()));
        var result = assertInstanceOf(QueryAnalysis.Available.class, inspectingAnalyzer.analyze("""
            WITH recent AS (SELECT * FROM orders)
            SELECT r.*, (SELECT COUNT(*) FROM accounts a CROSS /* JOIN */ JOIN owners o)
            FROM recent r, addresses d
            """));
        assertEquals(List.of("WILDCARD_PROJECTION", "WILDCARD_PROJECTION", "ROW_MULTIPLICATION", "ROW_MULTIPLICATION"),
            result.inspections().stream().map(inspection -> inspection.result().code()).toList());
        var wildcard = result.inspections().get(1).result();
        assertEquals(InspectionResult.Severity.INFO, wildcard.severity());
        assertEquals(new InspectionResult.Location(InspectionResult.Location.Kind.PROJECTION, 1),
            wildcard.location());
        assertEquals(Map.of("qualified", true), wildcard.evidence());
        var rowMultiplication = result.inspections().get(2).result();
        assertEquals(InspectionResult.Severity.WARNING, rowMultiplication.severity());
        assertEquals(Map.of("hasJoinPredicate", false), rowMultiplication.evidence());
        assertEquals(new InspectionResult.Location(InspectionResult.Location.Kind.JOIN, 0),
            rowMultiplication.location());
        assertEquals(new InspectionResult.Location(InspectionResult.Location.Kind.JOIN, 1),
            result.inspections().getLast().result().location());
        assertFalse(rowMultiplication.suggestedInvestigation().isBlank());
    }

    @Test
    void countsExplicitInEntriesAndTreatsThresholdAsExclusive() {
        var config = Configuration.of(Map.of(
            "inspectsql.inspectors.inspectsql.structure.wildcardProjection", "false",
            "inspectsql.inspectors.inspectsql.structure.rowMultiplication", "false",
            "inspectsql.inspectors.inspectsql.structure.inListThreshold", "2"));
        var lowThreshold = new QueryAnalyzer(POSTGRES, PARSERS, builtInInspectors(config));
        var sql = """
            SELECT t.* FROM orders t CROSS JOIN customers c
            WHERE t.id IN (?, ?) OR t.id NOT IN (1, ?, 987654)
            OR t.id IN (SELECT id FROM audit_items)
            OR (t.id, c.id) IN ((1, 2), (3, 4), (5, 6))
            """;
        var result = assertInstanceOf(QueryAnalysis.Available.class, lowThreshold.analyze(sql));
        var uninspected = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(sql));
        assertTrue(uninspected.inspections().isEmpty());
        assertEquals(uninspected.pattern().id(), result.pattern().id());
        assertEquals(2, result.inspections().size());
        var scalar = result.inspections().getFirst().result();
        assertEquals("LARGE_IN_LIST", scalar.code());
        assertEquals(Map.of("entries", 3, "threshold", 2, "negated", true), scalar.evidence());
        assertEquals(new InspectionResult.Location(InspectionResult.Location.Kind.IN_PREDICATE, 1), scalar.location());
        assertFalse(scalar.toString().contains("987654"));
        var rows = result.inspections().getLast().result();
        assertEquals(Map.of("entries", 3, "threshold", 2, "negated", false), rows.evidence());
        assertEquals(new InspectionResult.Location(InspectionResult.Location.Kind.IN_PREDICATE, 3), rows.location());
    }

    @Test
    void mysqlReportsTheSameRowMultiplicationForCrossJoinAndCommaJoin() {
        var mysql = new QueryAnalyzer(MYSQL, PARSERS,
            builtInInspectors(Configuration.defaults()));
        var explicit = assertInstanceOf(QueryAnalysis.Available.class,
            mysql.analyze("SELECT COUNT(*) FROM orders CROSS JOIN customers"));
        var comma = assertInstanceOf(QueryAnalysis.Available.class,
            mysql.analyze("SELECT COUNT(*) FROM orders, customers /* CROSS JOIN */"));
        assertEquals(explicit.pattern().id(), comma.pattern().id());
        assertEquals(List.of("ROW_MULTIPLICATION"), explicit.inspections().stream().map(item -> item.result().code()).toList());
        assertEquals(explicit.inspections(), comma.inspections());
    }

    @Test
    void skipsLateralAndPredicateJoinsWhenInspectingForRowMultiplication() {
        var inspectingAnalyzer = new QueryAnalyzer(POSTGRES, PARSERS, builtInInspectors(Configuration.defaults()));
        var result = assertInstanceOf(QueryAnalysis.Available.class, inspectingAnalyzer.analyze("""
            SELECT a.id FROM orders a
            CROSS JOIN LATERAL (SELECT b.id FROM customers b WHERE b.id = a.id) c
            JOIN addresses d ON d.id = c.id
            """));
        assertTrue(result.inspections().isEmpty());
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
        assertEquals("mysql:v2:8518bc1648b9e9a97055c38005da8106ebafbac2ea9512c262553310f0eae1ea", hinted.id());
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
    void analyzesPostgresHintsAndAppliesDisplayPoliciesWithASharedDialect() {
        var dialect = new PostgresDialect();
        var renderers = new Renderers(Map.of(SqlDialectId.POSTGRESQL, () -> dialect));
        var mark = new QueryRenderer(renderers);
        var remove = new QueryRenderer(renderers, QueryRenderer.HintDisplay.REMOVE);
        var preserve = new QueryRenderer(renderers, QueryRenderer.HintDisplay.PRESERVE);
        var hint = "/*+ Leading((orders customers)) Rows(orders customers +10) */";
        var query = "SELECT orders.id FROM orders JOIN customers ON orders.id = customers.id WHERE orders.id = 123456";
        var hinted = pattern(analyzer, hint + " " + query);
        var unhinted = pattern(analyzer, query);
        var withoutHint = render(unhinted);

        assertTrue(hinted.hasHints());
        assertNotEquals(unhinted.id(), hinted.id());
        assertEquals(hinted.id(), id(query.replace("SELECT ", "SELECT " + hint + " ")));
        assertEquals(hinted.id(), id(hint + " " + query.replace("123456", "987654")));
        assertNotEquals(hinted.id(), id(hint.replace("+10", "+20") + " " + query));
        assertEquals(withoutHint.replace("SELECT ", "SELECT /* hint removed */ /* hint removed */ "), mark.render(hinted).orElseThrow());
        assertEquals(withoutHint, remove.render(hinted).orElseThrow());
        assertEquals(withoutHint.replace("SELECT ", "SELECT " + hint + " "), preserve.render(hinted).orElseThrow());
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
        assertEquals("postgresql:v1:bb03a51127a47516b5b23f25c23f0fd51eb67bd40e6d52c14471a5e10c80ef25", pattern.id());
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
        "SELECT 1; SELECT 'undisclosed_value'"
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

    private static List<QueryInspector> builtInInspectors(Configuration configuration) {
        return QueryInspectors.configured(configuration, () -> fail("Invalid inspector configuration"));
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

    private record TestInspector(String id, Function<Statement, List<InspectionResult>> test, boolean supportsNormalizedStatement) implements QueryInspector {
        private TestInspector(String id, Function<Statement, List<InspectionResult>> test) {
            this(id, test, false);
        }

        @Override
        public List<InspectionResult> inspect(Statement statement) {
            return test.apply(statement);
        }
    }
}
