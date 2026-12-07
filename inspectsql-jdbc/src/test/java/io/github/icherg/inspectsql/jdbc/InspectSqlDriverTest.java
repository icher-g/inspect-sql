package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.StructuralQueryInspector;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.sqm.core.dialect.SqlDialectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class InspectSqlDriverTest {
    @Test
    void delegatesToH2WhenAnInspectorIdIsUnknown(@TempDir Path directory) throws Exception {
        var url = "jdbc:inspectsql:h2:mem:inspectsql_ansi";
        var driver = assertInstanceOf(InspectSqlDriver.class, DriverManager.getDriver(url));
        assertFalse(driver.acceptsURL("jdbc:h2:mem:inspectsql_ansi"));
        assertFalse(driver.acceptsURL("jdbc:inspectsql:"));
        assertFalse(driver.acceptsURL("jdbc:inspectsql:inspectsql:h2:mem:inspectsql_ansi"));

        var diagnostics = directory.resolve("diagnostics.log");
        var priorLog = System.setProperty("inspectsql.diagnostics.file", diagnostics.toString());
        var priorInspectors = System.setProperty("inspectsql.inspectors", "unknown-inspector");
        try {
            try (var connection = DriverManager.getConnection(url, "sa", "")) {
                assertEquals(42, queryResult(connection, "SELECT CAST(? AS INTEGER) + CAST(? AS INTEGER)", 40, 2));
                assertEquals(51, queryResult(connection, "SELECT CAST(50 AS INTEGER) + CAST(? AS INTEGER)", 1));
                assertEquals(53, queryResult(connection, "SELECT CAST(51 AS INTEGER) + CAST(2 AS INTEGER)"));
            }

            var monitor = driver.currentMonitor("h2");
            assertNotNull(monitor);
            assertTrue(monitor.awaitProcessed(Duration.ofSeconds(5)));
            var snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(3, 3, 0, 0), snapshot.delivery());
            assertEquals(1, snapshot.catalog().size());
            var pattern = snapshot.catalog().values().iterator().next();
            assertEquals(SqlDialectId.ANSI, pattern.dialect());
            var statistics = snapshot.statistics().get(pattern.id());
            assertEquals(3, statistics.executions());
            assertTrue(statistics.inspections().isEmpty());
        } finally {
            try {
                DriverManager.deregisterDriver(driver);
            } finally {
                restoreProperty("inspectsql.inspectors", priorInspectors);
                restoreProperty("inspectsql.diagnostics.file", priorLog);
            }
        }
        var contents = Files.readString(diagnostics);
        assertTrue(contents.contains("WARN INVALID_INSPECTOR_CONFIGURATION"), contents);
        assertFalse(contents.contains("unknown-inspector"), contents);
    }

    @ParameterizedTest
    @CsvSource({"postgresql,postgresql", "postgres,postgresql", "mysql,mysql", "oracle,oracle",
        "sqlserver,sqlserver", "mssql,sqlserver", "sqlite,ansi"})
    void selectsTheDialectFromTheSubprotocol(String subprotocol, String expectedDialect) {
        var analyzer = JdbcDialects.analyzerFor(subprotocol, List.of());
        var available = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze("SELECT 1"));
        assertEquals(SqlDialectId.of(expectedDialect), available.pattern().dialect());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"inspectsql.structure,inspectsql.structure"})
    void jdbcSnapshotUsesConfiguredBuiltInRules(String selection, @TempDir Path directory) throws Exception {
        var driver = new InspectSqlDriver();
        var diagnostics = directory.resolve("rules.log");
        var priorLog = System.setProperty("inspectsql.diagnostics.file", diagnostics.toString());
        var priorWildcard = System.setProperty("inspectsql.inspectors.inspectsql.structure.wildcardProjection", "false");
        var priorRowMultiplication = System.setProperty(
            "inspectsql.inspectors.inspectsql.structure.rowMultiplication", "invalid_private_value");
        var priorThreshold = System.setProperty("inspectsql.inspectors.inspectsql.structure.inListThreshold", "1");
        var priorSelection = System.getProperty("inspectsql.inspectors");
        boolean enabled = !"".equals(selection);
        try {
            restoreProperty("inspectsql.inspectors", selection);
            try (var connection = driver.connect("jdbc:inspectsql:h2:mem:inspectsql_rules", null);
                 var statement = connection.createStatement()) {
                statement.executeUpdate("CREATE TABLE orders (id INT)");
                try (var rows = statement.executeQuery("""
                    SELECT a.* FROM orders a CROSS JOIN orders b WHERE a.id IN (1, 2)
                    """)) {
                    assertFalse(rows.next());
                }
            }
            assertTrue(driver.awaitProcessed("H2", Duration.ofSeconds(5)));
            var snapshot = driver.snapshot("H2").orElseThrow();
            assertEquals("h2", snapshot.sourceId().orElseThrow());
            var findings = snapshot.statistics().values().iterator().next().inspections();
            if (enabled) {
                assertEquals(List.of("ROW_MULTIPLICATION", "LARGE_IN_LIST"),
                    findings.stream().map(finding -> finding.inspection().result().code()).toList());
                assertEquals(Map.of("entries", 2, "threshold", 1, "negated", false),
                    findings.getLast().inspection().result().evidence());
            } else {
                assertTrue(findings.isEmpty());
            }
        } finally {
            var monitor = driver.currentMonitor("h2");
            if (monitor != null) {
                monitor.close();
            }
            restoreProperty("inspectsql.inspectors", priorSelection);
            restoreProperty("inspectsql.inspectors.inspectsql.structure.inListThreshold", priorThreshold);
            restoreProperty("inspectsql.inspectors.inspectsql.structure.rowMultiplication", priorRowMultiplication);
            restoreProperty("inspectsql.inspectors.inspectsql.structure.wildcardProjection", priorWildcard);
            restoreProperty("inspectsql.diagnostics.file", priorLog);
        }
        var contents = Files.readString(diagnostics);
        assertEquals(enabled, contents.contains("WARN INVALID_INSPECTOR_CONFIGURATION"), contents);
        assertFalse(contents.contains("invalid_private_value"), contents);
    }

    @Test
    void sqlServerCrossApplyDoesNotTriggerTheRowMultiplicationRule() {
        var analyzer = JdbcDialects.analyzerFor("sqlserver", List.of(new StructuralQueryInspector()));
        var apply = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(
            "SELECT a.id FROM orders a CROSS APPLY (SELECT b.id FROM customers b) x"));
        assertTrue(apply.inspections().isEmpty());
        var join = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(
            "SELECT a.id FROM orders a CROSS JOIN customers b"));
        assertEquals(List.of("ROW_MULTIPLICATION"), join.inspections().stream().map(item -> item.result().code()).toList());
    }

    private static int queryResult(Connection connection, String sql, int... parameters) throws SQLException {
        try (var query = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                query.setInt(index + 1, parameters[index]);
            }
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

}
