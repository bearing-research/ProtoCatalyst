# master-goldens: Spark master's reflective `encoderFor` as the parity oracle

The drop-in derivations replace `encoderFor` **on Spark master**, so master's own reflective encoder
is the right thing to compare them against. This tool generates that golden set.

It compiles the golden generator,
`benchmark-spark/src/main/scala/org/apache/spark/sql/protocatalyst/AgnosticParityFixtures.scala`,
from its real location and unchanged. The build uses Scala 2.13.18 (master's own) against the latest
`5.0.0-SNAPSHOT` from the Apache snapshot repository. `encoderFor[T: TypeTag]` is 2.13-only, and
master is still a 2.13 build, so the reflective oracle is directly available. The release set
(`agnostic-parity/`, Spark 4.3.0) comes from the same file through `sbt benchmarkSpark/runMain …`. Both sets use
one generator, one corpus and one canonical dump.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
# From the repository root:
scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master
git diff --stat encoder-spark/src/test/resources/agnostic-parity-master
sbt 'encoderSpark/testOnly *MasterGoldenDriftSpec'
```

## Current set (2026-11-28)

`agnostic-parity-master/SPARK_BUILD.txt`: master `d1286ba2c169696d6b55efa12055561773d22cf9`
(nightly built 2026-11-27T01:26:03Z). The set covers 22 structural goldens and 24 `UnsafeRow`
goldens.

Against the release, 4.3.0 (`98bc0212`), master's reflective `encoderFor` is **identical on the
whole corpus**: all 22 structural and all 24 `UnsafeRow` goldens.

Against 4.1.2 (`f0bb2e6a`, the release set before the build moved) the bytes were identical too, and
the structure differed in one type, `Timed`. Its `LocalTime` field was `LocalTimeEncoder` on 4.1.2
and is `LocalTimeEncoder(6)` since 4.3: the leaf became a case class carrying the TIME precision,
with `DEFAULT_LOCAL_TIME_ENCODER` = precision 6.

`MasterGoldenDriftSpec` (in the sbt suite) compares the release and master sets. Every difference
between them must be listed in its `knownDrift` map with a cause; today the map is empty. Regenerating from a newer nightly therefore turns any
change in master's reflective derivation into a failing test, not a silent golden update.
`tools/master-probe` checks both drop-in forms against this set on master itself.

## Reproducibility

The snapshot floats, and Apache purges old timestamped snapshots, so a past set cannot always be
regenerated from the same jars. `SPARK_BUILD.txt` records the master commit each set came from
(from `spark-version-info.properties` in the Spark jars). To reproduce an old set exactly, build
Spark at that commit (`./build/mvn -DskipTests install`). Then point this tool at the local
`5.0.0-SNAPSHOT` (`//> using repository ivy2Local` or `m2Local`).

## Why the build uses the latest release, not master

- **Benchmarks** measure against the Spark people run today: a release, which is reproducible and
  citable. A nightly is neither.
- **The sbt test suite** runs on the release jars (`sparkVersion` in `build.sbt`, 4.3.0). Master
  parity is checked by `tools/master-probe`, against this set.
