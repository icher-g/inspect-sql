package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.CounterCollector;
import io.github.icherg.inspectsql.core.analysis.InspectionResult;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryInspector;
import io.github.icherg.inspectsql.core.analysis.StructureCollector;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.sqm.core.LiteralExpr;
import io.sqm.core.Statement;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class InspectSqlDriverTest {
    @Test
    void delegatesToH2AndRunsOnlyConfiguredInspectors(@TempDir Path directory) throws Exception {
        var url = "jdbc:inspectsql:h2:mem:inspectsql_ansi";
        var driver = assertInstanceOf(InspectSqlDriver.class, DriverManager.getDriver(url));
        assertFalse(driver.acceptsURL("jdbc:h2:mem:inspectsql_ansi"));
        assertFalse(driver.acceptsURL("jdbc:inspectsql:"));
        assertFalse(driver.acceptsURL("jdbc:inspectsql:inspectsql:h2:mem:inspectsql_ansi"));

        var diagnostics = directory.resolve("diagnostics.log");
        var priorLog = System.setProperty("inspectsql.diagnostics.file", diagnostics.toString());
        var priorInspectors = System.setProperty("inspectsql.inspectors", "fixture.missing,fixture.broken,fixture.literal");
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
            var oneLiteral = new InspectionResult("inline-literals", Map.of("count", 1L));
            var twoLiterals = new InspectionResult("inline-literals", Map.of("count", 2L));
            assertEquals(List.of(
                new QuerySnapshot.CountedInspection(new QueryAnalysis.Inspection("fixture.literal", oneLiteral), 1),
                new QuerySnapshot.CountedInspection(new QueryAnalysis.Inspection("fixture.literal", twoLiterals), 1)),
                statistics.inspections());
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
        assertTrue(contents.contains("ERROR INSPECTOR_FAILED"), contents);
        assertFalse(contents.contains("private exception text"), contents);
    }

    @ParameterizedTest
    @CsvSource({"postgresql,postgresql", "postgres,postgresql", "mysql,mysql", "oracle,oracle",
        "sqlserver,sqlserver", "mssql,sqlserver", "sqlite,ansi"})
    void selectsTheDialectFromTheSubprotocol(String subprotocol, String expectedDialect) {
        var analyzer = JdbcDialects.analyzerFor(subprotocol, List.of());
        var available = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze("SELECT 1"));
        assertEquals(SqlDialectId.of(expectedDialect), available.pattern().dialect());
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

    public static final class LiteralInspector implements QueryInspector {
        private final StructureCollector collector = new StructureCollector(List.of(
            new CounterCollector("literals", LiteralExpr.class::isInstance)));

        @Override
        public String id() {
            return "fixture.literal";
        }

        @Override
        public List<InspectionResult> inspect(Statement statement) {
            long count = collector.collect(statement).get("literals");
            return count == 0 ? List.of() : List.of(new InspectionResult("inline-literals", Map.of("count", count)));
        }
    }

    public static final class UnselectedInspector implements QueryInspector {
        @Override
        public String id() {
            return "fixture.unselected";
        }

        @Override
        public List<InspectionResult> inspect(Statement statement) {
            throw new AssertionError("A disabled inspector must never run");
        }
    }

    public static final class BrokenInspector implements QueryInspector {
        @Override
        public String id() {
            return "fixture.broken";
        }

        @Override
        public List<InspectionResult> inspect(Statement statement) {
            throw new IllegalStateException("private exception text");
        }
    }
}
