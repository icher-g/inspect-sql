package io.github.icherg.inspectsql.core.observation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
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
    private static final long FLUSH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final UUID runtimeId = UUID.randomUUID();
    private final String sourceId;
    private final Path path;
    private final AtomicLongArray pending = new AtomicLongArray(CODES.length);
    private final AtomicLong writeFailures = new AtomicLong();
    private final Thread writer;
    private volatile boolean closed;

    /**
     * Creates a batched log for a monitor to use and close. A null path selects the default file.
     */
    public ObservationLog(Path path) {
        this(null, path);
    }

    /**
     * Creates a batched log whose default path and entries identify the source.
     */
    public ObservationLog(String sourceId, Path path) {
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
        try {
            var source = logSource(sourceId);
            var line = appendDiagnostic(new StringBuilder(), UUID.randomUUID(), source, Code.INSTRUMENTATION_FAILED, 1);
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
        return batch.append(" count=").append(count).append('\n');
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

    /**
     * Records an invalid inspector selection or setting without exposing its value.
     */
    public void recordInspectorConfigurationFailure() {
        record(Code.INVALID_INSPECTOR_CONFIGURATION);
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

    void close(Duration timeout) {
        closed = true;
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
        StringBuilder batch = null;
        for (var code : CODES) {
            long count = pending.getAndSet(code.ordinal(), 0);
            if (count == 0) {
                continue;
            }
            if (batch == null) {
                batch = new StringBuilder();
            }
            appendDiagnostic(batch, runtimeId, sourceId, code, count);
        }
        if (batch != null) {
            try {
                append(path, batch);
            } catch (IOException | RuntimeException e) {
                writeFailures.incrementAndGet();
            }
        }
    }

    enum Code {
        INVALID_CONFIGURATION("ERROR"),
        INVALID_INSPECTOR_CONFIGURATION("WARN"),
        INVALID_DURATION("WARN"),
        INVALID_WAIT("WARN"),
        WAIT_TIMED_OUT("WARN"),
        WAIT_INTERRUPTED("WARN"),
        QUEUE_FULL("WARN"),
        CATALOG_FULL("WARN"),
        NO_SQL("WARN"),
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
