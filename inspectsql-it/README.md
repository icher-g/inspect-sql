# PostgreSQL integration tests

Run `mvn -Ppostgresql-it verify` from the repository root with Docker running.
The profile adds this module and Failsafe runs its tests. Testcontainers starts
and cleans up PostgreSQL 18.7 and supplies the URL and credentials. JUnit skips
the suite if Docker is unavailable. Default `mvn verify` excludes this module.

The suite connects through the real JDBC service provider and verifies results,
driver exceptions, and query analysis. Two PostgreSQL connections share a
monitor. An H2 connection uses a separate monitor in the same JVM, and both
sources write their own diagnostic files under `target/`. The suite also checks
PostgreSQL updates, generated keys, multiple results, and partially successful
`Statement` and `PreparedStatement` batches against snapshot statistics. A
rewritten insert batch exercises `SUCCESS_NO_INFO`, `clearBatch`, and reuse
with `executeLargeBatch`.
