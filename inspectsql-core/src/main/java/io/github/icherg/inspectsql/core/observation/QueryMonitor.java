package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis.Reason;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static io.github.icherg.inspectsql.core.observation.QuerySnapshot.*;

/**
 * Analyzes one source's JDBC observations on a background worker.
 */
public final class QueryMonitor implements AutoCloseable {
    private final UUID runtimeId;
    private final SqlAnalyzer analyzer;
    private final String analysisRevision;
    private final ObservationLimits limits;
    private final EventLimits eventLimits;
    private final @Nullable EventLogger eventLogger;
    private final Thread worker;
    private final ObservationLog diagnostics;
    private final PreparedTemplateCache preparedCache;

    private final Object mailbox = new Object();
    private final ArrayDeque<Observation> pending = new ArrayDeque<>();
    // Snapshot copies cannot hold the mailbox lock. The worker acquires statsLock before mailbox.
    private final Object statsLock = new Object();
    private final Map<String, QueryPattern> catalog = new HashMap<>();
    private final Map<String, Statistics> statistics = new HashMap<>();
    private final Map<Reason, Statistics> unavailable = new HashMap<>();
    private final Statistics overflow = new Statistics();
    private final ArrayDeque<ExecutionEvent> events = new ArrayDeque<>();
    private long evictedEvents;
    private long suppressedEventLogs;
    private boolean accepting = true;
    private boolean stopped;
    private boolean aborted;
    private long accepted;
    private long processed;
    private long dropped;
    private long abandoned;

    private QueryMonitor(Builder builder) {
        this.diagnostics = builder.diagnostics;
        this.runtimeId = diagnostics.runtimeId();
        this.analyzer = builder.analyzer;
        this.analysisRevision = analysisRevision(analyzer, diagnostics);
        this.eventLimits = builder.eventLimits;
        this.eventLogger = builder.eventLogger;
        var observationLimits = builder.observationLimits;
        if (observationLimits == null || !observationLimits.isValid()) {
            this.limits = Configuration.defaults().getObservationLimits();
            this.preparedCache = new PreparedTemplateCache(0);
            this.worker = null;
            accepting = false;
            stopped = true;
            diagnostics.record(ObservationLog.Code.INVALID_CONFIGURATION);
        }
        else {
            this.limits = observationLimits;
            this.preparedCache = new PreparedTemplateCache(builder.cachePreparedAnalysis ? limits.maxPreparedCacheEntries() : 0);
            boolean cacheAnalysis = builder.cacheAnalysis;
            Thread started;
            try {
                started = Thread.ofPlatform().daemon().name("inspectsql-" + runtimeId).start(() -> runWorker(cacheAnalysis));
            } catch (RuntimeException e) {
                started = null;
                accepting = false;
                stopped = true;
                diagnostics.recordFailure(Failure.START_OBSERVATION_WORKER, e);
            }
            this.worker = started;
        }
    }

    /**
     * Configures a monitor that owns the supplied diagnostics log.
     */
    public static Builder builder(ObservationLog diagnostics, SqlAnalyzer analyzer) {
        return new Builder(diagnostics, analyzer);
    }

    private static String analysisRevision(SqlAnalyzer analyzer, ObservationLog diagnostics) {
        try {
            return analyzer.analysisRevision().filter(revision -> !revision.isBlank()).orElse(null);
        } catch (RuntimeException | LinkageError e) {
            diagnostics.recordFailure(Failure.READ_ANALYSIS_REVISION, e);
            return null;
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

    public void recordFailure(Failure operation, Throwable error) {
        diagnostics.recordFailure(operation, error);
    }

    /**
     * Offers an observation without waiting for queue space or running analysis on this thread.
     */
    public boolean recordExecution(@Nullable String sql, long elapsedNanos, boolean failed, ExecutionDetails details) {
        return recordExecution(sql, false, elapsedNanos, failed, details);
    }

    /**
     * Offers an execution of the SQL template originally supplied to a prepared statement.
     */
    public boolean recordPreparedExecution(@Nullable String template, long elapsedNanos, boolean failed, ExecutionDetails details) {
        return recordExecution(template, true, elapsedNanos, failed, details);
    }

    private boolean recordExecution(@Nullable String sql, boolean prepared, long elapsedNanos, boolean failed, ExecutionDetails details) {
        if (exceedsSqlLimit(sql)) {
            return recordOversizedExecution(elapsedNanos, failed, details);
        }
        return enqueue(sql, prepared, false, elapsedNanos, failed, details);
    }

    /**
     * Checks whether the SQL is too large to retain for observation.
     */
    public boolean exceedsSqlLimit(@Nullable String sql) {
        return sql != null && sql.length() > limits.maxSqlCharacters();
    }

    /**
     * Records an oversized statement's JDBC outcome without retaining its text.
     */
    public boolean recordOversizedExecution(long elapsedNanos, boolean failed, ExecutionDetails details) {
        return enqueue(null, false, true, elapsedNanos, failed, details);
    }

    private boolean enqueue(@Nullable String sql, boolean prepared, boolean oversized, long elapsedNanos, boolean failed, ExecutionDetails details) {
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
            pending.addLast(new Observation(sql, prepared, oversized, elapsedNanos, failed, Instant.now(), details));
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
                runtimeId,
                Instant.now(),
                catalog,
                copyStatistics(statistics),
                copyStatistics(unavailable),
                overflow.invocations.count == 0 ? null : overflow.snapshot(),
                delivery,
                diagnostics.writeFailures(),
                diagnostics.sourceId(),
                analysisRevision,
                List.copyOf(events),
                evictedEvents,
                suppressedEventLogs,
                preparedCache.snapshot()
            );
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
            diagnostics.recordFailure(Failure.WAIT_FOR_OBSERVATION_WORKER, e);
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

    private void runWorker(boolean cacheAnalysis) {
        try {
            var workerAnalyzer = cacheAnalysis
                ? analyzer.withCache(limits.maxCacheEntries(), limits.maxCachedSqlCharacters(), () -> diagnostics.record(ObservationLog.Code.ANALYSIS_CACHE_EVICTED))
                : analyzer;
            Observation observation;
            while ((observation = take()) != null) {
                var template = preparedCache.key(observation, limits.maxCachedSqlCharacters());
                var cached = template == null ? null : preparedCache.find(template);
                var analysis = cached == null ? analyze(observation, workerAnalyzer) : cached;
                ExecutionEvent event;
                synchronized (statsLock) {
                    synchronized (mailbox) {
                        if (aborted) {
                            return;
                        }
                        event = aggregate(observation, analysis);
                        processed++;
                    }
                    if (template != null) {
                        preparedCache.record(template, cached != null, analysis);
                    }
                }
                if (event != null && eventLogger != null) {
                    logEvent(eventLogger, event);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            diagnostics.recordFailure(Failure.RUN_OBSERVATION_WORKER, e);
        } finally {
            synchronized (statsLock) {
                preparedCache.clear();
                synchronized (mailbox) {
                    accepting = false;
                    stopped = true;
                    discardPending();
                }
            }
            diagnostics.close(Duration.ZERO);
        }
    }

    private void logEvent(EventLogger logger, ExecutionEvent event) {
        // The application logging backend can block or call back into the driver.
        try {
            if (!logger.log(runtimeId, diagnostics.sourceId(), event)) {
                synchronized (statsLock) {
                    suppressedEventLogs++;
                }
            }
        } catch (RuntimeException | LinkageError e) {
            diagnostics.recordFailure(Failure.WRITE_EVENT_LOG, e);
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

    private @Nullable QueryAnalysis analyze(Observation observation, SqlAnalyzer workerAnalyzer) {
        if (observation.oversized()) {
            return new QueryAnalysis.Unavailable(Reason.SQL_TOO_LARGE);
        }
        try {
            var result = workerAnalyzer.analyze(observation.sql());
            if (result == null) {
                diagnostics.record(ObservationLog.Code.ANALYSIS_FAILED);
            }
            return result;
        } catch (RuntimeException | LinkageError e) {
            diagnostics.recordFailure(Failure.ANALYZE_STATEMENT, e);
            return null;
        }
    }

    private @Nullable ExecutionEvent aggregate(Observation observation, @Nullable QueryAnalysis analysis) {
        if (analysis instanceof QueryAnalysis.Available(QueryPattern pattern, List<QueryAnalysis.Inspection> inspections, int inspectorFailures)) {
            if (inspectorFailures > 0) {
                diagnostics.record(ObservationLog.Code.INSPECTOR_FAILED, inspectorFailures);
            }
            var stats = statistics.get(pattern.id());
            if (stats == null) {
                if (statistics.size() >= limits.maxQueryGroups()) {
                    overflow.add(observation);
                    diagnostics.record(ObservationLog.Code.CATALOG_FULL);
                    return retainEvent(observation, null, null, true);
                }
                catalog.put(pattern.id(), pattern);
                stats = new Statistics();
                statistics.put(pattern.id(), stats);
            }
            stats.add(observation);
            stats.addInspections(inspections, limits.maxInspectionsPerPattern());
            return retainEvent(observation, pattern.id(), null, false);
        }
        var reason = analysis == null ? Reason.ANALYSIS_FAILED : ((QueryAnalysis.Unavailable) analysis).reason();
        unavailable.computeIfAbsent(reason, ignored -> new Statistics()).add(observation);
        if (analysis != null) {
            diagnostics.record(switch (reason) {
                case NO_SQL -> ObservationLog.Code.NO_SQL;
                case SQL_TOO_LARGE -> ObservationLog.Code.SQL_TOO_LARGE;
                case DIALECT_NOT_REGISTERED -> ObservationLog.Code.DIALECT_NOT_REGISTERED;
                case UNSUPPORTED_SQL -> ObservationLog.Code.UNSUPPORTED_SQL;
                case NORMALIZATION_UNAVAILABLE -> ObservationLog.Code.NORMALIZATION_UNAVAILABLE;
                case ANALYSIS_FAILED -> ObservationLog.Code.ANALYSIS_FAILED;
            });
        }
        return retainEvent(observation, null, reason, false);
    }

    private @Nullable ExecutionEvent retainEvent(Observation observation, @Nullable String patternId, @Nullable Reason unavailable, boolean catalogOverflow) {
        boolean slow = observation.elapsedNanos() >= eventLimits.slowThreshold().toNanos();
        if (!slow && !observation.failed()) {
            return null;
        }
        if (events.size() == eventLimits.capacity()) {
            events.removeFirst();
            evictedEvents++;
        }
        var details = observation.details();
        var event = new ExecutionEvent(observation.completedAt(), patternId,
            unavailable, catalogOverflow, observation.elapsedNanos(), observation.failed(), slow,
            details.kind(), details.sqlState(), details.vendorCode());
        events.addLast(event);
        return event;
    }

    public static final class Builder {
        private final ObservationLog diagnostics;
        private final SqlAnalyzer analyzer;
        private @Nullable ObservationLimits observationLimits = Configuration.defaults().getObservationLimits();
        private EventLimits eventLimits = Configuration.defaults().getEventLimits();
        private @Nullable EventLogger eventLogger;
        private boolean cacheAnalysis;
        private boolean cachePreparedAnalysis;

        private Builder(ObservationLog diagnostics, SqlAnalyzer analyzer) {
            this.diagnostics = Objects.requireNonNull(diagnostics);
            this.analyzer = Objects.requireNonNull(analyzer);
        }

        public Builder observationLimits(@Nullable ObservationLimits limits) {
            this.observationLimits = limits;
            return this;
        }

        public Builder eventLimits(EventLimits limits) {
            this.eventLimits = Objects.requireNonNull(limits);
            return this;
        }

        public Builder eventLogger(@Nullable EventLogger logger) {
            this.eventLogger = logger;
            return this;
        }

        /**
         * Enables reuse of inspection results by normalized pattern when the analyzer supports it.
         */
        public Builder cacheAnalysis(boolean enabled) {
            this.cacheAnalysis = enabled;
            return this;
        }

        /**
         * Enables reuse of complete prepared-template analysis for a deterministic analyzer with fixed settings.
         */
        public Builder cachePreparedAnalysis(boolean enabled) {
            this.cachePreparedAnalysis = enabled;
            return this;
        }

        public QueryMonitor build() {
            return new QueryMonitor(this);
        }
    }

    private record Observation(@Nullable String sql, boolean prepared, boolean oversized, long elapsedNanos, boolean failed, Instant completedAt, ExecutionDetails details) {
    }

    private static final class PreparedTemplateCache {
        // Only the worker accesses entries. Entry count and metrics are published under statsLock.
        private final LinkedHashMap<String, QueryAnalysis.Available> entries = new LinkedHashMap<>(16, 0.75f, true);
        private final int capacity;
        private long hits;
        private long misses;
        private long evictions;
        private long retainedSqlCharacters;

        private PreparedTemplateCache(int capacity) {
            this.capacity = capacity;
        }

        private @Nullable String key(Observation observation, int maxSqlCharacters) {
            var sql = observation.sql();
            return capacity > 0 && observation.prepared() && sql != null && sql.length() <= maxSqlCharacters ? sql : null;
        }

        private QueryAnalysis.@Nullable Available find(String template) {
            return entries.get(template);
        }

        private void record(String template, boolean hit, @Nullable QueryAnalysis analysis) {
            if (hit) {
                hits++;
                return;
            }
            misses++;
            if (analysis instanceof QueryAnalysis.Available available && available.inspectorFailures() == 0) {
                if (entries.size() == capacity) {
                    retainedSqlCharacters -= entries.pollFirstEntry().getKey().length();
                    evictions++;
                }
                entries.put(template, available);
                retainedSqlCharacters += template.length();
            }
        }

        private PreparedCache snapshot() {
            return new PreparedCache(hits, misses, evictions, entries.size(), retainedSqlCharacters);
        }

        private void clear() {
            entries.clear();
            retainedSqlCharacters = 0;
        }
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

        private void addInspections(List<QueryAnalysis.Inspection> inspections, int maxInspections) {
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
                    if (inspectionCounts.size() < maxInspections) {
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
