package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.observation.QueryMonitor;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Internal JDBC wrappers for the prepared query observation path. */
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
                return wrapStatement(prepared, monitor, (String) args[0]);
            }
            return result;
        });
    }

    private static PreparedStatement wrapStatement(
        PreparedStatement delegate, QueryMonitor monitor, String sql
    ) {
        return wrapInterface(PreparedStatement.class, delegate, monitor, (proxy, method, args) -> {
            if (method.getName().equals("executeQuery") && method.getParameterCount() == 0) {
                return observeQuery(delegate, monitor, sql);
            }
            return invoke(delegate, method, args);
        });
    }

    private static ResultSet observeQuery(PreparedStatement delegate, QueryMonitor monitor, String sql)
        throws SQLException {
        boolean failed = true;
        long start = System.nanoTime();
        try {
            var result = delegate.executeQuery();
            failed = false;
            return result;
        } finally {
            long elapsedNanos = System.nanoTime() - start;
            try {
                monitor.recordExecution(sql, elapsedNanos, failed);
            } catch (RuntimeException ignored) {
                monitor.recordInstrumentationFailure();
            }
        }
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
                return handler.invoke(proxy, method, args);
            }));
        } catch (RuntimeException e) {
            monitor.recordInstrumentationFailure();
            return delegate;
        }
    }
}
