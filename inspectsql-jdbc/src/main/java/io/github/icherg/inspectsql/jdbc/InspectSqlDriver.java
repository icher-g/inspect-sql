package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.QueryInspectors;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.EventLogger;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import org.jspecify.annotations.Nullable;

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
    private static final long FINAL_REPORT_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long DIAGNOSTICS_NANOS = Duration.ofMillis(250).toNanos();

    static {
        try {
            var driver = new InspectSqlDriver();
            DriverManager.registerDriver(driver, driver::closeRuntime);
        } catch (SQLException | RuntimeException e) {
            logStartupFailure(null, Failure.REGISTER_DRIVER, e);
        }
    }

    private final Map<String, QueryMonitor> monitors = new HashMap<>();
    private final UUID runtimeId = UUID.randomUUID();
    private Configuration configuration = Configuration.defaults();
    private Path diagnosticsPath;
    private ObservationLog runtimeDiagnostics;
    private EventLogger eventLogger;
    private RuntimeReporter reporter;
    private Thread shutdownHook;
    private boolean monitoringStopped;

    private static void logStartupFailure(String sourceId, Failure operation, Throwable error) {
        Path path;
        try {
            path = Configuration.fromSystemProperties().getDiagnosticsFile();
        } catch (RuntimeException e) {
            path = null;
        }
        ObservationLog.recordStartupFailure(sourceId, path, operation, error);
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

    private static Duration remaining(long start, long shutdownNanos, long reservedNanos) {
        return Duration.ofNanos(Math.max(0, shutdownNanos - (System.nanoTime() - start) - reservedNanos));
    }

    private void configureRuntime() {
        RuntimeException readFailure = null;
        try {
            configuration = Configuration.fromSystemProperties();
        } catch (RuntimeException e) {
            configuration = Configuration.defaults();
            readFailure = e;
        }

        InvalidPathException invalidDiagnosticsFile = null;
        try {
            diagnosticsPath = configuration.getDiagnosticsFile();
        } catch (InvalidPathException e) {
            diagnosticsPath = null;
            invalidDiagnosticsFile = e;
        }

        runtimeDiagnostics = new ObservationLog(runtimeId, null, diagnosticsPath);
        if (readFailure != null) {
            runtimeDiagnostics.recordFailure(Failure.READ_CONFIGURATION, readFailure);
        }
        if (invalidDiagnosticsFile != null) {
            runtimeDiagnostics.recordFailure(Failure.RESOLVE_DIAGNOSTICS_FILE, invalidDiagnosticsFile);
        }
        var observationLimitsError = configuration.getObservationLimitsError();
        if (observationLimitsError != null) {
            runtimeDiagnostics.recordObservationConfigurationFailure(observationLimitsError);
        }
        var eventLimitsError = configuration.getEventLimitsError();
        if (eventLimitsError != null) {
            runtimeDiagnostics.recordEventConfigurationFailure(eventLimitsError);
        }
        configureEventLogging();
    }

    private void configureEventLogging() {
        try {
            if (configuration.isEventLogEnabled()) {
                eventLogger = new NotableEventLogger(configuration.getEventLogMaxPerMinute());
            }
        } catch (Configuration.InvalidSetting e) {
            runtimeDiagnostics.recordEventLogConfigurationFailure(e.getMessage());
        } catch (RuntimeException | LinkageError e) {
            runtimeDiagnostics.recordFailure(Failure.INITIALIZE_EVENT_LOG, e);
        }
    }

    private @Nullable QueryMonitor configureMonitor(String sourceId) {
        var diagnostics = new ObservationLog(runtimeId, sourceId, diagnosticsPath);
        SqlAnalyzer analyzer;
        try {
            analyzer = JdbcDialects.analyzerFor(
                sourceId,
                QueryInspectors.configuredWithDiagnostics(configuration, diagnostics::recordInspectorConfigurationFailure));
        } catch (RuntimeException | LinkageError e) {
            diagnostics.recordFailure(Failure.CREATE_ANALYZER, e);
            diagnostics.close(Duration.ofNanos(DIAGNOSTICS_NANOS));
            return null;
        }
        return QueryMonitor.builder(diagnostics, analyzer)
            .observationLimits(configuration.getObservationLimits())
            .eventLimits(configuration.getEventLimits())
            .eventLogger(eventLogger)
            .cacheAnalysis(true)
            .cachePreparedAnalysis(true)
            .build();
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

    private synchronized @Nullable QueryMonitor monitor(String sourceId) {
        if (monitoringStopped) {
            return null;
        }
        if (!monitors.isEmpty()) {
            return monitors.computeIfAbsent(sourceId, this::configureMonitor);
        }
        try {
            configureRuntime();
            var monitor = monitors.computeIfAbsent(sourceId, this::configureMonitor);
            if (monitor == null) {
                return null;
            }
            try {
                var hook = new Thread(() -> closeRuntime(true), "inspectsql-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHook = hook;
            } catch (RuntimeException e) {
                runtimeDiagnostics.recordFailure(Failure.REGISTER_SHUTDOWN_HOOK, e);
                return monitor;
            }
            reporter = RuntimeReporter.start(configuration, this::snapshots, runtimeDiagnostics, runtimeId);
            return monitor;
        } finally {
            if (monitors.isEmpty() && runtimeDiagnostics != null) {
                runtimeDiagnostics.close(Duration.ofNanos(DIAGNOSTICS_NANOS));
                runtimeDiagnostics = null;
                eventLogger = null;
            }
        }
    }

    void closeRuntime() {
        closeRuntime(false);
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
                runtimeDiagnostics.recordFailure(Failure.REMOVE_SHUTDOWN_HOOK, e);
            }
        }
        long shutdownNanos = configuration.getObservationLimits().shutdownTimeout().toNanos();
        // Keep time to flush diagnostics even when final publication uses its full budget.
        long diagnosticsReserve = Math.min(DIAGNOSTICS_NANOS, shutdownNanos / 4);
        long publicationReserve = reporter == null ? 0 : Math.min(FINAL_REPORT_NANOS, shutdownNanos / 5);
        try {
            for (var monitor : active) {
                monitor.closeWithin(remaining(start, shutdownNanos, publicationReserve + diagnosticsReserve));
            }
            if (reporter != null) {
                reporter.finish(remaining(start, shutdownNanos, diagnosticsReserve));
            }
        } finally {
            if (runtimeDiagnostics != null) {
                runtimeDiagnostics.close(remaining(start, shutdownNanos, 0));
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
                logStartupFailure(sourceId, Failure.START_MONITORING, e);
            }
            else {
                monitor.recordFailure(Failure.WRAP_CONNECTION, e);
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
