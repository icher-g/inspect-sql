package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.observation.ExecutionDetails;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails.Kind;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.UpdateCounts;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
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

        return wrapInterface(Connection.class, delegate, monitor, (proxy, method, args) -> {
            var result = invoke(delegate, method, args);
            if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement prepared) {
                return wrapInterface(PreparedStatement.class, prepared, monitor, new StatementHandler(prepared, (Connection) proxy, delegate, monitor, (String) args[0]));
            }
            if (method.getName().equals("createStatement") && result instanceof Statement statement) {
                return wrapInterface(Statement.class, statement, monitor, new StatementHandler(statement, (Connection) proxy, delegate, monitor, null));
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

    private static <T> T wrapInterface(Class<T> type, T delegate, QueryMonitor monitor, InvocationHandler handler) {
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
            monitor.recordFailure(Failure.CREATE_JDBC_PROXY, e);
            return delegate;
        }
    }

    private static final class StatementHandler implements InvocationHandler {
        private final Statement delegate;
        private final Connection connection;
        private final Connection driverConnection;
        private final QueryMonitor monitor;
        private final @Nullable String preparedSql;
        private final boolean oversizedPreparedSql;
        private final List<WrappedResult> results = new ArrayList<>();
        private long batchEntries;
        private boolean batchHasExplicitSql;

        private StatementHandler(Statement delegate, Connection connection, Connection driverConnection, QueryMonitor monitor, @Nullable String preparedSql) {
            this.delegate = delegate;
            this.connection = connection;
            this.driverConnection = driverConnection;
            this.monitor = monitor;
            this.oversizedPreparedSql = monitor.exceedsSqlLimit(preparedSql);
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
            boolean oversized = oversizedPreparedSql;
            if (kind.isBatch()) {
                if (batchHasExplicitSql) {
                    sql = null;
                    oversized = false;
                }
                resetBatch();
            }
            else
                if (method.getParameterCount() > 0) {
                    sql = (String) args[0];
                    oversized = false;
                }

            Object result;
            long start = System.nanoTime();
            try {
                result = ObservedConnection.invoke(delegate, method, args);
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable failure) {
                record(sql, oversized, kind, System.nanoTime() - start, entries, null, failure);
                throw failure;
            }
            record(sql, oversized, kind, System.nanoTime() - start, entries, result, null);
            return result;
        }

        private void resetBatch() {
            batchEntries = 0;
            batchHasExplicitSql = false;
        }

        private void record(@Nullable String sql, boolean oversized, Kind kind, long elapsed, long entries, @Nullable Object result, @Nullable Throwable failure) {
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
                else
                    if (kind.isBatch() && result instanceof long[] batchCounts) {
                        entries = Math.max(entries, batchCounts.length);
                        counts = countBatchUpdates(batchCounts.length, index -> batchCounts[index]);
                    }
                    else
                        if (result instanceof Number count && count.longValue() >= 0) {
                            counts = new UpdateCounts(count.longValue(), 1, 0, 0);
                        }
                var details = new ExecutionDetails(kind, sqlFailure == null ? null : sqlFailure.getSQLState(),
                    sqlFailure == null ? null : sqlFailure.getErrorCode(), entries, counts);
                if (oversized) {
                    monitor.recordOversizedExecution(elapsed, failure != null, details);
                } else {
                    monitor.recordExecution(sql, elapsed, failure != null, details);
                }
            } catch (RuntimeException e) {
                monitor.recordFailure(Failure.CAPTURE_EXECUTION, e);
            }
        }

        private synchronized ResultSet wrapResult(ResultSet rows, Statement statement) {
            // A live result can be returned again by a driver getter. Keep its wrapper identity
            // without retaining result sets from previous executions or KEEP_CURRENT_RESULT.
            var iterator = results.iterator();
            while (iterator.hasNext()) {
                var cached = iterator.next();
                var wrapper = cached.wrapper().get();
                if (wrapper == null) {
                    iterator.remove();
                }
                else
                    if (cached.delegate().get() == rows) {
                        return wrapper;
                    }
            }
            var wrapper = wrapInterface(ResultSet.class, rows, monitor, (proxy, method, args) -> {
                var result = ObservedConnection.invoke(rows, method, args);
                return method.getName().equals("getStatement") && result == delegate ? statement : result;
            });
            if (wrapper != rows) {
                results.add(new WrappedResult(new WeakReference<>(rows), new WeakReference<>(wrapper)));
            }
            return wrapper;
        }
    }

    private record WrappedResult(WeakReference<ResultSet> delegate, WeakReference<ResultSet> wrapper) {
    }
}
