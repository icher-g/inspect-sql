# InspectSQL simulator

The simulator continuously replays a SQL workload through an InspectSQL JDBC
URL. It uses an in-memory H2 database by default and needs no database setup.

From the repository root, build and run the simulator:

```shell
mvn -pl inspectsql-simulator -am package
java -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The driver creates or refreshes `inspectsql.html` in the working directory
every five seconds. Open it while the simulator is running and refresh your
browser to see new observations. Type `stop` and press Enter in the simulator's
terminal to stop adding queries, finish the current JDBC call, and publish the
final report. The simulator discards any queued queries when it stops.

## Change the workload

The bundled [workload.sql](src/main/resources/workload.sql) includes literal
variants, joins, a large `IN` list, aggregates, CTEs, reads of
`INFORMATION_SCHEMA`, and a deliberate conversion error. The simulator shuffles
the full list at the start of every pass, waits a random 100–500 ms before each
submission, and queues every entry once per pass. It starts another
shuffled pass after submitting the last entry. The single JDBC executor consumes
the bounded queue in submission order. SQL errors are logged and the next
query still runs.

Use `-Dsimulator.workload.file=path/to/workload.sql` to load your own UTF-8
file. Put one complete SQL statement on each line. Blank lines and lines that
start with `--` are ignored. Use `-Dsimulator.delay.min-ms=100` and
`-Dsimulator.delay.max-ms=500` to change the pacing. The minimum must be at
least 1 ms. If standard input closes, the simulator keeps running until its
process is stopped.

After a full pass, search the report for the `CAST` pattern to see the
successful executions and the deliberate failure. Expand patterns with a
wildcard projection, `CROSS JOIN`, or a large `IN` list to see their findings.
Find `INFORMATION_SCHEMA.TABLES` in the relation inventory.

## See notable execution warnings

The simulator enables notable-event logging by default. Its bundled Log4j 2
configuration writes `WARN` records from `io.github.icherg.inspectsql.events`
to standard error. The integer conversion failure in each pass produces
`event=execution_failure` warnings. Copy the full `query` value from a warning
into the HTML report's pattern search to find the query and its statistics.

To save the warnings, redirect standard error:

```shell
java -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar 2> simulator-warnings.log
```

Set `-Dinspectsql.events.log.enabled=false` to disable the warnings or
`-Dinspectsql.events.log.max-per-minute=20` to change the default cap of 10.

## View and export reports

To print the text report to standard output, select text:

```shell
java "-Dinspectsql.report.format=text" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

Open `inspectsql.html` from the working directory in a browser. Search by full
pattern ID, parameterized SQL, or relation. Sort the pattern list, choose a
display limit, and use **Link to pattern** to bookmark expanded details. For
combined reports, use the source selector to restrict both views to one observed
JDBC source. The relation inventory attributes each pattern's full JDBC call
time once to every relation it references and counts links hidden by the
display limit.
The file works offline. The pattern with a failed conversion shows the failure
under **Recent notable events**. Set `-Dinspectsql.report.interval=PT15S` to
refresh the report every 15 seconds. To select a custom HTML path or export JSON,
set the driver's format, file destination, and path. Each publication
atomically replaces the report.

```shell
java "-Dinspectsql.report.format=json" "-Dinspectsql.report.destination=file" "-Dinspectsql.report.file=inspectsql.json" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

SQM 0.5.1 reports `EXPLAIN` as `WARN UNSUPPORTED_SQL` in
`inspectsql-h2-diagnostics.log` in the working directory. Set
`-Dinspectsql.diagnostics.file=<path>` to select another diagnostics file.
An omitted or blank setting uses `inspectsql-<source>-diagnostics.log`.

To run the same application without observation, use the native JDBC URL:

```shell
java "-Dsimulator.jdbc.url=jdbc:h2:mem:inspectsql_simulator" "-Dinspectsql.diagnostics.file=inspectsql-simulator/target/plain.log" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The workload also runs through the native driver. Reports require an
InspectSQL URL. Observed runs append to their diagnostic log.

## Use PostgreSQL or an existing JDBC application

For PostgreSQL, supply `-Dsimulator.jdbc.url=jdbc:inspectsql:postgresql://localhost:5432/orders`,
set `-Dsimulator.jdbc.user` to the database user, and pass the password through
`SIMULATOR_JDBC_PASSWORD`. The bundled statements are read-only. Statements
from a custom file run with the configured database user's permissions.

In an existing application, put `inspectsql-jdbc` alongside the native JDBC
driver and change the connection pool or application URL from
`jdbc:<subprotocol>:...` to `jdbc:inspectsql:<subprotocol>:...`. If the pool
requires an explicit driver class, use
`io.github.icherg.inspectsql.jdbc.InspectSqlDriver`. The subprotocol selects the
matching SQM profile or ANSI fallback. Direct vendor DataSource construction
requires separate wiring.

The native JDBC subprotocol identifies the source. All connections using the same
subprotocol share a monitor. For example, H2 uses the source ID `h2` and the ANSI
parser. Each monitor writes its source ID in diagnostic entries. See
[JDBC observation](../README.md#jdbc-observation) for supported executions and
delegation boundaries.
