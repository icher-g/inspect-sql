package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.observation.ExecutionDetails;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails.Kind;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;
import org.jspecify.annotations.Nullable;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntToLongFunction;

/**
 * Internal JDBC wrappers for execution observation.
 */
final class ObservedConnection {
    private ObservedConnection() {
    }

    static Connection wrap(Connection delegate, QueryMonitor monitor) {
        if (!monitor.canObserve()) {
            return delegate;
        }
        return wrap(delegate, new MonitorObservation(monitor));
    }

    static Connection wrap(Connection delegate, Observation observation) {
        return wrapInterface(Connection.class, delegate, observation, (proxy, method, args) -> {
            var result = invoke(delegate, method, args);
            if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement prepared) {
                return wrapInterface(PreparedStatement.class, prepared, observation, new StatementHandler(prepared, (Connection) proxy, delegate, observation, (String) args[0]));
            }
            if (method.getName().equals("createStatement") && result instanceof Statement statement) {
                return wrapInterface(Statement.class, statement, observation, new StatementHandler(statement, (Connection) proxy, delegate, observation, null));
            }
            return result;
        });
    }

    private static UpdateCounts countBatchUpdates(int length, IntToLongFunction countAt) {
        long rows = 0;
        long known = 0;
        long unknownSuccess = 0;
        long failed = 0;
        for (int index = 0; index < length; index++) {
            long count = countAt.applyAsLong(index);
            if (count >= 0) {
                rows = UpdateCounts.addRows(rows, count);
                known++;
            }
            else
                if (count == Statement.SUCCESS_NO_INFO) {
                    unknownSuccess++;
                }
                else
                    if (count == Statement.EXECUTE_FAILED) {
                        failed++;
                    }
        }
        return new UpdateCounts(rows, known, unknownSuccess, failed);
    }

    private static Object invoke(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static <T> T wrapInterface(Class<T> type, T delegate, Observation observation, InvocationHandler handler) {
        try {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "equals" -> proxy == args[0];
                        case "hashCode" -> System.identityHashCode(proxy);
                        default -> handler.invoke(proxy, method, args);
                    };
                }
                if (method.getName().equals("unwrap") || method.getName().equals("isWrapperFor")) {
                    var requested = (Class<?>) args[0];
                    if (requested != null && requested.isInstance(proxy)) {
                        return method.getName().equals("unwrap") ? requested.cast(proxy) : true;
                    }
                    return invoke(delegate, method, args);
                }
                return handler.invoke(proxy, method, args);
            }));
        } catch (RuntimeException e) {
            observation.recordFailure(Failure.CREATE_JDBC_PROXY, e);
            return delegate;
        }
    }

    interface Observation {
        boolean exceedsSqlLimit(@Nullable String sql);

        void recordExecution(@Nullable String sql, boolean prepared, boolean oversized, long elapsedNanos, boolean failed, ExecutionDetails details);

        void recordFailure(Failure operation, Throwable error);
    }

    private record MonitorObservation(QueryMonitor monitor) implements Observation {
        @Override
        public boolean exceedsSqlLimit(@Nullable String sql) {
            return monitor.exceedsSqlLimit(sql);
        }

        @Override
        public void recordExecution(@Nullable String sql, boolean prepared, boolean oversized, long elapsedNanos, boolean failed, ExecutionDetails details) {
            if (oversized) {
                monitor.recordOversizedExecution(elapsedNanos, failed, details);
            }
            else if (prepared) {
                monitor.recordPreparedExecution(sql, elapsedNanos, failed, details);
            }
            else {
                monitor.recordExecution(sql, elapsedNanos, failed, details);
            }
        }

        @Override
        public void recordFailure(Failure operation, Throwable error) {
            monitor.recordFailure(operation, error);
        }
    }

    private static final class StatementHandler implements InvocationHandler {
        private final Statement delegate;
        private final Connection connection;
        private final Connection driverConnection;
        private final Observation observation;
        private final @Nullable String preparedSql;
        private final boolean oversizedPreparedSql;
        private final Map<ResultIdentity, WrappedResult> results = new HashMap<>();
        private final ReferenceQueue<ResultSet> collectedWrappers = new ReferenceQueue<>();
        private long batchEntries;
        private boolean batchHasExplicitSql;

        private StatementHandler(Statement delegate, Connection connection, Connection driverConnection, Observation observation, @Nullable String preparedSql) {
            this.delegate = delegate;
            this.connection = connection;
            this.driverConnection = driverConnection;
            this.observation = observation;
            this.oversizedPreparedSql = observation.exceedsSqlLimit(preparedSql);
            this.preparedSql = oversizedPreparedSql ? null : preparedSql;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            var kind = switch (method.getName()) {
                case "executeQuery" -> Kind.QUERY;
                case "execute" -> Kind.EXECUTE;
                case "executeUpdate" -> Kind.UPDATE;
                case "executeLargeUpdate" -> Kind.LARGE_UPDATE;
                case "executeBatch" -> Kind.BATCH;
                case "executeLargeBatch" -> Kind.LARGE_BATCH;
                default -> null;
            };
            var result = kind == null ? ObservedConnection.invoke(delegate, method, args) : execute(method, args, kind);
            switch (method.getName()) {
                case "addBatch" -> {
                    batchEntries++;
                    batchHasExplicitSql |= method.getParameterCount() > 0;
                }
                case "clearBatch", "close" -> resetBatch();
                case "getConnection" -> {
                    if (result == driverConnection) {
                        return connection;
                    }
                }
            }
            if (result instanceof ResultSet rows) {
                return wrapResult(rows, (Statement) proxy);
            }
            return result;
        }

        private Object execute(Method method, Object[] args, Kind kind) throws Throwable {
            long entries = kind.isBatch() ? batchEntries : 0;
            String sql = preparedSql;
            boolean prepared = preparedSql != null;
            boolean oversized = oversizedPreparedSql;
            if (kind.isBatch()) {
                if (batchHasExplicitSql) {
                    sql = null;
                    prepared = false;
                    oversized = false;
                }
                resetBatch();
            }
            else
                if (method.getParameterCount() > 0) {
                    sql = (String) args[0];
                    prepared = false;
                    oversized = false;
                }

            Object result;
            long start = System.nanoTime();
            try {
                result = ObservedConnection.invoke(delegate, method, args);
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                record(sql, prepared, oversized, kind, System.nanoTime() - start, entries, null, failure);
                throw failure;
            }
            record(sql, prepared, oversized, kind, System.nanoTime() - start, entries, result, null);
            return result;
        }

        private void resetBatch() {
            batchEntries = 0;
            batchHasExplicitSql = false;
        }

        private void record(@Nullable String sql, boolean prepared, boolean oversized, Kind kind, long elapsed, long entries, @Nullable Object result, @Nullable Throwable failure) {
            try {
                SQLException sqlFailure = failure instanceof SQLException error ? error : null;
                if (kind.isBatch() && failure instanceof BatchUpdateException batchFailure) {
                    result = kind == Kind.LARGE_BATCH ? batchFailure.getLargeUpdateCounts() : batchFailure.getUpdateCounts();
                }
                var counts = UpdateCounts.NONE;
                if (kind.isBatch() && result instanceof int[] batchCounts) {
                    entries = Math.max(entries, batchCounts.length);
                    counts = countBatchUpdates(batchCounts.length, index -> batchCounts[index]);
                }
                else {
                    if (kind.isBatch() && result instanceof long[] batchCounts) {
                        entries = Math.max(entries, batchCounts.length);
                        counts = countBatchUpdates(batchCounts.length, index -> batchCounts[index]);
                    }
                    else {
                        if (result instanceof Number count && count.longValue() >= 0) {
                            counts = new UpdateCounts(count.longValue(), 1, 0, 0);
                        }
                    }
                }
                var details = new ExecutionDetails(
                    kind,
                    sqlFailure == null ? null : sqlFailure.getSQLState(),
                    sqlFailure == null ? null : sqlFailure.getErrorCode(),
                    entries,
                    counts);
                observation.recordExecution(sql, prepared, oversized, elapsed, failure != null, details);
            } catch (RuntimeException e) {
                observation.recordFailure(Failure.CAPTURE_EXECUTION, e);
            }
        }

        private synchronized ResultSet wrapResult(ResultSet rows, Statement statement) {
            WrappedResult collected;
            while ((collected = (WrappedResult) collectedWrappers.poll()) != null) {
                // The driver may have returned these rows again before the old reference was enqueued.
                results.remove(collected.identity, collected);
            }

            var identity = new ResultIdentity(rows);
            var cached = results.get(identity);
            if (cached != null) {
                var wrapper = cached.get();
                if (wrapper != null) {
                    return wrapper;
                }
                identity = cached.identity;
            }

            var wrapper = wrapInterface(ResultSet.class, rows, observation, (proxy, method, args) -> {
                var result = ObservedConnection.invoke(rows, method, args);
                return method.getName().equals("getStatement") && result == delegate ? statement : result;
            });
            if (wrapper != rows) {
                results.put(identity, new WrappedResult(identity, wrapper, collectedWrappers));
            }
            return wrapper;
        }
    }

    private static final class ResultIdentity extends WeakReference<ResultSet> {
        private final int hash;

        private ResultIdentity(ResultSet rows) {
            super(rows);
            hash = System.identityHashCode(rows);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            var rows = get();
            return rows != null && other instanceof ResultIdentity identity && identity.refersTo(rows);
        }
    }

    private static final class WrappedResult extends WeakReference<ResultSet> {
        private final ResultIdentity identity;

        private WrappedResult(ResultIdentity identity, ResultSet wrapper, ReferenceQueue<ResultSet> collectedWrappers) {
            super(wrapper, collectedWrappers);
            this.identity = identity;
        }
    }
}
