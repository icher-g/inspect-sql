package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.DialectProfile;
import io.github.icherg.inspectsql.core.analysis.InspectionResult;
import io.github.icherg.inspectsql.core.analysis.Parsers;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryAnalyzer;
import io.github.icherg.inspectsql.core.analysis.QueryInspector;
import io.github.icherg.inspectsql.core.analysis.QueryPattern;
import io.github.icherg.inspectsql.core.analysis.SqlAnalyzer;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails.Kind;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.BatchOutcome;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.InvocationStatistics;
import io.sqm.core.Statement;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class QueryMonitorTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final ExecutionDetails QUERY_DETAILS = new ExecutionDetails(Kind.QUERY, null, null, 0, UpdateCounts.NONE);
    @TempDir
    Path logDirectory;

    private final QueryAnalyzer analyzer = new QueryAnalyzer(
        new DialectProfile(SqlDialectId.POSTGRESQL, "18.0"),
        new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new)));

    @Test
    void dropsWhenQueueIsFullWhileAnalysisStaysOnWorker() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        SqlAnalyzer blockingAnalyzer = sql -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            await(release);
            return analyzer.analyze(sql);
        };
        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("diagnostics.log")), blockingAnalyzer).observationLimits(new ObservationLimits(1, 4, WAIT)).build()) {
            try {
                assertTrue(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
                assertTrue(entered.await(WAIT.toNanos(), TimeUnit.NANOSECONDS));
                assertNotSame(Thread.currentThread(), worker.get());
                assertEquals(0, monitor.snapshot().delivery().processed());
                assertTimeoutPreemptively(WAIT, () -> {
                    assertTrue(monitor.recordExecution("SELECT 2", 20, true, QUERY_DETAILS));
                    assertFalse(monitor.recordExecution("SELECT 3", 30, false, QUERY_DETAILS));
                });
            } finally {
                release.countDown();
            }

            awaitObservations(monitor);
            var snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(2, 2, 1, 0), snapshot.delivery());
            assertEquals(1, snapshot.catalog().size());
            var stats = snapshot.statistics().values().iterator().next();
            assertEquals(2, stats.executions());
            assertEquals(1, stats.failures());
            assertEquals(30, stats.totalNanos());
            assertEquals(10, stats.minNanos());
            assertEquals(20, stats.maxNanos());
            assertEquals(15, stats.averageNanos());
        }
    }

    @Test
    void boundsGroupsAndPreservesUnavailableObservations() {
        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("diagnostics.log")), analyzer).observationLimits(new ObservationLimits(4, 1, WAIT)).build()) {
            assertTrue(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("SELECT 1, 2", 20, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("CREATE TABLE example (id int)", 30, false, QUERY_DETAILS));
            awaitObservations(monitor);
            var snapshot = monitor.snapshot();

            assertEquals(1, snapshot.catalog().size());
            assertEquals(1, snapshot.statistics().size());
            var overflow = snapshot.overflow();
            assertNotNull(overflow);
            assertEquals(20, overflow.totalNanos());
            assertEquals(30, snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).totalNanos());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.catalog().clear());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.statistics().clear());

            assertTrue(monitor.recordExecution("SELECT 1", 40, false, QUERY_DETAILS));
            monitor.close();
            assertEquals(1, snapshot.statistics().values().iterator().next().executions());
            assertEquals(2, monitor.snapshot().statistics().values().iterator().next().executions());
        }
    }

    @Test
    void retainsBoundedStatisticsAndEventsDuringDistinctQueryChurn() {
        var sample = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze("SELECT 1")).pattern();
        var limits = new ObservationLimits(8, 4, WAIT);
        var events = new EventLimits(5, Duration.ofNanos(1));
        SqlAnalyzer distinctQueries = sql -> new QueryAnalysis.Available(new QueryPattern(sql, sample.dialect(), sample.statement(), false));
        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("churn.log")), distinctQueries).observationLimits(limits).eventLimits(events).build()) {
            int submitted = 0;
            for (int batch = 0; batch < 32; batch++) {
                for (int i = 0; i < limits.queueCapacity(); i++) {
                    assertTrue(monitor.recordExecution("query-" + submitted++, 10, false, QUERY_DETAILS));
                }
                awaitObservations(monitor);
            }
            assertTrue(monitor.recordExecution("query-0", 10, true, QUERY_DETAILS));
            monitor.close();

            var snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(submitted + 1, submitted + 1, 0, 0), snapshot.delivery());
            assertEquals(4, snapshot.catalog().size());
            assertEquals(snapshot.catalog().keySet(), snapshot.statistics().keySet());
            assertEquals(2, snapshot.statistics().get("query-0").executions());
            assertEquals(1, snapshot.statistics().get("query-0").failures());
            assertEquals(submitted - 4, snapshot.overflow().executions());
            assertEquals(events.capacity(), snapshot.events().size());
            assertEquals(submitted + 1 - events.capacity(), snapshot.evictedEvents());
            assertEquals("query-0", snapshot.events().getLast().patternId());
            for (var event : snapshot.events().subList(0, events.capacity() - 1)) {
                assertTrue(event.catalogOverflow());
                assertNull(event.patternId());
            }
        }
    }

    @Test
    void cachesSuccessfulPreparedTemplatesByExactSqlAndEvictsTheLeastRecentlyUsed() throws Exception {
        var configuration = Configuration.of(Map.of(
            "inspectsql.observation.max-prepared-cache-entries", "2",
            "inspectsql.observation.max-cached-sql-characters", "12"
        ));
        var first = "SELECT 1";
        var second = "SELECT 10";
        var third = "SELECT 100";
        var tooLong = "SELECT 1234567890";
        var unavailable = "SELECT FROM";
        var partial = "SELECT 2";
        var analyzed = new ArrayList<String>();
        SqlAnalyzer counting = sql -> {
            analyzed.add(sql);
            if (sql.equals(unavailable)) {
                return new QueryAnalysis.Unavailable(QueryAnalysis.Reason.UNSUPPORTED_SQL);
            }
            var analysis = analyzer.analyze(sql);
            if (sql.equals(partial) && analysis instanceof QueryAnalysis.Available available) {
                return new QueryAnalysis.Available(available.pattern(), List.of(), 1);
            }
            return analysis;
        };

        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("prepared-cache.log")), counting)
            .observationLimits(configuration.getObservationLimits())
            .cachePreparedAnalysis(true)
            .build()) {
            for (var sql : List.of(first, second, first, third, first, second, tooLong, tooLong, unavailable, unavailable, partial, partial)) {
                assertTrue(monitor.recordPreparedExecution(sql, 10, false, QUERY_DETAILS));
            }
            assertTrue(monitor.recordExecution(first, 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution(first, 10, false, QUERY_DETAILS));
            awaitObservations(monitor);

            var snapshot = monitor.snapshot();
            assertEquals(List.of(first, second, third, second, tooLong, tooLong, unavailable, unavailable, partial, partial, first, first), analyzed);
            assertEquals(new QuerySnapshot.Delivery(14, 14, 0, 0), snapshot.delivery());
            assertEquals(new QuerySnapshot.PreparedCache(2, 8, 2, 2, first.length() + second.length()), snapshot.preparedCache());
            monitor.close();
            assertEquals(new QuerySnapshot.PreparedCache(2, 8, 2, 0, 0), monitor.snapshot().preparedCache());
        }
    }

    @Test
    void cachesNormalizedInspectionsWithLeastRecentlyUsedEviction() throws Exception {
        var calls = new AtomicInteger();
        var path = logDirectory.resolve("cache.log");
        var configuration = Configuration.of(Map.of(
            "inspectsql.observation.max-cache-entries", "2",
            "inspectsql.observation.max-cached-sql-characters", "20"
        ));
        var inspector = new QueryInspector() {
            @Override
            public String id() {
                return "counting-inspector";
            }

            @Override
            public boolean supportsNormalizedStatement() {
                return true;
            }

            @Override
            public List<InspectionResult> inspect(Statement statement) {
                calls.incrementAndGet();
                return List.of();
            }
        };
        var countingAnalyzer = new QueryAnalyzer(
            new DialectProfile(SqlDialectId.POSTGRESQL, "18.0"),
            new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new)),
            List.of(inspector)
        );
        var statements = List.of(
            "SELECT 1",
            "SELECT 1 + 1",
            "CREATE TABLE unsupported (id int)",
            "CREATE TABLE unsupported (id int)",
            "SELECT 2",
            "SELECT 1 * 1",
            "SELECT 3",
            "SELECT 2 + 2",
            "SELECT 'uncached literal'",
            "SELECT 'uncached literal'"
        );
        try (var monitor = QueryMonitor.builder(log(path), countingAnalyzer).observationLimits(configuration.getObservationLimits()).cacheAnalysis(true).build()) {
            for (var sql : statements) {
                assertTrue(monitor.recordExecution(sql, 10, false, QUERY_DETAILS));
            }
            monitor.close();

            var snapshot = monitor.snapshot();
            assertEquals(6, calls.get());
            assertEquals(2, snapshot.unavailable().get(QueryAnalysis.Reason.UNSUPPORTED_SQL).executions());
            assertEquals(List.of(1L, 2L, 5L), snapshot.statistics().values().stream().map(QuerySnapshot.ExecutionStatistics::executions).sorted().toList());
        }
        var diagnostics = Files.readString(path);
        assertTrue(diagnostics.contains("INFO ANALYSIS_CACHE_EVICTED"), diagnostics);
        assertFalse(diagnostics.contains("uncached literal"), diagnostics);
    }

    @Test
    void separatesBatchOutcomesFromIndividualExecutionsOfTheSamePattern() {
        String sql = "UPDATE example SET value = 1";
        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("diagnostics.log")), analyzer).build()) {
            assertTrue(monitor.recordExecution(sql, 10, false,
                new ExecutionDetails(Kind.UPDATE, null, null, 0, new UpdateCounts(7, 1, 0, 0))));
            assertTrue(monitor.recordExecution(sql, 20, true,
                new ExecutionDetails(Kind.UPDATE, "23505", 0, 0, UpdateCounts.NONE)));
            awaitObservations(monitor);
            var before = monitor.snapshot().statistics().values().iterator().next();
            assertNull(before.batchOutcome());

            assertTrue(monitor.recordExecution(sql, 40, false,
                new ExecutionDetails(Kind.BATCH, null, null, 2, new UpdateCounts(2, 1, 1, 0))));
            assertTrue(monitor.recordExecution(sql, 60, true,
                new ExecutionDetails(Kind.LARGE_BATCH, "23505", 0, 3, new UpdateCounts(0, 1, 0, 1))));
            awaitObservations(monitor);

            var stats = monitor.snapshot().statistics().values().iterator().next();
            assertEquals(4, stats.executions());
            assertEquals(2, stats.failures());
            assertEquals(130, stats.totalNanos());
            assertEquals(new InvocationStatistics(4, 2, 130, 10, 60), stats.invocations());
            assertEquals(new UpdateCounts(9, 3, 1, 1), stats.updateCounts());
            assertEquals(new BatchOutcome(new InvocationStatistics(2, 1, 100, 40, 60), 5, 1,
                    new UpdateCounts(2, 2, 1, 1)), stats.batchOutcome());
            assertNull(before.batchOutcome());
        }
    }

    @Test
    void countsDistinctInspectionResultsPerExecutionWithBoundedRetention() {
        var pattern = assertInstanceOf(QueryAnalysis.Available.class, analyzer.analyze("SELECT 1")).pattern();
        var inspections = new ArrayList<QueryAnalysis.Inspection>();
        for (int index = 0; index < 65; index++) {
            var finding = new InspectionResult("fixture", Map.of("location", index), InspectionResult.Severity.INFO, null, "", "");
            inspections.add(new QueryAnalysis.Inspection("fixture", finding));
        }
        inspections.add(inspections.getFirst());
        var analysis = new QueryAnalysis.Available(pattern, inspections, 0);

        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("diagnostics.log")), sql -> analysis).build()) {
            assertTrue(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("SELECT 2", 20, false, QUERY_DETAILS));
            awaitObservations(monitor);

            var statistics = monitor.snapshot().statistics().get(pattern.id());
            assertEquals(64, statistics.inspections().size());
            assertEquals(new QuerySnapshot.CountedInspection(inspections.getFirst(), 2), statistics.inspections().getFirst());
            assertEquals(2, statistics.omittedInspectionOccurrences());
            assertEquals(new QuerySnapshot.InspectionStatistics(statistics.inspections(), 2),
                statistics.inspectionStatistics());
        }
    }

    @Test
    void accountsForInFlightWorkWhenShutdownDeadlineExpires() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        SqlAnalyzer blockingAnalyzer = sql -> {
            entered.countDown();
            await(release);
            return analyzer.analyze(sql);
        };
        var limits = new ObservationLimits(2, 4, Duration.ofMillis(50));
        try (var monitor = QueryMonitor.builder(log(logDirectory.resolve("diagnostics.log")), blockingAnalyzer).observationLimits(limits).build()) {
            try {
                assertTrue(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
                assertTrue(entered.await(WAIT.toNanos(), TimeUnit.NANOSECONDS));
                assertTrue(monitor.recordExecution("SELECT 2", 20, false, QUERY_DETAILS));

                assertTimeoutPreemptively(WAIT, monitor::close);
                assertEquals(0, monitor.snapshot().delivery().processed());
                assertEquals(new QuerySnapshot.Delivery(2, 0, 0, 2), monitor.snapshot().delivery());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void accountsForSubmissionsRacingWithRepeatedClose() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var startRace = new CountDownLatch(1);
        var analyzerThread = new AtomicReference<Thread>();
        int submissions = 1000;
        var limits = new ObservationLimits(8, 4, Duration.ofMillis(50));
        SqlAnalyzer blockingAnalyzer = sql -> {
            analyzerThread.set(Thread.currentThread());
            entered.countDown();
            // This analyzer finishes only when the test releases it, even after the monitor interrupts it.
            while (release.getCount() != 0) {
                Thread.interrupted();
                await(release);
            }
            return analyzer.analyze(sql);
        };
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             var monitor = QueryMonitor.builder(log(logDirectory.resolve("close-race.log")), blockingAnalyzer).observationLimits(limits).build()) {
            try {
                assertTrue(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
                assertTrue(entered.await(WAIT.toNanos(), TimeUnit.NANOSECONDS));
                var submitting = workers.submit(() -> {
                    await(startRace);
                    int accepted = 0;
                    for (int index = 0; index < submissions; index++) {
                        if (monitor.recordExecution("SELECT 2", 10, false, QUERY_DETAILS)) {
                            accepted++;
                        }
                    }
                    return accepted;
                });
                var closing = workers.submit(() -> {
                    await(startRace);
                    monitor.close();
                });
                startRace.countDown();
                closing.get(WAIT.toNanos(), TimeUnit.NANOSECONDS);
                int accepted = submitting.get(WAIT.toNanos(), TimeUnit.NANOSECONDS) + 1;

                assertFalse(monitor.canObserve());
                assertFalse(monitor.recordExecution("SELECT 3", 10, false, QUERY_DETAILS));
                var expected = new QuerySnapshot.Delivery(accepted, 0, submissions + 2 - accepted, accepted);
                assertEquals(expected, monitor.snapshot().delivery());
                monitor.close();
                assertEquals(expected, monitor.snapshot().delivery());

                release.countDown();
                assertTrue(analyzerThread.get().join(WAIT));
                assertTrue(monitor.snapshot().catalog().isEmpty());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void logsAnAnalysisFailureAndRetriesTheSameSql() throws Exception {
        var log = logDirectory.resolve("diagnostics.log");
        var attempts = new AtomicInteger();
        var sql = "SELECT 1 /* private SQL */";
        SqlAnalyzer retryingAnalyzer = statement -> {
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("private exception message");
            }
            return analyzer.analyze(statement);
        };
        QuerySnapshot snapshot;
        try (var monitor = QueryMonitor.builder(log(log), retryingAnalyzer).cacheAnalysis(true).build()) {
            assertFalse(monitor.recordExecution(sql, -1, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution(sql, 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution(sql, 20, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution(sql, 30, false, QUERY_DETAILS));
            awaitObservations(monitor);

            snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(3, 3, 1, 0), snapshot.delivery());
            assertEquals(3, attempts.get());
            assertEquals(1, snapshot.catalog().size());
            assertEquals(1, snapshot.unavailable().get(QueryAnalysis.Reason.ANALYSIS_FAILED).executions());
        }

        var contents = Files.readString(log);
        assertTrue(contents.contains("WARN INVALID_DURATION"), contents);
        assertTrue(contents.contains("ERROR ANALYSIS_FAILED runtime=" + snapshot.runtimeId()), contents);
        assertTrue(contents.contains("message=\"The query analyzer failed while processing a statement\""), contents);
        assertTrue(contents.contains("exception=java.lang.IllegalStateException"), contents);
        assertFalse(contents.contains("private"), contents);
    }

    @Test
    void disclosesTheEventLoggingFailureWithoutStoppingObservation() throws Exception {
        var log = logDirectory.resolve("diagnostics.log");
        EventLogger failingLogger = (runtimeId, sourceId, event) -> {
            throw new NoClassDefFoundError("private backend details");
        };
        try (var monitor = QueryMonitor.builder(log(log), analyzer).eventLogger(failingLogger).build()) {
            assertTrue(monitor.recordExecution("SELECT 1", 10, true, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("SELECT 1", 20, false, QUERY_DETAILS));
            awaitObservations(monitor);
            assertEquals(2, monitor.snapshot().delivery().processed());
        }
        var diagnostics = Files.readString(log);
        assertTrue(diagnostics.contains("WARN EVENT_LOG_FAILED"), diagnostics);
        assertTrue(diagnostics.contains("message=\"Could not send a notable execution to the SLF4J logger\""), diagnostics);
        assertTrue(diagnostics.contains("exception=java.lang.NoClassDefFoundError"), diagnostics);
        assertFalse(diagnostics.contains("private backend details"), diagnostics);
    }

    @Test
    void invalidConfigurationDisablesCaptureAndWritesAnError() throws Exception {
        var log = logDirectory.resolve("diagnostics.log");
        try (var monitor = QueryMonitor.builder(log(log), analyzer).observationLimits(new ObservationLimits(0, 2, WAIT)).build()) {
            assertFalse(monitor.canObserve());
            assertFalse(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
            assertTrue(monitor.snapshot().catalog().isEmpty());
        }
        assertTrue(Files.readString(log).contains("ERROR INVALID_CONFIGURATION"));
    }

    @Test
    void exposesAFailedLogWriteWithoutStoppingObservation() {
        var monitor = QueryMonitor.builder(log(logDirectory), analyzer).build();
        try (monitor) {
            assertTrue(monitor.recordExecution("CREATE TABLE unsupported (id int)", 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("SELECT 1", 20, false, QUERY_DETAILS));
            awaitObservations(monitor);
            assertEquals(1, monitor.snapshot().catalog().size());
        }
        assertTrue(monitor.snapshot().diagnosticWriteFailures() > 0);
    }

    private static ObservationLog log(Path path) {
        return new ObservationLog(UUID.randomUUID(), null, path);
    }

    private static void awaitObservations(QueryMonitor monitor) {
        long accepted = monitor.snapshot().delivery().accepted();
        assertTimeoutPreemptively(WAIT, () -> {
            while (monitor.snapshot().delivery().processed() < accepted) {
                Thread.sleep(10);
            }
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
