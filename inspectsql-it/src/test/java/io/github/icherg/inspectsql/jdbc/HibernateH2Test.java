package io.github.icherg.inspectsql.jdbc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class HibernateH2Test {
    @Test
    void observesHibernateOverHikariOnH2(@TempDir Path directory) throws Exception {
        HibernateWorkload.verify("jdbc:h2:mem:hibernate_it", "org.h2.Driver", "sa", "", "h2", directory);
    }
}
