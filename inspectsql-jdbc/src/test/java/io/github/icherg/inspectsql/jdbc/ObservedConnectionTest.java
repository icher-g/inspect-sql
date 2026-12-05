package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ObservedConnectionTest {
    @TempDir
    Path logDirectory;

    @Test
    void returnsDriverResultAndRethrowsTheSameDriverException() throws Exception {
        var error = new SQLException("original", "22000");
        var fail = new AtomicBoolean();
        var closed = new AtomicBoolean();
        var result = stub(ResultSet.class, (proxy, method, args) -> null);
        var prepared = stub(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
            case "executeQuery" -> {
                if (fail.get()) {
                    throw error;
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

        try (var monitor = new QueryMonitor(new ObservationLog(logDirectory.resolve("diagnostics.log")),
            sql -> new QueryAnalysis.Unavailable(reason))) {
            try (var observed = ObservedConnection.wrap(connection, monitor);
                 var statement = observed.prepareStatement("SELECT 1")) {
                assertSame(result, statement.executeQuery());
                fail.set(true);
                assertSame(error, assertThrows(SQLException.class, statement::executeQuery));
            }
            assertTrue(closed.get());
            assertTrue(monitor.awaitProcessed(Duration.ofSeconds(5)));
            var stats = monitor.snapshot().unavailable().get(reason);
            assertEquals(2, stats.executions());
            assertEquals(1, stats.failures());
        }
    }

    @Test
    void disabledMonitorReturnsTheDriverConnectionAndLogsTheError() throws Exception {
        var connection = stub(Connection.class, (proxy, method, args) -> null);
        var log = logDirectory.resolve("diagnostics.log");
        try (var monitor = new QueryMonitor(new ObservationLog(log), null)) {
            assertSame(connection, ObservedConnection.wrap(connection, monitor));
        }
        assertTrue(Files.readString(log).contains("ERROR INVALID_CONFIGURATION"));
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
