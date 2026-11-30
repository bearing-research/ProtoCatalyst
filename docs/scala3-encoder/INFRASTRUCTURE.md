# Infrastructure: cross-version build & how to run the reflection-replacement work

This document explains how a single sbt build runs **two Scala versions at once** — the mechanism
that lets a Scala 3 compile-time encoder be compared against, and validated against, Spark's Scala
2.13 reflective encoder — and how to drive every piece of the reflection-replacement system
(`REFLECTION_REPLACEMENT.md`, `REPORT.md`). For the per-row / end-to-end query benchmark
methodology (statistics, ablations, disclosure), see `BENCHMARKS.md`.

## 1. Why two Scala versions

The whole thesis is "replace Spark's Scala-2.13 reflective encoder derivation with Scala 3
compile-time derivation." Measuring and validating that requires both sides present in one repo:

- **The baseline only exists on 2.13.** `ScalaReflection.encoderFor[T: TypeTag]` needs `TypeTag` and
  `scala.reflect.runtime` — neither exists on Scala 3. So the *baseline* (and the golden encoders we
  check against, and the patched `ScalaReflection` demonstrator) must be compiled as genuine 2.13.
- **The replacement only exists on 3.** `ProtoEncoder.derived[T]` is built on Scala 3 `Mirror` /
  `inline` / quotes. So the *replacement* must be compiled as Scala 3.

A single build with per-module `scalaVersion` lets the two interoperate on the same JVM, hardware,
and JMH harness — the precondition for a fair comparison.

## 2. Module topology

`ThisBuild / scalaVersion := "3.9.0"` (the 3.9 LTS line); individual modules override to `scala213` (2.13.18, Spark
4.3.0's own) where they must touch Spark's reflection. The Spark release is one `val`
(`sparkVersion = "4.3.0"`, the latest release), with its Arrow (`arrowVersion = "19.0.0"`).

| Module | Scala | Role | Spark dependency |
|---|---|---|---|
| `core`, `proto` | 3.9.0 | IR, protobuf (proto is Java-only) | none |
| `encoder` | 3.9.0 | `ProtoEncoder` (compile-time derivation engine), `InlineRowSerializer` | none |
| `encoder-spark` | 3.9.0 | **`AgnosticEncoderBridge`** (ProtoEncoder → Spark `AgnosticEncoder`), Arrow path | spark-sql/-catalyst 4.3.0 **via `for3Use2_13`** |
| `arrow`, `query` | 3.9.0 | Arrow IPC, query DSL | none / via encoder-spark |
| `benchmarks` | 3.9.0 | JMH: our side (`EncoderDerivationBenchmarks`, …) | — |
| `benchmark-spark` | **2.13.18** | JMH: Spark baseline (`SparkEncoderDerivationBenchmarks`) **and** the parity-golden generator (`AgnosticParityFixtures`) | spark-sql/-catalyst 4.3.0 (native 2.13) |
| `spark-catalyst` | **2.13.18** | Spark-side integration / e2e parity harness | native 2.13 |
| `spark-reflection-patch` | **2.13.18** | Spark 4.3.0's `ScalaReflection` with `findConstructor`'s companion-`apply` fallback de-reflected — the one Scala-3 wall still in the release (`FindConstructorFallbackSpec`). The two walls it used to carry (lazy `universe`, `SparkSession.lookupCompanion`) are stock since 4.3.0 (`REFLECTION_REPLACEMENT.md` §2.1.1, `UPSTREAM_SESSION_BUILDER.md`) | native 2.13 |

## 3. How the cross-version wiring works

### 3.1 Scala 3 modules consume Spark's 2.13 jars (`for3Use2_13`)

`encoder-spark` is Scala 3 but depends on Spark, which only publishes `_2.13` artifacts:

```scala
("org.apache.spark" %% "spark-sql" % sparkVersion).cross(CrossVersion.for3Use2_13)
```

`for3Use2_13` tells the resolver to fetch the `_2.13` artifact for a Scala 3 build. This works
because Scala 3 runs on the **2.13 standard library** and can consume 2.13 bytecode. The constraint
it imposes — and the entire design point — is that we may only call Spark through APIs that do *not*
need a Scala-3 `TypeTag`. The seam is the no-`TypeTag` overload:

```scala
ExpressionEncoder.apply[T](enc: AgnosticEncoder[T])   // reflection-free; callable from Scala 3
// (NOT  ExpressionEncoder.apply[T: TypeTag]()  — that routes through ScalaReflection.encoderFor)
```

`AgnosticEncoderBridge.toAgnostic` produces the `AgnosticEncoder[T]`; from there Spark's pipeline is
reused unchanged.

### 3.2 Scala 2.13 version and SemanticDB

The 2.13 modules use Spark's own Scala (`scala213`, 2.13.18 for 4.3.0), so SIP-51's
`allowUnsafeScalaLibUpgrade` escape hatch is no longer needed. sbt-scalafix 0.14.2's default
SemanticDB (4.13.1.1) predates 2.13.18, so those modules pin `semanticdbVersion := semanticdb213`
(4.17.4). While the build was on 4.1.2 it pinned 2.13.16 and demoted the SIP-51 check, because no
SemanticDB existed yet for the Scala that Spark pulled in: toolchain lag worth disclosing
(`BENCHMARKS.md` §3.5).

### 3.3 The classpath-shadow demonstrator

`spark-reflection-patch` compiles a verbatim copy of Spark 4.3.0's `ScalaReflection`, as 2.13
bytecode, with one change: `findConstructor`'s companion-`apply` fallback uses Java reflection
instead of the runtime universe. It is prepended to `encoder-spark`'s **test** classpath so the JVM
loads *ours* instead of Spark's (a class is resolved by the first match on the classpath). Only
`FindConstructorFallbackSpec` depends on it: run without it on stock 4.3.0, that spec fails with
scala/scala3#25896, while `ExecutionWallSpec` and `SparkSessionWallSpec` pass.

> Until the build moved to 4.3.0, this module also carried the 2-line down-payment and a de-reflected
> `SparkSession.lookupCompanion`. Both landed upstream (SPARK-57548, SPARK-58169, reached
> independently) and first shipped in **4.3.0**; 4.1.x and 4.2.x still carry the reflective code. See
> [UPSTREAM_SESSION_BUILDER.md](UPSTREAM_SESSION_BUILDER.md).

```scala
// build.sbt, encoderSpark settings
Test / fullClasspath := {
  val patched = (sparkReflectionPatch / Compile / products).value.map(Attributed.blank)
  patched ++ (Test / fullClasspath).value
}
```

This lets `ExecutionWallSpec` run Spark's real ser/deser from a Scala 3 process. Details and the
why-it's-not-a-cheat argument: `REFLECTION_REPLACEMENT.md` §2.1.1.

### 3.4 Cross-compile parity (the correctness oracle)

Because `encoderFor[T: TypeTag]` is 2.13-only, the goldens are generated on the 2.13 side and
asserted on the 3 side:

- `benchmark-spark` (2.13) — `AgnosticParityFixtures` runs `ScalaReflection.encoderFor[T]`, dumps a
  canonical structure (every non-closure field; corpus classes by simple name), writes `*.agnostic`
  files into `encoder-spark/src/test/resources/agnostic-parity/`, and the `UnsafeRow` bytes Spark
  writes for one fixed value per type into `rows/*.row`.
- `encoder-spark` (3) — `AgnosticEncoderBridgeSpec` derives the same type with `ProtoEncoder.derived`
  + the bridge and asserts its canonical dump equals the golden.
- `encoder-spark` (3) — `AgnosticDerivationSpec` does the same against the **same goldens** for the
  single-macro upstream form (`AgnosticDerivation.deriveAgnosticEncoder`, REPORT §11b), which emits
  `AgnosticEncoder` directly with no `ProtoType`/bridge layer.
- `encoder-spark` (3) — `QuotedAgnosticDerivationSpec` and `MirrorDerivationAuditSpec`: the
  `scala.quoted` alternative and the audit of the `Mirror` form (REPORT §11c).
- `encoder-spark` (3) — `RowBytesParitySpec` serializes the same values through each derived encoder
  and asserts byte-identical `UnsafeRow`s against `rows/*.row`.
- **A second golden set from Spark master.** `tools/master-goldens` (scala-cli, Scala 2.13.18)
  compiles the same `AgnosticParityFixtures.scala` against the latest `5.0.0-SNAPSHOT` and writes
  `agnostic-parity-master/`. Each set records its Spark commit in `SPARK_BUILD.txt`.
  `MasterGoldenDriftSpec` fails on any difference between the two sets that is not listed with its
  cause. Today there are none: 4.3.0 and master agree on the whole corpus. (4.1.2 differed in one,
  `Timed`: `LocalTimeEncoder` before `LocalTimeEncoder(6)`.) `tools/master-probe` checks both
  drop-in forms against the master set on master.

**Why the build is on the latest release, not master.** The project targets master, but the sbt
build pins a release on purpose:
- the benchmarks need a reproducible, citable baseline that people actually run;
- a nightly is neither, and old snapshots are purged.

Bump `sparkVersion` when a new release ships. Then regenerate the release goldens and every
Spark-generated fixture, rebase `spark-reflection-patch`, and re-run the benchmarks.

Master is covered by the two scala-cli tools, so the generator must keep compiling against both:
only members that exist in both versions.

The user case class lives in different packages on each side, so the canonical dump compares
`ClassTag`s by *simple* name. This is the same cross-compile fixture pattern the Arrow wire-format
parity uses.

## 4. How to run things

All commands are from the repo root. `Jmh / fork := true` and `Test / fork := true` are set, so each
run is a fresh JVM (see §5 on why that matters for the numbers).

### 4.1 Build & test

```bash
sbt compile                                   # all modules (both Scala versions)
sbt test                                       # full suite
sbt encoderSpark/test                          # bridge parity + execution-wall e2e (Scala 3 side)
sbt 'encoderSpark/testOnly *AgnosticEncoderBridgeSpec'   # structural parity only (ProtoEncoder + bridge)
sbt 'encoderSpark/testOnly *AgnosticDerivationSpec'      # same goldens, single-macro upstream form
sbt 'encoderSpark/testOnly *ExecutionWallSpec'           # end-to-end round-trips (uses the patch)
```

### 4.2 Derivation benchmarks (the headline)

Two suites, same JMH config, compared across thread counts. `deriveLineitem`/`deriveOrders` are
single-type; `deriveMixed` derives 8 distinct types per op (no repeat — defeats any "it's cached"
objection):

```bash
# Spark baseline (reflective, Scala 2.13) — note throughput DROPS as threads rise (global lock)
sbt 'benchmarkSpark/Jmh/run -f 1 -wi 3 -i 5 -t 1  SparkEncoderDerivationBenchmarks'
sbt 'benchmarkSpark/Jmh/run -f 1 -wi 3 -i 5 -t 8  SparkEncoderDerivationBenchmarks'

# Ours (compile-time, Scala 3) — scales with cores
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 1  EncoderDerivationBenchmarks'
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 8  EncoderDerivationBenchmarks'

# Publication fidelity: -f 3 -wi 5 -i 10 (the @Fork/@Warmup/@Measurement defaults on the classes)
```

`EncoderDerivationBenchmarks` times the **bridge** path. The upstream drop-ins are timed by
`DerivationApproachBenchmarks`, which runs the Mirror form, the `scala.quoted` form and the bridge
side by side (`mirror*`, `quoted*`, `bridge*` × `Lineitem`/`Mixed`). The whole REPORT §11c sequence
(warm-up, both forms at 1 and 8 threads, `-prof gc`, Spark's baseline, then the scalac harness
`scripts/compile-bench/run.sh`) is one script, strictly sequential:

```bash
sbt 'benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 1 DerivationApproachBenchmarks'
scripts/derivation-bench-pod.sh <repo_dir> <out_dir>   # needs JDK 21, sbt, python3, git; Linux (reads /proc, lscpu)
```

Every benchmark the REPORT cites (this section, 4.2b, 4.2c and the real-query run of §10b) runs in
one strictly sequential script, which calls `derivation-bench-pod.sh` first:

```bash
scripts/encoder-bench-pod.sh [repo_dir] [out_dir]   # adds gcc + make (TPC-H dbgen) to the above
```

The cited run (2026-11-30, Spark 4.3.0, Scala 3.9.0) used a RunPod `cpu5c` CPU pod (16 vCPU of an
AMD EPYC 4564P, `eclipse-temurin:21-jdk-jammy` + sbt 1.12.1): ~35 min of benchmarks, ~43 min of pod
time at $0.56/hr (≈ $0.40). Its artifacts are committed in
`docs/scala3-encoder/data/20261130-encoder-bench-runpod-cpu5c-scala390/`. The pod type does not pin
the CPU model: two earlier runs (2026-11-28 and 2026-11-29) landed on 8 dedicated cores of an EPYC
9575F, and their 8-thread figures differ from this one's by several times (REPORT §9, cross-host
check). Record the model (`machine.txt` does) and compare multi-threaded figures only within one CPU. The committed
`.sbtopts` pins the macOS Homebrew JDK; where that path does not exist, `derivation-bench-pod.sh`
repoints it at `$JAVA_HOME` (`/opt/java/openjdk` on Temurin). Pick a machine whose cores are dedicated (check
`cpuset.cpus.effective`), and record the host load average (`load.txt` does): dedicated cores do
not isolate the shared L3 or memory bandwidth. On the 9575F, a host at load 80–147 put the
compile-time figures 10–40% below a host at load 9–17 (REPORT §9). On the M1, local load from other jobs moved the
1-thread numbers by up to ±40%.

### 4.2b Multi-tenant experiment (operator view: throughput + tail latency)

Models a multi-threaded application that builds typed `Dataset`s concurrently (a query-serving
service on a shared `SparkSession`, or threaded job submission — *not* the Connect server, which
ships client-derived encoders) — `S` threads each deriving an `ExpressionEncoder` via the real public
API, cycling the 8 TPC-H types — reporting throughput + p50/p99 as `S` grows (REPORT §9d). Custom load
generator, not JMH:

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.MultiTenantDerivation'  # reflective
sbt 'benchmarks/runMain protocatalyst.bench.MultiTenantDerivation'                      # compile-time
```

### 4.2c Cold-start probe (the everyday, concurrency-free cost)

First reflective derivation in a fresh JVM (forces `scala.reflect.runtime.universe`) vs warm
steady-state (REPORT §9). Reflective side only: its ~1.0 s (1.4–1.5 s on the 9575F) also includes
class loading and the first `ExpressionEncoder` construction, which the compile-time path pays too.
The part compile-time derivation avoids is ~0.36 s per JVM (~0.5 s on the 9575F), measured on both
sides by the real-query benchmark (REPORT
§10b). One number per fresh JVM, so run it a few times:

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.ColdStartProbe'
```

### 4.3 Regenerate the parity goldens

After adding a type to the corpus (both `AgnosticParityFixtures` on 2.13 and the spec on 3):

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.AgnosticParityFixtures'
scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master
sbt 'encoderSpark/testOnly *AgnosticEncoderBridgeSpec *AgnosticDerivationSpec *QuotedAgnosticDerivationSpec *RowBytesParitySpec *MasterGoldenDriftSpec'
sbt dropInGuard/compile    # the drop-in files still compile under Spark's package, Spark-only classpath
scala-cli run tools/master-probe    # both forms on master, against master's goldens
```

New corpus types go in `ParityCorpus.scala` and `ParitySamples.scala`, which `tools/master-probe`
compiles too.

### 4.4 Use the bridge from code

```scala
import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.AgnosticEncoderBridge
import org.apache.spark.sql.catalyst.encoders.ExpressionEncoder

val agnostic = AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[MyCaseClass]) // no TypeTag
val enc      = ExpressionEncoder(agnostic).resolveAndBind()
val row      = enc.createSerializer()(value)      // executes only with the §3.3 patch on a Scala 3 JVM
```

## 5. Does the harness affect the numbers?

A reviewer's first question. Short answer: the sbt/JMH harness is *excluded* from the measurement,
and the cross-version setup is a fair same-contract comparison — with one asymmetry we state openly.
Full treatment is in `REPORT.md` §9c ("Measurement validity"); summary:

- **sbt is not in the measured JVM.** JMH forks a fresh JVM per `-f`; sbt only launches it. Harness
  and class-loading overhead land in warmup, not measurement.
- **Warmup excludes JIT + one-time init.** Spark's first-derivation cold start (~1.0–1.5 s in a
  fresh JVM, ~0.36–0.5 s of it reflective cost the compile-time path avoids; REPORT §9, §10b) happens
  during warmup, so the
  reported per-op Spark number *understates* real-world cost — a conservative bias against our own
  result.
- **Same JVM/hardware/JMH config on both sides.** The two suites differ only in the thing under
  test (reflective vs compile-time derivation of the same `AgnosticEncoder`).
- **The honest asymmetry.** `ProtoEncoder.derived` moves the *type analysis* to `scalac`, so our
  runtime number measures only residual construction; Spark does it all at runtime. That is the
  thesis, not a measurement trick — but the compile-time cost is real and is a `scalac`-time
  tradeoff, discussed in §9.

## See also

- `REPORT.md` — the writeup (blocker → replacement → results → migration), incl. §9c validity.
- `REFLECTION_REPLACEMENT.md` — bridge design, decisions, milestones, §2.1.1 wall patch.
- `SCALA3_SUPERSET.md` — behaviors beyond Spark's encoder model.
- `BENCHMARKS.md` — the benchmark suite, methodology (statistics/ablations/disclosure), and EC2 /
  cross-arch runs (this absorbed the former `BENCHMARK_METHODOLOGY.md` and `CLOUD_BENCH.md`).
- `archive/REPORT_encoder_perf.md` — the archived per-row "ceiling" study (UnsafeRow/Arrow serializers).
