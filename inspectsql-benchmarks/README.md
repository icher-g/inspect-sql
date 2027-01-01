# JDBC observation benchmarks

The `benchmarks` Maven profile builds a standalone [JMH](https://github.com/openjdk/jmh) JAR on JDK 21.
Run these commands from the repository root. Run the two benchmark commands in sequence to avoid CPU contention between runs.

```sh
mvn -Pbenchmarks -pl inspectsql-benchmarks -am -DskipTests package
java -jar inspectsql-benchmarks/target/benchmarks.jar JdbcBenchmark -p "workload=REPEATED,LITERAL_VARIANTS,DISTINCT" -t 1 -prof gc -foe true -rf json -rff inspectsql-benchmarks/target/steady.json > inspectsql-benchmarks/target/steady.log
java -jar inspectsql-benchmarks/target/benchmarks.jar JdbcBenchmark -p "workload=OVERLOAD" -t 4 -prof gc -foe true -rf json -rff inspectsql-benchmarks/target/overload.json > inspectsql-benchmarks/target/overload.log
```

| Driver path | Work measured |
| --- | --- |
| Native | The H2 JDBC connection, statement, and result set |
| Wrapper only | The same JDBC objects through InspectSQL's production proxies, including execution timing and capture of the last outcome in the client thread |
| Full observation | The InspectSQL JDBC URL with the default bounded queue, SQM parsing and analysis cache, and aggregation worker |

Every operation executes a pre-created prepared statement, consumes one row, and closes the result set. The repeated workload binds different values to one statement. The literal-variant workload cycles through 16 SQL strings that normalize to the same pattern. The distinct workload cycles through 512 views over the same data, exceeding the default 256-entry analysis cache. The overload workload uses cheap primary-key lookups and four concurrent clients sharing one observation worker. The in-memory H2 fixture disables [query result reuse](https://www.h2database.com/html/commands.html#set_optimize_reuse_results) so the queries still execute during measurement.

JMH runs throughput and sampled latency in separate forks. Each case uses two forks, two one-second warmup iterations, and three one-second measurement iterations. `gc.alloc.rate.norm` reports bytes allocated per JDBC operation across the JVM, including allocations on the observation worker. Setup, connection acquisition, and statement preparation are outside the timed operation. Full observation uses the normal analysis path with report publication disabled to isolate observation costs.

The full-observation forks also print `DELIVERY` lines for the measurement iterations. Use the first set of lines per workload for the throughput run and the second set for sampled latency. `accepted`, `processed`, and `dropped` are interval deltas. `pendingStart` and `pendingEnd` include work in flight on the worker. Compute observation processing rate as `sum(processed) / sum(seconds)` and drop share as `sum(dropped) / (sum(accepted) + sum(dropped))`. JDBC operations can complete while observation is backlogged or dropping work.

## Before the result-set lookup change

Measured on 2026-12-18 with H2 2.5.252, JMH 1.37, Eclipse Adoptium JDK 21.0.10, and a fixed 512 MiB heap. The host ran Windows 11 on an Intel Core i7-8565U with eight logical processors. Allocation comes from the throughput run. Latency percentiles come from the separate sample-time run.

| Workload | Driver path | JDBC ops/s | Allocated B/op | p50 µs | p95 µs | p99 µs |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Repeated | Native | 3,003 | 137,132 | 231.2 | 530.4 | 896.0 |
| Repeated | Wrapper only | 2,503 | 137,486 | 252.2 | 660.5 | 964.6 |
| Repeated | Full observation | 1,754 | 148,440 | 311.8 | 977.9 | 1,441.9 |
| Literal variants | Native | 2,362 | 137,213 | 479.7 | 965.8 | 1,245.2 |
| Literal variants | Wrapper only | 2,394 | 137,701 | 558.1 | 1,132.5 | 1,414.2 |
| Literal variants | Full observation | 2,216 | 149,232 | 586.8 | 1,196.0 | 1,509.8 |
| Distinct | Native | 1,578 | 137,286 | 482.3 | 737.1 | 1,030.4 |
| Distinct | Wrapper only | 1,476 | 137,617 | 283.6 | 630.8 | 1,013.8 |
| Distinct | Full observation | 1,529 | 149,228 | 277.5 | 736.9 | 1,136.6 |
| Overload | Native | 1,033,984 | 1,694 | 4.0 | 5.4 | 10.0 |
| Overload | Wrapper only | 6,495 | 1,931 | 718.8 | 1,660.9 | 1,938.3 |
| Overload | Full observation | 12,321 | 7,994 | 231.7 | 955.4 | 1,975.8 |

Full-observation delivery during the throughput runs

| Workload | Processed observations/s | Dropped / attempted | Patterns |
| --- | ---: | ---: | ---: |
| Repeated | 1,754 | 0 / 10,604 | 1 |
| Literal variants | 2,217 | 0 / 13,413 | 1 |
| Distinct | 1,529 | 0 / 9,242 | 512 |
| Overload | 8,014 | 25,923 / 74,807 (34.7%) | 1 |

The overloaded full-observation throughput score had a JMH 99.9% confidence interval half-width of 27,840 ops/s. The relative ranking of the two wrapped paths is inconclusive in this run. These measurements apply to this embedded H2 fixture and host. Production query mixes, network transport, connection pools, and report publication can change the results.

A separate four-client wrapper-only stack profile attributed 77.9% of runnable samples to the former scan of weak references used to preserve result-set wrapper identity. The scan walked the entries for earlier results on each query until it found the current result or reached the end of the list.

```sh
java -jar inspectsql-benchmarks/target/benchmarks.jar JdbcBenchmark -p "driverPath=WRAPPER_ONLY" -p "workload=OVERLOAD" -t 4 -bm thrpt -f 1 -prof "stack:lines=5;top=8;detailLine=true" -foe true > inspectsql-benchmarks/target/wrapper-profile.log
```

## After the result-set lookup change

The wrapper now indexes result-set objects by weak identity and removes entries through a reference queue when wrappers are collected. The rerun used the same H2, JVM, JMH, and workload settings as the baseline. [Result-set lookup](../inspectsql-jdbc/src/main/java/io/inspectsql/jdbc/ObservedConnection.java)

| Workload | Driver path | JDBC ops/s before → after | Allocated B/op after | p50 µs after | p95 µs after | p99 µs after |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Repeated | Native | 3,003 → 1,340 | 137,487 | 241.2 | 604.2 | 1,051.0 |
| Repeated | Wrapper only | 2,503 → 1,798 | 137,531 | 267.8 | 634.9 | 1,015.3 |
| Repeated | Full observation | 1,754 → 1,521 | 148,243 | 591.9 | 1,416.1 | 2,322.7 |
| Literal variants | Native | 2,362 → 3,012 | 137,131 | 506.9 | 1,234.9 | 1,949.8 |
| Literal variants | Wrapper only | 2,394 → 2,608 | 137,564 | 503.3 | 908.0 | 1,105.9 |
| Literal variants | Full observation | 2,216 → 2,464 | 149,008 | 583.7 | 1,321.0 | 2,103.7 |
| Distinct | Native | 1,578 → 3,051 | 137,238 | 230.4 | 800.8 | 1,216.5 |
| Distinct | Wrapper only | 1,476 → 2,975 | 137,544 | 230.9 | 602.1 | 1,048.6 |
| Distinct | Full observation | 1,529 → 1,202 | 149,554 | 498.2 | 1,116.2 | 1,481.4 |
| Overload | Native | 1,033,984 → 892,744 | 1,683 | 4.2 | 5.4 | 10.2 |
| Overload | Wrapper only | 6,495 → 861,716 | 1,952 | 5.6 | 7.5 | 21.0 |
| Overload | Full observation | 12,321 → 435,433 | 2,088 | 6.1 | 9.2 | 26.9 |

Full-observation delivery during the rerun's throughput trials

| Workload | Processed observations/s | Dropped / attempted | Patterns |
| --- | ---: | ---: | ---: |
| Repeated | 1,520 | 0 / 9,234 | 1 |
| Literal variants | 2,464 | 0 / 14,918 | 1 |
| Distinct | 1,198 | 0 / 7,357 | 512 |
| Overload | 6,180 | 2,629,323 / 2,667,622 (98.6%) | 1 |

In the overload run, wrapper-only JDBC throughput increased about 133× and p99 fell from 1,938 µs to 21 µs. Full-observation JDBC throughput increased about 35×, while its worker processed fewer observations per second under the higher offered load. Full-observation allocation per JDBC call includes calls whose observations were dropped.

The same wrapper-only stack profile showed 4.2% of runnable samples at the removal of collected wrapper entries. The speedups are ratios of the local throughput scores. The native control's single-client throughput ranged from 0.45× to 1.93× its baseline, illustrating the variation between these short runs.

### Four-client JDBC overload with prepared-template caching

This comparison uses the original full-observation `OVERLOAD` workload, with four clients cycling through bound IDs on the same prepared SQL template. The two settings differ only in the prepared-template cache capacity. The queue and normalized inspection cache use their defaults. Run the command with `max-prepared-cache-entries=0` for the disabled case and `256` for the enabled case, using a separate output path for each.

```sh
mvn -Pbenchmarks -pl inspectsql-benchmarks -am -DskipTests -Dmaven.jar.forceCreation=true package
java -jar inspectsql-benchmarks/target/benchmarks.jar JdbcBenchmark -p "driverPath=FULL" -p "workload=OVERLOAD" -t 4 -bm thrpt,sample -prof gc -foe true -jvmArgsAppend "-Xms512m -Xmx512m -Dinspectsql.report.enabled=false -Dinspectsql.observation.max-prepared-cache-entries=0" -rf json -rff inspectsql-benchmarks/target/jdbc-cache-disabled.json > inspectsql-benchmarks/target/jdbc-cache-disabled.log
```

The comparison uses the throughput iterations. Each `PREPARED_CACHE` line gives the hit, miss, and eviction deltas for its `DELIVERY` interval, plus live entry and SQL-character counts. Hit rate is `hits / (hits + misses)` for observations that reached the worker. Drop rate is `dropped / (accepted + dropped)` for attempted observations. The closed-loop JDBC clients produce work as quickly as they can, so offered load can vary by run.

| Run | JDBC ops/s | Cache hits / lookups | Observations processed | Processed/s | Dropped / attempted | Retained templates | Retained SQL characters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Historical, before prepared-template caching | 435,433 | — | 38,014 | 6,180 | 2,629,323 / 2,667,622 (98.6%) | 0 | 0 |
| Rerun, cache disabled | 570,606 | 0 / 0 | 84,628 | 13,681 | 3,412,009 / 3,497,454 (97.6%) | 0 | 0 |
| Rerun, cache enabled (256-entry limit) | 515,244 | 2,547,309 / 2,547,309 (100%) | 2,547,309 | 418,343 | 577,449 / 3,124,758 (18.5%) | 1 | 42 |

The enabled rerun processed about 31 times as many observations per second as the disabled rerun. The single template was warm when measurements started. The JDBC rate varied between runs, so the two reruns give the direct comparison and the 98.6% result gives historical context. The separate sampled-latency trials recorded drop rates of 98.9%, 97.3%, and 3.4%, respectively.

### Four-client JDBC overload with atomic commit (reverted)

The experimental build claimed a commit atomically before updating statistics under the statistics lock. The paced comparison below showed no repeatable drop-rate improvement, so the worker returned to aggregating under the mailbox lock. Both builds processed one observation at a time with the original 256-entry queue. The first pass used the same throughput and sampled-latency settings above. The reverse pass repeated throughput with caching enabled, running the experimental build first.

| Pass | Cache | JDBC ops/s before → after | Observations processed/s before → after | Dropped / attempted before | Dropped / attempted after |
| --- | --- | ---: | ---: | ---: | ---: |
| First | Disabled | 954,409 → 398,275 | 37,948 → 5,729 | 5,619,650 / 5,854,206 (96.0%) | 2,451,079 / 2,487,705 (98.5%) |
| First | Enabled | 381,430 → 390,006 | 346,455 → 292,291 | 209,600 / 2,305,103 (9.1%) | 591,161 / 2,361,276 (25.0%) |
| Reverse order | Enabled | 342,945 → 624,557 | 322,694 → 613,717 | 120,221 / 2,078,431 (5.8%) | 53,832 / 3,788,499 (1.4%) |

The cache-enabled throughput comparisons disagreed on the direction of the worker-rate and drop-rate changes. Offered load varied across the short runs. The first cache-enabled sampled-latency pass had a p99 of 85.4 µs before and 77.7 µs after. These are local benchmark results with one recurring prepared template.

### Paced four-client comparison

`PacedJdbcOverload` uses the same H2 workload with four clients, one shared SQL template, bound IDs, and a 256-entry observation queue. Each JVM gets an eight-second warmup and a 30-second measurement. This comparison uses combined targets of 260,000 and 320,000 JDBC operations per second. A client can briefly recover overdue submissions at up to 125% of its assigned rate. The harness records actual submissions per second, slots left unsubmitted at the end of the window, and observation counters. The drop rate divides the monitor's dropped count by actual submissions.

Compile the harness in a checkout that uses the same Java package names as the saved shaded JARs. Put the compiled harness classes first on the classpath so both builds run identical pacing code. The command below uses the current package name. Run in locking, atomic, atomic, locking order with the prepared-template cache enabled and report generation disabled.

```powershell
mvn -Pbenchmarks -pl inspectsql-benchmarks -am '-DskipTests' compile
$classes = 'inspectsql-benchmarks/target/classes'
$jar = 'path/to/saved-benchmarks.jar'
java -Xms512m -Xmx512m '-Dinspectsql.report.enabled=false' '-Dinspectsql.observation.max-prepared-cache-entries=256' -cp "$classes;$jar" io.inspectsql.jdbc.PacedJdbcOverload 260000 8 30
```

| Target JDBC ops/s | Run | Build | Actual JDBC ops/s | Processed/s | Dropped / submitted |
| ---: | --- | --- | ---: | ---: | ---: |
| 260,000 | 1 | Locking | 256,894 | 251,567 | 159,793 / 7,706,817 (2.073%) |
| 260,000 | 2 | Atomic | 259,635 | 256,453 | 95,484 / 7,789,064 (1.226%) |
| 260,000 | 3 | Atomic | 259,999 | 258,122 | 56,317 / 7,799,983 (0.722%) |
| 260,000 | 4 | Locking | 259,341 | 257,945 | 41,869 / 7,780,221 (0.538%) |
| 320,000 | 1 | Locking | 308,058 | 297,072 | 329,581 / 9,241,741 (3.566%) |
| 320,000 | 2 | Atomic | 318,352 | 315,648 | 81,141 / 9,550,573 (0.850%) |
| 320,000 | 3 | Atomic | 317,793 | 312,636 | 154,730 / 9,533,804 (1.623%) |
| 320,000 | 4 | Locking | 320,000 | 318,338 | 49,872 / 9,600,000 (0.520%) |

At the 260,000/s target, the pooled offered rates were 258,117/s with locking and 259,817/s with atomic commit, a 0.66% difference. The pooled drop rate fell from 1.302% to 0.974%, with a gain in the first pair and a regression in the closer-matched reverse pair. At the 320,000/s target, the pooled drop rate fell from 2.014% to 1.236%. The actual rates differed by 1.3%, and the drop-rate direction again reversed between pairs.

Every run had a 100% cache hit rate after warmup, retained one template, and had zero accepted observations left pending at the final snapshot. The per-second submission counts in the raw logs show the remaining variation in offered load within each run.

## Observation capacity under paced load

Measured on 2026-12-19 after restoring mailbox locking, using Windows 11 on an Intel Core i7-8565U, Temurin JDK 21.0.10, H2 2.5.252, and a fixed 512 MiB heap. Four clients share one observation worker and execute the same prepared SQL with varying bound IDs. The observation queue holds 256 waiting entries. Report generation is disabled. Each run had a 100% prepared-template cache hit rate after warmup and retained one template.

| Target JDBC calls/s across four clients | Measurement | Submitted | Processed | Dropped |
| ---: | ---: | ---: | ---: | ---: |
| 40,000 | 30 s | 1,200,000 | 1,200,000 | 0 |
| 40,000 | 30 s | 1,200,000 | 1,200,000 | 0 |
| 80,000 | 15 s | 1,200,000 | 1,198,544 | 1,456 |
| 80,000 | 30 s | 2,400,000 | 2,399,964 | 36 |
| 120,000 | 15 s | 1,799,997 | 1,799,997 | 0 |
| 120,000 | 30 s | 3,600,000 | 3,589,271 | 10,729 |
| 160,000 | 15 s | 2,400,000 | 2,399,816 | 184 |
| 200,000 | 15 s | 3,000,000 | 2,985,510 | 14,490 |

At 40,000 calls/s, both runs processed every observation. At 120,000 calls/s, one run processed everything and the other dropped 0.30%. The queue fills when submissions outpace the worker long enough to exhaust its free slots. For example, if the worker stops draining and submissions continue at 80,000 calls/s, an empty queue fills in about `256 / 80,000 = 3.2 ms`. These results describe one warm-cache H2 workload. Measure with your own SQL mix, report settings, and peak load to establish coverage for your application.

Run from the repository root. The arguments are the total target calls per second, warmup seconds, and measurement seconds. Use 5 seconds of warmup for the 15-second runs and 6 seconds for the 30-second runs. Run each rate in a separate JVM.

```powershell
mvn -Pbenchmarks -pl inspectsql-benchmarks -am '-DskipTests' '-Dmaven.jar.forceCreation=true' package
$jar = 'inspectsql-benchmarks/target/benchmarks.jar'
java -Xms512m -Xmx512m '-Dinspectsql.report.enabled=false' '-Dinspectsql.observation.queue-capacity=256' '-Dinspectsql.observation.max-prepared-cache-entries=256' -cp $jar io.inspectsql.jdbc.PacedJdbcOverload 40000 6 30
```

In the `PACED` output, use `offered / seconds` for the actual submission rate and `dropped / offered` for the drop share. `skipped` counts scheduled calls that the clients never submitted. For a fully processed run, check that `processed` equals `offered` and that both `dropped` and `pending` are zero. `OFFERED_PER_SECOND` shows how the actual load varied within the run.

## Hibernate and HikariCP prepared-template cache

This benchmark uses the regular Hibernate ORM 6.6.59.Final, HikariCP 5.1.0,
and embedded H2 2.5.252 JDBC path. Four clients open a Hibernate transaction
per operation, using one frequently repeated parameterized lookup and a
variable-width `IN` query every eighth transaction. The `IN` queries have 32
different widths. Hibernate prepares and closes JDBC statements across
transactions. The cache settings are disabled, 16 entries, and the default
256 entries. All cases keep the default normalized inspection cache and queue.

```sh
mvn -Pbenchmarks -pl inspectsql-benchmarks -am -DskipTests -Dmaven.jar.forceCreation=true package
java -jar inspectsql-benchmarks/target/benchmarks.jar HibernatePreparedCacheBenchmark -foe true -rf json -rff inspectsql-benchmarks/target/hibernate-prepared-cache.json > inspectsql-benchmarks/target/hibernate-prepared-cache.log
```

Use the `PREPARED_CACHE` lines to compare hits divided by hits plus misses,
worker processing rate, drops divided by accepted plus dropped, and live
retention. Disabled caching performs zero lookups. `retained` counts live
templates and `sqlCharacters` counts their UTF-16 code units. The keys, cache
entries, and cached analysis all contribute to heap usage. Counts are deltas over measurement
iterations. Retention and catalog size are sampled before teardown.

### Local comparison

Measured on 2026-12-19 with JMH 1.37 and Eclipse Adoptium JDK 21.0.10 on
Windows 11. Each setting used two forks, three two-second warmup iterations,
and three two-second measurement iterations per fork.

| Entry limit | Hibernate transactions/s | Cache hits / lookups | Observations processed | Processed/s | Dropped / attempted | Retained templates | Retained SQL characters |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Disabled | 40,606 | 0 / 0 | 31,969 | 2,591 | 466,820 / 499,093 (93.5%) | 0 | 0 |
| 16 | 31,737 | 169,223 / 185,081 (91.4%) | 185,081 | 14,815 | 208,825 / 394,518 (52.9%) | 16 | 1,335–1,639 |
| 256 | 45,651 | 527,651 / 527,651 (100%) | 527,651 | 43,496 | 24,687 / 552,338 (4.5%) | 33 | 3,262 |

All settings saw 33 patterns. The 16-entry cache evicted 15,858 templates
during measurement. All 33 templates fit at the default limit and were warm
before measurement. The default cache processed about 17 times as many
observations per second as the disabled case. Hibernate throughput varied
between forks. The transaction rates describe the load offered in this local
test, and the hit rates reflect the test's finite set of query shapes.

## SQM 0.5.2 cache measurements

Measured with InspectSQL commits `1ebff89` (SQM 0.5.1) and `8473acb` (SQM 0.5.2), Temurin JDK 21.0.10, H2 2.5.252, and a fixed 512 MiB heap on Windows 11. The paced JDBC tests used four clients, a 256-entry observation queue, one recurring prepared lookup, and disabled report publication. Each trial measured 15 seconds after a six-second warmup.

| SQM | Cache configuration | Trials | Actual calls/s | Processed observations/s | Dropped / submitted |
| --- | --- | ---: | ---: | ---: | ---: |
| 0.5.1 | Prepared cache off | 2 | 39,947 | 33,411 | 195,593 / 1,198,404 (16.32%) |
| 0.5.2 | Both enabled | 2 | 40,000 | 40,000 | 0 / 1,200,000 (0%) |
| 0.5.2 | Prepared cache off | 2 | 40,000 | 35,820 | 125,291 / 1,200,000 (10.44%) |
| 0.5.2 | Both off | 2 | 40,000 | 33,388 | 198,116 / 1,200,000 (16.51%) |

With SQM 0.5.2 in the closed-loop Hibernate/HikariCP workload, the worker processed 53,239 observations/s with both caches enabled and 5,940 observations/s with prepared caching disabled. Each setting ran in two forks with six seconds each of warmup and measurement per fork. All 33 templates fit in the enabled cache. Client transaction rate varied across forks and describes offered load. The zero-drop result applies to the paced repeated-query fixture.

Use the [paced command above](#observation-capacity-under-paced-load) with arguments `40000 6 15`. Set `inspectsql.observation.max-prepared-cache-entries=0` for the prepared-cache-off case. Also set `inspectsql.observation.max-cache-entries=0` for the both-off case.
