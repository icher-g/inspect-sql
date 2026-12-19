# First end-to-end release

Status: proposed implementation plan. Target: `0.1.0`.

## Outcome

A deployer adds InspectSQL to the runtime classpath and enables it through the
application's JDBC URL. InspectSQL collects observations and writes reports
automatically. The default is one text report to stdout on graceful shutdown.
A service can configure periodic output to a destination such as an offline
HTML file. The HTML report lets users search by SQL, relation, or query ID and
see parameterized SQL, SQM structure, findings, execution statistics, and
recent notable events. Versioned JSON supports automated analysis.

The standalone SQM analyzer and the Statement and PreparedStatement execution
paths are implemented.
See the [simulator](../inspectsql-simulator/README.md) for JDBC URL configuration
and the [integration suite](../inspectsql-it/README.md) for the PostgreSQL test.
See [JDBC observation](../README.md#jdbc-observation) for execution coverage,
update-count semantics, and delegation boundaries. The simulator continuously
replays a SQL workload and uses the driver's automatic reporting.

## Scope and decisions

- Java 21, Maven, and package prefix `io.github.icherg.inspectsql`.
- PostgreSQL is the first tested dialect; support is defined by tested SQL and
  driver versions rather than by a blanket SQM compatibility claim.
- JDBC driver discovery and opt-in through the `jdbc:inspectsql:` URL prefix.
- One bounded queue and one background analysis worker per JDBC source.
- Statement and PreparedStatement execution, including batches and failures.
- Counts, failures, total/min/max/average duration, and known update counts.
- A bounded query catalog with stable pattern IDs and statistics per runtime,
  source, and pattern.
- Initial rules: wildcard projection, row multiplication in Cartesian joins, large IN list.
- A relation inventory and rankings based on observed workload, backed by SQM
  structure and aggregated execution statistics.
- Automatic text, HTML, or JSON reports controlled by deployment settings,
  with optional rate-limited SLF4J records for notable events.
- No bind capture, result-set instrumentation, percentiles, N+1 detection,
  dashboard, plan collection, query enforcement, or SQL rewriting.

CallableStatement execution, vendor interfaces, generated keys, and multiple
results need explicit delegation tests and documented observation limits. Basic
execution observation must survive unsupported SQL, including DDL.

## Module boundaries

| Module | Responsibility |
| --- | --- |
| `inspectsql-core` | Configuration, execution events, bounded processing, SQM adapter, query catalog, workload analytics, notable events, snapshots, lifecycle, reporting |
| `inspectsql-jdbc` | Discoverable JDBC driver, internal connection and statement wrappers, execution capture, and reporting lifecycle wiring |
| `inspectsql-simulator` | Runnable JDBC workload for checking connection wiring and diagnostics |
| `inspectsql-it` | Hibernate and HikariCP tests on H2 and opt-in PostgreSQL tests with Testcontainers |

Core must not depend on Spring, a JDBC driver, or a logging implementation.
Add dependency versions when used and manage them in the parent. Analysis and
collector APIs use SQM statements. Reports expose InspectSQL's own data model.
The analyzer uses the parser, renderer, model, and JSON APIs from SQM 0.5.1.

## Data flow and contracts

```text
Application or pool -> InspectSQL JDBC driver -> connection/statement -> PostgreSQL JDBC driver
                                      |
                               execution event
                                      |
                             bounded non-waiting offer
                                      |
                                  one worker
                                      |
                             SQM parse and normalize
                                      |
                             inspection and pattern cache
                                      |
                      query catalog + source statistics
                              + notable events
                                      |
                         joined snapshot -> configured text / HTML / JSON output
                         optional concise event logging
```

### Capture

Measure the delegated execution call with `System.nanoTime()`, publishing an
event after completion or failure. Preserve the original return value or thrown
exception. If instrumentation fails, skip that observation or its structural
analysis and record a diagnostic. Leave the SQL call and its outcome with the
driver. Fatal JVM errors remain outside this failure policy.

The driver gives each monitor an observation log. By default each source writes
to `inspectsql-<source>-diagnostics.log` in the working directory. An explicit
`inspectsql.diagnostics.file` path receives diagnostic entries from all sources,
with the source ID on each entry. A separate worker batches repeated warnings
and errors and creates the file on the first write. A JDBC registration failure
uses `inspectsql-diagnostics.log` by default and is written directly without
starting either worker or registering a shutdown hook. Diagnostics identify the
failed operation and the exception type for caught runtime failures. Validation
errors name the setting and its requirement. Diagnostic output excludes SQL,
bind values, supplied configuration values, and raw exception text.
An unwritable destination is reflected in `diagnosticWriteFailures` in the
snapshot. An invalid `inspectsql.diagnostics.file` path uses the default
diagnostics files and records `INVALID_DIAGNOSTICS_FILE`.

The JVM discovers the InspectSQL driver through the JDBC service provider
file. Use `jdbc:inspectsql:<subprotocol>:...` to enable capture for an installed
JDBC driver. InspectSQL forwards `jdbc:<subprotocol>:...` and uses the lowercase
subprotocol as the source ID. Connections with the same subprotocol share one
monitor and analyzer. The supported SQM profiles are PostgreSQL, MySQL, Oracle,
and SQL Server. Unknown dialects use ANSI analysis with their own monitors.
Directly constructed vendor DataSources need their own wiring. Each monitor
starts on its first observed connection. The driver stops all monitors on
deregistration or JVM shutdown. If analyzer initialization fails, the driver
logs the error and returns the native connection. A later connection can retry
initialization for that source.

An event contains SQL where available, source ID, completion time,
execution kind, elapsed duration, outcome, optional SQLState/vendor code, and update-count
metadata. Never retain live JDBC objects, Throwable objects, or bind values in
the event. Capture no database error message by default.

Do not invoke JDBC getters solely to enrich an event if that could change
behavior or introduce driver calls. Capture counts already returned by methods;
represent unavailable counts explicitly. Preparing a statement is not an
execution. Do not count internal wrapper delegation twice.

The queue uses a non-waiting offer; a full queue drops the event and increments
a thread-safe loss counter. This does not promise zero contention or zero
allocation. If configured, apply the SQL length policy at capture, before the
statement is queued for analysis. Preserve execution timing and outcome and log
the skip reason, source, and input length. A future explicit dump destination may
capture skipped SQL for investigation. Keep that output separate from routine logs.

### Analysis and identity

Select a `DialectProfile` for each source. It carries SQM's `SqlDialectId` and a
settings key that identifies the registered parsing rules. Register SQM factories
in the `Parsers` and `Renderers` repositories by dialect ID. The analyzer looks
up the parser when it needs to parse SQL. The renderer uses the dialect ID on
the catalog entry to select its renderer. Fixtures exercise PostgreSQL and MySQL.

The ID has the form `dialect:<version>:<digest>`. The SHA-256 input includes the
fingerprint version, dialect, settings key, and sorted SQM JSON representation
of the normalized statement. Display formatting and diagnostic configuration
are independent. Use the full ID for references and a short prefix for display
and search. Check fingerprint fixtures before upgrading SQM and bump the
fingerprint version if the identity encoding changes.

Normalization replaces inline SQL literals with `?` and groups them with existing
JDBC `?` markers in the same positions. Unhinted statements use `v1`. Statements
with hints use `v2`, which retains hint arguments in the model and fingerprint.
The retained SQM tree distinguishes `$1` from
`$2`, regardless of how the SQM renderer displays them. SQM decides which input
its dialect supports. Record gaps in SQM, for example [PostgreSQL hint comments](https://github.com/icher-g/sqm/issues/521).
The analyzer returns a reason without SQL or exception text when SQM cannot
parse or normalize the statement.

Keep the normalized SQM statement with its catalog ID. Render that tree with SQM
on demand. The parameterized view can render hints in the selected dialect,
remove them from a copy of the tree, or mark each removed hint with a
`/* hint removed */` comment at its statement or table reference. The last
option is the default. If rendering fails, keep the available catalog data.
Normalized SQL can still reveal identifiers. Configured capture limits apply
before the analyzer runs.

Each monitor calls one `SqlAnalyzer`. `QueryAnalyzer` receives its inspectors
as a list. It parses each statement and derives its normalized pattern.
Inspectors that opt in to normalized statements receive that pattern's SQM tree.
Other inspectors receive the original read-only tree for the current execution.
Each returns zero or more results with a stable code and safe scalar evidence.
`QueryAnalysis.Available` carries each
result with its inspector ID. The monitor counts the executions in which each
distinct result appeared. Results with different evidence can share a pattern
ID and keep separate counts. The snapshot retains the first 64 distinct results
per pattern and counts omitted result occurrences. Runtime inspector failures
write `INSPECTOR_FAILED` and allow the remaining checks and execution statistics
to proceed.

JDBC takes a snapshot of system properties through `Configuration`
when the monitor starts. The comma-separated IDs in `inspectsql.inspectors`
select from the built-in inspector registry. The default list contains
`inspectsql.structure`. Inspectors read their own settings from that same
configuration and supply defaults. Unknown IDs or invalid values produce an
`INVALID_INSPECTOR_CONFIGURATION` warning and leave query capture running.

For structural counts, register the names and node matchers that a feature needs.
A `StructureCollector` runs them over one SQM visitor pass. The built-in
`QueryInspector` reports wildcard projections, row multiplication in Cartesian
joins, and large IN lists. Its findings carry severity, structural locations, scalar
evidence, and suggested investigations. The source snapshot reports the analyzer
implementation's revision number. SQM represents comma joins and `CROSS JOIN`
with the same node.
The inspector visits that node and skips joins to lateral inputs.

The source snapshot and text report carry one analysis revision and retain
distinct finding counts by pattern. `QueryReport` joins those counts to rendered
SQL and an SQM structural summary, including for patterns with zero findings.
The text view shows normalized SQL, execution counts, JDBC call timings, and
findings. The report data model exposes the structural summary.

The JDBC analysis worker uses a least-recently-used inspection cache per
source and configuration. It looks up results by pattern ID after parsing and
normalization, so literal variants reuse findings from inspectors that accept
normalized statements. The default cache holds findings for up to 256 patterns
and accepts SQL up to 4,096 UTF-16 code units. It stores pattern IDs and
successful inspector results. Parsing failures have no pattern ID, and failed
inspections retry on the next execution. Diagnostics count evictions.

The worker also keeps an independent, least-recently-used cache of complete
analysis for exact prepared SQL templates from the same source. A hit bypasses
parsing, fingerprinting, and inspection. Each invocation still contributes its
own timing and outcome. Cache entries contain the prepared SQL text and its
successful analysis. Bound values stay with the JDBC driver. Ordinary SQL,
oversized templates, and unsuccessful analysis stay outside this cache.
`QuerySnapshot.preparedCache()` exposes lookup and eviction counts plus live
entry and SQL-character counts. The worker releases the entries on shutdown.

SQL longer than the configured input limit, 131,072 UTF-16 code units by default,
is grouped under `SQL_TOO_LARGE` without
retaining the text for analysis.

For unsupported, oversized, or failed analysis, aggregate timing and outcome by
source and bounded analysis status. These categories have no pattern ID.
Count execution failures and analysis failures independently.

### Catalog, statistics, and notable events

| Dataset | Identity and contents | Update behavior |
| --- | --- | --- |
| Query catalog | Pattern ID, dialect, parameterized SQL, SQM structure | Add per distinct retained pattern. |
| Execution statistics | Runtime ID, source ID, pattern ID, first/last observation, counts, failures, timing and update counts | Aggregate processed executions. Variant-level findings carry observed occurrence counts under the source snapshot's analysis revision. |
| Notable events | Timestamp, runtime and source IDs, event kind, optional pattern ID, and safe details such as duration or SQLState | Record selected slow executions and execution failures under configurable limits. |

Use a runtime instance ID and a source ID distinct from the pattern ID. Identical
SQL from two sources can share a catalog entry while retaining independent
statistics and event histories. The three datasets live in bounded
memory and are published together in one snapshot. Separate on-disk datasets and
historical storage can follow when needed.

Each `QueryMonitor` owns its source's catalog and statistics. It retains the
first groups that fit its configured cap and
aggregates later groups into one overflow total. It exposes immutable snapshots
with accepted, processed, dropped, and abandoned counts. Drop and overflow counts
cover different stages. A processed execution can contribute to overflow when
the catalog is full.

### Aggregation

One worker owns mutable query statistics. Snapshots are immutable and safe for
other threads. Lifetime statistics carry first and last observation timestamps
for retained groups. Report coverage includes observations counted as overflow
without individual pattern details.

Report execution count, success/failure count, elapsed total/min/max/average,
and available update counts. A batch invocation counts as one timed execution;
report its entry count separately. Preserve JDBC unknown-success and failed-entry
sentinels and partial BatchUpdateException results without treating them as rows.
Do not infer individual batch-entry latency.

Execution duration covers the JDBC execution call, including driver/network work;
it is not server-only time and excludes later result consumption. All per-query
statistics describe processed observations. Include accepted, processed, dropped,
analysis-unavailable, and evicted counters plus snapshot time. Do not claim a
dropped event's query identity is known.

## Analytics

| View | First-release insight | Evidence and limits |
| --- | --- | --- |
| Query pattern | Statement kind, relations and aliases, read/write roles, column use in projections, joins, filters, grouping and ordering where identifiable, plus CTEs, nested queries, and row-limit shape | SQM structure. Preserve unresolved column references as unresolved. Physical access behind views and procedures is outside this inventory. |
| Findings | Wildcard projections, possible row multiplication in Cartesian joins, large explicit `IN` lists | Show the observed structure, why it may matter, and what to check. Plans, indexes, selectivity, and rows read require additional evidence. |
| Workload rankings | Most frequent patterns, highest cumulative or average execution duration, failure counts, or finding severity | Use processed observations in the retained statistics. Show first/last observation and loss counters. |
| Relation inventory | Patterns reading or modifying each identifiable relation, with links to those patterns and their associated executions and cumulative duration | Count a pattern once per relation even when it appears under several aliases. A query's full duration contributes to each referenced relation's associated total. Relation durations cannot be added to recover workload duration. |

Derive the relation inventory from the same retained snapshot as the pattern
view. Compute totals for the selected sources and matching patterns before
applying the display limit. Label that scope and show how many pattern links the
limit omits. Distinguish relations named in SQL from derived tables and CTE aliases.

Findings have stable rule IDs, severity, explanation, structural location where
available, and evidence such as a threshold. Rules are configurable and advisory.
Exclude COUNT(*) from wildcard projection. The row multiplication rule flags
non-lateral Cartesian join nodes, including comma joins and `CROSS JOIN`.
Filters can constrain the resulting row combinations. Large IN-list detection
counts explicit entries, with a configurable threshold.

Related query families, time trends, and request-level analytics such as
suspected N+1 and duplicate queries depend on additional grouping, historical
statistics, or request context and are later work.

## Report content and output configuration

### Joined snapshot

Every successfully analyzed fingerprint includes the following, even when it has
no findings:

- A stable versioned fingerprint ID and dialect.
- Pretty-printed normalized SQL rendered from the sanitized SQM model, with
  literal values replaced by placeholders. This is a representative pattern,
  not the original executed SQL.
- An SQM-derived structural summary: statement kind, relations and aliases,
  projections, joins and their predicates, filters, grouping, ordering, row-limit
  shape, and nested-query/CTE counts where applicable. Use explicit unavailable
  fields for unsupported details rather than inferring them from text.
- Findings anchored to the relevant structure, with evidence, why it matters,
  and a suggested investigation. Structural locations refer to the normalized
  representation, not offsets into discarded original SQL.
- Observed executions, failures, timing, available update counts, and retention
  timestamps for each selected source, alongside retained notable events.

For DML, include the target relation, assignment column names, source-query shape,
and RETURNING structure where supported, without retaining assigned literal values.
The summary is a bounded InspectSQL projection of SQM, not a public SQM AST dump.
Use the normalized tree for display and structure-only inspection.
Literal-dependent inspectors use the original parsed model transiently and emit
safe evidence.
For example, a future leading-wildcard rule can report a boolean property without
retaining the matched string. Variants grouped under one fingerprint can produce
different findings. Reports count each finding's observed occurrences.

Example pattern detail as rendered in a report:

```text
InspectSQL | source=postgresql | dialect=postgresql
Processed=120 | dropped=0 | analysis unavailable=0
Statistics: processed observations retained since the timestamps shown

Pattern pg:v1:8c2a...
SELECT *
FROM orders AS o
CROSS JOIN customers AS c
WHERE o.status = ?;

Executions | total=120 | succeeded=120 | failed=0
JDBC time | total=960.000 ms | avg=8.000 ms | min=2.000 ms | max=35.000 ms
Findings:
  ROW_MULTIPLICATION [warning] at join[0] | observed in 120 executions
    The join can form a Cartesian product before filters are applied.
    Check which filters constrain the row combinations and whether the expected row count is intentional.
  WILDCARD_PROJECTION [info] at projection[0] | observed in 120 executions
    All columns are requested. Review whether explicit columns would suffice.

Recent notable events:
  10:42:19 UTC | slow execution | duration=35ms | threshold=30ms
```

HTML opens directly from disk and works offline. It offers a searchable pattern
list, sortable workload columns, a relation view, and expandable details.
Use stable anchors based on the full pattern ID so a user can paste an ID from an
application log and find the pattern. JSON exports the same selected snapshot
with a schema version, explicit units, and catalog, statistics, and event
collections joined by ID. The optional text format is a compact human-readable
summary of the snapshot.

Each included statistics or event record with a pattern ID must resolve to an
entry in that snapshot's catalog. Retain catalog definitions referenced by the
bounded event buffer. If the catalog limit requires dropping a definition that
still has references, prune its dependent records together and count those
omissions. When report filters or size limits omit a pattern, omit its linked
records and disclose the omission. Events with unavailable analysis carry a
reason and no pattern ID. A log record can outlive the retention window, so an
older ID may only resolve in an earlier export if the user saved it.

Include health and loss counters, and label truncated structural details. If
the complete SQL display exceeds the report limit, mark it omitted explicitly.
Show the reason and statistics for unavailable analysis without using raw SQL
as a fallback.

### Notable events and application logs

Capture execution failures and calls above a configured duration threshold in a
bounded recent-event buffer. Keep event retention, event evictions, and log
suppression visible as separate counters so they are distinguishable from lost
execution observations. The source snapshot counts structural findings per
pattern under its analysis revision. Newly discovered findings and analysis failures
may become event kinds later if there is a use case for alerting on them.

Optional SLF4J logging emits a WARN record through
`io.github.icherg.inspectsql.events`. Records identify the driver runtime,
source, and full retained pattern ID, with elapsed nanoseconds and a validated
SQLState when available. A failed call uses `execution_failure`, including
when it also meets the slow threshold. A missing pattern ID carries a reason
for unavailable analysis or catalog overflow. The pattern ID below is abbreviated.

```text
event=slow_execution runtime=run-42 source=postgresql elapsedNanos=35000000 query=pg:v1:8c2a...
```

One rolling-minute limit is shared by every source in the driver runtime.
Each source snapshot exposes its own `suppressedEventLogs` count for records
denied by that limit. Each processed execution still contributes to statistics,
including when its log is suppressed or its event ages out. The application
controls the log file, routing, and rotation through its logging backend.

### Deployment configuration

Keep the native JDBC driver on the runtime classpath, add `inspectsql-jdbc`,
and set the application's JDBC URL to `jdbc:inspectsql:<subprotocol>:...`.
If the connection pool requires an explicit driver class, set it to
`io.github.icherg.inspectsql.jdbc.InspectSqlDriver`.
The driver starts observation and automatic reporting on the first observed
connection. Changing the JDBC URL and deployment settings is sufficient for
an existing application that uses a JDBC URL.

At startup the driver reads JVM system properties through
`Configuration`, which provides typed settings, defaults, and validation.
The driver shares the configuration snapshot across source monitors and the
report worker for the life of the runtime. If the properties
cannot be read, the driver uses defaults and records
`CONFIGURATION_READ_FAILED` in the default diagnostics log. A future
configuration file can supply the same keys through `Configuration`.
The snapshot API supports application-controlled inspection and export.

| JVM property | Default | Behavior |
| --- | --- | --- |
| `inspectsql.observation.queue-capacity` | `256` | Maximum queued observations per source. |
| `inspectsql.observation.max-query-groups` | `1024` | Maximum patterns and statistics groups per source. |
| `inspectsql.observation.shutdown-timeout` | `PT5S` | Positive ISO-8601 time budget for draining observations, final reporting, and diagnostics. |
| `inspectsql.observation.max-sql-characters` | `131072` | Maximum SQL input size for analysis in UTF-16 code units. |
| `inspectsql.observation.max-cached-sql-characters` | `4096` | Maximum SQL length eligible for caching, in UTF-16 code units. |
| `inspectsql.observation.max-cache-entries` | `256` | Maximum patterns with cached inspector results per source. Set to `0` to disable inspector caching. |
| `inspectsql.observation.max-prepared-cache-entries` | `256` | Maximum cached prepared templates per source. Set to `0` to disable prepared-template caching. |
| `inspectsql.observation.max-inspections-per-pattern` | `64` | Maximum distinct findings retained per pattern. |
| `inspectsql.report.enabled` | `true` | Controls automatic output independently of observation. |
| `inspectsql.report.destination` | `stdout` | Selects `stdout`, `stderr`, or `file`. |
| `inspectsql.report.file` | Unset | Supplies the path for a file destination. Relative paths resolve from the process working directory. |
| `inspectsql.report.format` | `text` | Selects `text`, `html`, or `json`. Standard streams support text and JSON. |
| `inspectsql.report.interval` | Unset | A positive ISO-8601 duration enables periodic output. |
| `inspectsql.report.file-window` | Unset | For a file destination, a positive ISO-8601 duration such as `PT1H` creates a separate file per runtime window. |
| `inspectsql.report.on-close` | `true` | Writes a final report when the runtime closes gracefully. |
| `inspectsql.report.pattern-limit` | All retained patterns | A positive count limits each source to patterns with the most total JDBC call time. Linked records omitted by this selection are counted. |
| `inspectsql.report.max-sql-characters` | `65536` | Limits the displayed normalized SQL per pattern, measured in UTF-16 code units. A positive value sets the limit and `0` includes the full normalized SQL. |
| `inspectsql.events.capacity` | `100` | A positive count bounds the recent-event history per source. |
| `inspectsql.events.slow-threshold` | `PT1S` | A positive ISO-8601 duration sets the minimum JDBC call time for a slow event. Failed calls always qualify. |
| `inspectsql.events.log.enabled` | `false` | Enables SLF4J notable-event logs independently of event retention and automatic reporting. |
| `inspectsql.events.log.max-per-minute` | `10` | A positive integer limits log records per rolling minute across all sources in the driver runtime. |

An invalid observation setting restores the observation defaults and records
`INVALID_OBSERVATION_CONFIGURATION`. Invalid event retention settings restore
the default capacity and slow threshold. Invalid logging settings disable event logging. Both cases record
`INVALID_EVENT_CONFIGURATION` with the property name and its validation requirement.

The default opt-in URL produces a text report on graceful shutdown. A
long-running service can refresh the active HTML report every minute and
start a new file each hour with these JVM options.

```text
-Dinspectsql.report.destination=file
-Dinspectsql.report.file=reports/inspectsql.html
-Dinspectsql.report.format=html
-Dinspectsql.report.interval=PT1M
-Dinspectsql.report.file-window=PT1H
```

Validate reporting settings at startup. An invalid setting disables automatic
output for the runtime while JDBC observation continues. The
`INVALID_REPORT_CONFIGURATION` diagnostic includes the property name and its
requirement. Diagnostic logging uses
`inspectsql.diagnostics.file` independently. Optional notable-event logging
uses the application's SLF4J routing and is enabled separately through
configuration.

Report settings also control the view.

- Pattern limit, ordering by total time/average time/count/finding severity,
  source selection, and optional findings-only filtering. Default view includes
  patterns without findings. Finding severity filters findings, not query statistics.
- Inclusion of normalized SQL and structural summaries, output-size limits,
  and explicit truncation markers. The text view prioritizes SQL, execution
  counts, JDBC timings, and findings. HTML and JSON include the structural summary.
- Hint display in parameterized SQL. The default marks removed hints. The report
  can also remove hints silently or preserve their rendered contents.
- Opt-in display of the original SQL for an individual observation, including
  inline values. Capture and retain those samples only when configured and label
  which execution each sample represents. The core renderer accepts the original
  text separately from the catalog entry and returns it as supplied.
- Notable event types, slow threshold, buffer size, and optional logging rate.
  Capture failures in the recent-event buffer by default when its capacity is
  positive. A disabled threshold keeps slow executions out of the buffer.
- Identifier policy: preserve names by default so the report is useful, or redact
  consistently across SQL, summaries, and findings.

Exclude raw SQL, bind values, database exception messages, comments, unverified
hint bodies, and sensitive literal evidence from default output. Preserve
fingerprint distinctions for hints where semantically relevant and report when
display omits them. If safe SQL rendering fails, keep the available structural
fields and mark SQL display unavailable. Escape all displayed content in HTML,
including SQL identifiers, source labels, and diagnostic evidence. Preserved
identifiers can still contain sensitive names.

Prepared SQL text contains placeholders. Displaying actual JDBC bind values
requires a separate opt-in capture policy and a per-execution value list. Keep
that data with the observation when bind capture is added.

### Automatic output

Use one destination and one reporting worker per driver runtime. Each output
cycle takes an immutable snapshot from each active source and writes one
report with source identities and separate per-source statistics. Periodic
reports contain the current retained totals. A file contains the latest
complete report. Stream UTF-8 output to a temporary sibling and replace the
destination atomically after the write finishes. A write or replacement failure
preserves the previous file. Standard streams remain open after publication.
On shared standard streams, application output can appear between report chunks.

When file windows are enabled, the configured path supplies the directory, base
name, and extension. Each filename includes the window's UTC start time and the
runtime ID, so restarts and concurrent runtimes can keep their own reports.
Windows start when the report worker starts. Periodic output refreshes the
active file, a boundary publishes the completed window, and graceful shutdown
publishes the active window when final output is enabled. Boundaries publish
even without a periodic interval. If publication falls behind by several
windows, the worker coalesces overdue boundaries into the latest available
snapshot for the window it was tracking.

The files contain cumulative snapshots of each runtime's retained workload.
Each snapshot preserves the events available at publication. Queue drops
and event evictions between publications can still leave gaps. Shorter
windows preserve snapshots more often, and `inspectsql.events.capacity`
controls how many events a snapshot can include per source. InspectSQL leaves the files
available for the deployer's retention policy.

Coalesce overdue periodic requests and serialize writes to the destination.
A final report takes priority over any queued periodic request.
Keep formatting and I/O off the observation and JDBC execution threads.
Count output failures and report them through value-free diagnostics. Event
logging has its own bounded queue and drop counter.

### Lifecycle and ownership

The InspectSQL runtime owns its workers, queue, and reporters. The application or
pool owns its JDBC resources. Connection and statement close operations continue
to delegate normally. Closing the runtime stops observation while wrapped JDBC
calls continue to delegate.

On driver deregistration or graceful JVM shutdown, stop scheduling periodic
reports and stop accepting observations. Drain accepted work within the shutdown
budget. When final output is enabled, take the final snapshot before discarding
source state and wait for publication within the remaining budget. Record any
abandoned observations or unfinished output. Close is
idempotent, and every execution offered during close is either accepted or
counted as dropped. Maximum input size bounds retained input. Parser timeouts
depend on SQM behavior.

## Implementation milestones

Implement a small vertical slice before broad JDBC coverage. Each milestone must
leave the reactor build green and update the documented behavior.

### 1. Verify SQM and freeze the small analysis contract

- Select an accessible, pinned SQM version and verify Java compatibility.
- Add only the required parser/model/transform/render dependencies.
- Create fixtures for literals, prepared placeholders, quoted identifiers,
  comments, hints, IN lists, unsupported syntax, and the three diagnostic rules.
- Define analysis success/unavailable and keep the normalized SQM statement for
  registered collectors and report-time rendering.
- Verify the shared analyzer against PostgreSQL and MySQL profiles.
- Specify the pattern ID inputs and verify that display and rule settings leave
  the ID stable.

Done when two literal variants group together, distinct structures remain
distinct, and unsupported SQL produces a safe result with no raw-value output.

### 2. Build the smallest observable execution path

- Add immutable configuration, event, analysis-result, and snapshot types as needed.
- Implement bounded submission, one worker, a bounded catalog, statistics per
  source and pattern, and close.
- Discover the InspectSQL driver through JDBC and wrap `Connection` and
  `PreparedStatement` internally for `executeQuery`.
- Preserve delegate exceptions and capture execution timing without fetching rows.
- Add a simple snapshot consumer showing normalized SQL, structure, and statistics.

Done when a real PostgreSQL prepared SELECT reaches a snapshot through SQM,
repeated executions aggregate, and an execution failure reaches the caller unchanged.
This is an internal checkpoint, not a release claiming full JDBC coverage.

### 3. Complete first-release JDBC semantics

- Cover Statement and PreparedStatement execute/query/update/large-update methods.
- Cover statement and prepared batches, clearBatch, reuse, partial failures,
  unknown update counts, and executeLargeBatch.
- Verify getConnection/getStatement wrapper relationships, close, unwrap,
  isWrapperFor, generated keys, multiple results, and unsupported vendor access.
- Document unwrapped access as a possible observation bypass.
- Specify CallableStatement support or observation exclusions explicitly.

Done when contract tests prove delegation and no double counting; integration
tests verify PostgreSQL failures, updates, and partial batch behavior.

### 4. Add workload analytics and joined reports

- Implement the three initial rules and configuration thresholds.
- Add the relation inventory and workload rankings.
- Build the joined snapshot and its offline HTML and versioned JSON formats.
  Wire the driver to publish a text report on graceful shutdown by default
  and support configuration-only destination, format, and periodic output.
- Use the same driver-owned reporting path in the workload simulator.
- Add the bounded notable-event buffer and optional rate-limited SLF4J output.
- Attach safe structural evidence and observed occurrence counts to findings.
  Test literal-dependent finding differences within one fingerprint.
- Verify sanitization, HTML escaping, reference integrity under eviction and
  filtering, and log suppression under repeated failures.

Done when an application that executes ordinary JDBC calls produces its default
report by changing only deployment configuration. A user can search the offline
report for a logged ID and see its parameterized SQL, structure, findings,
statistics, and recent events. The JSON
export contains the equivalent data and validates that every ID resolves within
the snapshot. Distinctive secret markers stay out of default output.

### 5. Showcase reports with a continuous simulator

- Bundle an editable SQL workload that showcases query grouping, structural
  findings, relation usage, and a deliberate execution failure.
- Shuffle the workload for each pass and enqueue each query once with a random
  delay. Execute queries from the bounded queue and repeat until the user types
  `stop` in the terminal.
- Publish periodic reports while the simulator runs and a final report after
  it stops. Document how to run the simulator and inspect its output.

Done when a contributor can run the bundled workload, open its report while
queries are still running, and stop the simulator from the terminal.

### 6. Validate overload and prepare 0.1.0

- Test queue saturation, distinct-SQL churn, cache eviction, catalog overflow,
  reporter and analyzer failures, shutdown deadlines, and submission/close races.
- Benchmark wrapper-only overhead separately from full analysis throughput.
  Include repeated SQL, distinct SQL, and overload; record allocation, throughput,
  and latency distributions against an unwrapped baseline.
- Publish tested versions, SQL coverage, default limits, privacy behavior,
  metric definitions, example output, and known limitations.
- Select a project license and add it before publication; configure release
  coordinates/signing/publishing only for the chosen distribution destination.

Done when the release gates below pass and a release artifact can be reproduced.

## Release gates

- All default unit/contract tests and opt-in PostgreSQL integration tests pass.
- Statement behavior, exceptions, return values, and ownership survive wrapping.
- No SQL parsing or diagnostics run on application execution threads.
- Saturated submission does not wait for queue space; losses remain visible.
- Queue, analysis cache, catalog, statistics, findings, and notable events have
  enforced limits.
- Unsupported SQL retains basic execution observations without leaking its text.
- Slow/failing reporters do not stall processing; analysis failures remain isolated.
- Close is idempotent and bounded, and accounts for unfinished work.
- A plain JDBC application produces the default stdout report on graceful
  shutdown after opting in through its URL. Configuration alone can switch to
  a periodic file report or disable output. A native JDBC URL has no report.
- Sanitization tests cover SQL literals, comments/hints, and database/parser errors.
- Benchmarks and measurement limitations accompany the release.
- The documented simulator publishes live and final reports and stops on command.
- Each analyzed pattern exposes normalized SQL and a structural summary alongside
  its statistics, even when every rule passes. Display failures are explicit.
- Pattern IDs remain stable across report formats and rule settings. Per-source
  statistics stay distinct, and every emitted snapshot reference resolves.
- The offline HTML report and JSON export agree on statistics and findings.
  Test destination selection, filters, file replacement failures, stream
  ownership, event retention, and rate limiting.

## Later work

Additional tested dialects, Spring Boot configuration, Micrometer and OpenTelemetry
adapters, request-scoped suspected N+1 detection, selective origin capture,
percentiles, result consumption timing, related query families, historical
statistics and event storage, and an optional live dashboard. A future
synchronous policy engine must remain separate from this observation pipeline.
