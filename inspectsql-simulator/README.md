# InspectSQL simulator

The simulator runs a small application workload using ordinary JDBC calls.
It repeats a prepared query, handles an expected database error, and asks the
database for an execution plan. The default URL enables InspectSQL and uses an
in-memory H2 database.

From the repository root, build and run the simulator:

```shell
mvn -pl inspectsql-simulator -am package
java -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The application prints the values `7`, `9`, and `11`, the expected JDBC error,
and confirmation that the database returned a plan. After it exits, open
`inspectsql-h2-diagnostics.log` in the working directory. SQM 0.5.1 reports `EXPLAIN` as
`WARN UNSUPPORTED_SQL`. This confirms that InspectSQL observed a call that
the database completed successfully. The file is for diagnostic warnings
and errors. Query statistics exports are a later milestone. Set
`-Dinspectsql.diagnostics.file=<path>` to send diagnostics from all sources to an
explicit file. An omitted or blank setting uses `inspectsql-<source>-diagnostics.log`.

To run the same application without observation, use the native JDBC URL:

```shell
java "-Dsimulator.jdbc.url=jdbc:h2:mem:inspectsql_simulator" "-Dinspectsql.diagnostics.file=inspectsql-simulator/target/plain.log" -jar inspectsql-simulator/target/inspectsql-simulator-0.1.0-SNAPSHOT-app.jar
```

The application prints the same results. With a fresh `plain.log` path, no
diagnostic file is created by this run. Observed runs append to their log file.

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
