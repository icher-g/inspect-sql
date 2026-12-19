package io.github.icherg.inspectsql.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.infra.ThreadParams;
import org.openjdk.jmh.runner.IterationType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 3, time = 2)
@Threads(4)
@Fork(value = 2, jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-Dinspectsql.report.enabled=false"})
public class HibernatePreparedCacheBenchmark {
    private static final String NATIVE_URL = "jdbc:h2:mem:hibernate_cache_bench";
    private static final String OBSERVED_URL = "jdbc:inspectsql:h2:mem:hibernate_cache_bench";
    private static final String CACHE_LIMIT = Configuration.OBSERVATION_PREFIX + "max-prepared-cache-entries";
    private static final int ROWS = 4096;
    private static final int DYNAMIC_SHAPES = 32;
    private static final List<Integer> IDS = IntStream.rangeClosed(1, ROWS).boxed().toList();

    @State(Scope.Benchmark)
    public static class Application {
        @Param({"0", "16", "256"})
        public int cacheEntries;

        private Connection anchor;
        private InspectSqlDriver driver;
        private HikariDataSource pool;
        private StandardServiceRegistry registry;
        private SessionFactory factory;
        private QuerySnapshot start;
        private long startNanos;

        @Setup(Level.Trial)
        public void open(BenchmarkParams parameters) throws SQLException {
            if (parameters.getForks() == 0) {
                throw new IllegalArgumentException("The Hibernate benchmark requires a separate JVM for each cache setting");
            }
            System.setProperty(CACHE_LIMIT, Integer.toString(cacheEntries));
            anchor = DriverManager.getConnection(NATIVE_URL);
            try (var statement = anchor.createStatement()) {
                statement.executeUpdate("CREATE TABLE cache_bench_order (id INT PRIMARY KEY, amount INT NOT NULL)");
                statement.executeUpdate("INSERT INTO cache_bench_order SELECT x, x FROM SYSTEM_RANGE(1, " + ROWS + ")");
            }
            driver = (InspectSqlDriver) DriverManager.getDriver(OBSERVED_URL);
            var settings = new HikariConfig();
            settings.setJdbcUrl(OBSERVED_URL);
            settings.setMaximumPoolSize(parameters.getThreads());
            settings.setMinimumIdle(parameters.getThreads());
            pool = new HikariDataSource(settings);
            registry = new StandardServiceRegistryBuilder().applySetting("hibernate.connection.datasource", pool).applySetting("hibernate.query.in_clause_parameter_padding", false).build();
            factory = new MetadataSources(registry).addAnnotatedClass(Order.class).buildMetadata().buildSessionFactory();
        }

        @Setup(Level.Iteration)
        public void beginSample(IterationParams iteration) {
            if (iteration.getType() == IterationType.MEASUREMENT) {
                start = driver.snapshots().getFirst();
                startNanos = System.nanoTime();
            }
        }

        @TearDown(Level.Iteration)
        public void endSample(IterationParams iteration) {
            if (iteration.getType() != IterationType.MEASUREMENT) {
                return;
            }
            double seconds = (System.nanoTime() - startNanos) / 1e9;
            var end = driver.snapshots().getFirst();
            var startDelivery = start.delivery();
            var endDelivery = end.delivery();
            var startCache = start.preparedCache();
            var endCache = end.preparedCache();
            var format = "PREPARED_CACHE capacity=%d seconds=%.6f accepted=%d processed=%d dropped=%d hits=%d misses=%d evictions=%d retained=%d sqlCharacters=%d patterns=%d%n";
            System.out.printf(
                Locale.ROOT,
                format,
                cacheEntries,
                seconds,
                endDelivery.accepted() - startDelivery.accepted(),
                endDelivery.processed() - startDelivery.processed(),
                endDelivery.dropped() - startDelivery.dropped(),
                endCache.hits() - startCache.hits(),
                endCache.misses() - startCache.misses(),
                endCache.evictions() - startCache.evictions(),
                endCache.retainedEntries(),
                endCache.retainedSqlCharacters(),
                end.catalog().size()
            );
        }

        @TearDown(Level.Trial)
        public void close() throws SQLException {
            try (var database = anchor; var connections = pool) {
                try (var sessions = factory) {
                    if (sessions == null) {
                        return;
                    }
                    var snapshot = driver.snapshots().getFirst();
                    var cache = snapshot.preparedCache();
                    if (snapshot.catalog().size() != DYNAMIC_SHAPES + 1 || !snapshot.unavailable().isEmpty() || cache.retainedEntries() > cacheEntries) {
                        throw new IllegalStateException("Unexpected Hibernate analysis or cache retention: " + cache);
                    }
                } finally {
                    if (registry != null) {
                        StandardServiceRegistryBuilder.destroy(registry);
                    }
                }
            } finally {
                if (driver != null) {
                    DriverManager.deregisterDriver(driver);
                }
            }
        }
    }

    @State(Scope.Thread)
    public static class Client {
        private long transaction;

        @Setup
        public void assignSequence(ThreadParams thread) {
            transaction = 41L * thread.getThreadIndex();
        }
    }

    @Benchmark
    public int transaction(Application app, Client client) {
        long index = client.transaction++;
        if (index % 8 == 0) {
            int count = 2 + (int) (index / 8 % DYNAMIC_SHAPES);
            int offset = (int) (index % (ROWS - DYNAMIC_SHAPES - 1));
            var ids = IDS.subList(offset, offset + count);
            return app.factory.fromTransaction(session -> {
                var query = session.createSelectionQuery("select o.amount from CacheBenchmarkOrder o where o.id in :ids", Integer.class);
                return query.setParameterList("ids", ids).getResultList().size();
            });
        }
        int id = 1 + (int) (index % ROWS);
        return app.factory.fromTransaction(session -> {
            var query = session.createSelectionQuery("select o.amount from CacheBenchmarkOrder o where o.id = :id", Integer.class);
            return query.setParameter("id", id).getSingleResult();
        });
    }

    @Entity(name = "CacheBenchmarkOrder")
    @Table(name = "cache_bench_order")
    public static class Order {
        @Id
        private Integer id;
        private Integer amount;

        protected Order() {
        }
    }
}
