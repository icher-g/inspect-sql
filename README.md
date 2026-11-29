# InspectSQL

SQL observability and structural diagnostics for Java applications.

InspectSQL will wrap a JDBC `DataSource`, observe executions, and use
[SQM](https://github.com/icher-g/sqm) to group query patterns and identify SQL
structures that deserve investigation. A query catalog gives each parameterized
structure a stable ID. Reports link it to SQM-derived findings, relation usage,
execution statistics, and recent notable events.

The planned inspection workflow starts with a self-contained HTML report and
offers JSON for automation. Applications choose where and when to export reports
and can enable concise, rate-limited SLF4J records for notable events.

## Status

Project skeleton only. Interception, analysis, reporting, and the database example
are not implemented. The build verifies the module structure and compilation;
there are no tests yet.

## Build

Requires JDK 21 and Maven 3.9 or newer:

```shell
mvn verify
```

## Layout

- `inspectsql-core`: processing, SQM analysis, diagnostics, aggregation, and snapshots.
- `inspectsql-jdbc`: JDBC wrappers, depending on core.
- `examples/postgresql`: future runnable PostgreSQL example, depending on JDBC.
- [First-release design](docs/first-release-design.md): scope, architecture, milestones, and release gates.
- [First-release user stories on GitHub](https://github.com/icher-g/inspect-sql/issues) with acceptance criteria for each milestone.

The first release targets PostgreSQL. Framework integrations, live dashboards, N+1
detection, percentiles, and SQL rewriting are outside its scope.
