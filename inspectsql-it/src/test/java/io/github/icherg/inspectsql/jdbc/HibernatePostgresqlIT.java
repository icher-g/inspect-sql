package io.github.icherg.inspectsql.jdbc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.file.Path;

@Testcontainers(disabledWithoutDocker = true)
class HibernatePostgresqlIT {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    @Test
    void observesHibernateOverHikariOnPostgresql(@TempDir Path directory) throws Exception {
        HibernateWorkload.verify(POSTGRES.getJdbcUrl(), "org.postgresql.Driver", POSTGRES.getUsername(), POSTGRES.getPassword(), "postgresql", directory);
    }
}
