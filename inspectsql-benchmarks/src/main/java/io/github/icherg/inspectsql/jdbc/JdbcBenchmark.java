package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.ExecutionDetails;
import io.github.icherg.inspectsql.core.observation.ObservationLog.Failure;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.Delivery;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.PreparedCache;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-Dinspectsql.report.enabled=false"})
public class JdbcBenchmark {
    private static final String NATIVE_URL = "jdbc:h2:mem:inspectsql_benchmark";
    private static final String OBSERVED_URL = "jdbc:inspectsql:h2:mem:inspectsql_benchmark";
    private static final int DISTINCT_PATTERNS = 512;

    public enum DriverPath {
        NATIVE, WRAPPER_ONLY, FULL
    }

    public enum Workload {
        REPEATED, LITERAL_VARIANTS, DISTINCT, OVERLOAD
    }

    @State(Scope.Benchmark)
    public static class Database {
        @Param
        public DriverPath driverPath;

        @Param
        public Workload workload;

        private Connection anchor;
        private InspectSqlDriver fullDriver;
        private Delivery startDelivery;
        private PreparedCache startCache;
        private long startNanos;

        @Setup(Level.Trial)
        public void createDatabase() throws SQLException {
            anchor = DriverManager.getConnection(NATIVE_URL);
            try (var statement = anchor.createStatement()) {
                statement.execute("SET OPTIMIZE_REUSE_RESULTS 0");
                statement.executeUpdate("CREATE TABLE bench_data (id INT PRIMARY KEY, bucket INT NOT NULL, amount INT NOT NULL)");
                statement.executeUpdate("INSERT INTO bench_data SELECT x, MOD(x, 16) + 1, x FROM SYSTEM_RANGE(1, 4096)");
                int views = switch (workload) {
                    case REPEATED, LITERAL_VARIANTS -> 1;
                    case DISTINCT -> DISTINCT_PATTERNS;
                    case OVERLOAD -> 0;
                };
                for (int index = 0; index < views; index++) {
                    statement.executeUpdate("CREATE VIEW bench_view_" + index + " AS SELECT bucket, amount FROM bench_data");
                }
            }
            if (driverPath == DriverPath.FULL) {
                fullDriver = new InspectSqlDriver();
            }
        }

        private int queryCount() {
            return switch (workload) {
                case REPEATED, OVERLOAD -> 1;
                case LITERAL_VARIANTS -> 16;
                case DISTINCT -> DISTINCT_PATTERNS;
            };
        }

        private String sql(int index) {
            return switch (workload) {
                case REPEATED -> "SELECT SUM(amount) FROM bench_view_0 WHERE bucket = ?";
                case LITERAL_VARIANTS -> "SELECT SUM(amount) FROM bench_view_0 WHERE bucket = " + (index + 1);
                case DISTINCT -> "SELECT SUM(amount) FROM bench_view_" + index + " WHERE bucket = ?";
                case OVERLOAD -> "SELECT amount FROM bench_data WHERE id = ?";
            };
        }

        QuerySnapshot fullSnapshot() {
            return fullDriver.snapshots().getFirst();
        }

        @Setup(Level.Iteration)
        public void startDeliverySample(IterationParams iteration) {
            if (fullDriver != null && iteration.getType() == IterationType.MEASUREMENT) {
                var snapshots = fullDriver.snapshots();
                if (snapshots.isEmpty()) {
                    startDelivery = new Delivery(0, 0, 0, 0);
                    startCache = new PreparedCache(0, 0, 0, 0, 0);
                } else {
                    var snapshot = snapshots.getFirst();
                    startDelivery = snapshot.delivery();
                    startCache = snapshot.preparedCache();
                }
                startNanos = System.nanoTime();
            }
        }

        @TearDown(Level.Iteration)
        public void printDeliverySample(IterationParams iteration) {
            if (fullDriver == null || iteration.getType() != IterationType.MEASUREMENT) {
                return;
            }
            double seconds = (System.nanoTime() - startNanos) / 1e9;
            var snapshot = fullDriver.snapshots().getFirst();
            var end = snapshot.delivery();
            var cache = snapshot.preparedCache();
            long accepted = end.accepted() - startDelivery.accepted();
            long processed = end.processed() - startDelivery.processed();
            long dropped = end.dropped() - startDelivery.dropped();
            long pendingAtStart = startDelivery.accepted() - startDelivery.processed() - startDelivery.abandoned();
            long pendingAtEnd = end.accepted() - end.processed() - end.abandoned();
            long unavailable = snapshot.unavailable().values().stream().mapToLong(ExecutionStatistics::executions).sum();
            long overflow = snapshot.overflow() == null ? 0 : snapshot.overflow().executions();
            int patterns = snapshot.catalog().size();
            boolean expectedPatterns = workload == Workload.DISTINCT ? patterns > 1 : patterns == 1;
            if (!expectedPatterns || unavailable > 0 || overflow > 0) {
                throw new IllegalStateException("Unexpected benchmark analysis: patterns=" + patterns + ", unavailable=" + unavailable + ", overflow=" + overflow);
            }
            System.out.printf(
                Locale.ROOT,
                "DELIVERY workload=%s seconds=%.6f accepted=%d processed=%d dropped=%d pendingStart=%d pendingEnd=%d patterns=%d%n",
                workload,
                seconds,
                accepted,
                processed,
                dropped,
                pendingAtStart,
                pendingAtEnd,
                patterns
            );
            System.out.printf(
                Locale.ROOT,
                "PREPARED_CACHE hits=%d misses=%d evictions=%d retained=%d sqlCharacters=%d%n",
                cache.hits() - startCache.hits(),
                cache.misses() - startCache.misses(),
                cache.evictions() - startCache.evictions(),
                cache.retainedEntries(),
                cache.retainedSqlCharacters()
            );
        }

        @TearDown(Level.Trial)
        public void closeDatabase() throws SQLException {
            try {
                if (fullDriver != null) {
                    fullDriver.closeRuntime();
                }
            } finally {
                anchor.close();
            }
        }
    }

    @State(Scope.Thread)
    public static class Client {
        private Connection connection;
        private PreparedStatement[] statements;
        private WrapperCapture capture;
        private boolean bindParameter;
        private int nextStatement;
        private int nextParameter;

        @Setup(Level.Trial)
        public void prepare(Database database) throws SQLException {
            connection = switch (database.driverPath) {
                case NATIVE -> DriverManager.getConnection(NATIVE_URL);
                case WRAPPER_ONLY -> {
                    capture = new WrapperCapture();
                    yield ObservedConnection.wrap(DriverManager.getConnection(NATIVE_URL), capture);
                }
                case FULL -> database.fullDriver.connect(OBSERVED_URL, new Properties());
            };
            if (database.driverPath != DriverPath.NATIVE && !Proxy.isProxyClass(connection.getClass())) {
                throw new IllegalStateException("The benchmark connection did not use the InspectSQL wrapper");
            }
            bindParameter = database.workload != Workload.LITERAL_VARIANTS;
            statements = new PreparedStatement[database.queryCount()];
            for (int index = 0; index < statements.length; index++) {
                statements[index] = connection.prepareStatement(database.sql(index));
            }
        }

        @TearDown(Level.Trial)
        public void close() throws SQLException {
            connection.close();
            if (capture != null && capture.lastExecution == null) {
                throw new IllegalStateException("The wrapper did not capture any executions");
            }
        }
    }

    @Benchmark
    public long executeQuery(Client client) throws SQLException {
        var statement = client.statements[client.nextStatement++];
        if (client.bindParameter) {
            statement.setInt(1, client.nextParameter + 1);
        }
        if (client.nextStatement == client.statements.length) {
            client.nextStatement = 0;
            client.nextParameter = (client.nextParameter + 1) & 15;
        }
        try (var result = statement.executeQuery()) {
            if (!result.next()) {
                throw new IllegalStateException("The benchmark query returned no row");
            }
            return result.getLong(1);
        }
    }

    private static final class WrapperCapture implements ObservedConnection.Observation {
        private final int maxSqlCharacters = Configuration.defaults().getObservationLimits().maxSqlCharacters();
        private ExecutionDetails lastExecution;

        @Override
        public boolean exceedsSqlLimit(@Nullable String sql) {
            return sql != null && sql.length() > maxSqlCharacters;
        }

        @Override
        public void recordExecution(@Nullable String sql, boolean prepared, boolean oversized, long elapsedNanos, boolean failed, ExecutionDetails details) {
            // Keep the capture observable to the JVM without starting a worker or retaining SQL.
            lastExecution = details;
        }

        @Override
        public void recordFailure(Failure operation, Throwable error) {
            throw new IllegalStateException(operation.name(), error);
        }
    }
}
