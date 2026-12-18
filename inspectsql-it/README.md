# Integration tests

`mvn verify` runs the Hibernate and HikariCP compatibility test on in-memory H2.
`mvn -Ppostgresql-it verify` also runs the PostgreSQL tests through Failsafe.
Testcontainers starts PostgreSQL 18.7 and supplies the JDBC URL and credentials.
JUnit skips the PostgreSQL tests when Docker is unavailable.

The same Hibernate 6.6.59.Final and HikariCP 5.1.0 workload runs on each
database with observed and native JDBC URLs. The tests check HQL reads with
different bind values, an update, batched inserts, a duplicate-key failure,
rollback, and use of the application-owned pool after Hibernate shuts down.
The observed URL publishes a JSON report with grouped reads, batch counts,
and the failure's SQLState. The native URL produces no report.
[Hibernate JDBC setup](../README.md#hibernate-with-hikaricp)

The PostgreSQL suite also connects through the real JDBC service provider and verifies results,
driver exceptions, and query analysis. Two PostgreSQL connections share a
monitor. An H2 connection uses a separate monitor in the same JVM, and both
sources write their own diagnostic files under `target/`. The suite also checks
PostgreSQL updates, generated keys, multiple results, and partially successful
`Statement` and `PreparedStatement` batches against snapshot statistics. A
rewritten insert batch exercises `SUCCESS_NO_INFO`, `clearBatch`, and reuse
with `executeLargeBatch`.
