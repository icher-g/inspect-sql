package io.github.icherg.inspectsql.simulator;

import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.Renderers;
import io.github.icherg.inspectsql.core.report.HtmlInspectWriter;
import io.github.icherg.inspectsql.core.report.QueryReport;
import io.github.icherg.inspectsql.jdbc.InspectSqlDriver;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.render.ansi.spi.AnsiDialect;
import io.sqm.render.postgresql.spi.PostgresDialect;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Runs a small read-only workload through the application's configured JDBC URL.
 */
public final class WorkloadSimulator {
    private static final QueryRenderer RENDERER = new QueryRenderer(new Renderers(Map.of(
        SqlDialectId.ANSI, AnsiDialect::new,
        SqlDialectId.POSTGRESQL, PostgresDialect::new)));

    private WorkloadSimulator() {
    }

    public static void main(String[] args) throws SQLException, IOException {
        var format = ReportFormat.valueOf(System.getProperty("simulator.report.format", "html").toUpperCase(Locale.ROOT));
        var url = System.getProperty("simulator.jdbc.url", "jdbc:inspectsql:h2:mem:inspectsql_simulator");
        var user = System.getProperty("simulator.jdbc.user", "sa");
        var password = System.getenv().getOrDefault("SIMULATOR_JDBC_PASSWORD", "");

        try (var connection = DriverManager.getConnection(url, user, password)) {
            readValues(connection);
            readJoinedValues(connection);
            readSchemaTables(connection);
            explainQuery(connection);
        }
        writeReport(url, format);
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

    private static void writeReport(String url, ReportFormat format) throws SQLException, IOException {
        if (DriverManager.getDriver(url) instanceof InspectSqlDriver driver) {
            // InspectSQL URLs put the native subprotocol in the third component.
            var sourceId = url.split(":", 4)[2];
            if (!driver.awaitProcessed(sourceId, Duration.ofSeconds(5))) {
                System.err.println("InspectSQL could not finish processing the workload before the report.");
            }
            switch (format) {
                case TEXT -> driver.snapshot(sourceId).ifPresent(snapshot -> {
                    System.out.println();
                    System.out.print(QueryReport.from(snapshot, RENDERER).text());
                });
                case HTML -> {
                    var reports = driver.snapshots().stream().map(snapshot -> QueryReport.from(snapshot, RENDERER)).toList();
                    if (!reports.isEmpty()) {
                        var destination = Path.of(System.getProperty("simulator.report.file", "inspectsql.html"));
                        Files.writeString(destination, new HtmlInspectWriter().writeSources(reports));
                        System.out.println("InspectSQL report written to " + destination.toAbsolutePath());
                    }
                }
            }
        }
    }

    private enum ReportFormat {TEXT, HTML}
}
