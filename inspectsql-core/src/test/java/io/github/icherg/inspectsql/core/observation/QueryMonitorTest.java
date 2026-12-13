package io.github.icherg.inspectsql.core.observation;

import io.github.icherg.inspectsql.core.analysis.DialectProfile;
import io.github.icherg.inspectsql.core.analysis.InspectionResult;
import io.github.icherg.inspectsql.core.analysis.Parsers;
import io.github.icherg.inspectsql.core.analysis.QueryAnalysis;
import io.github.icherg.inspectsql.core.analysis.QueryAnalyzer;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails.Kind;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.BatchOutcome;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.InvocationStatistics;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class QueryMonitorTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final QueryMonitor.EventLimits EVENT_LIMITS = Configuration.defaults().getEventLimits();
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
        try (var monitor = new QueryMonitor(log(logDirectory.resolve("diagnostics.log")), sql -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            await(release);
            return analyzer.analyze(sql);
        }, new QueryMonitor.Limits(1, 4, WAIT), EVENT_LIMITS)) {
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
        try (var monitor = new QueryMonitor(log(logDirectory.resolve("diagnostics.log")),
            analyzer, new QueryMonitor.Limits(4, 1, WAIT), EVENT_LIMITS)) {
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
    void separatesBatchOutcomesFromIndividualExecutionsOfTheSamePattern() {
        String sql = "UPDATE example SET value = 1";
        try (var monitor = QueryMonitor.withEvents(log(logDirectory.resolve("diagnostics.log")), analyzer, EVENT_LIMITS)) {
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

        try (var monitor = QueryMonitor.withEvents(log(logDirectory.resolve("diagnostics.log")), sql -> analysis, EVENT_LIMITS)) {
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
        try (var monitor = new QueryMonitor(log(logDirectory.resolve("diagnostics.log")), sql -> {
            entered.countDown();
            await(release);
            return analyzer.analyze(sql);
        }, new QueryMonitor.Limits(2, 4, Duration.ofMillis(50)), EVENT_LIMITS)) {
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
    void logsObservationFailuresAndContinuesWithTheNextQuery() throws Exception {
        var log = logDirectory.resolve("diagnostics.log");
        QuerySnapshot snapshot;
        try (var monitor = QueryMonitor.withEvents(log(log), sql -> {
            if (sql.equals("private SQL")) {
                throw new IllegalStateException("private exception message");
            }
            return analyzer.analyze(sql);
        }, EVENT_LIMITS)) {
            assertFalse(monitor.recordExecution("private SQL", -1, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("private SQL", 10, false, QUERY_DETAILS));
            assertTrue(monitor.recordExecution("SELECT 1", 20, false, QUERY_DETAILS));
            awaitObservations(monitor);

            snapshot = monitor.snapshot();
            assertEquals(new QuerySnapshot.Delivery(2, 2, 1, 0), snapshot.delivery());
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
        try (var monitor = QueryMonitor.withEvents(log(log), analyzer, EVENT_LIMITS, (runtimeId, sourceId, event) -> {
            throw new NoClassDefFoundError("private backend details");
        })) {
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
        try (var monitor = new QueryMonitor(log(log), analyzer,
            new QueryMonitor.Limits(0, 2, WAIT), EVENT_LIMITS)) {
            assertFalse(monitor.canObserve());
            assertFalse(monitor.recordExecution("SELECT 1", 10, false, QUERY_DETAILS));
            assertTrue(monitor.snapshot().catalog().isEmpty());
        }
        assertTrue(Files.readString(log).contains("ERROR INVALID_CONFIGURATION"));
    }

    @Test
    void exposesAFailedLogWriteWithoutStoppingObservation() {
        var monitor = QueryMonitor.withEvents(log(logDirectory), analyzer, EVENT_LIMITS);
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
