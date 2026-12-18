package io.github.icherg.inspectsql.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.exception.ConstraintViolationException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the same Hibernate workload through the observed and native JDBC URLs.
 */
public final class HibernateWorkload {
    private static final String TABLE = "hibernate_it_orders";
    private static final String UPDATED_LABEL = "hibernate-private-label";

    private HibernateWorkload() {
    }

    static void verify(String nativeUrl, String nativeDriver, String username, String password, String sourceId, Path directory) throws Exception {
        var observedUrl = "jdbc:inspectsql:" + nativeUrl.substring("jdbc:".length());
        launch(observedUrl, InspectSqlDriver.class.getName(), username, password, directory, "observed");
        launch(nativeUrl, nativeDriver, username, password, directory, "native");

        assertFalse(Files.exists(directory.resolve("native.json")));
        var text = Files.readString(directory.resolve("observed.json"));
        assertFalse(text.contains(UPDATED_LABEL), text);
        var sources = new JsonMapper().readTree(text).path("sources");
        assertEquals(1, sources.size(), text);
        var source = sources.get(0);
        assertEquals(sourceId, source.path("sourceId").asText());
        var delivery = source.path("coverage").path("delivery");
        assertEquals(delivery.path("accepted").asLong(), delivery.path("processed").asLong());
        assertEquals(0, delivery.path("dropped").asLong());
        assertEquals(0, delivery.path("abandoned").asLong());

        var select = pattern(source, "SELECT");
        var reads = execution(source, select).path("invocations");
        assertEquals(3, reads.path("count").asInt());
        assertEquals(0, reads.path("failures").asInt());
        assertTrue(reads.path("totalNanos").asLong() > 0);

        var update = execution(source, pattern(source, "UPDATE"));
        assertEquals(1, update.path("invocations").path("count").asInt());
        assertEquals(1, update.path("updateCounts").path("affectedRows").asInt());

        var insert = pattern(source, "INSERT");
        var batch = execution(source, insert).path("batchOutcome");
        assertEquals(3, batch.path("entries").asInt());
        assertEquals(2, batch.path("invocations").path("count").asInt());
        assertEquals(1, batch.path("invocations").path("failures").asInt());
        assertTrue(source.path("events").valueStream().anyMatch(event -> event.path("failed").asBoolean()
            && "23505".equals(event.path("sqlState").asText()) && insert.path("patternId").equals(event.path("patternId"))));
    }

    private static JsonNode pattern(JsonNode source, String operation) {
        var matches = source.path("catalog").valueStream().filter(entry -> entry.path("sql").asText().startsWith(operation)).filter(entry -> entry.path("sql").asText().contains(TABLE)).toList();
        assertEquals(1, matches.size(), () -> "Expected one " + operation + " pattern in " + source.path("catalog"));
        var pattern = matches.getFirst();
        assertTrue(pattern.path("sql").asText().contains("?"), pattern.toString());
        return pattern;
    }

    private static JsonNode execution(JsonNode source, JsonNode pattern) {
        return source.path("statistics").valueStream().filter(entry -> pattern.path("patternId").equals(entry.path("patternId"))).findFirst().orElseThrow().path("execution");
    }

    private static void launch(String url, String driver, String username, String password, Path directory, String name) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var output = directory.resolve(name + ".log");
        var launch = new ProcessBuilder(
            java,
            "-Dinspectsql.report.enabled=true",
            "-Dinspectsql.report.on-close=true",
            "-Dinspectsql.report.format=json",
            "-Dinspectsql.report.destination=file",
            "-Dinspectsql.report.file=" + name + ".json",
            "-Dinspectsql.diagnostics.file=" + name + "-diagnostics.log",
            "-cp",
            classpath,
            HibernateWorkload.class.getName(),
            url,
            driver
        )
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile());
        launch.environment().put("INSPECTSQL_TEST_JDBC_USER", username);
        launch.environment().put("INSPECTSQL_TEST_JDBC_PASSWORD", password);
        var process = launch.start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "Hibernate workload timed out");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static void main(String[] args) throws SQLException {
        var config = new HikariConfig();
        config.setJdbcUrl(args[0]);
        config.setDriverClassName(args[1]);
        config.setUsername(System.getenv("INSPECTSQL_TEST_JDBC_USER"));
        config.setPassword(System.getenv("INSPECTSQL_TEST_JDBC_PASSWORD"));
        config.setMaximumPoolSize(2);
        try (var pool = new HikariDataSource(config)) {
            var registry = new StandardServiceRegistryBuilder()
                .applySetting("hibernate.connection.datasource", pool)
                .applySetting("hibernate.hbm2ddl.auto", "create-drop")
                .applySetting("hibernate.jdbc.batch_size", 10)
                .build();
            try {
                try (var factory = new MetadataSources(registry).addAnnotatedClass(Order.class).buildMetadata().buildSessionFactory()) {
                    exercise(factory);
                }
            } finally {
                StandardServiceRegistryBuilder.destroy(registry);
            }
            try (var connection = pool.getConnection()) {
                assertTrue(connection.isValid(2));
            }
        }
    }

    private static void exercise(SessionFactory factory) {
        factory.inTransaction(session -> {
            session.persist(new Order(1, "first"));
            session.persist(new Order(2, "second"));
        });
        assertEquals("first", label(factory, 1));
        assertEquals("second", label(factory, 2));

        factory.inTransaction(session -> {
            var updated = session.createMutationQuery("update HibernateOrder set label = :label where id = :id").setParameter("label", UPDATED_LABEL).setParameter("id", 1L).executeUpdate();
            assertEquals(1, updated);
        });

        var failure = assertThrows(ConstraintViolationException.class, () -> factory.inTransaction(session -> session.persist(new Order(1, "duplicate"))));
        assertEquals("23505", failure.getSQLState());
        assertEquals(UPDATED_LABEL, label(factory, 1));
    }

    private static String label(SessionFactory factory, long id) {
        return factory.fromTransaction(session -> session.createSelectionQuery("from HibernateOrder where id = :id", Order.class).setParameter("id", id).getSingleResult().label);
    }

    @Entity(name = "HibernateOrder")
    @Table(name = TABLE)
    public static class Order {
        @Id
        private Long id;
        @Column(nullable = false)
        private String label;

        protected Order() {
        }

        private Order(long id, String label) {
            this.id = id;
            this.label = label;
        }
    }
}
