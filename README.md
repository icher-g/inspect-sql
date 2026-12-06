# InspectSQL

SQL observability and structural diagnostics for Java applications.

InspectSQL observes executions from a configured JDBC connection and uses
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
The analysis fixtures cover PostgreSQL and MySQL. The JDBC driver observes
statement and prepared-statement executions through a JDBC URL prefix and builds
an immutable snapshot. Report exports are an upcoming milestone.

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

Configure parameterized SQL with `new QueryRenderer(renderers, hintDisplay)`.
`HintDisplay.MARK_REMOVED` is the default. It places a `/* hint removed */`
comment at the statement or table reference for each removed hint.
`HintDisplay.REMOVE` omits hints silently. `HintDisplay.PRESERVE` renders the
parsed hints in the selected SQM dialect, including their argument values.

For reports that explicitly allow original SQL, construct the renderer with
`QueryRenderer.Display.INCLUDE_ORIGINAL` and call `renderOriginal` with the SQL
from the selected observation. The original text includes its inline literals.
JDBC bind values are separate from the SQL text.

### Query inspectors

A `QueryInspector` is one check on a parsed SQM `Statement`. To supply checks
directly, pass a list to `new QueryAnalyzer(profile, parsers, inspectors)`.
The analyzer parses each statement once and gives the same parsed tree to
each enabled inspector. An inspector returns a list of `InspectionResult`
values, each with a code and optional scalar evidence. `QueryAnalysis.Available`
includes the results and their inspector IDs. The snapshot counts executions
for each distinct result per retained query pattern.

For JDBC, register provider classes with public no-argument constructors in
`META-INF/services/io.github.icherg.inspectsql.core.analysis.QueryInspector`.
Enable their IDs with `-Dinspectsql.inspectors=id1,id2` when starting the
application. Each monitor reads the enabled list when it starts. Omit the
property or leave it blank to run without inspectors. InspectSQL currently
ships no built-in inspectors.

## JDBC observation

Use `jdbc:inspectsql:<subprotocol>:...` with the native JDBC driver on the
classpath. InspectSQL observes `executeQuery`, `execute`, `executeUpdate`,
`executeLargeUpdate`, `executeBatch`, and `executeLargeBatch` on `Statement` and
`PreparedStatement`. It times each call once, including calls that throw, and
offers the observation to a bounded queue. JDBC return values, generated keys,
result navigation, and exceptions follow the native driver. Result sets obtained
through an observed statement return that statement from `getStatement` when
the driver identifies it as the owner. The wrapper delegates row access and
closure.

Snapshot groups expose call counts and durations through `invocations()`.
`inspectionStatistics()` contains the findings and the number of omitted
occurrences. `updateCounts()` reports the known row total and the number of
known update counts, including zeros. `execute` returns a boolean, so its update
count is unavailable to the monitor. Application calls to `getUpdateCount` and
`getLargeUpdateCount` go straight to the driver. A batch contributes one timed execution and a separate
entry count based on successful `addBatch` calls since the last `clearBatch` or
batch execution, or the length of the driver count array if it is larger. The
monitor classifies partial counts carried by `BatchUpdateException`. When a
snapshot group contains batches, its `batchOutcome()` contains the entry count,
batch-only invocation statistics, and batch-only update counts. It
distinguishes known counts, including zero, successful entries with an unknown
row count (`SUCCESS_NO_INFO`), and failed entries (`EXECUTE_FAILED`). Entries
without a classified driver result, such as those missing from a partial count
array, are reported as unreported. Duration is available at invocation level.
The known row total saturates at `Long.MAX_VALUE`.

Prepared batches use their SQL template for analysis. Batches submitted through
`addBatch(String)` are grouped under `NO_SQL`. Unsupported SQL, including DDL
that SQM cannot analyze, keeps basic execution statistics in the unavailable
group for its analysis status. InspectSQL captures no bind values or database
exception messages.

`prepareCall` returns the native `CallableStatement`, whose executions are
outside observation. `unwrap` and `isWrapperFor` recognize JDBC interfaces
implemented by the wrapper and delegate other requests to the driver. Calls
through a native object returned for a vendor interface can bypass observation.

## Build

Requires JDK 21 and Maven 3.9 or newer:

```shell
mvn verify
```

CI runs the same build for pull requests and pushes to `main`. Each run makes
Surefire test results and JaCoCo coverage reports available as an artifact.

Run the [simulator](inspectsql-simulator/README.md) to see the JDBC wiring and
inspect the diagnostic log. Use `mvn -Ppostgresql-it verify` for the opt-in
[PostgreSQL integration suite](inspectsql-it/README.md).

## Layout

- `inspectsql-core`: processing, SQM analysis, diagnostics, aggregation, and snapshots.
- `inspectsql-jdbc`: JDBC driver integration and internal JDBC wrappers, depending on core.
- `inspectsql-simulator`: runnable JDBC workload for manual testing.
- `inspectsql-it`: real PostgreSQL tests, enabled by the `postgresql-it` profile.
- [First-release design](docs/first-release-design.md): scope, architecture, milestones, and release gates.
- [First-release user stories on GitHub](https://github.com/icher-g/inspect-sql/issues) with acceptance criteria for each milestone.

The first release is tested end to end with PostgreSQL. The `jdbc:inspectsql:`
prefix delegates to the driver named in the rest of the URL. Analysis uses the
matching SQM dialect when available and ANSI otherwise. Framework integrations,
live dashboards, N+1 detection, percentiles, and SQL rewriting are outside the
first release scope.
