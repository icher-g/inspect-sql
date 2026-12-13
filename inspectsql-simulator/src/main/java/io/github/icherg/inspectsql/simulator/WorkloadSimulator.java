package io.github.icherg.inspectsql.simulator;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.configuration.Configuration.Destination;
import io.github.icherg.inspectsql.core.configuration.Configuration.Format;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Replays a shuffled SQL workload over the configured JDBC connection until stopped.
 */
public final class WorkloadSimulator {
    private static final String BUNDLED_WORKLOAD = "/workload.sql";
    private static final int QUEUE_CAPACITY = 32;

    private WorkloadSimulator() {
    }

    public static void main(String[] args) throws IOException, SQLException, InterruptedException {
        var queries = loadWorkload();
        int minDelayMillis = Integer.parseInt(System.getProperty("simulator.delay.min-ms", "100"));
        int maxDelayMillis = Integer.parseInt(System.getProperty("simulator.delay.max-ms", "500"));
        if (minDelayMillis < 1 || maxDelayMillis < minDelayMillis) {
            throw new IllegalArgumentException("Set simulator.delay.min-ms to at least 1 and simulator.delay.max-ms to at least the minimum");
        }
        configureReport();
        System.getProperties().putIfAbsent(Configuration.EVENTS_PREFIX + "log.enabled", "true");
        var url = System.getProperty("simulator.jdbc.url", "jdbc:inspectsql:h2:mem:inspectsql_simulator");
        var user = System.getProperty("simulator.jdbc.user", "sa");
        var password = System.getenv().getOrDefault("SIMULATOR_JDBC_PASSWORD", "");

        var queue = new ArrayBlockingQueue<String>(QUEUE_CAPACITY);
        var stopping = new AtomicBoolean();
        try (var connection = DriverManager.getConnection(url, user, password)) {
            System.out.println("Loaded " + queries.size() + " queries. Type stop and press Enter to exit.");
            var producer = Thread.ofVirtual().name("simulator-enqueue").start(() -> enqueueQueries(queries, queue, minDelayMillis, maxDelayMillis));
            Thread.ofVirtual().name("simulator-commands").start(() -> readCommands(stopping, producer));
            try {
                while (!stopping.get()) {
                    var sql = queue.poll(250, TimeUnit.MILLISECONDS);
                    if (sql != null && !stopping.get()) {
                        execute(connection, sql);
                    }
                }
            } finally {
                producer.interrupt();
                producer.join();
            }
        }
    }

    private static List<String> loadWorkload() throws IOException {
        var file = System.getProperty("simulator.workload.file");
        var source = file == null ? BUNDLED_WORKLOAD : file;
        var stream = file == null ? WorkloadSimulator.class.getResourceAsStream(BUNDLED_WORKLOAD) : Files.newInputStream(Path.of(file));
        if (stream == null) {
            throw new IOException("Missing bundled workload " + source);
        }
        var queries = new ArrayList<String>();
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                var sql = line.strip();
                if (!sql.isEmpty() && !sql.startsWith("--")) {
                    queries.add(sql);
                }
            }
        }
        if (queries.isEmpty()) {
            throw new IOException("Workload contains no SQL statements: " + source);
        }
        return queries;
    }

    private static void enqueueQueries(List<String> queries, BlockingQueue<String> queue, int minDelayMillis, int maxDelayMillis) {
        var round = new ArrayList<>(queries);
        var random = ThreadLocalRandom.current();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Collections.shuffle(round, random);
                for (var sql : round) {
                    Thread.sleep(random.nextLong(minDelayMillis, (long) maxDelayMillis + 1));
                    queue.put(sql);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void readCommands(AtomicBoolean stopping, Thread producer) {
        var input = new BufferedReader(new InputStreamReader(System.in));
        try {
            String command;
            while ((command = input.readLine()) != null) {
                if ("stop".equalsIgnoreCase(command.strip())) {
                    stopping.set(true);
                    producer.interrupt();
                    return;
                }
                if (!command.isBlank()) {
                    System.out.println("Type stop and press Enter to exit.");
                }
            }
        } catch (IOException e) {
            System.err.println("Could not read simulator commands: " + e.getMessage());
        }
    }

    private static void execute(Connection connection, String sql) {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            System.err.println("Application caught a JDBC error (SQLState " + e.getSQLState() + ")");
        }
    }

    private static void configureReport() {
        var properties = System.getProperties();
        if (!properties.containsKey(Configuration.REPORT_FORMAT_PROPERTY) && !properties.containsKey(Configuration.REPORT_DESTINATION_PROPERTY)
            && !properties.containsKey(Configuration.REPORT_FILE_PROPERTY)) {
            var format = System.getProperty("simulator.report.format", Format.HTML.name()).toLowerCase(Locale.ROOT);
            properties.setProperty(Configuration.REPORT_FORMAT_PROPERTY, format);
            if (Format.HTML.name().equalsIgnoreCase(format) || Format.JSON.name().equalsIgnoreCase(format)) {
                properties.setProperty(Configuration.REPORT_DESTINATION_PROPERTY, Destination.FILE.name());
                properties.setProperty(Configuration.REPORT_FILE_PROPERTY, System.getProperty("simulator.report.file", "inspectsql." + format));
            }
        }
        properties.putIfAbsent(Configuration.REPORT_PREFIX + "interval", "PT5S");
    }
}
