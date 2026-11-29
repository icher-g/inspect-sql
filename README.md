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

The core analyzes SQL using a supplied SQM dialect profile. It returns a stable
pattern ID and a normalized SQM statement for diagnostics and report rendering.
The analysis fixtures cover PostgreSQL and MySQL. JDBC capture and reporting
are upcoming milestones.

```java
var parsers = new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new));
var renderers = new Renderers(Map.of(SqlDialectId.POSTGRESQL, PostgresDialect::new));
var profile = new DialectProfile(SqlDialectId.POSTGRESQL, "18.0");
var sql = "SELECT * FROM orders WHERE id = 123";
var analysis = new QueryAnalyzer(profile, parsers).analyze(sql);
if (analysis instanceof QueryAnalysis.Available available) {
    new QueryRenderer(renderers).render(available.pattern()).ifPresent(System.out::println);
}
```

InspectSQL types are in `io.github.icherg.inspectsql.core.analysis`. Include the
SQM parser and renderer artifacts for the dialect you supply. See the
[analysis contract](docs/first-release-design.md#analysis-and-identity) for
normalization rules and availability limits.

For reports that explicitly allow original SQL, construct the renderer with
`QueryRenderer.Display.INCLUDE_ORIGINAL` and call `renderOriginal` with the SQL
from the selected observation. The original text includes its inline literals.
JDBC bind values are separate from the SQL text.

## Build

Requires JDK 21 and Maven 3.9 or newer:

```shell
mvn verify
```

CI runs the same build for pull requests and pushes to `main`. Each run makes
Surefire test results and JaCoCo coverage reports available as an artifact.

## Layout

- `inspectsql-core`: processing, SQM analysis, diagnostics, aggregation, and snapshots.
- `inspectsql-jdbc`: JDBC wrappers, depending on core.
- `examples/postgresql`: future runnable PostgreSQL example, depending on JDBC.
- [First-release design](docs/first-release-design.md): scope, architecture, milestones, and release gates.
- [First-release user stories on GitHub](https://github.com/icher-g/inspect-sql/issues) with acceptance criteria for each milestone.

The first release targets PostgreSQL. Framework integrations, live dashboards, N+1
detection, percentiles, and SQL rewriting are outside its scope.
