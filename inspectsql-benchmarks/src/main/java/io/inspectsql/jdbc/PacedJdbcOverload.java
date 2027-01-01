package io.inspectsql.jdbc;

import io.inspectsql.core.configuration.Configuration;
import io.inspectsql.core.observation.QuerySnapshot;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs the JDBC overload workload at a fixed target submission rate across four clients.
 */
public final class PacedJdbcOverload {
    private static final int CLIENTS = 4;
    private static final int MAX_CATCH_UP_PERCENT = 125;
    private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long SPIN_THRESHOLD_NANOS = TimeUnit.MICROSECONDS.toNanos(100);

    private PacedJdbcOverload() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: PacedJdbcOverload <queries-per-second> <warmup-seconds> <measurement-seconds>");
        }
        int targetRate = Integer.parseInt(args[0]);
        int warmupSeconds = Integer.parseInt(args[1]);
        int measurementSeconds = Integer.parseInt(args[2]);
        if (targetRate < CLIENTS || targetRate > 1_000_000 || warmupSeconds < 1 || warmupSeconds > 600 || measurementSeconds < 1 || measurementSeconds > 600) {
            throw new IllegalArgumentException("Use a rate between 4 and 1,000,000 and durations between 1 and 600 seconds");
        }

        var database = new JdbcBenchmark.Database();
        database.driverPath = JdbcBenchmark.DriverPath.FULL;
        database.workload = JdbcBenchmark.Workload.OVERLOAD;
        database.createDatabase();
        var clients = new ArrayList<JdbcBenchmark.Client>(CLIENTS);
        try (var threads = Executors.newFixedThreadPool(CLIENTS)) {
            for (int index = 0; index < CLIENTS; index++) {
                var client = new JdbcBenchmark.Client();
                client.prepare(database);
                clients.add(client);
            }
            var workload = new JdbcBenchmark();
            runPhase(threads, workload, clients, targetRate, warmupSeconds);
            var before = awaitDrain(database);
            var phase = runPhase(threads, workload, clients, targetRate, measurementSeconds);
            var end = database.fullSnapshot();
            var drained = awaitDrain(database);
            printResult(targetRate, measurementSeconds, phase, before, end, drained);
        } finally {
            try {
                for (var client : clients) {
                    client.close();
                }
            } finally {
                database.closeDatabase();
            }
        }
    }

    private static Phase runPhase(ExecutorService threads, JdbcBenchmark workload, List<JdbcBenchmark.Client> clients, int targetRate, int seconds) throws Exception {
        long start = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        long slots = (long) targetRate * seconds;
        var tasks = new ArrayList<Future<long[]>>(CLIENTS);
        for (int index = 0; index < clients.size(); index++) {
            int lane = index;
            tasks.add(threads.submit(() -> drive(workload, clients.get(lane), lane, targetRate, start, seconds, slots)));
        }
        var total = new long[seconds];
        for (var task : tasks) {
            var counts = task.get();
            for (int second = 0; second < seconds; second++) {
                total[second] += counts[second];
            }
        }
        var summary = Arrays.stream(total).summaryStatistics();
        return new Phase(slots, summary.getSum(), summary.getMin(), summary.getMax(), total);
    }

    private static long[] drive(JdbcBenchmark workload, JdbcBenchmark.Client client, int lane, int targetRate, long start, int seconds, long slots) throws SQLException {
        var submitted = new long[seconds];
        long stop = start + seconds * NANOS_PER_SECOND;
        long minimumSpacing = CLIENTS * NANOS_PER_SECOND * 100 / (targetRate * (long) MAX_CATCH_UP_PERCENT);
        long nextAllowed = start;
        for (long slot = lane; slot < slots; slot += CLIENTS) {
            long scheduled = start + slot * NANOS_PER_SECOND / targetRate;
            long now = waitUntil(Math.max(scheduled, nextAllowed));
            if (now >= stop) {
                break;
            }
            // Recover after a pause at a capped rate across successive calls.
            nextAllowed = now + minimumSpacing;
            workload.executeQuery(client);
            submitted[(int) ((now - start) / NANOS_PER_SECOND)]++;
        }
        return submitted;
    }

    private static long waitUntil(long deadline) {
        long now = System.nanoTime();
        while (now < deadline) {
            long remaining = deadline - now;
            if (remaining > SPIN_THRESHOLD_NANOS) {
                LockSupport.parkNanos(remaining - SPIN_THRESHOLD_NANOS);
            }
            else {
                Thread.onSpinWait();
            }
            now = System.nanoTime();
        }
        return now;
    }

    private static QuerySnapshot awaitDrain(JdbcBenchmark.Database database) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            var snapshot = database.fullSnapshot();
            var delivery = snapshot.delivery();
            if (delivery.accepted() == delivery.processed()) {
                return snapshot;
            }
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("The worker did not drain the queue after submissions stopped");
            }
            Thread.sleep(1);
        }
    }

    private static void printResult(int targetRate, int seconds, Phase phase, QuerySnapshot before, QuerySnapshot end, QuerySnapshot drained) {
        var initial = before.delivery();
        var finalDelivery = end.delivery();
        long accepted = finalDelivery.accepted() - initial.accepted();
        long dropped = finalDelivery.dropped() - initial.dropped();
        long processed = finalDelivery.processed() - initial.processed();
        long hits = drained.preparedCache().hits() - before.preparedCache().hits();
        long misses = drained.preparedCache().misses() - before.preparedCache().misses();
        long expectedCacheLookups = Configuration.fromSystemProperties().getObservationLimits().maxPreparedCacheEntries() == 0 ? 0 : accepted;
        if (accepted + dropped != phase.submitted() || hits + misses != expectedCacheLookups || drained.catalog().size() != 1 || finalDelivery.abandoned() != 0) {
            throw new IllegalStateException("Paced operations do not match observation or cache accounting");
        }
        var format = "PACED target=%d seconds=%d scheduled=%d offered=%d skipped=%d accepted=%d processed=%d dropped=%d pending=%d hits=%d misses=%d retained=%d minSecond=%d maxSecond=%d%n";
        System.out.printf(
            Locale.ROOT,
            format,
            targetRate,
            seconds,
            phase.scheduled(),
            phase.submitted(),
            phase.scheduled() - phase.submitted(),
            accepted,
            processed,
            dropped,
            accepted - processed,
            hits,
            misses,
            drained.preparedCache().retainedEntries(),
            phase.minSecond(),
            phase.maxSecond()
        );
        System.out.println("OFFERED_PER_SECOND " + Arrays.toString(phase.offeredPerSecond()));
    }

    private record Phase(long scheduled, long submitted, long minSecond, long maxSecond, long[] offeredPerSecond) {
    }
}
