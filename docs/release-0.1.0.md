# InspectSQL 0.1.0

InspectSQL observes JDBC executions through the `jdbc:inspectsql:` URL prefix. It groups SQL into stable patterns, reports execution statistics and structural findings, and links notable executions to their patterns. Reports are available as text, offline HTML, and JSON. InspectSQL is licensed under the MIT License.

## Install

Use `io.github.icher-g:inspectsql-jdbc:0.1.0` alongside your application's JDBC driver. Maven resolves `inspectsql-core` transitively. Add `inspectsql:` after `jdbc:` in the connection URL. When a connection pool requires an explicit driver class, use `io.inspectsql.jdbc.InspectSqlDriver`.

```xml
<dependency>
    <groupId>io.github.icher-g</groupId>
    <artifactId>inspectsql-jdbc</artifactId>
    <version>0.1.0</version>
</dependency>
```

## Example report

The default text report includes SQL, outcome counts, and JDBC timing. This excerpt came from two executions of a prepared statement against H2.

```text
SELECT amount
FROM orders
WHERE id = ?

Executions | total=2 | succeeded=2 | failed=0
Findings: none retained
```

## Compatibility

| Path | Versions covered |
| --- | --- |
| Build and runtime | Java 21, Maven 3.9.11 for verification |
| PostgreSQL JDBC | PostgreSQL 18.7, pgJDBC 42.7.15 |
| Hibernate and HikariCP | Hibernate ORM 6.6.59.Final and HikariCP 5.1.0 on H2 2.5.252 and PostgreSQL 18.7 |
| SQL analysis | SQM 0.5.2, with PostgreSQL and MySQL analysis fixtures |

Observation covers execution and batch methods on `Statement` and `PreparedStatement`. Calls on native `CallableStatement` instances and connections obtained directly from vendor data sources bypass observation. SQL analysis depends on the SQM dialect and statement syntax. When analysis is unavailable, the monitor still records the JDBC call's timing and outcome. [JDBC behavior and limitations](https://github.com/icher-g/inspect-sql/blob/v0.1.0/README.md#jdbc-observation)

The default queue holds 256 observations per source. Each source retains up to 1,024 patterns, 256 prepared templates, and 256 normalized inspection cache entries. Reports disclose work lost to queue saturation, catalog overflow, or shutdown. Timings cover delegated JDBC calls, excluding row consumption after the call returns. Batch timings describe invocations, while row totals describe the update counts the driver supplied. [Metric definitions](https://github.com/icher-g/inspect-sql/blob/v0.1.0/docs/first-release-design.md#aggregation) · [Configuration](https://github.com/icher-g/inspect-sql/blob/v0.1.0/docs/first-release-design.md#deployment-configuration)

Default reports parameterize literals and redact parsed hints. They can expose identifiers and retain explicit parameter ordinals such as `$1`. The capture path omits bind values and database exception messages. [Caching and original-text display settings](https://github.com/icher-g/inspect-sql/blob/v0.1.0/README.md)

## Performance evidence

The benchmark suite compares native JDBC, wrapper-only observation, and the full observation path under repeated, distinct, and overload workloads. It reports client throughput, latency percentiles, allocation, and worker delivery. The latest SQM 0.5.2 comparison processed all 1.2 million observations at 40,000 calls/s with both caches enabled. Disabling the prepared cache dropped 10.44% at the same offered rate. These are local H2 results. [Benchmarks and measurement limits](https://github.com/icher-g/inspect-sql/blob/v0.1.0/inspectsql-benchmarks/README.md#sqm-052-cache-measurements)

## Build and verify

From a clean checkout of the release commit, use JDK 21 and start Docker for the PostgreSQL tests.

```sh
mvn -B -ntp -Ppostgresql-it clean verify
```

The standard verification build includes the H2 integration test. The PostgreSQL profile adds tests for prepared statements, batch outcomes, and Hibernate on PostgreSQL. The simulator can be built from source to explore the report formats. [Integration tests](https://github.com/icher-g/inspect-sql/blob/v0.1.0/inspectsql-it/README.md) · [Simulator](https://github.com/icher-g/inspect-sql/blob/v0.1.0/inspectsql-simulator/README.md) · [Release gates](https://github.com/icher-g/inspect-sql/blob/v0.1.0/docs/first-release-design.md#release-gates)
