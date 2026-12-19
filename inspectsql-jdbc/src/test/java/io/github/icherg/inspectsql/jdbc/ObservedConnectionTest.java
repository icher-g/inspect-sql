package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.observation.ObservationLimits;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.Delivery;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Wrapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.sql.Statement.*;

import static org.junit.jupiter.api.Assertions.*;

class ObservedConnectionTest {
    @TempDir
    Path logDirectory;

    @Test
    void returnsDriverResultAndRethrowsTheSameDriverException() throws Exception {
        var error = new SQLException("original", "22000");
        var driverError = new AbstractMethodError("missing driver method");
        var failure = new AtomicReference<Throwable>();
        var closed = new AtomicBoolean();
        var result = stub(ResultSet.class, (proxy, method, args) -> method.getName().equals("unwrap") ? proxy : null);
        var prepared = stub(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "executeQuery" -> {
                if (failure.get() != null) {
                    throw failure.get();
                }
                yield result;
            }
            case "close" -> null;
            default -> throw new AssertionError(method);
        });
        var connection = stub(Connection.class, (proxy, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> prepared;
            case "close" -> {
                closed.set(true);
                yield null;
            }
            default -> throw new AssertionError(method);
        });
        var reason = QueryAnalysis.Reason.UNSUPPORTED_SQL;

        try (var monitor = monitor(sql -> new QueryAnalysis.Unavailable(reason))) {
            try (var observed = ObservedConnection.wrap(connection, monitor);
                 var statement = observed.prepareStatement("SELECT 1")) {
                assertSame(result, statement.executeQuery().unwrap(VendorAccess.class));
                failure.set(error);
                assertSame(error, assertThrows(SQLException.class, statement::executeQuery));
                failure.set(driverError);
                assertSame(driverError, assertThrows(AbstractMethodError.class, statement::executeQuery));
            }
            assertTrue(closed.get());
            monitor.closeWithin(Duration.ofSeconds(5));
            var stats = monitor.snapshot().unavailable().get(reason);
            assertEquals(3, stats.executions());
            assertEquals(2, stats.failures());
        }
    }

    @Test
    void oversizedSqlStillExecutesThroughBothStatementPaths() throws Exception {
        var oversized = "SELECT 42 /* " + "private_marker".repeat(10_000) + " */";
        var analysisCalls = new AtomicInteger();
        try (var monitor = monitor(sql -> {
            analysisCalls.incrementAndGet();
            return new QueryAnalysis.Unavailable(QueryAnalysis.Reason.UNSUPPORTED_SQL);
        });
             var observed = ObservedConnection.wrap(DriverManager.getConnection("jdbc:h2:mem:oversized"), monitor);
             var direct = observed.createStatement();
             var prepared = observed.prepareStatement(oversized)) {
            assertScalar(direct.executeQuery(oversized), 42);
            assertScalar(prepared.executeQuery(), 42);
            assertScalar(direct.executeQuery("SELECT 43"), 43);
            monitor.close();

            assertEquals(1, analysisCalls.get());
            var snapshot = monitor.snapshot();
            assertEquals(new Delivery(3, 3, 0, 0), snapshot.delivery());
            assertEquals(2, snapshot.unavailable().get(QueryAnalysis.Reason.SQL_TOO_LARGE).executions());
            assertEquals(0, snapshot.unavailable().get(QueryAnalysis.Reason.SQL_TOO_LARGE).failures());
            assertTrue(snapshot.catalog().isEmpty());
        }
    }

    @Test
    void analyzerFailureAndMonitorShutdownLeaveDataSourceOwnedByApplication() throws Exception {
        var pool = JdbcConnectionPool.create("jdbc:h2:mem:pool_ownership", "sa", "");
        try {
            try (var monitor = monitor(sql -> {
                if ("SELECT 41".equals(sql)) {
                    throw new NoClassDefFoundError("analysis dependency");
                }
                return new QueryAnalysis.Unavailable(QueryAnalysis.Reason.UNSUPPORTED_SQL);
            });
                 var connection = ObservedConnection.wrap(pool.getConnection(), monitor);
                 var statement = connection.createStatement()) {
                assertScalar(statement.executeQuery("SELECT 41"), 41);
                assertScalar(statement.executeQuery("SELECT 42"), 42);
                monitor.close();
                monitor.close();

                var snapshot = monitor.snapshot();
                assertEquals(new Delivery(2, 2, 0, 0), snapshot.delivery());
                assertEquals(1, snapshot.unavailable().get(QueryAnalysis.Reason.ANALYSIS_FAILED).successes());
                assertEquals(1, snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).successes());
                assertFalse(connection.isClosed());
                assertScalar(statement.executeQuery("SELECT 43"), 43);
                try (var freshConnection = pool.getConnection(); var freshStatement = freshConnection.createStatement()) {
                    assertScalar(freshStatement.executeQuery("SELECT 44"), 44);
                }
            }
        } finally {
            pool.dispose();
        }
    }

    private static void assertScalar(ResultSet rows, int expected) throws SQLException {
        try (rows) {
            assertTrue(rows.next());
            assertEquals(expected, rows.getInt(1));
        }
    }

    @Test
    void delegatesEveryExecutionOverloadOnceAndUsesOnlyReturnedCounts() throws Exception {
        var seen = new ArrayList<String>();
        var preparedSql = "prepared template";
        var statementSql = "statement SQL";
        var columns = new int[]{2};
        var names = new String[]{"id"};
        var error = new SQLFeatureNotSupportedException("statement SQL on prepared statement", "0A000", 17);
        var statement = stub(Statement.class, (proxy, method, args) -> {
            assertEquals(statementSql, args[0]);
            if (args.length == 2) {
                switch (args[1]) {
                    case Integer flag -> assertEquals(RETURN_GENERATED_KEYS, flag);
                    case int[] indexes -> assertSame(columns, indexes);
                    case String[] labels -> assertSame(names, labels);
                    default -> fail("Unexpected argument");
                }
            }
            seen.add(method.getName() + args.length);
            return switch (method.getName()) {
                case "executeQuery" -> null;
                case "executeUpdate" -> 0;
                case "executeLargeUpdate" -> 3_000_000_000L;
                case "execute" -> true;
                default -> throw new AssertionError(method);
            };
        });
        var prepared = stub(PreparedStatement.class, (proxy, method, args) -> {
            seen.add(method.getName() + method.getParameterCount());
            if (args != null) {
                assertEquals(statementSql, args[0]);
                throw error;
            }
            return switch (method.getName()) {
                case "executeQuery" -> null;
                case "executeUpdate" -> 2;
                case "executeLargeUpdate" -> 3L;
                case "execute" -> false;
                default -> throw new AssertionError(method);
            };
        });
        var analysisInputs = new ArrayList<String>();
        var reason = QueryAnalysis.Reason.UNSUPPORTED_SQL;
        try (var monitor = monitor(sql -> {
            analysisInputs.add(sql);
            return new QueryAnalysis.Unavailable(reason);
        })) {
            var connection = ObservedConnection.wrap(connectionFor(statement, prepared), monitor);
            var plain = connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                ResultSet.HOLD_CURSORS_OVER_COMMIT);
            var query = connection.prepareStatement(preparedSql, RETURN_GENERATED_KEYS);
            assertNull(plain.executeQuery(statementSql));
            assertTrue(plain.execute(statementSql));
            assertTrue(plain.execute(statementSql, RETURN_GENERATED_KEYS));
            assertTrue(plain.execute(statementSql, columns));
            assertTrue(plain.execute(statementSql, names));
            assertEquals(0, plain.executeUpdate(statementSql));
            assertEquals(0, plain.executeUpdate(statementSql, RETURN_GENERATED_KEYS));
            assertEquals(0, plain.executeUpdate(statementSql, columns));
            assertEquals(0, plain.executeUpdate(statementSql, names));
            assertEquals(3_000_000_000L, plain.executeLargeUpdate(statementSql));
            assertEquals(3_000_000_000L, plain.executeLargeUpdate(statementSql, RETURN_GENERATED_KEYS));
            assertEquals(3_000_000_000L, plain.executeLargeUpdate(statementSql, columns));
            assertEquals(3_000_000_000L, plain.executeLargeUpdate(statementSql, names));
            assertNull(query.executeQuery());
            assertFalse(query.execute());
            assertEquals(2, query.executeUpdate());
            assertEquals(3L, query.executeLargeUpdate());
            assertSame(error, assertThrows(SQLException.class, () -> query.execute(statementSql)));

            monitor.closeWithin(Duration.ofSeconds(5));
            assertEquals(new Delivery(18, 18, 0, 0), monitor.snapshot().delivery());
            var stats = monitor.snapshot().unavailable().get(reason);
            assertEquals(18, stats.executions());
            assertEquals(1, stats.failures());
            assertEquals(new UpdateCounts(12_000_000_005L, 10, 0, 0), stats.updateCounts());
            assertEquals(List.of("executeQuery1", "execute1", "execute2", "execute2", "execute2",
                "executeUpdate1", "executeUpdate2", "executeUpdate2", "executeUpdate2",
                "executeLargeUpdate1", "executeLargeUpdate2", "executeLargeUpdate2", "executeLargeUpdate2",
                "executeQuery0", "execute0", "executeUpdate0", "executeLargeUpdate0", "execute1"), seen);
            assertEquals(14, analysisInputs.stream().filter(statementSql::equals).count());
            assertEquals(4, analysisInputs.stream().filter(preparedSql::equals).count());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void countsBatchInvocationsAndPreservesArraysAndPartialFailures(boolean prepared) throws Exception {
        var intCounts = new int[]{0, 2, SUCCESS_NO_INFO};
        var longCounts = new long[]{3_000_000_000L, EXECUTE_FAILED};
        var ordinaryFailure = new BatchUpdateException("partial batch", "23505", 22, new int[]{5});
        var largeFailure = new BatchUpdateException("partial batch", "23505", 23,
            new long[]{4_000_000_000L, SUCCESS_NO_INFO, EXECUTE_FAILED}, null);
        var entries = new AtomicInteger();
        var batches = new AtomicInteger();
        var driver = stub(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "addBatch" -> {
                if (!prepared) {
                    assertEquals("UPDATE example SET value = 1", args[0]);
                }
                entries.incrementAndGet();
                yield null;
            }
            case "clearBatch" -> {
                entries.set(0);
                yield null;
            }
            case "executeBatch" -> {
                int size = entries.getAndSet(0);
                yield switch (batches.getAndIncrement()) {
                    case 0 -> {
                        assertEquals(3, size);
                        yield intCounts;
                    }
                    case 2 -> {
                        assertEquals(2, size);
                        throw ordinaryFailure;
                    }
                    case 4 -> {
                        assertEquals(0, size);
                        yield new int[0];
                    }
                    default -> throw new AssertionError("Unexpected executeBatch call");
                };
            }
            case "executeLargeBatch" -> {
                int size = entries.getAndSet(0);
                switch (batches.getAndIncrement()) {
                    case 1 -> assertEquals(2, size);
                    case 3 -> {
                        assertEquals(4, size);
                        throw largeFailure;
                    }
                    default -> throw new AssertionError("Unexpected executeLargeBatch call");
                }
                yield longCounts;
            }
            default -> throw new AssertionError(method);
        });
        var reason = prepared ? QueryAnalysis.Reason.UNSUPPORTED_SQL : QueryAnalysis.Reason.NO_SQL;
        try (var monitor = monitor(sql -> {
            assertEquals(prepared ? "UPDATE example SET value = ?" : null, sql);
            return new QueryAnalysis.Unavailable(reason);
        })) {
            var connection = ObservedConnection.wrap(connectionFor(driver, driver), monitor);
            var batch = prepared ? connection.prepareStatement("UPDATE example SET value = ?") : connection.createStatement();
            addEntries(batch, prepared, 2);
            batch.clearBatch();
            addEntries(batch, prepared, 3);
            assertSame(intCounts, batch.executeBatch());
            addEntries(batch, prepared, 2);
            assertSame(longCounts, batch.executeLargeBatch());
            addEntries(batch, prepared, 2);
            assertSame(ordinaryFailure, assertThrows(BatchUpdateException.class, batch::executeBatch));
            addEntries(batch, prepared, 4);
            assertSame(largeFailure, assertThrows(BatchUpdateException.class, batch::executeLargeBatch));
            assertArrayEquals(new int[0], batch.executeBatch());
            intCounts[1] = 100;
            longCounts[0] = 200;

            monitor.closeWithin(Duration.ofSeconds(5));
            assertEquals(new Delivery(5, 5, 0, 0), monitor.snapshot().delivery());
            var stats = monitor.snapshot().unavailable().get(reason);
            assertEquals(2, stats.failures());
            var expectedCounts = new UpdateCounts(7_000_000_007L, 5, 2, 2);
            assertEquals(expectedCounts, stats.updateCounts());
            var batchOutcome = stats.batchOutcome();
            assertNotNull(batchOutcome);
            assertEquals(5, batchOutcome.invocations().count());
            assertEquals(11, batchOutcome.entries());
            assertEquals(expectedCounts, batchOutcome.updateCounts());
            assertEquals(2, batchOutcome.unreportedEntries());
            assertEquals(stats.invocations(), batchOutcome.invocations());
        }
    }

    @Test
    void keepsWrapperOwnershipAndDelegatesVendorAccessAndResultNavigation() throws Exception {
        var unsupported = new SQLException("Unsupported wrapper", "0A000");
        var closedConnection = new AtomicBoolean();
        var closedStatement = new AtomicBoolean();
        var closedRows = new AtomicBoolean();
        var resultNumber = new AtomicInteger();
        var executionCalls = new AtomicInteger();
        var owner = new Statement[1];
        var nativeConnection = new Connection[1];
        var first = rows(owner, closedRows, unsupported);
        var second = rows(owner, new AtomicBoolean(), unsupported);
        var keys = rows(owner, new AtomicBoolean(), unsupported);
        owner[0] = stub(Statement.class, (proxy, method, args) -> switch (method.getName()) {
            case "executeQuery" -> {
                if (closedStatement.get()) {
                    throw unsupported;
                }
                executionCalls.incrementAndGet();
                yield first;
            }
            case "execute" -> {
                executionCalls.incrementAndGet();
                resultNumber.set(0);
                yield true;
            }
            case "getResultSet" -> switch (resultNumber.get()) {
                case 0, 3 -> first;
                case 2 -> second;
                default -> null;
            };
            case "getMoreResults" -> {
                if (args != null) {
                    assertEquals(KEEP_CURRENT_RESULT, args[0]);
                }
                int next = resultNumber.incrementAndGet();
                yield next == 2 || next == 3;
            }
            case "getUpdateCount" -> resultNumber.get() == 1 ? 4 : -1;
            case "getLargeUpdateCount" -> resultNumber.get() == 1 ? 4L : -1L;
            case "getGeneratedKeys" -> keys;
            case "getConnection" -> nativeConnection[0];
            case "close" -> {
                closedStatement.set(true);
                yield null;
            }
            case "isClosed" -> closedStatement.get();
            default -> vendorMethod(proxy, method.getName(), args, unsupported);
        });
        var callable = stub(CallableStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "execute" -> false;
            case "getConnection" -> nativeConnection[0];
            default -> throw new AssertionError(method);
        });
        nativeConnection[0] = stub(Connection.class, (proxy, method, args) -> switch (method.getName()) {
            case "createStatement" -> owner[0];
            case "prepareCall" -> callable;
            case "close" -> {
                closedConnection.set(true);
                yield null;
            }
            case "isClosed" -> closedConnection.get();
            default -> vendorMethod(proxy, method.getName(), args, unsupported);
        });

        var reason = QueryAnalysis.Reason.UNSUPPORTED_SQL;
        try (var monitor = monitor(sql -> new QueryAnalysis.Unavailable(reason))) {
            var connection = ObservedConnection.wrap(nativeConnection[0], monitor);
            var statement = connection.createStatement();
            assertSame(connection, statement.getConnection());
            assertWrapper(connection, Connection.class, nativeConnection[0], unsupported);
            assertWrapper(statement, Statement.class, owner[0], unsupported);
            assertTrue(statement.execute("multiple results", RETURN_GENERATED_KEYS));
            var rows = statement.getResultSet();
            assertSame(rows, statement.getResultSet());
            assertSame(rows, statement.executeQuery("another query"));
            assertSame(statement, rows.getStatement());
            assertWrapper(rows, ResultSet.class, first, unsupported);
            var generatedKeys = statement.getGeneratedKeys();
            assertSame(generatedKeys, statement.getGeneratedKeys());
            assertSame(statement, generatedKeys.getStatement());
            assertSame(keys, generatedKeys.unwrap(VendorAccess.class));
            assertFalse(statement.getMoreResults(KEEP_CURRENT_RESULT));
            assertNull(statement.getResultSet());
            assertEquals(4, statement.getUpdateCount());
            assertEquals(4L, statement.getLargeUpdateCount());
            assertTrue(statement.getMoreResults());
            var nextRows = statement.getResultSet();
            assertEquals(first, second);
            assertNotSame(rows, nextRows);
            assertSame(second, nextRows.unwrap(VendorAccess.class));
            assertSame(nextRows, statement.getResultSet());
            assertTrue(statement.getMoreResults(KEEP_CURRENT_RESULT));
            assertSame(rows, statement.getResultSet());
            assertSame(generatedKeys, statement.getGeneratedKeys());
            assertFalse(closedRows.get());
            rows.close();
            assertTrue(rows.isClosed());

            assertSame(first, ((Statement) statement.unwrap(VendorAccess.class)).executeQuery("bypass"));
            assertSame(callable, connection.prepareCall("CALL work()"));
            assertFalse(callable.execute());
            assertSame(nativeConnection[0], callable.getConnection());
            statement.close();
            assertTrue(statement.isClosed());
            assertSame(unsupported, assertThrows(SQLException.class, () -> statement.executeQuery("closed")));
            connection.close();
            assertTrue(connection.isClosed());

            monitor.closeWithin(Duration.ofSeconds(5));
            assertEquals(new Delivery(3, 3, 0, 0), monitor.snapshot().delivery());
            assertEquals(3, executionCalls.get());
            var stats = monitor.snapshot().unavailable().get(reason);
            assertEquals(1, stats.failures());
            assertEquals(UpdateCounts.NONE, stats.updateCounts());
        }
    }

    @Test
    void disabledMonitorReturnsTheDriverConnectionAndLogsTheError() throws Exception {
        var connection = stub(Connection.class, (proxy, method, args) -> null);
        var log = logDirectory.resolve("diagnostics.log");
        var diagnostics = new ObservationLog(UUID.randomUUID(), null, log);
        var limits = new ObservationLimits(0, 1, Duration.ofSeconds(5));
        SqlAnalyzer analyzer = sql -> new QueryAnalysis.Unavailable(QueryAnalysis.Reason.UNSUPPORTED_SQL);
        try (var monitor = QueryMonitor.builder(diagnostics, analyzer).observationLimits(limits).build()) {
            assertSame(connection, ObservedConnection.wrap(connection, monitor));
        }
        assertTrue(Files.readString(log).contains("ERROR INVALID_CONFIGURATION"));
    }

    private QueryMonitor monitor(SqlAnalyzer analyzer) {
        var log = new ObservationLog(UUID.randomUUID(), null, logDirectory.resolve("diagnostics.log"));
        return QueryMonitor.builder(log, analyzer).build();
    }

    private static Connection connectionFor(Statement statement, PreparedStatement prepared) {
        return stub(Connection.class, (proxy, method, args) -> switch (method.getName()) {
            case "createStatement" -> statement;
            case "prepareStatement" -> prepared;
            default -> throw new AssertionError(method);
        });
    }

    private static void addEntries(Statement statement, boolean prepared, int count) throws SQLException {
        for (int entry = 0; entry < count; entry++) {
            if (prepared) {
                ((PreparedStatement) statement).addBatch();
            } else {
                statement.addBatch("UPDATE example SET value = 1");
            }
        }
    }

    private static ResultSet rows(Statement[] owner, AtomicBoolean closed, SQLException unsupported) {
        return stub(ResultSet.class, (proxy, method, args) -> switch (method.getName()) {
            case "equals" -> args[0] instanceof ResultSet;
            case "hashCode" -> 1;
            case "getStatement" -> owner[0];
            case "close" -> {
                closed.set(true);
                yield null;
            }
            case "isClosed" -> closed.get();
            default -> vendorMethod(proxy, method.getName(), args, unsupported);
        });
    }

    private static Object vendorMethod(Object proxy, String method, Object[] args, SQLException unsupported)
        throws SQLException {
        return switch (method) {
            case "isWrapperFor" -> args[0] == VendorAccess.class;
            case "unwrap" -> {
                if (args[0] != VendorAccess.class) {
                    throw unsupported;
                }
                yield proxy;
            }
            default -> throw new AssertionError(method);
        };
    }

    private static void assertWrapper(Wrapper wrapper, Class<?> jdbcType, Object nativeObject, SQLException unsupported)
        throws SQLException {
        assertTrue(wrapper.isWrapperFor(jdbcType));
        assertSame(wrapper, wrapper.unwrap(jdbcType));
        assertTrue(wrapper.isWrapperFor(VendorAccess.class));
        assertSame(nativeObject, wrapper.unwrap(VendorAccess.class));
        assertFalse(wrapper.isWrapperFor(Runnable.class));
        assertSame(unsupported, assertThrows(SQLException.class, () -> wrapper.unwrap(Runnable.class)));
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(VendorAccess.class.getClassLoader(),
            new Class<?>[]{type, VendorAccess.class}, handler));
    }

    interface VendorAccess {
    }
}
