package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.CounterCollector;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.Renderers;
import io.github.icherg.inspectsql.core.analysis.StructureCollector;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;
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
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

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
        QuerySnapshot postgresSnapshot;
        QuerySnapshot h2Snapshot;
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

            var snapshots = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                var current = driver.snapshots();
                while (current.stream().mapToLong(source -> source.delivery().processed()).sum() < 7) {
                    Thread.sleep(10);
                    current = driver.snapshots();
                }
                return current;
            });
            assertEquals(2, snapshots.size());
            postgresSnapshot = snapshots.stream().filter(source -> "postgresql".equals(source.sourceId())).findFirst().orElseThrow();
            assertEquals(new QuerySnapshot.Delivery(5, 5, 0, 0), postgresSnapshot.delivery());
            assertEquals(1, postgresSnapshot.catalog().size());
            assertEquals(1, postgresSnapshot.statistics().size());
            var pattern = postgresSnapshot.catalog().values().iterator().next();
            var renderer = new QueryRenderer(new Renderers(Map.of(dialect, PostgresDialect::new)));
            var normalizedSql = renderer.render(pattern).orElseThrow();
            assertTrue(normalizedSql.contains("?"), normalizedSql);
            assertTrue(normalizedSql.contains("result"), normalizedSql);
            var structure = new StructureCollector(List.of(new CounterCollector("casts", CastExpr.class::isInstance)));
            assertEquals(Map.of("casts", 1L), structure.collect(pattern.statement()));

            var stats = postgresSnapshot.statistics().get(pattern.id());
            assertEquals(4, stats.executions());
            assertEquals(1, stats.failures());
            assertTrue(stats.totalNanos() > 0);
            assertEquals(1, postgresSnapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).executions());

            h2Snapshot = snapshots.stream().filter(source -> "h2".equals(source.sourceId())).findFirst().orElseThrow();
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
        assertTrue(driver.snapshots().isEmpty());
        var postgresLog = Files.readString(Path.of("inspectsql-postgresql-diagnostics.log"));
        var h2Log = Files.readString(Path.of("inspectsql-h2-diagnostics.log"));
        assertTrue(postgresLog.contains("WARN UNSUPPORTED_SQL runtime=" + postgresSnapshot.runtimeId()
            + " source=postgresql count=1"), postgresLog);
        assertTrue(h2Log.contains("WARN UNSUPPORTED_SQL runtime=" + h2Snapshot.runtimeId()
            + " source=h2 count=1"), h2Log);
    }

    @Test
    void preservesPostgresqlUpdatesGeneratedKeysMultipleResultsAndPartialBatches() throws Exception {
        var analyzer = JdbcDialects.analyzerFor("postgresql", List.of());
        String insert = "INSERT INTO jdbc_observation (id, value) VALUES (?, ?)";
        var properties = new Properties();
        properties.setProperty("user", POSTGRES.getUsername());
        properties.setProperty("password", POSTGRES.getPassword());
        // Use individual Simple Query messages so an earlier entry can commit before a later entry fails.
        properties.setProperty("preferQueryMode", "simple");
        try (var monitor = QueryMonitor.withEvents(new ObservationLog(UUID.randomUUID(), null, Path.of("jdbc-observation-it.log")),
                analyzer, Configuration.defaults().getEventLimits());
             var connection = ObservedConnection.wrap(DriverManager.getConnection(POSTGRES.getJdbcUrl(), properties),
                 monitor);
             var statement = connection.createStatement()) {
            assertEquals(0, statement.executeUpdate("CREATE TEMP TABLE jdbc_observation "
                + "(id integer PRIMARY KEY, value integer NOT NULL)"));
            try (var prepared = connection.prepareStatement(insert, Statement.RETURN_GENERATED_KEYS)) {
                assertSame(connection, prepared.getConnection());
                prepared.setInt(1, 1);
                prepared.setInt(2, 10);
                assertEquals(1, prepared.executeUpdate());
                try (var keys = prepared.getGeneratedKeys()) {
                    assertSame(prepared, keys.getStatement());
                    assertTrue(keys.next());
                    assertEquals(1, keys.getInt("id"));
                    assertFalse(keys.next());
                }
                prepared.setInt(1, 2);
                assertEquals(1L, prepared.executeLargeUpdate());
            }

            assertEquals(0, statement.executeUpdate("UPDATE jdbc_observation SET value = 20 WHERE id = 99"));
            assertEquals(1L, statement.executeLargeUpdate("UPDATE jdbc_observation SET value = 20 WHERE id = 1"));
            var duplicateInsert = "INSERT INTO jdbc_observation (id, value) VALUES (1, 10)";
            var duplicate = assertThrows(PSQLException.class, () -> statement.executeUpdate(duplicateInsert));
            assertEquals("23505", duplicate.getSQLState());

            statement.addBatch("INSERT INTO jdbc_observation (id, value) VALUES (3, 10)");
            statement.addBatch(duplicateInsert);
            var plainBatch = assertThrows(BatchUpdateException.class, statement::executeBatch);
            assertEquals("23505", plainBatch.getSQLState());
            assertArrayEquals(new int[]{1, Statement.EXECUTE_FAILED}, plainBatch.getUpdateCounts());

            try (var prepared = connection.prepareStatement(insert)) {
                prepared.setInt(2, 10);
                prepared.setInt(1, 4);
                prepared.addBatch();
                prepared.setInt(1, 1);
                prepared.addBatch();
                var preparedBatch = assertThrows(BatchUpdateException.class, prepared::executeLargeBatch);
                assertEquals("23505", preparedBatch.getSQLState());
                assertArrayEquals(new long[]{1, Statement.EXECUTE_FAILED}, preparedBatch.getLargeUpdateCounts());
            }

            assertTrue(statement.execute("SELECT 41; UPDATE jdbc_observation SET value = 30 WHERE id = 1; SELECT 42"));
            var first = statement.getResultSet();
            assertSame(statement, first.getStatement());
            assertTrue(first.next());
            assertEquals(41, first.getInt(1));
            assertFalse(statement.getMoreResults());
            assertTrue(first.isClosed());
            assertEquals(1, statement.getUpdateCount());
            assertTrue(statement.getMoreResults());
            try (var last = statement.getResultSet()) {
                assertTrue(last.next());
                assertEquals(42, last.getInt(1));
            }
            assertFalse(statement.getMoreResults());
            assertEquals(-1, statement.getUpdateCount());

            monitor.closeWithin(Duration.ofSeconds(5));
            var snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(9, 9, 0, 0), snapshot.delivery());
            var pattern = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(insert)).pattern();
            var inserts = snapshot.statistics().get(pattern.id());
            assertEquals(4, inserts.executions());
            assertEquals(2, inserts.failures());
            assertEquals(new UpdateCounts(3, 3, 0, 1), inserts.updateCounts());
            var preparedOutcome = inserts.batchOutcome();
            assertNotNull(preparedOutcome);
            assertEquals(1, preparedOutcome.invocations().count());
            assertEquals(2, preparedOutcome.entries());
            assertEquals(1, preparedOutcome.invocations().failures());
            assertEquals(new UpdateCounts(1, 1, 0, 1), preparedOutcome.updateCounts());
            assertEquals(0, preparedOutcome.unreportedEntries());
            var preparedInvocations = preparedOutcome.invocations();
            assertTrue(preparedInvocations.totalNanos() > 0);
            assertEquals(preparedInvocations.totalNanos(), preparedInvocations.minNanos());
            assertEquals(preparedInvocations.totalNanos(), preparedInvocations.maxNanos());
            var plain = snapshot.unavailable().get(QueryAnalysis.Reason.NO_SQL);
            assertEquals(1, plain.executions());
            assertEquals(1, plain.failures());
            assertEquals(new UpdateCounts(1, 1, 0, 1), plain.updateCounts());
            var plainOutcome = plain.batchOutcome();
            assertNotNull(plainOutcome);
            assertEquals(1, plainOutcome.invocations().count());
            assertEquals(2, plainOutcome.entries());
            assertEquals(plain.updateCounts(), plainOutcome.updateCounts());
            assertEquals(0, plainOutcome.unreportedEntries());
            assertTrue(plainOutcome.invocations().totalNanos() > 0);
            assertEquals(plain.invocations(), plainOutcome.invocations());
            var update = assertInstanceOf(QueryAnalysis.Available.class,
                analyzer.analyze("UPDATE jdbc_observation SET value = ? WHERE id = ?")).pattern();
            assertEquals(new UpdateCounts(1, 2, 0, 0), snapshot.statistics().get(update.id()).updateCounts());
            var unavailable = snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL);
            assertTrue(unavailable.executions() >= 1);
            assertEquals(0, unavailable.failures());
            assertEquals(new UpdateCounts(0, 1, 0, 0), unavailable.updateCounts());
        }
    }

    @Test
    void reportsUnknownSuccessForRewrittenPostgresqlBatchesAfterClearAndReuse() throws Exception {
        var analyzer = JdbcDialects.analyzerFor("postgresql", List.of());
        var insert = "INSERT INTO jdbc_batch_rewrite (id) VALUES (?)";
        var properties = new Properties();
        properties.setProperty("user", POSTGRES.getUsername());
        properties.setProperty("password", POSTGRES.getPassword());
        properties.setProperty("reWriteBatchedInserts", "true");
        try (var monitor = QueryMonitor.withEvents(new ObservationLog(UUID.randomUUID(), null, Path.of("jdbc-batch-rewrite-it.log")),
                analyzer, Configuration.defaults().getEventLimits());
             var connection = ObservedConnection.wrap(DriverManager.getConnection(POSTGRES.getJdbcUrl(), properties),
                 monitor);
             var statement = connection.createStatement();
             var prepared = connection.prepareStatement(insert)) {
            statement.executeUpdate("CREATE TEMP TABLE jdbc_batch_rewrite (id integer PRIMARY KEY)");

            prepared.setInt(1, 1);
            prepared.addBatch();
            prepared.clearBatch();
            prepared.setInt(1, 1);
            prepared.addBatch();
            prepared.setInt(1, 2);
            prepared.addBatch();
            assertArrayEquals(new int[]{Statement.SUCCESS_NO_INFO, Statement.SUCCESS_NO_INFO}, prepared.executeBatch());

            prepared.setInt(1, 3);
            prepared.addBatch();
            assertArrayEquals(new long[]{1}, prepared.executeLargeBatch());

            monitor.closeWithin(Duration.ofSeconds(5));
            var pattern = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze(insert)).pattern();
            var stats = monitor.snapshot().statistics().get(pattern.id());
            assertEquals(2, stats.executions());
            var outcome = stats.batchOutcome();
            assertNotNull(outcome);
            assertEquals(2, outcome.invocations().count());
            assertEquals(3, outcome.entries());
            assertEquals(0, outcome.unreportedEntries());
            assertEquals(new UpdateCounts(1, 1, 2, 0), outcome.updateCounts());
            assertEquals(0, stats.invocations().failures());
            assertEquals(stats.invocations(), outcome.invocations());
        }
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
