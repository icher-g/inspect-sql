package io.github.icherg.inspectsql.simulator;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.github.icherg.inspectsql.core.configuration.Configuration.Destination;
import io.github.icherg.inspectsql.core.configuration.Configuration.Format;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Runs a small read-only workload through the application's configured JDBC URL.
 */
public final class WorkloadSimulator {
    private WorkloadSimulator() {
    }

    public static void main(String[] args) throws SQLException {
        configureReport();
        System.getProperties().putIfAbsent(Configuration.EVENTS_PREFIX + "log.enabled", "true");
        var url = System.getProperty("simulator.jdbc.url", "jdbc:inspectsql:h2:mem:inspectsql_simulator");
        var user = System.getProperty("simulator.jdbc.user", "sa");
        var password = System.getenv().getOrDefault("SIMULATOR_JDBC_PASSWORD", "");

        try (var connection = DriverManager.getConnection(url, user, password)) {
            for (int i = 0; i < 10; i++) {
                readValues(connection);
                readJoinedValues(connection);
                readSchemaTables(connection);
            }
            explainQuery(connection);
        }
    }

    private static void configureReport() {
        if (Configuration.fromSystemProperties().hasReportOverrides()) {
            return;
        }
        // Preserve the simulator's default example and its existing launch options.
        var format = System.getProperty("simulator.report.format", Format.HTML.name()).toLowerCase(Locale.ROOT);
        System.setProperty(Configuration.REPORT_FORMAT_PROPERTY, format);
        if (Format.HTML.name().equalsIgnoreCase(format) || Format.JSON.name().equalsIgnoreCase(format)) {
            System.setProperty(Configuration.REPORT_DESTINATION_PROPERTY, Destination.FILE.name());
            System.setProperty(Configuration.REPORT_FILE_PROPERTY, System.getProperty("simulator.report.file", "inspectsql." + format));
        }
    }

    private static void readJoinedValues(Connection connection) throws SQLException {
        var ids = IntStream.rangeClosed(1, 101).mapToObj(Integer::toString).collect(Collectors.joining(", "));
        var sql = """
            SELECT a.*
            FROM (VALUES (1), (2)) AS a(id)%s(VALUES (10), (20)) AS b(id)
            WHERE a.id IN (%s)
            """;
        try (var statement = connection.createStatement()) {
            for (var join : List.of(" CROSS JOIN ", ", ")) {
                try (var rows = statement.executeQuery(sql.formatted(join, ids))) {
                    int count = 0;
                    while (rows.next()) {
                        count++;
                    }
                    System.out.println("Application received " + count + " joined rows");
                }
            }
        }
    }

    private static void readValues(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT CAST(? AS INTEGER) AS result")) {
            for (int value : new int[]{7, 9, 11}) {
                query.setInt(1, value);
                try (var rows = query.executeQuery()) {
                    if (rows.next()) {
                        System.out.println("Application received " + rows.getInt(1));
                    }
                }
            }
            query.setString(1, "not an integer");
            try (var ignored = query.executeQuery()) {
                throw new IllegalStateException("Expected the database to reject the integer conversion");
            } catch (SQLException e) {
                if (e.getSQLState() == null || !e.getSQLState().startsWith("22")) {
                    throw e;
                }
                System.out.println("Application caught the expected JDBC error " + e.getSQLState());
            }
        }
    }

    private static void explainQuery(Connection connection) throws SQLException {
        // Both engines execute EXPLAIN. SQM 0.5.1 reports its analysis as unavailable.
        try (var query = connection.prepareStatement("EXPLAIN SELECT 42"); var rows = query.executeQuery()) {
            if (rows.next()) {
                System.out.println("Application received an execution plan");
            }
        }
    }

    private static void readSchemaTables(Connection connection) throws SQLException {
        var sql = """
            WITH available_tables AS (
                SELECT table_name FROM information_schema.tables WHERE LOWER(table_schema) = ?
            )
            SELECT COUNT(*) FROM available_tables
            """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, "information_schema");
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    System.out.println("Application counted " + rows.getLong(1) + " information schema tables");
                }
            }
        }
    }

}
