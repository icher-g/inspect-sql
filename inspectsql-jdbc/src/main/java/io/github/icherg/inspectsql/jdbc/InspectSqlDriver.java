package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryInspectors;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.configuration.InspectSqlConfiguration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;

import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.logging.Logger;

/**
 * JDBC service provider for URLs with the {@code jdbc:inspectsql:} prefix.
 */
public final class InspectSqlDriver implements Driver {
    private static final String PREFIX = "jdbc:inspectsql:";
    private static final String JDBC_PREFIX = "jdbc:";

    static {
        try {
            var driver = new InspectSqlDriver();
            DriverManager.registerDriver(driver, driver::stopMonitoring);
        } catch (SQLException | RuntimeException e) {
            logStartupFailure(null);
        }
    }

    private final Map<String, QueryMonitor> monitors = new HashMap<>();
    private Thread shutdownHook;
    private boolean monitoringStopped;

    private static void logStartupFailure(String sourceId) {
        Path path;
        try {
            path = diagnosticPath(InspectSqlConfiguration.fromSystemProperties());
        } catch (RuntimeException e) {
            path = null;
        }
        ObservationLog.recordStartupFailure(sourceId, path);
    }

    private static String subprotocol(String url) {
        if (url == null || !url.startsWith(PREFIX)) {
            return null;
        }
        int end = url.indexOf(':', PREFIX.length());
        if (end <= PREFIX.length()) {
            return null;
        }

        var subprotocol = url.substring(PREFIX.length(), end);
        // A nested InspectSQL prefix would route back into this driver.
        return subprotocol.isBlank() || subprotocol.equalsIgnoreCase("inspectsql") ? null : subprotocol;
    }

    private static String nativeUrl(String url) {
        return JDBC_PREFIX + url.substring(PREFIX.length());
    }

    private static QueryMonitor configureMonitor(String sourceId) {
        InspectSqlConfiguration configuration;
        Path path;
        try {
            configuration = InspectSqlConfiguration.fromSystemProperties();
            path = diagnosticPath(configuration);
        } catch (RuntimeException e) {
            return new QueryMonitor(new ObservationLog(sourceId, null), null);
        }

        var diagnostics = new ObservationLog(sourceId, path);
        SqlAnalyzer analyzer;
        try {
            analyzer = JdbcDialects.analyzerFor(
                sourceId,
                QueryInspectors.configured(configuration, diagnostics::recordInspectorConfigurationFailure));
        } catch (RuntimeException e) {
            analyzer = null;
        }
        return new QueryMonitor(diagnostics, analyzer);
    }

    private static Path diagnosticPath(InspectSqlConfiguration configuration) {
        return configuration.find("inspectsql.diagnostics.file").filter(path -> !path.isBlank())
            .map(Path::of).orElse(null);
    }

    synchronized QueryMonitor currentMonitor(String sourceId) {
        return monitors.get(sourceId.toLowerCase(Locale.ROOT));
    }

    /**
     * Waits for the active source to process observations accepted before this call.
     */
    public boolean awaitProcessed(String sourceId, Duration timeout) {
        var monitor = currentMonitor(sourceId);
        return monitor != null && monitor.awaitProcessed(timeout);
    }

    /**
     * Returns the observations processed so far for an active JDBC source.
     */
    public Optional<QuerySnapshot> snapshot(String sourceId) {
        return Optional.ofNullable(currentMonitor(sourceId)).map(QueryMonitor::snapshot);
    }

    /**
     * Returns one snapshot per active JDBC source in source ID order.
     */
    public List<QuerySnapshot> snapshots() {
        List<QueryMonitor> active;
        synchronized (this) {
            active = new TreeMap<>(monitors).values().stream().toList();
        }
        return active.stream().map(QueryMonitor::snapshot).toList();
    }

    private synchronized QueryMonitor monitor(String sourceId) {
        if (monitoringStopped) {
            return null;
        }
        boolean first = monitors.isEmpty();
        var monitor = monitors.computeIfAbsent(sourceId, InspectSqlDriver::configureMonitor);
        if (first) {
            try {
                var hook = new Thread(this::closeMonitors, "inspectsql-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHook = hook;
            } catch (RuntimeException e) {
                monitor.recordInstrumentationFailure();
            }
        }
        return monitor;
    }

    private synchronized void stopMonitoring() {
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (RuntimeException e) {
                monitors.values().forEach(QueryMonitor::recordInstrumentationFailure);
            }
        }
        closeMonitors();
    }

    private synchronized void closeMonitors() {
        monitoringStopped = true;
        shutdownHook = null;
        monitors.values().forEach(QueryMonitor::close);
        monitors.clear();
    }

    @Override
    public boolean acceptsURL(String url) {
        return subprotocol(url) != null;
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        var subprotocol = subprotocol(url);
        if (subprotocol == null) {
            return null;
        }

        var driverConnection = DriverManager.getConnection(nativeUrl(url), info == null ? new Properties() : info);
        var sourceId = subprotocol.toLowerCase(Locale.ROOT);
        QueryMonitor monitor = null;
        try {
            monitor = monitor(sourceId);
            return monitor == null ? driverConnection : ObservedConnection.wrap(driverConnection, monitor);
        } catch (RuntimeException e) {
            if (monitor == null) {
                logStartupFailure(sourceId);
            }
            else {
                monitor.recordInstrumentationFailure();
            }
            return driverConnection;
        }
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) {
            return new DriverPropertyInfo[0];
        }
        var nativeUrl = nativeUrl(url);
        return DriverManager.getDriver(nativeUrl).getPropertyInfo(nativeUrl, info == null ? new Properties() : info);
    }

    @Override
    public int getMajorVersion() {
        return 0;
    }

    @Override
    public int getMinorVersion() {
        return 1;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() {
        return Logger.getLogger(InspectSqlDriver.class.getPackageName());
    }
}
