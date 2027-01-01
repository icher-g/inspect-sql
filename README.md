# InspectSQL

SQL observability and structural diagnostics for Java applications.

InspectSQL observes executions from a configured JDBC connection and uses
[SQM](https://github.com/icher-g/sqm) to group query patterns and identify SQL
structures that deserve investigation. A query catalog gives each parameterized
structure a stable ID. Reports link it to SQM-derived findings, relation usage,
execution statistics, and recent notable events.

The driver writes a text report to stdout on graceful
shutdown. Deployment settings select periodic output, a file destination,
HTML, or JSON. The application enables observation through its JDBC URL.
See the [reporting design](docs/first-release-design.md#deployment-configuration).

For file output, set `-Dinspectsql.report.file-window=PT1H` to keep a
separate report file for each hour of the driver runtime. Use
`-Dinspectsql.report.interval=PT5M` to refresh the active file every five
minutes. At each boundary the driver saves the completed window as a
timestamped snapshot and keeps earlier files. Each snapshot contains
cumulative statistics and the events still retained when it was taken.

## Correlate application logs with reports

Set `-Dinspectsql.events.log.enabled=true` to send slow and failed execution
records to the `inspectsql.events` SLF4J logger at WARN. Use
your application's SLF4J provider to route the records. Set
`-Dinspectsql.events.log.max-per-minute=20` to change the default limit of 10
records per rolling minute across all sources in one driver runtime. Event
retention and report publication have their own settings.

Copy the full `query` value into the HTML pattern search or look up `patternId`
in the JSON catalog. Use `runtime` and `source` to find the matching snapshot.
Older events can age out while their patterns remain searchable. If a report
filter omits the pattern, look in an earlier export that retained it. Snapshots
and reports count rate-limited logs separately from evicted events.

## Status

The core analyzes SQL using a supplied SQM dialect profile. It returns a stable
pattern ID and a normalized SQM statement for diagnostics and report rendering.
The analysis fixtures cover PostgreSQL and MySQL. The JDBC driver observes
statement and prepared-statement executions through a JDBC URL prefix and builds
an immutable snapshot. The text report shows each pattern's SQL, execution
counts, JDBC call timings, and findings. The simulator uses the same automatic
reporting path as other JDBC applications.

```java
var parsers = new Parsers(Map.of(SqlDialectId.POSTGRESQL, PostgresSpecs::new));
var renderers = new Renderers(Map.of(SqlDialectId.POSTGRESQL, () -> new PostgresDialect(new OrdinalParamExprRenderer())));
var profile = new DialectProfile(SqlDialectId.POSTGRESQL, "18.0");
var sql = "SELECT * FROM orders WHERE id = 123";
var analysis = new QueryAnalyzer(profile, parsers).analyze(sql);
if (analysis instanceof QueryAnalysis.Available available) {
    new QueryRenderer(renderers).render(available.pattern()).ifPresent(System.out::println);
}
```

InspectSQL types are in `io.inspectsql.core.analysis`. Include the
SQM parser and renderer artifacts for the dialect you supply. See the
[analysis contract](docs/first-release-design.md#analysis-and-identity) for
normalization rules and availability limits.

Configure parameterized SQL with `new QueryRenderer(renderers, hintDisplay)`.
`HintDisplay.MARK_REMOVED` is the default. It places a `/* hint removed */`
comment at the statement or table reference for each removed hint.
`HintDisplay.REMOVE` omits hints silently. `HintDisplay.PRESERVE` renders the
parsed hints in the selected SQM dialect, including their argument values.
SQM 0.5.2 recognizes PostgreSQL `pg_hint_plan` hints on `SELECT` statements.
The JDBC driver and the PostgreSQL renderer configuration above preserve explicit
`$1`, `$2`, and subsequent ordinals in reports. JDBC parameters and normalized
literals render as `?`.

For reports that explicitly allow original SQL, construct the renderer with
`QueryRenderer.Display.INCLUDE_ORIGINAL` and call `renderOriginal` with the SQL
from the selected observation. The original text includes its inline literals.
JDBC bind values are separate from the SQL text.

### Structural findings

The built-in query inspector flags bare or qualified wildcard projections,
potential row multiplication in Cartesian joins, and explicit `IN` or
`NOT IN` lists above the configured number of entries. `COUNT(*)` does not
trigger a finding. A row in a tuple list counts as one entry.

Standalone callers can create an `Configuration` from their
application settings and pass the enabled built-in inspectors to `QueryAnalyzer`.

```java
var configuration = Configuration.of(Map.of(
    "inspectsql.inspectors.inspectsql.structure.inListThreshold", "50",
    "inspectsql.inspectors.inspectsql.structure.wildcardProjection", "false"));
var inspectors = QueryInspectors.configured(configuration, () -> System.err.println("Invalid inspector configuration"));
var analyzer = new QueryAnalyzer(profile, parsers, inspectors);
```

Import `Configuration` from `io.inspectsql.core.configuration`.
You can also pass an explicit list of inspectors to `QueryAnalyzer`.
The two-argument constructor runs parsing and normalization with an empty list.

| Structural inspector key | Default |
| --- | --- |
| `wildcardProjection` | `true` |
| `rowMultiplication` | `true` |
| `largeInList` | `true` |
| `inListThreshold` | `100` |

The threshold is a nonnegative integer. Missing or invalid values use the
inspector's defaults. Prefix the keys with
`inspectsql.inspectors.inspectsql.structure.`, for example
`-Dinspectsql.inspectors.inspectsql.structure.inListThreshold=50` with JDBC.
JDBC logs invalid settings or unknown inspector IDs as
`INVALID_INSPECTOR_CONFIGURATION`.

Build a report from a `QueryMonitor.snapshot()` or, in a JDBC application,
retrieve the snapshot from the registered driver. The snapshot shows
observations processed by the background worker at the time of the call.
Use a `QueryRenderer` with the matching SQM dialect as in the example above.

```java
var driver = (InspectSqlDriver) DriverManager.getDriver(inspectSqlUrl);
var renderer = new QueryRenderer(renderers);
int maxSqlCharacters = Configuration.fromSystemProperties().getReportMaxSqlCharacters();
var reports = driver.snapshots().stream()
    .map(snapshot -> QueryReport.from(snapshot, renderer, maxSqlCharacters))
    .toArray(QueryReport[]::new);
try (var output = Files.newOutputStream(Path.of("inspectsql.html"))) {
    new HtmlInspectWriter().write(output, reports);
}
```

`QueryReport`, `InspectWriter`, and the three report writers are in
`io.inspectsql.core.report`. Each writer takes a caller-owned
`OutputStream` and one or more reports through `write(output, reports...)`.
The writer streams one UTF-8 document and leaves the stream open.
Report and snapshot records mark fields that can be absent with `@Nullable`.

Each pattern includes normalized SQL and a summary of its SQM structure,
even when no findings were observed. The offline HTML report supports search
by pattern ID, SQL, or relation, sortable workload metrics,
and expandable details with recent slow or failed calls. The relation inventory
shows read and write usage. Use `JsonInspectWriter` to export the same source
snapshot using schema version 1, nanosecond durations, and UTC timestamps.
Each source has a catalog, statistics and retained events linked by
`patternId`. Coverage includes observation loss, catalog overflow,
event evictions, and rate-limited event logs. `filterPatterns(...)` keeps linked statistics and events
with the selected patterns and counts the omissions.

Reports default to 65,536 characters of normalized SQL per pattern. Set
`-Dinspectsql.report.max-sql-characters=131072` to raise the limit or
`-Dinspectsql.report.max-sql-characters=0` to include the full normalized SQL.
Programmatic exports can pass the limit to
`QueryReport.from(snapshot, renderer, maxSqlCharacters)`.

The [simulator](inspectsql-simulator/README.md) can generate an example.

The text view shows total, successful, and failed
executions alongside total, average, minimum, and maximum JDBC call time in
milliseconds. Each finding includes severity, a structural location
where available, safe evidence, and a suggested investigation. Built-in
locations are zero-based positions among nodes of that kind in SQM traversal
order. Comma joins and `CROSS JOIN` share a structural finding when they
represent the same Cartesian join. The rule skips joins to lateral inputs,
including SQL Server `CROSS APPLY`. Its evidence describes the join shape.
Use filters and input cardinalities to assess the actual row count.

Each source snapshot carries one revision number for the analyzer implementation.
Within the snapshot, counts are per pattern and distinct finding. Different
evidence or locations get separate counts. Each pattern retains up to 64 distinct
findings and reports omitted occurrences.

### Query inspectors

A `QueryInspector` checks a parsed SQM `Statement`. The analyzer reads the
supplied list at construction and gives each inspector the same parsed
tree. An inspector returns a list of `InspectionResult` values with codes and
optional scalar evidence. `QueryAnalysis.Available` includes the results with
their inspector IDs.

`QueryInspectors.configured` selects enabled built-ins from the comma-separated
`inspectsql.inspectors` setting. It defaults to `inspectsql.structure`.
An empty value disables all inspectors. JDBC reads InspectSQL system properties
into an `Configuration` when its first source monitor starts. Embedded
applications can supply their own `QueryInspector` instances in the analyzer's
list.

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

By default each JDBC source queues up to 256 observations and retains up to 1,024 query
patterns with their statistics. A full queue drops new observations. Once the
catalog is full, new patterns count toward overflow and existing patterns
continue to accumulate statistics. Reports disclose drops, overflow, abandoned
observations, omitted findings, and event evictions.

With the default input limit, SQL over 131,072 UTF-16 code units still runs through JDBC and contributes
timing and outcome statistics under `SQL_TOO_LARGE`. The monitor skips analysis
and retains no text for those executions. The JDBC worker reuses successful
analysis of exact prepared SQL templates, with up to 256 templates per source
by default. It also caches eligible findings by normalized pattern ID, which
allows reuse across different SQL texts. Both caches accept SQL up to 4,096
UTF-16 code units by default. Set `inspectsql.observation.max-prepared-cache-entries=0`
to disable prepared-template reuse independently.
Set the `inspectsql.observation.*` JVM properties to tune these limits.
[Observation settings](docs/first-release-design.md#deployment-configuration)

`prepareCall` returns the native `CallableStatement`, whose executions are
outside observation. `unwrap` and `isWrapperFor` recognize JDBC interfaces
implemented by the wrapper and delegate other requests to the driver. Calls
through a native object returned for a vendor interface can bypass observation.

### Load and observation coverage

In a local H2 benchmark, InspectSQL processed every observation at **40,000 JDBC
calls per second across four clients** in two 30-second runs, for 2.4 million
observations total. The clients shared one source and repeatedly executed one
prepared query with different bind values. The runs used a warm prepared-template
cache, the default 256-entry queue, and disabled report generation. Both runs at
80,000 calls per second recorded drops. [Benchmark results and reproduction](inspectsql-benchmarks/README.md#observation-capacity-under-paced-load)

The rate your application can sustain depends on how much analysis each query
needs, how often templates are reused, and how bursty submissions are. With an
empty 256-entry queue, a worker pause of about 3.2 ms can fill it at 80,000 calls
per second. A larger `inspectsql.observation.queue-capacity` provides more room
for short bursts. The worker still has to keep up over time.

To check coverage at your expected load, compare the observation counters in
reports or `QuerySnapshot.delivery()` before the run and after the queue drains.
Full coverage means `dropped` and `abandoned` stayed flat and the increase in
`processed` matches the increase in `accepted`. `QUEUE_FULL` in the diagnostic
log identifies drops caused by a full queue.

## Hibernate with HikariCP

Put `io.github.icher-g:inspectsql-jdbc` and your database's JDBC driver on the
runtime classpath. Set the pool's JDBC URL to use the `jdbc:inspectsql:` prefix.
InspectSQL then observes Hibernate's executed SQL, including JDBC batches.

For a Hibernate-managed pool, add `org.hibernate.orm:hibernate-hikaricp` at
the same version as Hibernate ORM. Use the following settings alongside your
database credentials. [Hibernate modules](https://hibernate.org/orm/releases/6.6/)
· [Hibernate HikariCP configuration](https://docs.hibernate.org/orm/6.6/userguide/html_single/#database-access-hikaricp)

```properties
hibernate.connection.url=jdbc:inspectsql:postgresql://localhost:5432/app
hibernate.connection.driver_class=io.inspectsql.jdbc.InspectSqlDriver
hibernate.hikari.maximumPoolSize=10
```

For Spring Boot's auto-configured pool, use the same values in
`spring.datasource.url` and `spring.datasource.driver-class-name`.
[Spring Boot data source configuration](https://docs.spring.io/spring-boot/reference/data/sql.html#data.sql.datasource)

If the application creates its own `HikariDataSource`, set `jdbcUrl` and
`driverClassName` on its `HikariConfig` and pass the pool to Hibernate through
`hibernate.connection.datasource`. Configure a JNDI pool at its source. A vendor
data source that creates connections directly needs separate wrapping.
[Hibernate data source configuration](https://docs.hibernate.org/orm/6.6/userguide/html_single/#database-access-datasource)

InspectSQL writes a text report on graceful JVM shutdown by default. The
same reporting settings apply to Hibernate workloads.
[Report settings](docs/first-release-design.md#deployment-configuration)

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

See the [0.1.0 release notes](docs/release-0.1.0.md) for compatibility and
measurements, and the [release guide](docs/releasing.md) for bundle preparation.

## Layout

- `inspectsql-core`: processing, SQM analysis, diagnostics, aggregation, and snapshots.
- `inspectsql-jdbc`: JDBC driver integration and internal JDBC wrappers, depending on core.
- `inspectsql-simulator`: runnable JDBC workload for manual testing.
- `inspectsql-it`: Hibernate and HikariCP coverage on H2 and opt-in PostgreSQL tests.
- [Opt-in JDBC overhead benchmarks](inspectsql-benchmarks/README.md) run with JMH.
- [First-release design](docs/first-release-design.md): scope, architecture, milestones, and release gates.
- [First-release user stories on GitHub](https://github.com/icher-g/inspect-sql/issues) with acceptance criteria for each milestone.

The first release is tested end to end with PostgreSQL. The `jdbc:inspectsql:`
prefix delegates to the driver named in the rest of the URL. Analysis uses the
matching SQM dialect when available and ANSI otherwise. Framework-specific adapters,
live dashboards, N+1 detection, percentiles, and SQL rewriting are outside the
first release scope.

## License

InspectSQL is distributed under the [MIT License](LICENSE).
