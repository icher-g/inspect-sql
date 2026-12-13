package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryInspectors;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;

import java.nio.file.InvalidPathException;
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
    private static final long SHUTDOWN_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long FINAL_REPORT_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long DIAGNOSTICS_NANOS = Duration.ofMillis(250).toNanos();

    static {
        try {
            var driver = new InspectSqlDriver();
            DriverManager.registerDriver(driver, () -> driver.closeRuntime(false));
        } catch (SQLException | RuntimeException e) {
            logStartupFailure(null);
        }
    }

    private final Map<String, QueryMonitor> monitors = new HashMap<>();
    private final UUID runtimeId = UUID.randomUUID();
    private Configuration configuration = Configuration.defaults();
    private Path diagnosticsPath;
    private ObservationLog runtimeDiagnostics;
    private RuntimeReporter reporter;
    private Thread shutdownHook;
    private boolean monitoringStopped;

    private static void logStartupFailure(String sourceId) {
        Path path;
        try {
            path = Configuration.fromSystemProperties().getDiagnosticsFile();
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

    private static Duration remaining(long start, long reservedNanos) {
        return Duration.ofNanos(Math.max(0, SHUTDOWN_NANOS - (System.nanoTime() - start) - reservedNanos));
    }

    private void configureRuntime() {
        boolean readFailed = false;
        try {
            configuration = Configuration.fromSystemProperties();
        } catch (RuntimeException e) {
            configuration = Configuration.defaults();
            readFailed = true;
        }

        boolean invalidDiagnosticsFile = false;
        try {
            diagnosticsPath = configuration.getDiagnosticsFile();
        } catch (InvalidPathException e) {
            diagnosticsPath = null;
            invalidDiagnosticsFile = true;
        }

        runtimeDiagnostics = new ObservationLog(runtimeId, null, diagnosticsPath);
        if (readFailed) {
            runtimeDiagnostics.recordConfigurationReadFailure();
        }
        if (invalidDiagnosticsFile) {
            runtimeDiagnostics.recordInvalidDiagnosticsFile();
        }
        if (configuration.hasInvalidEventSettings()) {
            runtimeDiagnostics.recordEventConfigurationFailure();
        }
    }

    private QueryMonitor configureMonitor(String sourceId) {
        var diagnostics = new ObservationLog(runtimeId, sourceId, diagnosticsPath);
        SqlAnalyzer analyzer;
        try {
            analyzer = JdbcDialects.analyzerFor(
                sourceId,
                QueryInspectors.configured(configuration, diagnostics::recordInspectorConfigurationFailure));
        } catch (RuntimeException e) {
            analyzer = null;
        }
        return QueryMonitor.withEvents(diagnostics, analyzer, configuration.getEventLimits());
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
        if (first) {
            configureRuntime();
        }
        var monitor = monitors.computeIfAbsent(sourceId, this::configureMonitor);
        if (first) {
            try {
                var hook = new Thread(() -> closeRuntime(true), "inspectsql-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHook = hook;
                reporter = RuntimeReporter.start(configuration, this::snapshots, runtimeDiagnostics, runtimeId);
            } catch (RuntimeException e) {
                monitor.recordInstrumentationFailure();
            }
        }
        return monitor;
    }

    private void closeRuntime(boolean fromHook) {
        long start = System.nanoTime();
        List<QueryMonitor> active;
        Thread hook;
        synchronized (this) {
            if (monitoringStopped) {
                return;
            }
            monitoringStopped = true;
            hook = shutdownHook;
            shutdownHook = null;
            active = List.copyOf(monitors.values());
            if (reporter != null) {
                reporter.stopPeriodic();
            }
            active.forEach(QueryMonitor::stopAccepting);
        }
        if (hook != null && !fromHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (RuntimeException e) {
                active.forEach(QueryMonitor::recordInstrumentationFailure);
            }
        }
        try {
            long publicationReserve = reporter == null ? 0 : FINAL_REPORT_NANOS;
            for (var monitor : active) {
                monitor.closeWithin(remaining(start, publicationReserve + DIAGNOSTICS_NANOS));
            }
            if (reporter != null) {
                reporter.finish(remaining(start, DIAGNOSTICS_NANOS));
            }
        } finally {
            if (runtimeDiagnostics != null) {
                runtimeDiagnostics.close(remaining(start, 0));
            }
            synchronized (this) {
                monitors.clear();
            }
        }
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
