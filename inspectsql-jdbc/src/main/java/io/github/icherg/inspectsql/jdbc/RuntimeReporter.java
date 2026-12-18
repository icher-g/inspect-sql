package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ObservationLog;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.report.*;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Serializes scheduled and final publications for one driver runtime.
 */
final class RuntimeReporter {
    private static final ReentrantLock STREAM_REPORT_LOCK = new ReentrantLock();

    private final Configuration configuration;
    private final Supplier<List<QuerySnapshot>> snapshots;
    private final ObservationLog diagnostics;
    private final ScheduledThreadPoolExecutor worker;
    private final ScheduledFuture<?> periodic;
    private final @Nullable Path reportFile;
    private final WindowFiles windows;
    private ScheduledFuture<?> rollover;
    private boolean schedulingStopped;

    private RuntimeReporter(Configuration configuration, Supplier<List<QuerySnapshot>> snapshots, ObservationLog diagnostics, UUID runtimeId) {
        this.configuration = configuration;
        this.snapshots = snapshots;
        this.diagnostics = diagnostics;
        this.reportFile = configuration.getReportFile();
        long window = configuration.getReportFileWindowNanos();
        this.windows = window == 0 ? null : new WindowFiles(Objects.requireNonNull(reportFile), window, runtimeId);
        this.worker = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("inspectsql-reporter").factory());
        worker.setRemoveOnCancelPolicy(true);
        long interval = configuration.getReportIntervalNanos();
        try {
            scheduleRollover();
            periodic = interval == 0 ? null : worker.scheduleWithFixedDelay(this::publish, interval, interval, TimeUnit.NANOSECONDS);
        } catch (RuntimeException e) {
            worker.shutdownNow();
            throw e;
        }
    }

    static RuntimeReporter start(Configuration configuration, Supplier<List<QuerySnapshot>> snapshots, ObservationLog diagnostics, UUID runtimeId) {
        try {
            if (!configuration.shouldStartReporting()) {
                return null;
            }
        } catch (Configuration.InvalidSetting e) {
            diagnostics.recordReportConfigurationFailure(e.getMessage());
            return null;
        } catch (RuntimeException e) {
            diagnostics.recordFailure(Failure.VALIDATE_REPORT_CONFIGURATION, e);
            return null;
        }
        try {
            return new RuntimeReporter(configuration, snapshots, diagnostics, runtimeId);
        } catch (RuntimeException | LinkageError e) {
            diagnostics.recordFailure(Failure.START_REPORTER, e);
            return null;
        }
    }

    private static void writeStream(PrintStream stream, InspectWriter writer, QueryReport[] reports) throws IOException {
        // Serialize InspectSQL reports across runtimes as each report is written in chunks.
        try {
            STREAM_REPORT_LOCK.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Report publication interrupted");
        }
        try {
            checkInterrupted();
            writer.write(stream, reports);
            if (stream.checkError()) {
                throw new IOException("Could not write report to standard stream");
            }
        } finally {
            STREAM_REPORT_LOCK.unlock();
        }
    }

    static void replaceFile(Path destination, InspectWriter writer, QueryReport... reports) throws IOException {
        checkInterrupted();
        var temporary = Files.createTempFile(destination.getParent(), ".inspectsql-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                writer.write(output, reports);
            }
            checkInterrupted();
            Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Report publication interrupted");
        }
    }

    private static QueryReport limitPatterns(QueryReport report, int limit) {
        if (report.patterns().size() <= limit) {
            return report;
        }
        var ids = report.patterns().stream()
            .sorted(Comparator.comparingLong((QueryReport.PatternDetail pattern) -> pattern.statistics().totalNanos()).reversed().thenComparing(QueryReport.PatternDetail::patternId))
            .limit(limit)
            .map(QueryReport.PatternDetail::patternId)
            .collect(Collectors.toSet());
        return report.filterPatterns(pattern -> ids.contains(pattern.patternId()));
    }

    synchronized void stopPeriodic() {
        schedulingStopped = true;
        if (periodic != null) {
            periodic.cancel(false);
        }
        if (rollover != null) {
            rollover.cancel(false);
        }
    }

    private synchronized void scheduleRollover() {
        if (windows != null && !schedulingStopped) {
            rollover = worker.schedule(this::closeWindow, windows.delayUntilBoundary(), TimeUnit.NANOSECONDS);
        }
    }

    private void closeWindow() {
        try {
            publishCompletedWindow();
        } finally {
            scheduleRollover();
        }
    }

    void finish(Duration timeout) {
        if (configuration.isReportOnClose()) {
            try {
                worker.execute(this::publish);
            } catch (RuntimeException e) {
                diagnostics.recordFailure(Failure.SCHEDULE_FINAL_REPORT, e);
            }
        }
        worker.shutdown();
        try {
            if (worker.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            diagnostics.recordFailure(Failure.WAIT_FOR_REPORTER, e);
            worker.shutdownNow();
            return;
        }
        diagnostics.recordReportTimeout();
        worker.shutdownNow();
    }

    private void publish() {
        if (windows == null) {
            publish(reportFile);
            return;
        }
        publishCompletedWindow();
        publish(windows.currentFile());
    }

    private void publishCompletedWindow() {
        var completed = windows.advance();
        if (completed != null) {
            publish(completed);
        }
    }

    private void publish(@Nullable Path file) {
        var operation = Failure.BUILD_REPORT;
        try {
            int maxSqlCharacters = configuration.getReportMaxSqlCharacters();
            int patternLimit = configuration.getReportPatternLimit();
            var reports = snapshots.get().stream()
                .map(snapshot -> QueryReport.from(snapshot, JdbcDialects.RENDERER, maxSqlCharacters))
                .map(report -> limitPatterns(report, patternLimit)).toArray(QueryReport[]::new);
            InspectWriter writer = switch (configuration.getFormat()) {
                case TEXT -> new TextInspectWriter();
                case HTML -> new HtmlInspectWriter();
                case JSON -> new JsonInspectWriter();
            };
            switch (configuration.getDestination()) {
                case STDOUT -> {
                    operation = Failure.WRITE_REPORT_STDOUT;
                    writeStream(System.out, writer, reports);
                }
                case STDERR -> {
                    operation = Failure.WRITE_REPORT_STDERR;
                    writeStream(System.err, writer, reports);
                }
                case FILE -> {
                    operation = Failure.WRITE_REPORT_FILE;
                    replaceFile(Objects.requireNonNull(file), writer, reports);
                }
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            diagnostics.recordFailure(operation, e);
        }
    }

    /**
     * Uses monotonic window boundaries and a runtime-specific, sortable filename.
     */
    private static final class WindowFiles {
        private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss.SSSSSSSSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
        private final Path file;
        private final String stem;
        private final String extension;
        private final long windowNanos;
        private final UUID runtimeId;
        private final Instant startedAt = Instant.now();
        private final long startedNanos = System.nanoTime();
        private long activeWindow;

        WindowFiles(Path file, long windowNanos, UUID runtimeId) {
            this.file = file;
            this.windowNanos = windowNanos;
            this.runtimeId = runtimeId;
            var name = file.getFileName().toString();
            int dot = name.lastIndexOf('.');
            stem = dot > 0 ? name.substring(0, dot) : name;
            extension = dot > 0 ? name.substring(dot) : "";
        }

        long delayUntilBoundary() {
            long elapsed = System.nanoTime() - startedNanos;
            return elapsed / windowNanos > activeWindow ? 0 : windowNanos - elapsed % windowNanos;
        }

        Path advance() {
            long current = (System.nanoTime() - startedNanos) / windowNanos;
            if (current <= activeWindow) {
                return null;
            }
            var completed = currentFile();
            activeWindow = current;
            return completed;
        }

        Path currentFile() {
            var windowStart = startedAt.plusNanos(activeWindow * windowNanos);
            return file.resolveSibling(stem + "-" + TIME.format(windowStart) + "-" + runtimeId + extension);
        }
    }
}
