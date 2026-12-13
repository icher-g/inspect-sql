package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static io.github.icherg.inspectsql.core.observation.QuerySnapshot.*;

/**
 * Analyzes one source's JDBC observations on a background worker.
 */
public final class QueryMonitor implements AutoCloseable {
    private static final Duration MAX_WAIT = Duration.ofNanos(Long.MAX_VALUE);
    private static final Limits DEFAULT_LIMITS = new Limits(256, 1024, Duration.ofSeconds(5));
    private static final int MAX_INSPECTIONS_PER_PATTERN = 64;
    private final UUID runtimeId;
    private final SqlAnalyzer analyzer;
    private final String analysisRevision;
    private final Limits limits;
    private final EventLimits eventLimits;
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
    private final ArrayDeque<ExecutionEvent> events = new ArrayDeque<>();
    private long evictedEvents;
    private boolean accepting = true;
    private boolean stopped;
    private boolean aborted;
    private long accepted;
    private long processed;
    private long dropped;
    private long abandoned;

    /**
     * Uses the supplied diagnostics log and limits for a single analyzer.
     * The monitor closes the diagnostics log when it stops.
     */
    public QueryMonitor(ObservationLog diagnostics, SqlAnalyzer analyzer, Limits limits, EventLimits eventLimits) {
        this.diagnostics = diagnostics;
        this.runtimeId = diagnostics.runtimeId();
        this.analyzer = analyzer;
        this.analysisRevision = analysisRevision(analyzer);
        this.eventLimits = Objects.requireNonNull(eventLimits);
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

    public static QueryMonitor withEvents(ObservationLog diagnostics, SqlAnalyzer analyzer, EventLimits eventLimits) {
        return new QueryMonitor(diagnostics, analyzer, DEFAULT_LIMITS, eventLimits);
    }

    private static String analysisRevision(SqlAnalyzer analyzer) {
        if (analyzer != null) {
            try {
                return analyzer.analysisRevision().filter(revision -> !revision.isBlank()).orElse(null);
            } catch (RuntimeException | LinkageError e) {
                // A custom analyzer can still process observations without a revision.
            }
        }
        return null;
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
                overflow.invocations.count == 0 ? null : overflow.snapshot(),
                delivery,
                diagnostics.writeFailures(),
                diagnostics.sourceId(),
                analysisRevision,
                List.copyOf(events),
                evictedEvents);
        }
    }

    /**
     * Stops observation and drains accepted work within the configured shutdown deadline.
     */
    @Override
    public void close() {
        closeWithin(limits.shutdownTimeout());
    }

    /**
     * Stops and drains this monitor within the supplied shutdown budget.
     */
    public void closeWithin(Duration timeout) {
        long start = System.nanoTime();
        stopAccepting();
        if (Thread.currentThread() == worker) {
            return;
        }
        try {
            closeWorker(timeout);
        } finally {
            long remaining = timeout.toNanos() - (System.nanoTime() - start);
            diagnostics.close(Duration.ofNanos(Math.max(0, remaining)));
        }
    }

    /**
     * Stops admitting work while the worker continues to drain the queue.
     */
    public void stopAccepting() {
        synchronized (mailbox) {
            accepting = false;
            mailbox.notifyAll();
        }
    }

    private void closeWorker(Duration timeout) {
        synchronized (mailbox) {
            if (aborted || stopped) {
                return;
            }
        }
        try {
            if (worker.join(timeout)) {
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
                    retainEvent(observation, null, null, true);
                    return;
                }
                catalog.put(pattern.id(), pattern);
                stats = new Statistics();
                statistics.put(pattern.id(), stats);
            }
            stats.add(observation);
            stats.addInspections(inspections);
            retainEvent(observation, pattern.id(), null, false);
        }
        else
            if (analysis instanceof QueryAnalysis.Unavailable(QueryAnalysis.Reason reason)) {
                unavailable.computeIfAbsent(reason, ignored -> new Statistics()).add(observation);
                retainEvent(observation, null, reason, false);
                diagnostics.record(switch (reason) {
                    case NO_SQL -> ObservationLog.Code.NO_SQL;
                    case DIALECT_NOT_REGISTERED -> ObservationLog.Code.DIALECT_NOT_REGISTERED;
                    case UNSUPPORTED_SQL -> ObservationLog.Code.UNSUPPORTED_SQL;
                    case NORMALIZATION_UNAVAILABLE -> ObservationLog.Code.NORMALIZATION_UNAVAILABLE;
                    case ANALYSIS_FAILED -> ObservationLog.Code.ANALYSIS_FAILED;
                });
            }
    }

    private void retainEvent(Observation observation, String patternId, QueryAnalysis.Reason unavailable, boolean catalogOverflow) {
        boolean slow = observation.elapsedNanos() >= eventLimits.slowThreshold().toNanos();
        if (!slow && !observation.failed()) {
            return;
        }
        if (events.size() == eventLimits.capacity()) {
            events.removeFirst();
            evictedEvents++;
        }
        var details = observation.details();
        events.addLast(new ExecutionEvent(observation.completedAt(), patternId,
            unavailable, catalogOverflow, observation.elapsedNanos(), observation.failed(), slow,
            details.kind(), details.sqlState(), details.vendorCode()));
    }

    public record EventLimits(int capacity, Duration slowThreshold) {
        public EventLimits {
            if (capacity <= 0 || slowThreshold.isZero() || slowThreshold.isNegative() || slowThreshold.compareTo(MAX_WAIT) > 0) {
                throw new IllegalArgumentException("Invalid notable event retention settings");
            }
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

    private static final class InvocationTotals {
        private long count;
        private long failures;
        private long totalNanos;
        private long minNanos = Long.MAX_VALUE;
        private long maxNanos;

        private void add(Observation observation) {
            count++;
            if (observation.failed()) {
                failures++;
            }
            totalNanos += observation.elapsedNanos();
            minNanos = Math.min(minNanos, observation.elapsedNanos());
            maxNanos = Math.max(maxNanos, observation.elapsedNanos());
        }

        private InvocationStatistics snapshot() {
            return new InvocationStatistics(count, failures, totalNanos, minNanos, maxNanos);
        }
    }

    private static final class Statistics {
        private final InvocationTotals invocations = new InvocationTotals();
        private final InvocationTotals batchInvocations = new InvocationTotals();
        private Map<QueryAnalysis.Inspection, Long> inspectionCounts = Map.of();
        private long omittedInspectionOccurrences;
        private long batchEntries;
        private long unreportedBatchEntries;
        private UpdateCounts batchUpdateCounts = UpdateCounts.NONE;
        private UpdateCounts updateCounts = UpdateCounts.NONE;
        private Instant first;
        private Instant last;

        private void add(Observation observation) {
            invocations.add(observation);
            var details = observation.details();
            var counts = details.updateCounts();
            if (details.kind().isBatch()) {
                batchInvocations.add(observation);
                batchEntries += details.batchEntries();
                unreportedBatchEntries += Math.max(0, details.batchEntries() - counts.known() - counts.unknownSuccess() - counts.failed());
                if (counts != UpdateCounts.NONE) {
                    batchUpdateCounts = batchUpdateCounts.plus(counts);
                }
            }
            if (counts != UpdateCounts.NONE) {
                updateCounts = updateCounts.plus(counts);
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
                }
                else
                    if (inspectionCounts.size() < MAX_INSPECTIONS_PER_PATTERN) {
                        inspectionCounts.put(inspection, 1L);
                    }
                    else {
                        omittedInspectionOccurrences++;
                    }
            }
        }

        private ExecutionStatistics snapshot() {
            var inspections = new ArrayList<CountedInspection>(inspectionCounts.size());
            inspectionCounts.forEach((inspection, count) -> inspections.add(new CountedInspection(inspection, count)));
            var batchOutcome = batchInvocations.count == 0
                ? null
                : new BatchOutcome(batchInvocations.snapshot(), batchEntries, unreportedBatchEntries, batchUpdateCounts);
            return new ExecutionStatistics(invocations.snapshot(), first, last,
                new InspectionStatistics(inspections, omittedInspectionOccurrences), updateCounts, batchOutcome);
        }
    }
}
