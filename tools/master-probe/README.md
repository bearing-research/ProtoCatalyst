# master-probe — does a Scala 3 driver work on Spark master, unpatched?

A standalone `scala-cli` check against a published Spark master snapshot. It needs nothing from this
repo's build. It compiles the two drop-in derivations (`AgnosticDerivation.scala`, the Mirror form;
`QuotedAgnosticDerivation.scala`, the `scala.quoted` form) and the parity corpus straight from their
real locations (`//> using file`, never copied). So it tests exactly the files a Spark maintainer
would take (REPORT §11b/§11c) against master's encoder API, from a Scala 3 process.

## Result (2026-11-28, nightly `5.0.0-20261127.012411-103`, nothing applied)

The nightly carries both upstream fixes ([SPARK-57548] lazy `universe`, [SPARK-58169]
`getCompanionObject`; checked with `javap`), so this is **stock master**. The goldens are
**master's own**: written by its reflective `encoderFor` from the same commit
([`tools/master-goldens`](../master-goldens/README.md)).

```
PROBE spark-sql on classpath: package org.apache.spark.sql, Spark Project SQL API, version 5.0
PROBE running master d1286ba2c169696d6b55efa12055561773d22cf9 (2026-11-27T01:26:03Z)
PROBE goldens from    d1286ba2c169696d6b55efa12055561773d22cf9 (2026-11-27T01:26:03Z)
PROBE parity: 24 samples, 134 checks, 0 failed []
PROBE SparkSession OK: 5.0.0-SNAPSHOT (org.apache.spark.sql.classic.SparkSession)
PROBE typed workloads (filter/map, groupByKey, joinWith, nested, enum, parquet) done
PROBE RESULT: SCALA 3 DRIVER WORKS END-TO-END, NO PATCH
```

What is checked, for **both** drop-in forms:

1. **Parity with Spark master's reflective `encoderFor`, on master.** Every `ParitySamples` entry
   (the whole §8 + §11c corpus plus `Timed`, 24 samples) is checked three ways against
   `agnostic-parity-master/`:
   - the structural dump equals the `*.agnostic` golden;
   - the `UnsafeRow` that master's serializer writes equals the `rows/*.row` golden byte for byte;
   - deserialize → reserialize gives the same bytes again.

   In total: 134 checks, 0 failures.

   **Control (2026-11-28, before the build moved to 4.3.0):** pointed at the then-4.1.2 release set
   (`scala-cli run tools/master-probe -- encoder-spark/src/test/resources/agnostic-parity`), exactly
   two checks failed: `mirror Timed structure` and `quoted Timed structure`. That is the `LocalTime`
   drift, so the probe sees a difference between golden sets. The release set is now 4.3.0's, which
   equals master's, so the same command passes.
2. **Scala-3-only shapes:** a Scala 3 enum field and a sealed family of case objects round-trip.
3. **`LocalTime`:** the derived leaf *is* master's `DEFAULT_LOCAL_TIME_ENCODER` (object equality,
   not only the same rendering), and a `Dataset` of it round-trips. TIME needs
   `spark.sql.timeType.enabled`, an internal flag that is off by default outside Spark's own tests;
   the probe and the golden generator both turn it on.
4. **A stock `SparkSession.builder()`** returns a Classic session.
5. **Typed `Dataset` workloads**, once per form: `filter`/`map`, `groupByKey`/`mapGroups`,
   `joinWith`, a nested case class with `Seq`/`Map`/`Option` of case classes, an enum field, and a
   parquet write/read.

Separately, both files were compiled **with only the `package` line rewritten** to
`org.apache.spark.sql.catalyst.encoders` against the same nightly, with `-Werror`. They compile
clean. This is the `dropInGuard` check, run against master.

**API drift found and fixed.** Master turned `AgnosticEncoders.LocalTimeEncoder` from a
`case object` into `case class LocalTimeEncoder(precision: Int)`, with `DEFAULT_LOCAL_TIME_ENCODER`
as the default. Both drop-ins referenced the 4.1.2 object, so neither compiled on master. They first
obtained the leaf with `JavaTypeInference.encoderFor(classOf[LocalTime])` (a `Class` lookup that
worked on both). Since the build moved to 4.3.0, which also has `DEFAULT_LOCAL_TIME_ENCODER`, they
name it directly. The
test-side dump had the same kind of drift (`CharEncoder`/`VarcharEncoder` now carry a `dt`, not a
`length`) and reads the length from the data type now.

### Scope — what this does not show

- Spark Connect, UDFs, streaming and the SQL surface are not exercised; only `sql`, `catalyst`,
  `sql-api` and `common-utils` are.
- The probe prints both commits. When the nightly has moved past the commit that wrote the goldens,
  a parity failure can be master drift, not a derivation bug. Regenerate with
  `tools/master-goldens` and let `MasterGoldenDriftSpec` say what changed.

## Earlier result (2026-08-23, snapshot `5.0.0-20260823.002322-57`)

That nightly predated both fixes by ~13 h, so `apply-upstream-fixes.sh` re-applied them to its own
sources. With them, the Mirror form derived, `SparkSession.builder()` worked, and one small typed
pipeline round-tripped. Without them it stopped at the session:

```
PROBE SparkSession FAILED java.lang.IllegalStateException:
      Cannot find a SparkSession implementation on the Classpath.
```

The helper is kept for re-running against snapshots older than the fixes.

## Running it

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21

# From the repository root: the goldens are read by repo-relative path.
scala-cli run tools/master-probe

# After the nightly moves: regenerate master's goldens first, then check what drifted.
scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master
sbt 'encoderSpark/testOnly *MasterGoldenDriftSpec'

# Optional: is the nightly new enough? (prints getCompanionObject when SPARK-58169 is in)
cs fetch --repository https://repository.apache.org/content/repositories/snapshots \
  org.apache.spark:spark-common-utils_2.13:5.0.0-SNAPSHOT
javap -p -cp <that jar> 'org.apache.spark.util.SparkClassUtils$' | grep -i companion

# Older snapshot only: reconstruct the fixes and prepend them to the probe classpath.
FIX=$(tools/master-probe/apply-upstream-fixes.sh 5.0.0-20260823.002322-57)
CP=$(scala-cli compile --print-class-path tools/master-probe | tail -1)
java --add-opens=java.base/java.lang=ALL-UNNAMED ... -cp "$FIX:$CP" MasterProbe
```

The probe carries its `//> using` directives inline (Scala version, the Apache snapshot repository,
the Spark deps, the JDK 21 `--add-opens` set and the source files it compiles), so
`scala-cli run tools/master-probe` is self-contained. `ParityCorpus.scala` and `ParitySamples.scala`
are the same files `encoderSpark`'s tests use, so the probe and the sbt suite cannot drift apart.

[SPARK-57548]: https://github.com/apache/spark/pull/57303
[SPARK-58169]: https://github.com/apache/spark/pull/57302
