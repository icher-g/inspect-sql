package io.github.icherg.inspectsql.core.observation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

/**
 * Batches diagnostics by code and keeps file access off the capture and analysis threads.
 */
public final class ObservationLog {
    private static final Path DEFAULT_LOG_FILE = Path.of("inspectsql-diagnostics.log");
    private static final Pattern FILE_SOURCE = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Code[] CODES = Code.values();
    private static final int MAX_PENDING_DETAILS = 64;
    private static final long FLUSH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final UUID runtimeId;
    private final String sourceId;
    private final Path path;
    private final AtomicLongArray pending = new AtomicLongArray(CODES.length);
    private final Map<Detail, Long> pendingDetails = new LinkedHashMap<>();
    private final AtomicLong writeFailures = new AtomicLong();
    private final Thread writer;
    private volatile boolean closed;

    /**
     * Associates source or runtime diagnostics with an existing runtime ID.
     * A null path selects the default file for the source or runtime.
     */
    public ObservationLog(UUID runtimeId, String sourceId, Path path) {
        this.runtimeId = runtimeId;
        this.sourceId = logSource(sourceId);
        this.path = logPath(this.sourceId, path);
        Thread started;
        try {
            started = Thread.ofPlatform().daemon().name("inspectsql-log-" + runtimeId).start(this::writeLoop);
        } catch (RuntimeException e) {
            writeFailures.incrementAndGet();
            started = null;
        }
        writer = started;
    }

    /**
     * Appends a startup failure directly when no monitoring runtime is available.
     */
    public static void recordStartupFailure(String sourceId, Path path) {
        recordStartupFailure(sourceId, path, new Detail(Code.INSTRUMENTATION_FAILED, null, null));
    }

    public static void recordStartupFailure(String sourceId, Path path, Failure operation, Throwable error) {
        recordStartupFailure(sourceId, path, operation.detail(error));
    }

    private static void recordStartupFailure(String sourceId, Path path, Detail detail) {
        try {
            var source = logSource(sourceId);
            var line = appendDetail(new StringBuilder(), UUID.randomUUID(), source, detail, 1);
            append(logPath(source, path), line);
        } catch (IOException | RuntimeException ignored) {
            // A diagnostic write must not prevent the JDBC driver from loading.
        }
    }

    private static String logSource(String sourceId) {
        if (sourceId == null || FILE_SOURCE.matcher(sourceId).matches()) {
            return sourceId;
        }
        // Keep unusual subprotocols distinct without using them as paths or log text.
        return "~" + UUID.nameUUIDFromBytes(sourceId.getBytes(StandardCharsets.UTF_8));
    }

    private static Path logPath(String sourceId, Path path) {
        if (path != null) {
            return path;
        }
        return sourceId == null ? DEFAULT_LOG_FILE : Path.of("inspectsql-" + sourceId + "-diagnostics.log");
    }

    private static StringBuilder appendDiagnostic(StringBuilder batch, UUID runtimeId, String sourceId, Code code, long count) {
        batch.append(Instant.now())
            .append(' ').append(code.level).append(' ').append(code)
            .append(" runtime=").append(runtimeId);
        if (sourceId != null) {
            batch.append(" source=").append(sourceId);
        }
        return batch.append(" count=").append(count);
    }

    private static StringBuilder appendDetail(StringBuilder batch, UUID runtimeId, String sourceId, Detail detail, long count) {
        appendDiagnostic(batch, runtimeId, sourceId, detail.code(), count);
        if (detail.message() != null) {
            batch.append(" message=\"").append(detail.message()).append('"');
        }
        if (detail.exceptionType() != null) {
            batch.append(" exception=").append(detail.exceptionType());
        }
        return batch.append('\n');
    }

    private static synchronized void append(Path path, CharSequence text) throws IOException {
        Files.writeString(path, text, CREATE, APPEND);
    }

    UUID runtimeId() {
        return runtimeId;
    }

    String sourceId() {
        return sourceId;
    }

    public void recordInspectorConfigurationFailure(String message) {
        recordDetail(new Detail(Code.INVALID_INSPECTOR_CONFIGURATION, message, null));
    }

    public void recordObservationConfigurationFailure(String message) {
        recordDetail(new Detail(Code.INVALID_OBSERVATION_CONFIGURATION, message, null));
    }

    public void recordEventConfigurationFailure(String message) {
        recordDetail(new Detail(Code.INVALID_EVENT_CONFIGURATION, message, null));
    }

    public void recordEventLogConfigurationFailure(String message) {
        recordEventConfigurationFailure(message);
    }

    /**
     * Records the fixed validation message for a rejected reporting setting.
     * The message contains the setting name and requirement without the supplied value.
     */
    public void recordReportConfigurationFailure(String message) {
        recordDetail(new Detail(Code.INVALID_REPORT_CONFIGURATION, message, null));
    }

    public void recordReportTimeout() {
        record(Code.REPORT_SHUTDOWN_TIMEOUT);
    }

    public void recordFailure(Failure operation, Throwable error) {
        recordDetail(operation.detail(error));
    }

    private void recordDetail(Detail detail) {
        synchronized (pendingDetails) {
            if (closed) {
                return;
            }
            if (pendingDetails.size() < MAX_PENDING_DETAILS || pendingDetails.containsKey(detail)) {
                pendingDetails.merge(detail, 1L, Long::sum);
            } else {
                record(detail.code());
            }
        }
    }

    void record(Code code) {
        record(code, 1);
    }

    void record(Code code, long count) {
        if (!closed) {
            pending.addAndGet(code.ordinal(), count);
        }
    }

    long writeFailures() {
        return writeFailures.get();
    }

    public void close(Duration timeout) {
        synchronized (pendingDetails) {
            closed = true;
        }
        if (writer == null) {
            return;
        }
        LockSupport.unpark(writer);
        try {
            writer.join(timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeLoop() {
        while (!closed) {
            LockSupport.parkNanos(FLUSH_INTERVAL_NANOS);
            flush();
        }
        flush();
    }

    private void flush() {
        var batch = new StringBuilder();
        synchronized (pendingDetails) {
            pendingDetails.forEach((detail, count) -> appendDetail(batch, runtimeId, sourceId, detail, count));
            pendingDetails.clear();
        }
        for (var code : CODES) {
            long count = pending.getAndSet(code.ordinal(), 0);
            if (count == 0) {
                continue;
            }
            appendDiagnostic(batch, runtimeId, sourceId, code, count).append('\n');
        }
        if (!batch.isEmpty()) {
            try {
                append(path, batch);
            } catch (IOException | RuntimeException e) {
                writeFailures.incrementAndGet();
            }
        }
    }

    private record Detail(Code code, String message, String exceptionType) {
    }

    /** Diagnostic operations with fixed messages. Exception payloads may contain application data. */
    public enum Failure {
        REGISTER_DRIVER(Code.INSTRUMENTATION_FAILED, "Could not register the InspectSQL JDBC driver"),
        START_MONITORING(Code.INSTRUMENTATION_FAILED, "Could not initialize JDBC observation"),
        REGISTER_SHUTDOWN_HOOK(Code.INSTRUMENTATION_FAILED, "Could not register the InspectSQL shutdown hook"),
        REMOVE_SHUTDOWN_HOOK(Code.INSTRUMENTATION_FAILED, "Could not remove the InspectSQL shutdown hook"),
        WRAP_CONNECTION(Code.INSTRUMENTATION_FAILED, "Could not wrap the JDBC connection for observation"),
        CREATE_JDBC_PROXY(Code.INSTRUMENTATION_FAILED, "Could not create a JDBC observation proxy"),
        CAPTURE_EXECUTION(Code.INSTRUMENTATION_FAILED, "Could not capture JDBC execution metadata"),
        READ_CONFIGURATION(Code.CONFIGURATION_READ_FAILED, "Could not read InspectSQL JVM system properties"),
        RESOLVE_DIAGNOSTICS_FILE(Code.INVALID_DIAGNOSTICS_FILE, "inspectsql.diagnostics.file must be a valid filesystem path"),
        INITIALIZE_EVENT_LOG(Code.EVENT_LOG_FAILED, "Could not initialize SLF4J event logging"),
        WRITE_EVENT_LOG(Code.EVENT_LOG_FAILED, "Could not send a notable execution to the SLF4J logger"),
        VALIDATE_REPORT_CONFIGURATION(Code.INVALID_REPORT_CONFIGURATION, "Could not validate report configuration"),
        START_REPORTER(Code.REPORT_FAILED, "Could not start the report worker"),
        SCHEDULE_FINAL_REPORT(Code.REPORT_FAILED, "Could not schedule the final report"),
        WAIT_FOR_REPORTER(Code.REPORT_SHUTDOWN_INTERRUPTED, "Interrupted while waiting for the report worker to shut down"),
        BUILD_REPORT(Code.REPORT_FAILED, "Could not build the report from query snapshots"),
        WRITE_REPORT_FILE(Code.REPORT_FAILED, "Could not publish the report file"),
        WRITE_REPORT_STDOUT(Code.REPORT_FAILED, "Could not write the report to stdout"),
        WRITE_REPORT_STDERR(Code.REPORT_FAILED, "Could not write the report to stderr"),
        CREATE_ANALYZER(Code.INVALID_CONFIGURATION, "Could not initialize the query analyzer"),
        READ_ANALYSIS_REVISION(Code.ANALYSIS_FAILED, "Could not read the query analyzer revision"),
        ANALYZE_STATEMENT(Code.ANALYSIS_FAILED, "The query analyzer failed while processing a statement"),
        START_OBSERVATION_WORKER(Code.WORKER_FAILED, "Could not start the observation worker"),
        RUN_OBSERVATION_WORKER(Code.WORKER_FAILED, "The observation worker failed while processing an execution"),
        WAIT_FOR_OBSERVATION_WORKER(Code.WORKER_FAILED, "Could not wait for the observation worker to shut down");

        private final Code code;
        private final String message;

        Failure(Code code, String message) {
            this.code = code;
            this.message = message;
        }

        private Detail detail(Throwable error) {
            return new Detail(code, message, error.getClass().getName());
        }
    }

    enum Code {
        INVALID_CONFIGURATION("ERROR"),
        INVALID_OBSERVATION_CONFIGURATION("WARN"),
        CONFIGURATION_READ_FAILED("WARN"),
        INVALID_DIAGNOSTICS_FILE("WARN"),
        INVALID_INSPECTOR_CONFIGURATION("WARN"),
        INVALID_EVENT_CONFIGURATION("WARN"),
        EVENT_LOG_FAILED("WARN"),
        INVALID_REPORT_CONFIGURATION("WARN"),
        REPORT_FAILED("ERROR"),
        REPORT_SHUTDOWN_TIMEOUT("WARN"),
        REPORT_SHUTDOWN_INTERRUPTED("WARN"),
        INVALID_DURATION("WARN"),
        QUEUE_FULL("WARN"),
        CATALOG_FULL("WARN"),
        ANALYSIS_CACHE_EVICTED("INFO"),
        NO_SQL("WARN"),
        SQL_TOO_LARGE("WARN"),
        DIALECT_NOT_REGISTERED("WARN"),
        UNSUPPORTED_SQL("WARN"),
        NORMALIZATION_UNAVAILABLE("ERROR"),
        ANALYSIS_FAILED("ERROR"),
        INSPECTOR_FAILED("ERROR"),
        WORKER_FAILED("ERROR"),
        INSTRUMENTATION_FAILED("ERROR"),
        OBSERVATIONS_ABANDONED("WARN");

        private final String level;

        Code(String level) {
            this.level = level;
        }
    }
}
