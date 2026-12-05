package io.github.icherg.inspectsql.simulator;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** Runs a small read-only workload through the application's configured JDBC URL. */
public final class WorkloadSimulator {
    private WorkloadSimulator() {
    }

    public static void main(String[] args) throws SQLException {
        var url = System.getProperty("simulator.jdbc.url", "jdbc:inspectsql:h2:mem:inspectsql_simulator");
        var user = System.getProperty("simulator.jdbc.user", "sa");
        var password = System.getenv().getOrDefault("SIMULATOR_JDBC_PASSWORD", "");

        try (var connection = DriverManager.getConnection(url, user, password)) {
            readValues(connection);
            explainQuery(connection);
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
}
