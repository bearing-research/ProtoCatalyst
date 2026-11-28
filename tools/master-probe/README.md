# master-probe — does a Scala 3 driver work on Spark master, unpatched?

A standalone check that needs **nothing from this repo except one file**: it compiles
`encoder-spark`'s drop-in `AgnosticDerivation.scala` against a published Spark master snapshot and
runs a real typed `Dataset` query from Scala 3. That is deliberately the same file a Spark
maintainer would take (REPORT §11b), so this doubles as a check that the drop-in still applies to
master's encoder API.

## Result (2026-08-23, snapshot `5.0.0-20260823.002322-57`)

**A Scala 3 driver works end-to-end on master with no ProtoCatalyst patch**, given the two fixes that
landed upstream that day (the snapshot predates them, so `apply-upstream-fixes.sh` applies just those
two to its sources) ([SPARK-58169], [SPARK-57548] — see
[`../../docs/scala3-encoder/UPSTREAM_SESSION_BUILDER.md`](../../docs/scala3-encoder/UPSTREAM_SESSION_BUILDER.md)):

```
PROBE derived encoder OK: struct<id:int,name:string,amount:bigint,price:decimal(38,18),day:date>
PROBE SparkSession OK: 5.0.0-SNAPSHOT (org.apache.spark.sql.classic.SparkSession)
PROBE count = 3
PROBE typed filter+map+collect = List((b,20), (a,30))
PROBE full round-trip = Row3(1,a,10,1.500000000000000000,2026-01-01)
PROBE RESULT: SCALA 3 DRIVER WORKS END-TO-END, NO PATCH
```

Two findings worth keeping:

1. **`AgnosticDerivation.scala` compiles unchanged against Spark 5.0.0.** No drift in
   `AgnosticEncoders` between 4.1.2 and master affects the drop-in.
2. **No third wall.** Once the session-builder and `ScalaReflection` walls are gone, nothing else
   blocked this path — `spark-reflection-patch` is needed only because this repo builds against
   *released* 4.1.2.

Run without the fixes and it stops exactly where expected:

```
PROBE derived encoder OK: struct<...>          <- derivation itself needs no patch
PROBE SparkSession FAILED java.lang.IllegalStateException:
      Cannot find a SparkSession implementation on the Classpath.
```

## Scope — what this does not show

- The workload is one `createDataset` plus typed `filter`/`map`/`collect` over
  `Int/String/Long/BigDecimal/LocalDate`. It is **not** the `ExecutionWallSpec` corpus, and there are
  no joins, aggregations, UDFs, parquet reads, or Connect paths.
- Snapshot `-57` was built at 00:23 UTC on 2026-08-23; both fixes landed at ~13:38 UTC. So the run
  above is *that nightly plus the two commits applied to its own sources*, not a true master build —
  about 13 hours of drift. Once a nightly carries both fixes, drop the helper script and the result
  becomes unqualified.
- Only `sql`/`catalyst`/`sql-api`/`common-utils` are exercised.

## Running it

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21

# 1. Does the current nightly already contain SPARK-58169?
cs fetch --repository https://repository.apache.org/content/repositories/snapshots \
  org.apache.spark:spark-common-utils_2.13:5.0.0-SNAPSHOT
javap -p -cp <that jar> 'org.apache.spark.util.SparkClassUtils$' | grep -i companion

# 2a. If YES — just run the probe; scala-cli resolves everything from the directives in the file.
cp ../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/AgnosticDerivation.scala .
scala-cli run .

# 2b. If NO — reconstruct master by applying both commits to the nightly's own sources,
#     then prepend the result to the probe classpath.
FIX=$(./apply-upstream-fixes.sh 5.0.0-20260823.002322-57)
CP=$(scala-cli compile --print-class-path . | tail -1)
java --add-opens=java.base/java.lang=ALL-UNNAMED ... -cp "$FIX:$CP" MasterProbe
```

(The probe carries its `//> using` directives inline — Scala version, the Apache snapshot repository,
the Spark deps and the JDK 21 `--add-opens` set — so `scala-cli run .` is self-contained. Copy
`AgnosticDerivation.scala` in beside it first; it is not duplicated here on purpose, so this always
tests the real file rather than a stale copy.)

[SPARK-57548]: https://github.com/apache/spark/pull/57303
[SPARK-58169]: https://github.com/apache/spark/pull/57302
