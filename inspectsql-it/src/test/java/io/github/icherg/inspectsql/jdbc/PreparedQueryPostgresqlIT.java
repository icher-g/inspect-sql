package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.CounterCollector;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.Renderers;
import io.github.icherg.inspectsql.core.analysis.StructureCollector;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.sqm.core.CastExpr;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.render.postgresql.spi.PostgresDialect;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class PreparedQueryPostgresqlIT {
    private static final String SQL = "SELECT CAST(? AS INTEGER) AS result";
    private static final String DIAGNOSTIC_PROPERTY = "inspectsql.diagnostics.file";

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    @Test
    void discoversTheDriverAndKeepsPostgresqlAndH2MonitorsAndLogsSeparate() throws Exception {
        var dialect = SqlDialectId.POSTGRESQL;
        var nativeUrl = POSTGRES.getJdbcUrl();
        var observedUrl = "jdbc:inspectsql:" + nativeUrl.substring("jdbc:".length());
        var properties = new Properties();
        properties.setProperty("user", POSTGRES.getUsername());
        properties.setProperty("password", POSTGRES.getPassword());
        var driver = assertInstanceOf(InspectSqlDriver.class, DriverManager.getDriver(observedUrl));
        var previousLog = System.clearProperty(DIAGNOSTIC_PROPERTY);
        QueryMonitor postgresMonitor;
        QueryMonitor h2Monitor;
        try {
            assertFalse(driver.acceptsURL(nativeUrl));

            try (var connection = DriverManager.getConnection(nativeUrl, properties);
                 var statement = connection.prepareStatement(SQL)) {
                assertEquals(5, execute(statement, 5));
            }
            try (var connection = DriverManager.getConnection(observedUrl, properties);
                 var statement = connection.prepareStatement(SQL)) {
                assertEquals(7, execute(statement, 7));
                assertEquals(9, execute(statement, 9));
                statement.setString(1, "not an integer");
                var failure = assertThrows(PSQLException.class, statement::executeQuery);
                assertEquals("22P02", failure.getSQLState());
            }
            try (var connection = DriverManager.getConnection(observedUrl, properties);
                 var statement = connection.prepareStatement(SQL)) {
                assertEquals(11, execute(statement, 11));
                explain(connection);
            }
            try (var connection = DriverManager.getConnection("jdbc:inspectsql:h2:mem:inspectsql_it", "sa", "");
                 var statement = connection.prepareStatement(SQL)) {
                assertEquals(13, execute(statement, 13));
                explain(connection);
            }

            postgresMonitor = driver.currentMonitor("postgresql");
            h2Monitor = driver.currentMonitor("h2");
            assertNotNull(postgresMonitor);
            assertNotNull(h2Monitor);
            assertNotSame(postgresMonitor, h2Monitor);
            assertTrue(postgresMonitor.awaitProcessed(Duration.ofSeconds(5)));
            assertTrue(h2Monitor.awaitProcessed(Duration.ofSeconds(5)));
            var snapshot = postgresMonitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(5, 5, 0, 0), snapshot.delivery());
            assertEquals(1, snapshot.catalog().size());
            assertEquals(1, snapshot.statistics().size());
            var pattern = snapshot.catalog().values().iterator().next();
            var renderer = new QueryRenderer(new Renderers(Map.of(dialect, PostgresDialect::new)));
            var normalizedSql = renderer.render(pattern).orElseThrow();
            assertTrue(normalizedSql.contains("?"), normalizedSql);
            assertTrue(normalizedSql.contains("result"), normalizedSql);
            var structure = new StructureCollector(List.of(new CounterCollector("casts", CastExpr.class::isInstance)));
            assertEquals(Map.of("casts", 1L), structure.collect(pattern.statement()));

            var stats = snapshot.statistics().get(pattern.id());
            assertEquals(4, stats.executions());
            assertEquals(1, stats.failures());
            assertTrue(stats.totalNanos() > 0);
            assertEquals(1, snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).executions());

            var h2Snapshot = h2Monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(2, 2, 0, 0), h2Snapshot.delivery());
            assertEquals(1, h2Snapshot.catalog().size());
            assertEquals(SqlDialectId.ANSI, h2Snapshot.catalog().values().iterator().next().dialect());
            assertEquals(1, h2Snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).executions());
        } finally {
            try {
                DriverManager.deregisterDriver(driver);
            } finally {
                if (previousLog != null) {
                    System.setProperty(DIAGNOSTIC_PROPERTY, previousLog);
                }
            }
        }
        assertFalse(postgresMonitor.canObserve());
        assertFalse(h2Monitor.canObserve());
        var postgresLog = Files.readString(Path.of("inspectsql-postgresql-diagnostics.log"));
        var h2Log = Files.readString(Path.of("inspectsql-h2-diagnostics.log"));
        assertTrue(postgresLog.contains("WARN UNSUPPORTED_SQL runtime=" + postgresMonitor.snapshot().runtimeId()
            + " source=postgresql count=1"), postgresLog);
        assertTrue(h2Log.contains("WARN UNSUPPORTED_SQL runtime=" + h2Monitor.snapshot().runtimeId()
            + " source=h2 count=1"), h2Log);
    }

    private static void explain(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("EXPLAIN SELECT 42"); var rows = statement.executeQuery()) {
            assertTrue(rows.next());
        }
    }

    private static int execute(PreparedStatement statement, int parameter) throws SQLException {
        statement.setInt(1, parameter);
        try (var result = statement.executeQuery()) {
            assertTrue(result.next());
            int value = result.getInt(1);
            assertFalse(result.next());
            return value;
        }
    }

}
