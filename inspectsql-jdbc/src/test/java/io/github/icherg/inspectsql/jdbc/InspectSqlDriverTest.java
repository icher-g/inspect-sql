package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryInspectors;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.sqm.core.dialect.SqlDialectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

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
            var repeated = "SELECT CAST(? AS INTEGER) + CAST(? AS INTEGER)";
            var literal = "SELECT CAST(51 AS INTEGER) + CAST(2 AS INTEGER)";
            try (var connection = DriverManager.getConnection(url, "sa", "")) {
                assertEquals(42, queryResult(connection, repeated, 40, 2));
                assertEquals(43, queryResult(connection, repeated, 41, 2));
                assertEquals(51, queryResult(connection, "SELECT CAST(50 AS INTEGER) + CAST(? AS INTEGER)", 1));
                assertEquals(53, queryResult(connection, literal));
                try (var statement = connection.createStatement(); var rows = statement.executeQuery(literal)) {
                    assertTrue(rows.next());
                    assertEquals(53, rows.getInt(1));
                }
            }

            var snapshot = awaitSnapshots(driver, 5).getFirst();
            assertEquals(new QuerySnapshot.Delivery(5, 5, 0, 0), snapshot.delivery());
            assertEquals(1, snapshot.preparedCache().hits());
            assertEquals(3, snapshot.preparedCache().misses());
            assertEquals(3, snapshot.preparedCache().retainedEntries());
            assertEquals(1, snapshot.catalog().size());
            var pattern = snapshot.catalog().values().iterator().next();
            assertEquals(SqlDialectId.ANSI, pattern.dialect());
            var statistics = snapshot.statistics().get(pattern.id());
            assertEquals(5, statistics.executions());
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
        assertTrue(contents.contains("message=\"inspectsql.inspectors contains an unknown inspector ID\""), contents);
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

    @Test
    void rendersPostgresOrdinalsAlongsideJdbcParametersAndRedactsHints() {
        var analyzer = JdbcDialects.analyzerFor("postgresql", List.of());
        var available = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze("""
            SELECT /*+ SeqScan(orders) */ id FROM orders
            WHERE id = $1 OR related_id = $1 OR parent_id = $2 OR tenant_id=? OR status = 'private'
            """));
        var sql = JdbcDialects.RENDERER.render(available.pattern()).orElseThrow().replaceAll("\\s+", " ");

        assertEquals("SELECT /* hint removed */ id FROM orders WHERE id = $1 OR related_id = $1 OR parent_id = $2 OR tenant_id = ? OR status = ?", sql);
    }

    @Test
    void sqlServerCrossApplyDoesNotTriggerTheRowMultiplicationRule() {
        var analyzer = JdbcDialects.analyzerFor("sqlserver",
            QueryInspectors.configured(Configuration.defaults(), () -> fail("Invalid inspector configuration")));
        var apply = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(
            "SELECT a.id FROM orders a CROSS APPLY (SELECT b.id FROM customers b) x"));
        assertTrue(apply.inspections().isEmpty());
        var join = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(
            "SELECT a.id FROM orders a CROSS JOIN customers b"));
        assertEquals(List.of("ROW_MULTIPLICATION"), join.inspections().stream().map(item -> item.result().code()).toList());
    }

    static List<QuerySnapshot> awaitSnapshots(InspectSqlDriver driver, long processed) throws InterruptedException {
        long start = System.nanoTime();
        do {
            var snapshots = driver.snapshots();
            if (snapshots.stream().mapToLong(snapshot -> snapshot.delivery().processed()).sum() >= processed) {
                return snapshots;
            }
            Thread.sleep(10);
        } while (System.nanoTime() - start < Duration.ofSeconds(5).toNanos());
        throw new AssertionError("JDBC observations did not reach the snapshot");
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
