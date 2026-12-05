# PostgreSQL integration tests

Run `mvn -Ppostgresql-it verify` from the repository root with Docker running.
The profile adds this module and Failsafe runs its tests. Testcontainers starts
and cleans up PostgreSQL 18.7 and supplies the URL and credentials. JUnit skips
the suite if Docker is unavailable. Default `mvn verify` excludes this module.

The test connects through the real JDBC service provider and verifies results,
driver exceptions, and query analysis. Two PostgreSQL connections share a
monitor. An H2 connection uses a separate monitor in the same JVM, and both
sources write their own diagnostic files under `target/`.
