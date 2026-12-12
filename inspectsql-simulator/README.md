# InspectSQL simulator

The simulator runs a small application workload using ordinary JDBC calls.
It repeats a prepared query, handles an expected database error, compares two
equivalent joins, counts information schema tables through a CTE, and asks the database for an execution plan. The default URL
enables InspectSQL and uses an in-memory H2 database.

From the repository root, build and run the simulator:

```shell
mvn -pl inspectsql-simulator -am package
java -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The application prints the values `7`, `9`, and `11`, the expected JDBC error,
four joined rows for each join spelling, the number of information schema tables,
and confirmation that the database returned a plan. The simulator writes
`inspectsql.html` in the working directory. Look for a prepared-query pattern
with three successes and one failure, a joined pattern with two successes, and
the read of `INFORMATION_SCHEMA.TABLES` in the relation inventory.
The joined pattern reports
`WILDCARD_PROJECTION`, `ROW_MULTIPLICATION`, and `LARGE_IN_LIST` once per
execution under the default rule settings.

To print the text report to standard output, select text:

```shell
java "-Dsimulator.report.format=text" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

Open `inspectsql.html` from the working directory in a browser. Search by full
pattern ID, parameterized SQL, or relation. Sort the pattern list, choose a
display limit, and use **Link to pattern** to bookmark expanded details. For
combined reports, use the source selector to restrict both views to one observed
JDBC source. The relation inventory attributes each pattern's full JDBC call
time once to every relation it references and counts links hidden by the
display limit.
The file works offline. Set `-Dsimulator.report.file=<path>` to choose a
different output file. Running the simulator again replaces the file.

SQM 0.5.1 reports `EXPLAIN` as `WARN UNSUPPORTED_SQL` in
`inspectsql-h2-diagnostics.log` in the working directory. Set
`-Dinspectsql.diagnostics.file=<path>` to select another diagnostics file.
An omitted or blank setting uses `inspectsql-<source>-diagnostics.log`.

To run the same application without observation, use the native JDBC URL:

```shell
java "-Dsimulator.jdbc.url=jdbc:h2:mem:inspectsql_simulator" "-Dinspectsql.diagnostics.file=inspectsql-simulator/target/plain.log" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The application prints the JDBC results. Reports require an InspectSQL
URL. With a fresh `plain.log` path, no diagnostic file is created by the native
run. Observed runs append to their log file.

## Use PostgreSQL or an existing JDBC application

For PostgreSQL, supply `-Dsimulator.jdbc.url=jdbc:inspectsql:postgresql://localhost:5432/orders`,
set `-Dsimulator.jdbc.user` to the database user, and pass the password through
`SIMULATOR_JDBC_PASSWORD`. The simulator runs read-only statements.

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
