# Running: build, test and benchmark

**In plain terms.** This project compares two things that cannot live in the same Scala version:
Spark's current encoder derivation, which exists only on Scala 2.13, and its compile-time
replacement, which exists only on Scala 3. This document explains how one build compiles both
(§1), gives the command for every test and benchmark (§2–§3), and sets the rules every published
number follows (§4). Unfamiliar terms are in the [glossary](GLOSSARY.md).

The one reference for how to build, test and benchmark the reflection-replacement work
([`DESIGN.md`](DESIGN.md), [`REPORT.md`](REPORT.md)), and the
methodology rules every published number follows. It covers how a single sbt build runs **two Scala
versions at once** (the mechanism that lets a Scala 3 compile-time encoder be compared against, and
validated against, Spark's Scala 2.13 reflective encoder), the commands for every test and
benchmark, the RunPod and EC2 procedures, and the rules for citing the output.

Results are not restated here. The derivation-cost figures are in [REPORT §9](REPORT.md)–§9d and
[`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) §3, the real-query figures in
[REPORT §10b](REPORT.md), the measurement-validity argument in [REPORT §9c](REPORT.md), and the
per-row "ceiling" data in the archived [`REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md).

The audience priority is **Spark committers first** (rigorous, no hand-waving), Scala 3 community
second. The rules in §4 exist to make the comparison unimpeachable, and were locked in *before*
numbers existed so we can't drift toward convenient results later.

Toolchain: sbt 1.12.1, Scala 3.9.0 (the 3.9 LTS line) and 2.13.18, Spark 4.3.0, JDK 21 (wired via
`.sbtopts`; see `CLAUDE.md`).

---

## §1. Build topology

### 1.1 Why two Scala versions

The whole thesis is "replace Spark's Scala-2.13 reflective encoder derivation with Scala 3
compile-time derivation." Measuring and validating that requires both sides present in one repo:

- **The baseline only exists on 2.13.** `ScalaReflection.encoderFor[T: TypeTag]` needs `TypeTag` and
  `scala.reflect.runtime` — neither exists on Scala 3. So the *baseline* (and the golden encoders we
  check against, and the patched `ScalaReflection` demonstrator) must be compiled as genuine 2.13.
- **The replacement only exists on 3.** Both drop-in derivations are Scala 3 macros —
  `AgnosticDerivation` on `Mirror` / `inline`, `QuotedAgnosticDerivation` on `scala.quoted` — and so
  is the in-repo `ProtoEncoder.derived[T]` (`Mirror` / `inline`). So the *replacement* must be
  compiled as Scala 3.

A single build with per-module `scalaVersion` lets the two interoperate on the same JVM, hardware,
and JMH harness — the precondition for a fair comparison.

### 1.2 Module topology

`ThisBuild / scalaVersion := "3.9.0"` (the 3.9 LTS line); individual modules override to `scala213`
(2.13.18, Spark 4.3.0's own) where they must touch Spark's reflection. The Spark release is one
`val` (`sparkVersion = "4.3.0"`, the latest release), with its Arrow (`arrowVersion = "19.0.0"`).

| Module | Scala | Role | Spark dependency |
|---|---|---|---|
| `core`, `proto` | 3.9.0 | IR, protobuf (proto is Java-only) | none |
| `encoder` | 3.9.0 | `ProtoEncoder` (compile-time derivation engine), `InlineRowSerializer` | none |
| `encoder-spark` | 3.9.0 | The two drop-ins **`AgnosticDerivation`** (`Mirror`) and **`QuotedAgnosticDerivation`** (`scala.quoted`), each emitting Spark's `AgnosticEncoder` directly (recompiled under Spark's package by `dropInGuard`, `encoder-spark/drop-in-guard`); **`AgnosticEncoderBridge`** (ProtoEncoder → Spark `AgnosticEncoder`); Arrow path | spark-sql/-catalyst 4.3.0 **via `for3Use2_13`** |
| `arrow`, `query` | 3.9.0 | Arrow IPC, query DSL | none / via encoder-spark |
| `benchmarks` | 3.9.0 | JMH: our side (`EncoderDerivationBenchmarks`, `DerivationApproachBenchmarks`, …) | — |
| `benchmark-spark` | **2.13.18** | JMH: Spark baseline (`SparkEncoderDerivationBenchmarks`) **and** the parity-golden generator (`AgnosticParityFixtures`) | spark-sql/-catalyst 4.3.0 (native 2.13) |
| `spark-catalyst` | **2.13.18** | Spark-side integration / e2e parity harness | native 2.13 |
| `spark-reflection-patch` | **2.13.18** | Spark 4.3.0's `ScalaReflection` with `findConstructor`'s companion-`apply` fallback de-reflected — the one Scala-3 wall still in the release (`FindConstructorFallbackSpec`). The two walls it used to carry (lazy `universe`, `SparkSession.lookupCompanion`) are stock since 4.3.0 (`DESIGN.md` §2.1.1, `UPSTREAMING.md` §1) | native 2.13 |

### 1.3 Scala 3 modules consume Spark's 2.13 jars (`for3Use2_13`)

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

Either drop-in's `deriveAgnosticEncoder[T]`, or `AgnosticEncoderBridge.toAgnostic` in-repo, produces
the `AgnosticEncoder[T]`; from there Spark's pipeline is reused unchanged.

### 1.4 Scala 2.13 version and SemanticDB

The 2.13 modules use Spark's own Scala (`scala213`, 2.13.18 for 4.3.0), so SIP-51's
`allowUnsafeScalaLibUpgrade` escape hatch is no longer needed. sbt-scalafix 0.14.2's default
SemanticDB (4.13.1.1) predates 2.13.18, so those modules pin `semanticdbVersion := semanticdb213`
(4.17.4). While the build was on 4.1.2 it pinned 2.13.16 and demoted the SIP-51 check, because no
SemanticDB existed yet for the Scala that Spark pulled in: toolchain lag worth disclosing (§4.5).

### 1.5 The classpath-shadow demonstrator

`spark-reflection-patch` compiles a verbatim copy of Spark 4.3.0's `ScalaReflection`, as 2.13
bytecode, with one change: `findConstructor`'s companion-`apply` fallback uses Java reflection
instead of the runtime universe. It is prepended to `encoder-spark`'s **test** classpath so the JVM
loads *ours* instead of Spark's (a class is resolved by the first match on the classpath):

```scala
// build.sbt, encoderSpark settings
Test / fullClasspath := {
  val patched = (sparkReflectionPatch / Compile / products).value.map(Attributed.blank)
  patched ++ (Test / fullClasspath).value
}
```

Only `FindConstructorFallbackSpec` depends on it: run without it on stock 4.3.0, that spec fails with
scala/scala3#25896, while `ExecutionWallSpec` and `SparkSessionWallSpec` pass. Details and the
why-it's-not-a-cheat argument: `DESIGN.md` §2.1.1.

> Until the build moved to 4.3.0, this module also carried the 2-line down-payment and a de-reflected
> `SparkSession.lookupCompanion`. Both landed upstream (SPARK-57548, SPARK-58169, reached
> independently) and first shipped in **4.3.0**; 4.1.x and 4.2.x still carry the reflective code. See
> [UPSTREAMING.md](UPSTREAMING.md) §1.

### 1.6 Cross-compile parity (the correctness oracle)

Because `encoderFor[T: TypeTag]` is 2.13-only, the goldens are generated on the 2.13 side and
asserted on the 3 side:

- `benchmark-spark` (2.13) — `AgnosticParityFixtures` runs `ScalaReflection.encoderFor[T]`, dumps a
  canonical structure (every non-closure field; corpus classes by simple name), writes `*.agnostic`
  files into `encoder-spark/src/test/resources/agnostic-parity/`, and the `UnsafeRow` bytes Spark
  writes for one fixed value per type into `rows/*.row`.
- `encoder-spark` (3) — `AgnosticEncoderBridgeSpec` derives the same type with `ProtoEncoder.derived`
  + the bridge and asserts its canonical dump equals the golden.
- `encoder-spark` (3) — `AgnosticDerivationSpec` and `QuotedAgnosticDerivationSpec` do the same
  against the **same goldens** for the two drop-in forms, `AgnosticDerivation.deriveAgnosticEncoder`
  (`Mirror`, REPORT §11b) and `QuotedAgnosticDerivation.deriveAgnosticEncoder` (`scala.quoted`,
  REPORT §11c), which emit `AgnosticEncoder` directly with no `ProtoType`/bridge layer.
  `QuotedAgnosticDerivationSpec` also asserts `==` with the `Mirror` form wherever both derive.
- `encoder-spark` (3) — `MirrorDerivationAuditSpec`: the audit of the `Mirror` form, pinning where it
  still differs from Spark (REPORT §11c).
- `encoder-spark` (3) — `RowBytesParitySpec` serializes the same values through each derived encoder
  and asserts byte-identical `UnsafeRow`s against `rows/*.row`.
- **A second golden set from Spark master.** `tools/master-goldens` (scala-cli, Scala 2.13.18)
  compiles the same `AgnosticParityFixtures.scala` against the latest `5.0.0-SNAPSHOT` and writes
  `agnostic-parity-master/`. Each set records its Spark commit in `SPARK_BUILD.txt`.
  `MasterGoldenDriftSpec` fails on any difference between the two sets that is not listed with its
  cause. Today there are none: 4.3.0 and master agree on the whole corpus. (4.1.2 differed in one,
  `Timed`: `LocalTimeEncoder` before `LocalTimeEncoder(6)`.) `tools/master-probe` checks both
  drop-in forms against the master set on master.

The user case class lives in different packages on each side, so the canonical dump compares
`ClassTag`s by *simple* name. This is the same cross-compile fixture pattern the Arrow wire-format
parity uses.

**Why the build is on the latest release, not master.** The project targets master, but the sbt
build pins a release on purpose:
- the benchmarks need a reproducible, citable baseline that people actually run;
- a nightly is neither, and old snapshots are purged.

Bump `sparkVersion` when a new release ships. Then regenerate the release goldens and every
Spark-generated fixture (§2.2), rebase `spark-reflection-patch`, and re-run the benchmarks (§3.9).

Master is covered by the two scala-cli tools, so the generator must keep compiling against both:
only members that exist in both versions.

---

## §2. Build & test

All commands are from the repo root. `Jmh / fork := true` and `Test / fork := true` are set, so each
run is a fresh JVM (§4.8 on why that matters for the numbers).

### 2.1 Commands

```bash
sbt compile                                    # all modules (both Scala versions)
sbt test                                       # full suite
sbt encoderSpark/test                          # derivation parity + execution-wall e2e (Scala 3 side)
sbt 'encoderSpark/testOnly *AgnosticEncoderBridgeSpec'   # structural parity only (ProtoEncoder + bridge)
sbt 'encoderSpark/testOnly *AgnosticDerivationSpec *QuotedAgnosticDerivationSpec'  # same goldens, both drop-ins
sbt 'encoderSpark/testOnly *MirrorDerivationAuditSpec'   # where the Mirror form differs (REPORT §11c)
sbt 'encoderSpark/testOnly *RowBytesParitySpec'          # UnsafeRow bytes == Spark's, per corpus type
sbt 'encoderSpark/testOnly *ExecutionWallSpec'           # end-to-end round-trips
sbt 'encoderSpark/testOnly *SparkSessionWallSpec'        # stock SparkSession.builder() on Scala 3
sbt 'encoderSpark/testOnly *FindConstructorFallbackSpec' # the de-reflected fallback (needs §1.5)
sbt 'encoderSpark/testOnly *ExecutionWallSpec -- *nested*'   # single munit test (name filter after --)

sbt scalafmtAll                                # format
sbt scalafixAll                                # OrganizeImports
```

### 2.2 Regenerate the parity goldens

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

### 2.3 Use the bridge from code

```scala
import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.AgnosticEncoderBridge
import org.apache.spark.sql.catalyst.encoders.ExpressionEncoder

val agnostic = AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[MyCaseClass]) // no TypeTag
val enc      = ExpressionEncoder(agnostic).resolveAndBind()
val row      = enc.createSerializer()(value)
```

The drop-ins replace the first line and skip the bridge; the rest is the same:

```scala
import protocatalyst.encoder.spark.{AgnosticDerivation, QuotedAgnosticDerivation}

val viaQuoted = QuotedAgnosticDerivation.deriveAgnosticEncoder[MyCaseClass] // no import, no Mirror bound

import AgnosticDerivation.given                                            // the Mirror form's leaves
val viaMirror = AgnosticDerivation.deriveAgnosticEncoder[MyCaseClass]      // needs Mirror.Of[MyCaseClass]
```

---

## §3. Benchmarks

### 3.1 The suites

#### `benchmarks/` (Scala 3) — our side

| Benchmark | Description |
|-----------|-------------|
| `EncoderDerivationBenchmarks` | Compile-time `AgnosticEncoder` derivation through the bridge (the headline; REPORT §9) |
| `DerivationApproachBenchmarks` | The two drop-in forms (`mirror*`, `quoted*`) beside the bridge (`bridge*`) (REPORT §9, §11c) |
| `InlineSerializerBenchmarks` | Core per-row serialization/deserialization |
| `ProtoEncoderBenchmarks` | Schema derivation (compile-time, measures residual construction) |
| `CollectionBenchmarks` | Collection scaling (10, 100, 1000 elements) |
| `AllocationBenchmarks` | Memory allocation profiling |
| `ScalingBenchmarks` | Row-count scaling |
| `ArrowBenchmarks` | Arrow batch writing |
| `CodecBenchmarks` | `TransformingEncoder` codecs (Java, Kryo, Fory) |
| `MultiTenantDerivation` | *(not JMH)* concurrent derivation through the public API (REPORT §9d) |
| `tpch.QueryColdStartProto` | *(not JMH)* whole short-lived driver running real typed queries, with either drop-in form (`TpchDropInEncoders`) — REPORT §10b |

#### `benchmark-spark/` (Scala 2.13) — the Spark baseline

| Benchmark | Description |
|-----------|-------------|
| `SparkEncoderDerivationBenchmarks` | `ScalaReflection.encoderFor[T]` derivation (REPORT §9 baseline) |
| `SparkEncoderBenchmarks` | `ExpressionEncoder` per-row performance |
| `SparkScalingBenchmarks` | Spark serialization scaling |
| `SparkArrowBenchmarks` | Spark Arrow integration |
| `MultiTenantDerivation` | *(not JMH)* the reflective half of the multi-tenant experiment (REPORT §9d) |
| `ColdStartProbe` | *(not JMH)* first reflective derivation in a fresh JVM (REPORT §9) |
| `tpch.QueryColdStartBaseline` | *(not JMH)* the reflective half of the real-query benchmark — REPORT §10b |
| `tpch.TpchQueryBench` | End-to-end TPC-H DataFrame vs Dataset[T] under config ablations (Spark-only) |

### 3.2 JMH basics

Quick run (single benchmark):

```bash
sbt "benchmarks/Jmh/run -i 5 -wi 3 -f 1 InlineSerializerBenchmarks"
sbt "benchmarks/Jmh/run -i 5 -wi 3 -f 1 InlineSerializerBenchmarks.serializeSimple"   # one method
```

Full run (publication quality). The `@Fork(3) @Warmup(5,1s) @Measurement(10,1s)` defaults on the
classes are the publication setting:

```bash
sbt "benchmarks/Jmh/run -f 3 -wi 5 -i 10"
sbt "benchmarkSpark/Jmh/run -f 3 -wi 5 -i 10"
```

Memory profiling:

```bash
sbt "benchmarks/Jmh/run -prof gc AllocationBenchmarks"
#   gc.alloc.rate.norm - bytes allocated per operation
#   gc.count           - number of GC events
```

| Parameter | Typical | Description |
|-----------|---------|-------------|
| `-i` | 10 | Measurement iterations |
| `-wi` | 5 | Warmup iterations |
| `-f` | 3 | Forks (JVM restarts) |
| `-t` | 1 | Threads |
| `-tu` | ns | Time unit (ns, us, ms, s) |
| `-prof` | none | Profiler (gc, stack, async) |

### 3.3 Derivation benchmarks (the headline)

Spark's reflective suite against the compile-time suites (the bridge in
`EncoderDerivationBenchmarks`, both drop-in forms and the bridge in `DerivationApproachBenchmarks`),
same JMH config, compared across thread counts. `*Lineitem`/`*Orders` are single-type; `*Mixed`
derives 8 distinct types per op (no repeat — defeats any "it's cached"
objection):

```bash
# Spark baseline (reflective, Scala 2.13) — throughput DROPS as threads rise (global lock)
sbt 'benchmarkSpark/Jmh/run -f 1 -wi 3 -i 5 -t 1  SparkEncoderDerivationBenchmarks'
sbt 'benchmarkSpark/Jmh/run -f 1 -wi 3 -i 5 -t 8  SparkEncoderDerivationBenchmarks'

# Ours (compile-time, Scala 3) — scales with cores. This suite is the in-repo bridge path;
# both drop-in forms (mirror*/quoted*) are in DerivationApproachBenchmarks (§3.4)
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 1  EncoderDerivationBenchmarks'
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 8  EncoderDerivationBenchmarks'
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 1  DerivationApproachBenchmarks'
sbt 'benchmarks/Jmh/run -f 1 -wi 3 -i 5 -t 8  DerivationApproachBenchmarks'

# Publication fidelity: -f 3 -wi 5 -i 10 (the @Fork/@Warmup/@Measurement defaults on the classes)
```

### 3.4 Drop-in comparison and compile cost

`EncoderDerivationBenchmarks` times the **bridge** path. The two drop-in forms are timed by
`DerivationApproachBenchmarks`, which runs the Mirror form, the `scala.quoted` form and the bridge
side by side (`mirror*`, `quoted*`, `bridge*` × `Lineitem`/`Mixed`). The `scalac` cost of each path is
measured by `scripts/compile-bench/run.sh`. The whole REPORT §11c sequence (warm-up, both forms at 1
and 8 threads, `-prof gc`, Spark's baseline, then the scalac harness) is one script, strictly
sequential:

```bash
sbt 'benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 1 DerivationApproachBenchmarks'
scripts/compile-bench/run.sh <out_dir> 25 100          # scalac time per path; nothing else running
scripts/derivation-bench-pod.sh <repo_dir> <out_dir>   # needs JDK 21, sbt, python3, git; Linux (reads /proc, lscpu)
```

Results: [`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) §3 (its "Reproduce" section lists
the same commands).

### 3.5 Multi-tenant experiment (operator view: throughput + tail latency)

Models a multi-threaded application that builds typed `Dataset`s concurrently (a query-serving
service on a shared `SparkSession`, or threaded job submission — *not* the Connect server, which
ships client-derived encoders) — `S` threads each deriving an `ExpressionEncoder` via the real public
API, cycling the 8 TPC-H types — reporting throughput + p50/p99 as `S` grows (REPORT §9d). Custom
load generator, not JMH:

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.MultiTenantDerivation'  # reflective
sbt 'benchmarks/runMain protocatalyst.bench.MultiTenantDerivation'                      # compile-time
```

### 3.6 Cold-start probe (the everyday, concurrency-free cost)

First reflective derivation in a fresh JVM (forces `scala.reflect.runtime.universe`) vs warm
steady-state (REPORT §9). Reflective side only, so its first-derivation figure also includes class
loading and the first `ExpressionEncoder` construction, which the compile-time path pays too. The
part compile-time derivation avoids is measured on both sides by the real-query benchmark (§3.7,
REPORT §10b). One number per fresh JVM, so run it a few times:

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.ColdStartProbe'
```

### 3.7 Real-query benchmark (what a user's job actually gains)

The JMH suites measure derivation and per-row cost in isolation. This one measures a whole
short-lived Spark driver, end to end, and is the number to quote when someone asks "what does this do
to my query?" — including when the answer is "nothing", which for steady-state throughput it is, by
design.

```bash
./scripts/query-bench.sh 0.01 3 5      # smoke (~5 min, NOT citable — the report says so)
./scripts/query-bench.sh 1 5 10        # the citable run (SF=1, 5 reps, 10 steady iterations)
```

Three sides, differing in exactly one thing — where `Encoder[T]` comes from:

| side | Scala | encoder source | module |
|---|---|---|---|
| `baseline` | 2.13 | `ScalaReflection.encoderFor` (runtime reflection) | `benchmark-spark` |
| `proto` | 3 | `deriveAgnosticEncoder[T]`, `Mirror` form (compile time) | `benchmarks` |
| `quoted` | 3 | `deriveAgnosticEncoder[T]`, `scala.quoted` form (compile time) | `benchmarks` |

Both compile-time sides run `QueryColdStartProto`; its fourth argument (`mirror`/`quoted`) picks the
form, whose eight encoders live in their own object (`TpchDropInEncoders`), chosen before any timer
starts. `proto` kept its name from runs that had only the `Mirror` form, so older `raw.csv` files
still aggregate; `summary.txt` prints one column per compile-time side present.

Workloads: `q6` (TPC-H Q6 predicate as a typed lambda over `lineitem`; one type, scan-heavy) and
`wide` (all 8 TPC-H tables as typed `Dataset`s; eight types — where per-type derivation cost shows).

Design choices that matter for reading the output:

- **Fresh JVM per measurement.** The costs at issue (reflective universe init, per-type derivation)
  are paid once per JVM; a warmed-up in-process harness cannot see them. `java` is invoked directly —
  sbt resolves the classpaths and then exits, so it is not in the measured process.
- **The cold encoder is measured first, before `SparkSession.builder()`.** Otherwise the reflective
  universe init is silently charged to session creation — `builder()` forces it too (REPORT §3b) —
  and the derivation looks free on the baseline side.
- **One discarded settling run**, recorded as `rep 0` in `raw.csv` so the noise stays visible rather
  than being quietly dropped. Sides are interleaved within a rep so drift hits every side equally.
- **The summary prints the attributable share**: how much of the total delta the encoder phases can
  actually explain, versus variance in phases both sides execute identically. When the residual is
  large (it sometimes exceeds the effect), that is the honest headline, not the total.
- **Every side runs stock Spark 4.3.0.** Since 4.3.0 a Scala 3 driver needs no patch (SPARK-57548,
  SPARK-58169), so `spark-reflection-patch` is on no side's classpath. On 4.1.x/4.2.x a Scala 3 driver
  needs the patch's earlier form to start a session at all.

Output lands in `results/<timestamp>-query-sf<SF>/`: `raw.csv` (one row per side × workload × phase ×
rep), `summary.txt` (the comparison table), `disclosure.txt` (hardware/JVM/git + the confounds to
state when citing — notably that the reflective and compile-time sides necessarily run on different Scala versions).

Results and interpretation: [REPORT §10b](REPORT.md).

### 3.8 TPC-H + per-row suite (`bench.sh`)

`scripts/bench.sh` wraps `gen-tpch.sh` → `TpchParquetConverter` → JMH microbench (both sides) →
`TpchQueryBench` into one artifact-producing run under `results/<timestamp>-sf<SF>/`, with the
disclosure header of §4.1:

```bash
./scripts/bench.sh 0.01 --quick        # smoke (1 fork × 1 warmup × 2 iterations; not citable)
./scripts/bench.sh 1                   # SF=1
./scripts/bench.sh 100 --skip-data     # cloud headline, data pre-staged (§3.10)
# also: --skip-micro, --skip-queries
```

It is the driver of the reproducibility contract (§4.6) and of the EC2 runs (§3.10). The per-row
results are in the archived [`REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md).

### 3.9 The full pod run (every cited encoder benchmark)

Every benchmark the REPORT cites (§3.3–§3.7: the original suites at publication fidelity, the
drop-in comparison and compile cost, multi-tenant, cold-start, and the real-query run of REPORT
§10b) runs in one strictly sequential script, which calls `derivation-bench-pod.sh` (§3.4) first:

```bash
scripts/encoder-bench-pod.sh [repo_dir] [out_dir]   # adds gcc + make (TPC-H dbgen) to derivation-bench-pod.sh's needs
```

The cited run (2026-11-30, Spark 4.3.0, Scala 3.9.0) used a RunPod `cpu5c` CPU pod (16 vCPU of an
AMD EPYC 4564P, `eclipse-temurin:21-jdk-jammy` + sbt 1.12.1): ~35 min of benchmarks, ~43 min of pod
time at $0.56/hr (≈ $0.40). Its artifacts are committed in
`docs/scala3-encoder/data/20261130-encoder-bench-runpod-cpu5c-scala390/`.

- **The pod type does not pin the CPU model.** Two earlier runs (2026-11-28 and 2026-11-29) landed on
  8 dedicated cores of an EPYC 9575F, and their 8-thread figures differ from this one's by several
  times (REPORT §9, cross-host check). Record the model (`machine.txt` does) and compare
  multi-threaded figures only within one CPU.
- **JDK path.** The committed `.sbtopts` pins the macOS Homebrew JDK; where that path does not exist,
  `derivation-bench-pod.sh` repoints it at `$JAVA_HOME` (`/opt/java/openjdk` on Temurin).
- **Dedicated cores and host load.** Pick a machine whose cores are dedicated (check
  `cpuset.cpus.effective`), and record the host load average (`load.txt` does): dedicated cores do
  not isolate the shared L3 or memory bandwidth. On the 9575F, a host at load 80–147 put the
  compile-time figures 10–40% below a host at load 9–17 (REPORT §9). On the M1, local load from
  other jobs moved the 1-thread numbers by up to ±40%.

### 3.10 Cloud runs (EC2) for publication-quality numbers

Local-Mac numbers are fine for development and SF≤10. For SF=100 (~100 GB lineitem) and the
single-box headline numbers committers expect, use one EC2 `m6i.8xlarge` (32 vCPUs Ice Lake/AVX-512,
128 GB RAM, 12.5 Gbps). ~$1.54/hr; a full SF=100 sweep is ~90 min (~$2.50/run).

#### Instance setup

```sh
# m6i.8xlarge, Ubuntu 24.04 LTS (amd64), 500 GB gp3 root.
# AMI (us-east-1): ami-053b0d53c279acc90 — Canonical Ubuntu 24.04 amd64.
ssh -i ~/.ssh/your-key.pem ubuntu@<public-ip>

sudo apt-get update && sudo apt-get install -y openjdk-21-jdk git make gcc unzip

# sbt via Coursier
curl -fLo cs https://github.com/coursier/launchers/raw/master/cs-x86_64-pc-linux.gz
gunzip cs && chmod +x cs && ./cs setup -y && source ~/.profile
sbt --version   # confirm 1.12.x

git clone https://github.com/<org>/ProtoCatalyst.git && cd ProtoCatalyst
git checkout <commit-sha>
sbt 'encoderSpark/test'   # prime caches + verify
```

#### Running the benchmark

```sh
./scripts/bench.sh 100        # full SF=100 run, ~90 min
# results land in results/<timestamp>-sf100/:
#   disclosure.txt   full hardware/JVM/git disclosure
#   micro-*.json     JMH JSON for our serializer + Spark's encoder
#   queries.csv      end-to-end query timings

# Copy back from your laptop:
scp -i ~/.ssh/your-key.pem -r ubuntu@<public-ip>:~/ProtoCatalyst/results/<ts>-sf100 ./
```

Before publishing any cloud number: `disclosure.txt` shows JDK 21, `arch=x86_64`, `cores=32`,
`RAM=124+ GB`; git SHA matches; JMH JSON has non-zero scores; `queries.csv` has 0 `error` rows.

**Cost discipline.** Stop the instance immediately after copying results ($1.54/hr idle = $37
overnight). Spot is ~60% cheaper but a 90-minute run killed at minute 89 is expensive in time —
on-demand for the benchmark itself.

#### Cross-architecture validation (Graviton / Intel / AMD)

A reviewer's first objection to a microbenchmark is *"it doesn't generalize."* To answer that, run
the same `bench.sh` on three current-gen CPU families and confirm the ratios hold:

| Label | Instance | CPU | arch |
|----------|---------------|----------------------------|-------|
| graviton | `c7g.4xlarge` | AWS Graviton3 (Neoverse V1) | arm64 |
| intel | `c7i.4xlarge` | Intel Sapphire Rapids | amd64 |
| amd | `c7a.4xlarge` | AMD EPYC (Genoa) | amd64 |

`scripts/ec2-cross-arch.sh` provisions one instance, rsyncs the working tree (no private-repo clone
needed), installs JDK 21 + sbt, runs `bench.sh`, copies results back, and **always terminates the
instance** (EXIT trap). It auto-creates an EC2 key pair and a security group allowing SSH from your
current public IP only.

```sh
# Credentials + region configured (aws configure / AWS_PROFILE).
TS=$(date -u +%Y%m%dT%H%M%SZ)

# Dry-run first — prints the launch plan, spends nothing.
scripts/ec2-cross-arch.sh --label graviton --instance-type c7g.4xlarge --cpu-arch arm64 \
  --sf 1 --out results/cross-arch-$TS/graviton --dry-run

# Run all three (parallel — each is independent and self-terminating).
scripts/ec2-cross-arch.sh --label graviton --instance-type c7g.4xlarge --cpu-arch arm64 \
  --sf 1 --out results/cross-arch-$TS/graviton &
scripts/ec2-cross-arch.sh --label intel    --instance-type c7i.4xlarge --cpu-arch amd64 \
  --sf 1 --out results/cross-arch-$TS/intel &
scripts/ec2-cross-arch.sh --label amd      --instance-type c7a.4xlarge --cpu-arch amd64 \
  --sf 1 --out results/cross-arch-$TS/amd &
wait

scripts/cross_arch_report.py \
  graviton=results/cross-arch-$TS/graviton \
  intel=results/cross-arch-$TS/intel \
  amd=results/cross-arch-$TS/amd
```

Cost ~$0.58–0.73/instance-hour; a full SF=1 `bench.sh` is ~60–90 min, so a three-arch sweep is
roughly **$3–5 total**. What to look for: the derivation-cost ratios (REPORT §9) and the per-row
ceiling ratios (REPORT §10) should be stable across all three arches. Divergence >~15% on one arch is
a finding worth documenting, not hiding.

Cluster (shuffle-heavy SF≥1000) runs are future work; the encoder narrative published now doesn't
require them.

---

## §4. Methodology (the rules every published number follows)

### 4.1 Hardware + environment disclosure

Every chart or table in a published report is preceded by a full-disclosure paragraph (Photon paper
format, SIGMOD 2022). Minimum contents:

- Hardware: CPU model + core count + RAM + storage backend (NVMe SSD vs network).
- JDK: vendor + version + GC algorithm (e.g. `Temurin 21.0.7, G1GC`).
- Scala version + sbt version + project git SHA.
- Spark version (currently 4.3.0, which the cited runs used) + every non-default `spark.sql.*` config.
- Scale factor + data location (local FS vs S3) + file format (Parquet/text).
- Number of runs and which statistic is reported.
- Single-node or cluster + worker count.

For pod runs, also the host load average and the CPU model (§3.9).

### 4.2 Statistical treatment

Following Georges et al., OOPSLA 2007, *Statistically Rigorous Java Performance Evaluation*:

- **JMH microbenchmarks**: 3 forks, 5 warmup + 10–15 measurement iterations, each 1 s. JMH reports
  mean + CI; report both. Declare "no significant difference" when CIs overlap.
- **End-to-end queries**: 1 warmup run discarded, then min-of-3 with caches dropped between runs (the
  ClickBench pattern). Report the min plus all three raw values in the appendix.
- **Aggregate speedup across queries**: geometric mean (Eyerman et al. CAL 2024 — arithmetic mean of
  ratios is mathematically wrong).
- **Allocation profiling**: `-prof gc`, report `gc.alloc.rate.norm` (bytes per op).

### 4.3 Required ablations

Each headline end-to-end number is reported with at least these axes varied:

| Axis | Values | Why |
|---|---|---|
| `spark.sql.codegen.wholeStage` | `true` (default), `false` | ON is realistic; OFF isolates encoder cost from query-plan codegen. |
| `spark.sql.adaptive.enabled` | `true` (default), `false` | AQE can mask encoder gains by reshuffling. |
| Master URL | `local[1]`, `local[*]` | Single-thread isolates per-row cost; multi-thread shows realistic throughput. |

Document but don't ablate: `spark.sql.shuffle.partitions`, `autoBroadcastJoinThreshold`,
`files.maxPartitionBytes`, `spark.serializer`, `memory.offHeap.*`, `execution.arrow.*`.

### 4.4 Reporting format

- **Per-query bar chart** (Photon style): one bar per system per query; log-scale y when range > 5×;
  error bars at CI.
- **Raw timing matrix** (ClickBench style): per-query, per-system, all runs visible.
- **Aggregate speedup**: geometric mean, with the caveat that geomean compresses outliers.
- **Anti-patterns (do not do)**: single-query headline, "up to N× faster" without distribution,
  microbenchmark labeled as end-to-end, aggregate-only with no per-query breakdown, mean-with-no-CI,
  missing Spark config disclosure.

### 4.5 Honesty rules

- Cite Frameless's "implicit-derived encoders perform identically to reflection-based" claim and
  state exactly what this work tests about it.
- Document at least one workload or scale factor where ProtoCatalyst doesn't win, if one exists.
- The migration-path discussion must acknowledge real costs: Scala 3 stdlib migration, Spark's
  existing 2.13 user base, and the SemanticDB / Scalafix toolchain lag (§1.4).

### 4.6 Reproducibility contract

A run is "credible" only if: (1) the disclosure paragraph exists; (2) it was produced by
`./scripts/bench.sh <SF>` from a clean checkout at a public git SHA; (3) raw JMH JSON +
end-to-end CSV are attached; (4) for cloud runs, the EC2 setup + AMI ID + instance type are
documented so the numbers reproduce on a fresh instance.

### 4.7 Scale factors

| SF | `lineitem` rows | Approx size | Role |
|---:|---:|---:|---|
| 0.01 | ~60K | ~10 MB | Smoke fixture, committed. |
| 1 | ~6M | ~1 GB | JMH encoder microbenchmark. |
| 10 | ~60M | ~10 GB | Local-Mac headline end-to-end. |
| 100 | ~600M | ~100 GB | EC2 headline. Publication-quality. |

We don't publish SF≥1000 unless we get a cluster.

### 4.8 Does the harness affect the numbers?

A reviewer's first question. Short answer: the sbt/JMH harness is *excluded* from the measurement,
and the cross-version setup is a fair same-contract comparison, with one asymmetry stated openly
(type analysis moves to `scalac`, so its cost is measured there). The argument and the measured
`scalac` cost are in [REPORT §9c](REPORT.md). The procedural rules that keep it true:

- **sbt is never in the measured JVM.** `Jmh / fork := true`: JMH forks a fresh JVM per `-f`, and
  sbt only launches it. The real-query benchmark runs bare `java` processes (§3.7).
- **Warm up before measuring.** Class loading, JIT and one-time init (including Spark's cold start)
  land in warmup, not in the per-op figure; the per-JVM cost is measured separately (§3.6, §3.7).
- **Same JVM, hardware and JMH config on both sides.** The two suites differ only in the thing under
  test. Run both in one session on one machine.
- **Never overlap runs.** Do not run a benchmark while another sbt process or benchmark touches the
  same machine or module; the pod scripts are strictly sequential for this reason.

---

## §5. Interpreting results

- **Score**: lower ns/op is better; higher ops/s is better.
- **Error (±)**: CI half-width — smaller is more reliable. Overlapping CIs ⇒ "no significant
  difference."
- **Run on the same machine, same JVM settings, warm up sufficiently, use multiple forks** when
  comparing the two sides.
- **Multi-threaded figures are hardware-dependent.** Compare them only within one CPU model (§3.9).

Sample output:

```
Benchmark                                     Mode  Cnt   Score   Error  Units
InlineSerializerBenchmarks.serializeSimple    avgt   30   28.3 ±  0.5  ns/op
InlineSerializerBenchmarks.serializePerson    avgt   30  101.2 ±  2.1  ns/op
```

**Where the results live.** Derivation results: [REPORT §9](REPORT.md)–§9d and
[`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) §3. Real-query results: REPORT §10b. Per-row
results: the archived [`REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md), which superseded
the hand-entered per-row tables earlier drafts carried. Treat those reports, not memory, as the
source of truth.

**Why the compile-time path is faster.** The type analysis Spark does at runtime (walking `TypeTag`
reflection, re-derived per call and uncached, REPORT §9b) happens once at `scalac` (via `Mirror` /
`inline` or a `scala.quoted` macro), so what runs is lock-free object construction. On the per-row
side, specialized inline code replaces runtime type dispatch and Catalyst `Expression`-tree
interpretation. The mechanism is in [REPORT §6](REPORT.md); the cost of moving the analysis to compile time is in REPORT §9c.

---

## §6. Adding new benchmarks

1. Create the class in `benchmarks/src/main/scala/protocatalyst/bench/`.
2. Add test data to `BenchmarkData.scala` if needed.
3. Use JMH annotations matching the publication config:

```scala
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(3) @Warmup(iterations = 5, time = 1) @Measurement(iterations = 10, time = 1)
class MyBenchmarks:
  @Benchmark def myOperation(): Unit = ...
```

Benchmarks are not run in CI by default (too slow). Quick smoke test:

```bash
sbt "benchmarks/Jmh/run -i 1 -wi 1 -f 1 InlineSerializerBenchmarks.serializeSimple"
```

---

## See also

- [`REPORT.md`](REPORT.md) — the writeup (blocker → replacement → results → migration), incl. §9c
  validity.
- [`DESIGN.md`](DESIGN.md) — bridge design, decisions, type map, beyond-Spark superset, milestones
  (M7: the two drop-in forms), §2.1.1 wall patch.
- [`UPSTREAMING.md`](UPSTREAMING.md) — upstream state and the step-by-step checklist.
- [`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) — `Mirror` vs `scala.quoted`, with the
  drop-in benchmark tables (§3).
- [`archive/REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md) — the archived per-row
  "ceiling" study (UnsafeRow/Arrow serializers).

This doc absorbed the former `INFRASTRUCTURE.md` and `BENCHMARKS.md` (which had earlier absorbed
`BENCHMARK_METHODOLOGY.md` and `CLOUD_BENCH.md`).

## Sources

- Georges et al., *Statistically Rigorous Java Performance Evaluation*, OOPSLA 2007 —
  https://dri.es/files/oopsla07-georges.pdf
- Behm et al., *Photon: A Fast Query Engine for Lakehouse Systems*, SIGMOD 2022 —
  https://people.eecs.berkeley.edu/~matei/papers/2022/sigmod_photon.pdf
- ClickBench — https://github.com/ClickHouse/ClickBench
- DuckDB benchmarking guidelines — https://duckdb.org/docs/current/guides/performance/benchmarks
- TPC-H Standard Specification v3.0.1 —
  https://www.tpc.org/TPC_Documents_Current_Versions/pdf/TPC-H_v3.0.1.pdf
- Sinchenko, *Benchmarking Spark with JMH* —
  https://semyonsinchenko.github.io/ssinchenko/post/spark-and-jmh/
- Eyerman et al., *R.I.P. Geomean Speedup*, UGent CAL 2024 —
  https://users.elis.ugent.be/~leeckhou/papers/CAL-2024-geomean.pdf
