package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static io.github.icherg.inspectsql.core.observation.QuerySnapshot.Delivery;
import static io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import static io.github.icherg.inspectsql.core.observation.QuerySnapshot.CountedInspection;

/**
 * Analyzes one source's JDBC observations on a background worker.
 */
public final class QueryMonitor implements AutoCloseable {
    private static final Duration MAX_WAIT = Duration.ofNanos(Long.MAX_VALUE);
    private static final Limits DEFAULT_LIMITS = new Limits(256, 1024, Duration.ofSeconds(5));
    private static final int MAX_INSPECTIONS_PER_PATTERN = 64;
    private final UUID runtimeId;
    private final SqlAnalyzer analyzer;
    private final Limits limits;
    private final Thread worker;
    private final ObservationLog diagnostics;

    private final Object mailbox = new Object();
    private final ArrayDeque<Observation> pending = new ArrayDeque<>();
    // Snapshot copies cannot hold the mailbox lock. The worker acquires statsLock before mailbox.
    private final Object statsLock = new Object();
    private final Map<String, QueryPattern> catalog = new HashMap<>();
    private final Map<String, Statistics> statistics = new HashMap<>();
    private final Map<QueryAnalysis.Reason, Statistics> unavailable = new HashMap<>();
    private final Statistics overflow = new Statistics();
    private boolean accepting = true;
    private boolean stopped;
    private boolean aborted;
    private long accepted;
    private long processed;
    private long dropped;
    private long abandoned;

    /**
     * Uses the supplied diagnostics log and closes it when the monitor stops.
     */
    public QueryMonitor(ObservationLog diagnostics, SqlAnalyzer analyzer) {
        this(diagnostics, analyzer, DEFAULT_LIMITS);
    }

    /**
     * Uses the supplied diagnostics log and limits for a single analyzer.
     */
    public QueryMonitor(ObservationLog diagnostics, SqlAnalyzer analyzer, Limits limits) {
        this.diagnostics = diagnostics;
        this.runtimeId = diagnostics.runtimeId();
        this.analyzer = analyzer;
        if (analyzer == null || limits == null || !limits.isValid()) {
            this.limits = DEFAULT_LIMITS;
            this.worker = null;
            accepting = false;
            stopped = true;
            diagnostics.record(ObservationLog.Code.INVALID_CONFIGURATION);
        }
        else {
            this.limits = limits;
            Thread started;
            try {
                started = Thread.ofPlatform().daemon().name("inspectsql-" + runtimeId).start(this::runWorker);
            } catch (RuntimeException e) {
                started = null;
                accepting = false;
                stopped = true;
                diagnostics.record(ObservationLog.Code.WORKER_FAILED);
            }
            this.worker = started;
        }
    }

    private static <K> Map<K, ExecutionStatistics> copyStatistics(Map<K, Statistics> source) {
        var copy = new HashMap<K, ExecutionStatistics>(source.size());
        source.forEach((key, value) -> copy.put(key, value.snapshot()));
        return copy;
    }

    /**
     * Checks whether the monitor is accepting observations.
     */
    public boolean canObserve() {
        synchronized (mailbox) {
            return accepting;
        }
    }

    /**
     * Records a wrapper failure without sending exception text or SQL to the log.
     */
    public void recordInstrumentationFailure() {
        diagnostics.record(ObservationLog.Code.INSTRUMENTATION_FAILED);
    }

    /**
     * Offers an observation without waiting for queue space or running analysis on this thread.
     */
    public boolean recordExecution(String sql, long elapsedNanos, boolean failed) {
        return recordExecution(sql, elapsedNanos, failed, ExecutionDetails.UNSPECIFIED);
    }

    /** Offers an observation with optional driver outcome details. */
    public boolean recordExecution(String sql, long elapsedNanos, boolean failed, ExecutionDetails details) {
        Objects.requireNonNull(details);
        synchronized (mailbox) {
            if (!accepting) {
                dropped++;
                return false;
            }
            if (elapsedNanos < 0) {
                dropped++;
                diagnostics.record(ObservationLog.Code.INVALID_DURATION);
                return false;
            }
            if (pending.size() >= limits.queueCapacity()) {
                dropped++;
                diagnostics.record(ObservationLog.Code.QUEUE_FULL);
                return false;
            }
            pending.addLast(new Observation(sql, elapsedNanos, failed, Instant.now(), details));
            accepted++;
            mailbox.notifyAll();
            return true;
        }
    }

    /**
     * Waits for observations accepted before this call, up to the supplied deadline.
     */
    public boolean awaitProcessed(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.compareTo(MAX_WAIT) > 0) {
            diagnostics.record(ObservationLog.Code.INVALID_WAIT);
            return false;
        }
        long budget = timeout.toNanos();
        long start = System.nanoTime();
        synchronized (mailbox) {
            long target = accepted;
            while (processed < target && !stopped && !aborted) {
                long remaining = budget - (System.nanoTime() - start);
                if (remaining <= 0) {
                    if (budget > 0) {
                        diagnostics.record(ObservationLog.Code.WAIT_TIMED_OUT);
                    }
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(mailbox, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    diagnostics.record(ObservationLog.Code.WAIT_INTERRUPTED);
                    return false;
                }
            }
            return processed >= target;
        }
    }

    public QuerySnapshot snapshot() {
        synchronized (statsLock) {
            Delivery delivery;
            synchronized (mailbox) {
                delivery = new Delivery(accepted, processed, dropped, abandoned);
            }
            return new QuerySnapshot(
                runtimeId, Instant.now(),
                catalog,
                copyStatistics(statistics),
                copyStatistics(unavailable),
                overflow.executions == 0 ? Optional.empty() : Optional.of(overflow.snapshot()),
                delivery,
                diagnostics.writeFailures());
        }
    }

    /**
     * Stops observation and drains accepted work within the configured shutdown deadline.
     */
    @Override
    public void close() {
        long start = System.nanoTime();
        if (Thread.currentThread() == worker) {
            stopAccepting();
            return;
        }
        try {
            closeWorker();
        } finally {
            long remaining = limits.shutdownTimeout().toNanos() - (System.nanoTime() - start);
            diagnostics.close(Duration.ofNanos(Math.max(0, remaining)));
        }
    }

    private void stopAccepting() {
        synchronized (mailbox) {
            accepting = false;
            mailbox.notifyAll();
        }
    }

    private void closeWorker() {
        synchronized (mailbox) {
            if (aborted || stopped) {
                return;
            }
            accepting = false;
            mailbox.notifyAll();
        }
        try {
            if (worker.join(limits.shutdownTimeout())) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            diagnostics.record(ObservationLog.Code.WORKER_FAILED);
        }
        synchronized (mailbox) {
            if (stopped) {
                return;
            }
            aborted = true;
            discardPending();
        }
        worker.interrupt();
    }

    private void runWorker() {
        try {
            Observation observation;
            while ((observation = take()) != null) {
                var analysis = analyze(observation);
                synchronized (statsLock) {
                    synchronized (mailbox) {
                        if (aborted) {
                            return;
                        }
                        aggregate(observation, analysis);
                        processed++;
                        mailbox.notifyAll();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            diagnostics.record(ObservationLog.Code.WORKER_FAILED);
        } finally {
            synchronized (mailbox) {
                accepting = false;
                stopped = true;
                discardPending();
            }
        }
    }

    private Observation take() throws InterruptedException {
        synchronized (mailbox) {
            while (pending.isEmpty() && accepting) {
                mailbox.wait();
            }
            return pending.pollFirst();
        }
    }

    private void discardPending() {
        long newlyAbandoned = accepted - processed - abandoned;
        if (newlyAbandoned > 0) {
            diagnostics.record(ObservationLog.Code.OBSERVATIONS_ABANDONED, newlyAbandoned);
            abandoned += newlyAbandoned;
        }
        pending.clear();
        mailbox.notifyAll();
    }

    private QueryAnalysis analyze(Observation observation) {
        try {
            var result = analyzer.analyze(observation.sql());
            if (result != null) {
                return result;
            }
        } catch (RuntimeException e) {
            // Custom analyzers can fail. Keep only a diagnostic code.
        }
        return new QueryAnalysis.Unavailable(QueryAnalysis.Reason.ANALYSIS_FAILED);
    }

    private void aggregate(Observation observation, QueryAnalysis analysis) {
        if (analysis instanceof QueryAnalysis.Available(QueryPattern pattern, List<QueryAnalysis.Inspection> inspections, int inspectorFailures)) {
            if (inspectorFailures > 0) {
                diagnostics.record(ObservationLog.Code.INSPECTOR_FAILED, inspectorFailures);
            }
            var stats = statistics.get(pattern.id());
            if (stats == null) {
                if (statistics.size() >= limits.maxQueryGroups()) {
                    overflow.add(observation);
                    diagnostics.record(ObservationLog.Code.CATALOG_FULL);
                    return;
                }
                catalog.put(pattern.id(), pattern);
                stats = new Statistics();
                statistics.put(pattern.id(), stats);
            }
            stats.add(observation);
            stats.addInspections(inspections);
        }
        else
            if (analysis instanceof QueryAnalysis.Unavailable(QueryAnalysis.Reason reason)) {
                unavailable.computeIfAbsent(reason, ignored -> new Statistics()).add(observation);
                diagnostics.record(switch (reason) {
                    case NO_SQL -> ObservationLog.Code.NO_SQL;
                    case DIALECT_NOT_REGISTERED -> ObservationLog.Code.DIALECT_NOT_REGISTERED;
                    case UNSUPPORTED_SQL -> ObservationLog.Code.UNSUPPORTED_SQL;
                    case NORMALIZATION_UNAVAILABLE -> ObservationLog.Code.NORMALIZATION_UNAVAILABLE;
                    case ANALYSIS_FAILED -> ObservationLog.Code.ANALYSIS_FAILED;
                });
            }
    }

    public record Limits(int queueCapacity, int maxQueryGroups, Duration shutdownTimeout) {
        private boolean isValid() {
            return queueCapacity > 0 && maxQueryGroups > 0 && shutdownTimeout != null
                && !shutdownTimeout.isNegative() && !shutdownTimeout.isZero() && shutdownTimeout.compareTo(MAX_WAIT) <= 0;
        }
    }

    private record Observation(String sql, long elapsedNanos, boolean failed, Instant completedAt, ExecutionDetails details) {
    }

    private static final class Statistics {
        private Map<QueryAnalysis.Inspection, Long> inspectionCounts = Map.of();
        private long omittedInspectionOccurrences;
        private long executions;
        private long failures;
        private long totalNanos;
        private long minNanos = Long.MAX_VALUE;
        private long maxNanos;
        private long batchExecutions;
        private long batchEntries;
        private ExecutionDetails.UpdateCounts updateCounts = ExecutionDetails.UpdateCounts.NONE;
        private Instant first;
        private Instant last;

        private void add(Observation observation) {
            executions++;
            if (observation.failed()) {
                failures++;
            }
            totalNanos += observation.elapsedNanos();
            minNanos = Math.min(minNanos, observation.elapsedNanos());
            maxNanos = Math.max(maxNanos, observation.elapsedNanos());
            var details = observation.details();
            if (details.kind().isBatch()) {
                batchExecutions++;
                batchEntries += details.batchEntries();
            }
            if (details.updateCounts() != ExecutionDetails.UpdateCounts.NONE) {
                updateCounts = updateCounts.plus(details.updateCounts());
            }
            if (first == null || first.isAfter(observation.completedAt())) {
                first = observation.completedAt();
            }
            if (last == null || last.isBefore(observation.completedAt())) {
                last = observation.completedAt();
            }
        }

        private void addInspections(List<QueryAnalysis.Inspection> inspections) {
            if (inspections.isEmpty()) {
                return;
            }
            if (inspectionCounts.isEmpty()) {
                inspectionCounts = new LinkedHashMap<>();
            }
            // Count executions rather than duplicate findings within one execution.
            for (var inspection : new LinkedHashSet<>(inspections)) {
                var executions = inspectionCounts.get(inspection);
                if (executions != null) {
                    inspectionCounts.put(inspection, executions + 1);
                } else if (inspectionCounts.size() < MAX_INSPECTIONS_PER_PATTERN) {
                    inspectionCounts.put(inspection, 1L);
                } else {
                    omittedInspectionOccurrences++;
                }
            }
        }

        private ExecutionStatistics snapshot() {
            var inspections = new ArrayList<CountedInspection>(inspectionCounts.size());
            inspectionCounts.forEach((inspection, count) -> inspections.add(new CountedInspection(inspection, count)));
            return new ExecutionStatistics(executions, failures, totalNanos, minNanos, maxNanos, first, last,
                inspections, omittedInspectionOccurrences, batchExecutions, batchEntries, updateCounts);
        }
    }
}
