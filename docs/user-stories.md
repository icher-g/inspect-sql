# InspectSQL 0.1.0 user stories

The first release serves Java developers who want to understand the structure and
observed cost of their PostgreSQL workload. Stories follow the order in the
[first-release design](first-release-design.md#implementation-milestones). The
first two milestones establish a complete path for a single prepared query. The
remaining milestones extend JDBC coverage and make the results usable and safe
to collect under load.

## Milestone 1: Verify the SQM analysis contract

### ISQL-01 Group executions by query structure

As an application developer, I want SQL with different literal values to share a
pattern ID so I can investigate the combined workload for that structure.

- [ ] A clean Java 21 build resolves the pinned SQM dependencies and passes
  PostgreSQL parsing, normalization, and rendering fixtures.
- [ ] Literal variants share an ID. Changes to meaningful structure, such as
  the comparison operator or `IN`-list length, produce distinct IDs.
- [ ] The ID includes a dialect and fingerprint version. Report formatting,
  identifier display settings, and rule configuration leave it stable.
- [ ] The catalog exposes parameterized SQL and an SQM-derived summary through
  InspectSQL types. Unsupported or oversized input yields an explicit analysis
  status and excludes raw SQL from output.

## Milestone 2: Observe a prepared query end to end

### ISQL-02 Inspect a query from an existing JDBC application

As a Java developer, I want to wrap my existing PostgreSQL `DataSource` so I can
observe prepared queries without editing query code.

- [ ] A real PostgreSQL `PreparedStatement.executeQuery()` produces an immutable
  snapshot containing parameterized SQL, structure, and execution statistics.
- [ ] Repeated executions aggregate under one pattern for that source. The same
  pattern from a second source shares a catalog ID and has separate statistics.
- [ ] The caller can consume the returned result normally and receives the
  original exception on failure. Duration covers the delegated execution call.
- [ ] SQL analysis runs on a worker. Submission uses a bounded queue and tracks
  dropped observations when the queue is full.

## Milestone 3: Preserve JDBC behavior

### ISQL-03 Observe statements, updates, and failures

As a JDBC application maintainer, I want the wrapper to preserve driver behavior
so I can add observation to existing applications with predictable results.

- [ ] Supported `Statement` and `PreparedStatement` execution methods preserve
  results and exceptions, count each invocation once, and record update counts
  when available from the delegated call.
- [ ] Contract tests cover statement reuse and closure, wrapper relationships,
  `unwrap` and `isWrapperFor`, generated keys, and multiple results.
- [ ] Document observation boundaries for callable statements, unwrapped vendor
  interfaces, and unsupported SQL. Basic execution statistics remain available
  when structural analysis is unavailable.

### ISQL-04 Understand batch execution outcomes

As a developer using JDBC batches, I want to see how many entries were submitted
and how the batch ended so I can diagnose partial failures.

- [ ] Statement and prepared batches, including `executeLargeBatch`, record one
  invocation duration and report entry counts separately.
- [ ] Tests cover reuse, `clearBatch`, unknown success counts, failed entries,
  and partial `BatchUpdateException` results on PostgreSQL.
- [ ] Batch reports distinguish known update counts, unknown counts, and failed
  entries. Per-entry latency remains unavailable.

## Milestone 4: Explore the workload and export reports

### ISQL-05 Understand structural findings

As an application developer, I want findings next to the SQL that produced them
so I can decide which queries deserve investigation.

- [ ] Rules identify wildcard projections, explicit `CROSS JOIN`, and an `IN`
  list above the configured threshold. `COUNT(*)` passes the projection rule.
- [ ] Findings carry a rule ID, severity, structural location where available,
  safe evidence, and a suggested investigation. Rule settings are configurable.
- [ ] The report counts finding occurrences per pattern, source, and analysis
  revision, including when variants under one pattern produce different evidence.
  Patterns with zero findings still have readable SQL and a structural summary.

### ISQL-06 Find the patterns that matter to a relation or workload

As a developer investigating a database workload, I want to rank patterns and
see which ones read or modify a relation so I can focus on the relevant SQL.

- [ ] I can sort patterns by frequency, cumulative or average duration, failures,
  or finding severity and restrict the view to a DataSource.
- [ ] The relation view distinguishes reads from writes, excludes CTE aliases
  and derived tables as standalone relations, and links to retained patterns.
- [ ] Timings are labeled as measurements of JDBC execution calls. Each relation
  receives a pattern's full associated duration once, with the attribution rule,
  retention scope, and omitted links visible in the report.

### ISQL-07 Open a report or consume it programmatically

As a developer, I want an offline report I can browse and a JSON export I can
process so I can use the same data for investigation and tooling.

- [ ] HTML opens from disk and supports searching by query ID, SQL, or relation.
  The pattern detail shows SQL, structure, statistics, findings, and retained events.
- [ ] Versioned JSON from the same snapshot carries equivalent data and explicit
  units. Included statistics and events with a pattern ID resolve in the catalog,
  including after filtering and eviction. The report discloses omissions and loss.
- [ ] I can explicitly configure file or stream output and choose on-demand,
  periodic, or final reporting. Text output is available for streams. The runtime
  leaves caller-owned streams open, and failed replacement preserves the last file.
- [ ] Default exports exclude raw SQL, bind values, unverified hint bodies, and
  database or parser messages that could reveal values. HTML escapes rendered content.

### ISQL-08 Correlate notable executions with their patterns

As an operator, I want concise records for slow or failed executions so I can
follow an ID from application logs to the retained query detail.

- [ ] A bounded recent-event buffer records selected failures and executions
  above a configured threshold. Users can independently enable SLF4J event logs.
- [ ] A log line contains the event type, runtime and source IDs, and the full
  pattern ID when available, with safe metadata such as elapsed time or SQLState.
  Unavailable analysis has an explicit reason. SQL appears once in the catalog.
- [ ] Rate limits cap log volume during repeated failures. Suppression and event
  evictions have separate counters, and processed executions still contribute to
  statistics. Document when older log IDs can fall outside snapshot retention.

## Milestone 5: Demonstrate InspectSQL on PostgreSQL

### ISQL-09 Run the example from a clean checkout

As a new contributor, I want a reproducible PostgreSQL example so I can verify
what an end user sees before integrating InspectSQL.

- [ ] The instructions start a pinned PostgreSQL version and run the example
  against a documented schema and seed dataset with local configuration.
- [ ] The workload exercises repeated queries, literal variants, all three
  findings, updates, batches, and one deliberate execution failure.
- [ ] The example drains capture, writes `inspectsql.html` and `inspectsql.json`
  from one final snapshot, prints the paths, and closes its JDBC resources.
  Users can verify grouping, findings, and the deliberate failure in the report.
- [ ] `mvn verify` runs without Docker. `mvn -Ppostgresql-it verify` runs the
  opt-in real-database integration suite.

## Milestone 6: Validate operation and prepare the release

### ISQL-10 Keep observation bounded under load

As an operator, I want capture and reporting to stay within their limits so I
can enable InspectSQL on a busy application.

- [ ] Saturation and distinct-query churn exercise queue, cache, catalog,
  statistics, finding, and event bounds. Loss and eviction counters stay visible.
- [ ] Slow or failing reporting and failing analysis leave JDBC execution
  unaffected. Tests cover submission racing with close and deadline expiry.
- [ ] Shutdown is idempotent and accounts for unfinished work. It leaves the
  application-owned `DataSource` open.

### ISQL-11 Evaluate and reproduce the first release

As an adopter, I want a reproducible release and published compatibility and
overhead measurements so I can judge whether InspectSQL fits my application.

- [ ] Benchmarks report allocation, throughput, and latency for wrapper-only and
  full observation against an unwrapped baseline, with repeated SQL, distinct
  SQL, and overload workloads.
- [ ] Release documentation lists tested dialect and driver versions, supported
  SQL and JDBC behavior, limits, privacy defaults, metric definitions, and example output.
- [ ] The release passes the [design gates](first-release-design.md#release-gates),
  includes the chosen project license, and has reproducible `0.1.0` artifacts.
