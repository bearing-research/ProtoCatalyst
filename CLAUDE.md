# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Read this first; deeper detail lives in `docs/` (index: `docs/README.md`).

## What this project is

ProtoCatalyst is a compile-time Spark SQL / Catalyst optimizer that grew into an engine-independent
query compiler (LLVM-for-queries analogy). The **headline initiative** is the *reflection
replacement*: replace Spark's runtime reflection-based encoder derivation
(`ScalaReflection.encoderFor[T: TypeTag]`) with Scala 3 compile-time derivation, to unblock Spark's
migration to Scala 3 (upstream blocker: scala/scala3#25896 — `scala.reflect.runtime` crashes on
init under Scala 3.8+, which includes the 3.9 LTS).

- **Primary goal:** push Spark toward Scala 3. Stock Spark is the correctness oracle + benchmark
  baseline only — we do not ship a plugin.
- **Strategy:** tech-report-first to gain traction, then upstream, **targeting Spark master (5.0.0),
  no backports**. The 2-line `ScalaReflection` down-payment landed upstream independently on 2026-08-23
  (SPARK-57548), as did the `SparkSession.builder()` fix (SPARK-58169); both ship in **Spark 4.3.0**
  (2026-10-27), the first release with them. So the ask is now the derivation itself:
  one drop-in file, in either of two implementations (below). See `docs/scala3-encoder/UPSTREAMING.md`.
- **Scala target: the 3.9 LTS** (decided 2026-11-29). That is the Scala 3 a Scala-3 Spark should
  ship on, and the build runs on it (3.9.0). It has the new 3.8+ standard library, so
  scala/scala3#25896 applies there. The open SPARK-58200 profile pins 3.3.8, the previous LTS, which
  still uses the 2.13 standard library. REPORT §11 and UPSTREAMING §2 carry this.

Key docs (docs are split into `docs/scala3-encoder/`, `docs/compiler/`, `docs/decisions/`):
- `docs/scala3-encoder/REPORT.md` — the writeup (blocker → replacement → results → migration). The artifact.
- `docs/scala3-encoder/UPSTREAMING.md` — upstream state, the position (master, no backports, 3.9 LTS), the step-by-step checklist (§3), the issues still worth filing (§4).
- `docs/scala3-encoder/DESIGN.md` — design reference: decisions, bridge, oracle harness, type map vs `AgnosticEncoder` (§7), beyond-Spark superset (§8), milestones; §2.1.1 = the wall patch.
- `docs/scala3-encoder/DERIVATION_COMPARISON.md` — the two drop-in implementations (`scala.quoted` vs `Mirror`): audit, benchmarks, recommendation.
- `docs/scala3-encoder/GLOSSARY.md` — plain-language definitions of every term; the docs' entry points (README, REPORT opening and Part 1) are written for a reader who knows Scala but not Spark internals, so keep them that way.
- `docs/scala3-encoder/RUNNING.md` — cross-version build mechanics + **how to run every test and benchmark** (incl. the pod run) + methodology rules.
- Benchmark figures live only in REPORT §9–§10b and DERIVATION_COMPARISON §3; other docs link there.

## Build & toolchain

- sbt **1.12.1**. `ThisBuild/scalaVersion := 3.9.0` (the 3.9 LTS line; bump to each 3.9.x patch,
  not to 3.10+); the 2.13 modules use `scala213` = **2.13.18**
  (Spark's own). Versions are `val`s at the top of `build.sbt`: `sparkVersion`, `scala213`,
  `arrowVersion`, `semanticdb213`.
- **JDK 21 is required** and is wired via `.sbtopts` (`-java-home /opt/homebrew/opt/openjdk@21`).
  The shell's default `java` is JDK 1.8 and will NOT run scalac/Spark 4.x. If you run scalac or a
  Scala 3 JVM directly (outside sbt), first `export JAVA_HOME=/opt/homebrew/opt/openjdk@21`.
- Spark target: **4.3.0**, the latest release (Spark master is covered by `tools/master-probe` and
  `tools/master-goldens`; bump `sparkVersion` when a newer release ships). Test framework: **munit**. Scala 3 modules compile with `-Werror`
  (2.13 modules deliberately do not — Spark deprecations).
- The Truffle modules override `javaHome` to `/Library/Java/JavaVirtualMachines/graalvm-21.jdk`.

### Cross-version layout (why two Scala versions)

The baseline (`encoderFor[T: TypeTag]`) only exists on 2.13; the replacement only on 3. Both live in
one build:

- **Scala 3 (3.9.0):** `core`, `encoder`, `arrow`, `query`, `sql-parser`, `executor`, `ml-*`,
  `benchmarks`, `encoderSpark` (which consumes Spark's 2.13 jars via `CrossVersion.for3Use2_13`).
- **Scala 2.13.18:** `benchmarkSpark` (Spark baseline + parity-golden generator), `sparkCatalyst`,
  `sparkReflectionPatch` (the `findConstructor`-patched `ScalaReflection`).
- **Java:** `proto` (protobuf schema, consumed by both Scala versions), `truffle-exec`.

The seam that makes this work: `ExpressionEncoder.apply[T](enc: AgnosticEncoder[T])` — the
no-`TypeTag` overload, callable from Scala 3.

### Derivation paths — know which one you're touching

The upstream contribution is **compile-time derivation of Spark's `AgnosticEncoder`**, and it has two
interchangeable implementations. Neither is "the" file: write docs and comments about the derivation
in form-neutral terms, and name a form only when the point is specific to it.

1. **Drop-in, two forms** (`encoder-spark`). Each is one self-contained file that emits Spark's
   `AgnosticEncoder` **directly**, depends only on Spark's encoder model + the Scala/JDK stdlib, and
   is what a Spark maintainer takes with the package line rewritten (for Spark master, with
   `tools/spark-master/derivation.patch`, which adds the types 4.3.0 lacks):
   - **`QuotedAgnosticDerivation.deriveAgnosticEncoder[T]`** (~485 lines): a `scala.quoted` walk over
     `TypeRepr` transliterating `encoderFor` case for case. Also covers non-case-class UDTs,
     `scala.Enumeration`, value classes, and Spark's own compile-time rejections.
   - **`AgnosticDerivation.deriveAgnosticEncoder[T]`** (~435 lines): `Mirror`/`inline` implicit
     resolution; needs `import AgnosticDerivation.given`.

   They are `==` wherever both derive. `docs/scala3-encoder/DERIVATION_COMPARISON.md` (REPORT §11c)
   compares them and recommends the quoted form; **which one is proposed upstream is the user's call.**
2. **`ProtoEncoder.derived[T]` → `AgnosticEncoderBridge.toAgnostic`** — the repo's two-layer path
   (engine-independent IR, then a runtime lowering). Exists because `ProtoEncoder` also targets
   non-Spark backends. **Does not go upstream.**

All three are asserted against the same goldens generated by Spark's own reflective `encoderFor`.

## Modules & status

Two bodies of work. The **Scala-3 reflection-replacement thesis** is the active focus; the broader
**query compiler** is feature-complete and mostly **frozen since ~Feb 2026** — verify against the
code before assuming a frozen module is current. Full detail: `ROADMAP.md`.

- **Active (encoder / Scala 3):** `encoder` (`ProtoEncoder` derivation, `InlineRowSerializer`),
  `encoder-spark` (both drop-in derivations + the bridge + `UnsafeRowSerializer` + Arrow path),
  `spark-reflection-patch` (the wall patch), `benchmarks` + `benchmark-spark`. `core` (shared IR)
  still moves with this work.
- **Frozen / feature-complete:**
  - `core` (3) — IR (ProtoExpr 100 / ProtoLogicalPlan 27 / ProtoPhysicalPlan 30), 41-rule SQL optimizer, JSON+protobuf codec.
  - `sql-parser`, `query` (`quote {}` DSL), `arrow` (+ Parquet) — Scala 3, complete.
  - `spark-catalyst` (2.13) — Spark execution bridge (`SparkQueryRunner`) + parity tests.
  - `executor` (3) — standalone Arrow engine + DataFusion backend (SQL transpiler + ADBC Flight SQL).
  - `ml-core` / `ml-query` (3) — tensor IR, autograd, ONNX, 8 ML rules, ML-in-SQL `Predict`/`Fit`.
- **Exploratory, outside the root aggregate:** `truffle-exec` (Java) + `truffle-backend` (3) — the
  GraalVM Truffle execution backend. `sbt compile` / `sbt test` do **not** touch them; build them by
  name, and only on GraalVM. Framing: cold-start/AOT case study (~47× to first result vs Spark at
  small scale), *never* a Spark throughput competitor. Write-up: `docs/compiler/TRUFFLE_BACKEND.md`.
- **Removed:** the dead `spark/` module (superseded by `encoder-spark` + `spark-catalyst`); the
  `substrait` prototype (never reached plan conversion — SQL transpiler is the chosen interchange
  path; see ADR-002/ADR-003).
- **Not started:** Velox backend.

Non-module directories: `scripts/` (benchmark + TPC-H + EC2 driver scripts), `results/` (timestamped
benchmark artifacts), `data/` (generated TPC-H `.tbl`/Parquet, gitignored), `native/` (native-image
build for the TPC-H demo).

## Common commands

```bash
sbt compile                                             # all aggregated modules, both Scala versions
sbt test                                                # full suite (~2,800 tests)
sbt encoderSpark/test                                   # derivation parity + execution-wall e2e (Scala 3)

sbt 'encoderSpark/testOnly *AgnosticDerivationSpec'     # the Mirror drop-in vs Spark's reflective goldens
sbt 'encoderSpark/testOnly *AgnosticEncoderBridgeSpec'  # the two-layer bridge vs the same goldens
sbt 'encoderSpark/testOnly *ExecutionWallSpec'          # end-to-end round-trips (stock 4.3.0)
sbt 'encoderSpark/testOnly *RowBytesParitySpec'         # UnsafeRow bytes == Spark's, per corpus type
sbt 'encoderSpark/testOnly *QuotedAgnosticDerivationSpec *MirrorDerivationAuditSpec'  # §11c audit
sbt 'encoderSpark/testOnly *FindConstructorFallbackSpec' # the de-reflected companion-apply fallback
sbt 'encoderSpark/testOnly *SparkSessionWallSpec'       # stock SparkSession.builder() works on Scala 3
sbt 'encoderSpark/testOnly *DerivedEncoderSuite'        # Spark's own encoder test cases (ScalaTest; the suite meant for Spark)
tools/spark-master/into-spark.sh ../spark               # put the derivations + suite into a Spark master checkout (see its README)

sbt 'encoderSpark/testOnly *ExecutionWallSpec -- *nested*'   # single munit test (name filter after --)

sbt scalafmtAll                                         # format (scalafmt 3.10.5, maxColumn 100)
sbt scalafixAll                                         # OrganizeImports (needs -Wunused:imports + SemanticDB)

# Derivation benchmarks (headline). deriveMixed = 8 distinct types/op (defeats "it's cached")
sbt 'benchmarkSpark/Jmh/run -f 1 -wi 3 -i 5 -t 8 SparkEncoderDerivationBenchmarks'  # reflective
sbt 'benchmarks/Jmh/run     -f 1 -wi 3 -i 5 -t 8 EncoderDerivationBenchmarks'        # compile-time

sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.ColdStartProbe'      # cold-start cost
./scripts/bench.sh 0.01 --quick                         # full TPC-H + encoder artifact run (smoke)

# Real-query benchmark: whole short-lived drivers, reflective (2.13) vs compile-time (3), same
# queries and data. Runs bare JVMs; sbt only resolves classpaths. REPORT §10b.
./scripts/query-bench.sh 0.01 3 5                       # smoke (not citable)
./scripts/query-bench.sh 1 5 10                         # citable: SF=1, 5 reps, 10 steady iters
```

Regenerate parity goldens after adding a corpus type (edit both the 2.13 fixtures and
`ParityCorpus.scala`/`ParitySamples.scala`; the generator writes structural `*.agnostic` goldens and
`rows/*.row` UnsafeRow-byte goldens). There are two sets from the same generator: the Spark release
(`agnostic-parity/`, via sbt) and Spark master (`agnostic-parity-master/`, via scala-cli on 2.13.18).
`MasterGoldenDriftSpec` fails on any undocumented difference between them:
```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.AgnosticParityFixtures'
scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master
sbt 'encoderSpark/testOnly *AgnosticDerivationSpec *AgnosticEncoderBridgeSpec *QuotedAgnosticDerivationSpec *RowBytesParitySpec'
```

## Build invariants that break non-obviously

- **`AgnosticDerivation.scala` and `QuotedAgnosticDerivation.scala` must stay dependency-free.** The
  `dropInGuard` module (`encoder-spark/drop-in-guard`) recompiles a copy of each with *only* the
  package line rewritten to `org.apache.spark.sql.catalyst.encoders` (a split package with the real
  spark-catalyst jar), on a classpath of Spark + stdlib only. Reference `protocatalyst.*` from either
  file and `sbt compile` fails — that is the guard proving the "rename the package and it's
  `encoderFor`'s replacement" claim, so fix the reference, don't weaken the guard.
- **`encoderSpark`'s test classpath prepends `sparkReflectionPatch`'s products** to shadow Spark's
  own `ScalaReflection`. On 4.3.0 only `FindConstructorFallbackSpec` depends on it (without it that
  spec hits scala/scala3#25896); `ExecutionWallSpec` and `SparkSessionWallSpec` pass on stock 4.3.0.
- `spark-reflection-patch` holds a **verbatim copy of Spark 4.3.0's `ScalaReflection`** with one
  change: `findConstructor`'s companion-`apply` fallback on Java reflection. The lazy `universe`,
  `NameTransformer.encode` and the `SparkSession` `lookupCompanion` fix are stock since 4.3.0, so
  they are no longer in the module. Rebase it on each Spark bump; keep the diff minimal and
  upstream-shaped — it *is* the PR.

## Hard constraints (do not violate)

- **Never run a benchmark while another sbt process is touching the same module.** Concurrent
  recompilation corrupts/aborts the run. Don't edit a module's sources while its benchmark runs.
- **Commit messages** must end with a co-author trailer naming the model that actually wrote the
  commit — not whatever the git history happens to show:
  `Co-Authored-By: Claude <model name> <noreply@anthropic.com>`
  e.g. `Co-Authored-By: Claude Opus 5 (1M context) <noreply@anthropic.com>`. Commits through
  2026-08 say `Claude Opus 4.8 (1M context)`; don't copy that forward if you are a different model.
- **Push only when explicitly told.** Branch first if on `main` and the user wants a PR.

## Status (2026-08)

Reflection-replacement engine, the single-file drop-in derivation (two forms), structural/byte parity, the execution-wall
patch, and the benchmark suite (derivation cost, cold-start, multi-tenant, and now real-query /
REPORT §10b) are done and reported in `docs/scala3-encoder/REPORT.md`.

**2026-08-23 changed the upstream picture.** Both walls this project documented were fixed on Spark
master the same day by an outside contributor (SPARK-57548 = the 2-line down-payment, verbatim;
SPARK-58169 = the session-builder de-reflection), alongside SPARK-58166/58168 and an open scala-3
build profile (SPARK-58200). So the down-payment PR is no longer an available ask; **compile-time
encoder derivation remains untouched upstream** and is the contribution. Decision: target master, do
not pursue backports. Spark 4.3.0 (2026-10-27) is the first release with both fixes (4.1.4 and 4.2.1
still have both walls); the build moved to it on 2026-11-28.

Master-snapshot validation is **done** (`tools/master-probe/`, `scala-cli run tools/master-probe`
from the repo root). On 2026-11-28 the stock nightly `5.0.0-20261127.012411-103` (which carries both
fixes, nothing applied) ran a Scala 3 driver end to end. Both drop-in forms matched goldens written by
*master's own* reflective `encoderFor` (`tools/master-goldens`, same commit), structurally and byte
for byte (134/134), and passed typed workloads: groupByKey, joinWith, parquet. Both files also
compile on master with only the package renamed. 4.3.0's reflective `encoderFor` and master's agree
on the whole corpus (4.1.2 differed only in `LocalTimeEncoder`, now `LocalTimeEncoder(6)`), so both
drop-ins name `DEFAULT_LOCAL_TIME_ENCODER` directly. Every cited benchmark (REPORT §9–§10b, §11c)
was re-run on 2026-11-30 on Spark 4.3.0 + Scala 3.9.0 in one RunPod cpu5c run
(`scripts/encoder-bench-pod.sh`, ~43 min; artifacts in
`docs/scala3-encoder/data/20261130-encoder-bench-runpod-cpu5c-scala390/`). That pod landed on an AMD
EPYC 4564P on a quiet host. The two earlier runs (2026-11-28 and 2026-11-29, Scala 3.8.1) landed on an
EPYC 9575F and are kept as the cross-host check (REPORT §9). The pod type does not pin the CPU, and
the 8-thread figures depend on it, in both directions: Spark's lock costs far more on the 9575F, and
the compile-time forms stop near 21.5 M ops/s on the 4564P (likely memory bandwidth). So 8-thread
ratios range from ~6,000× to ~74,000×. The single-threaded figures agree to within a factor of two
across hosts. The §10 per-row TPC-H suites were not re-run.
The probe compiles the real files plus the shared test corpus (`ParityCorpus.scala`,
`ParitySamples.scala`): keep those two free of munit and of non-drop-in `protocatalyst.*` code.

Open directions: rescoped dev@spark pitch leading with the derivation; file the one remaining
`DEFAULT_COMPANION` diagnostics issue; tech-report polish + related work; later —
cross-arch EC2 sweep (parked on AWS creds), second backend. There is one stale JIRA ticket (only the
user has updated it). `tools/spark-master/` holds what Spark master needs beyond the
drop-in files (2026-12-31): `derivation.patch` (UUID, FILE, rejecting `OffsetDateTime`/`ZonedDateTime`, looking up a class
with no encoder in `UDTRegistration` at run time as Spark does; decided 2027-01-01),
`find-constructor.patch` (SPARK-57596) and `into-spark.sh`, which runs `DerivedEncoderSuite` in Spark's
own sbt build. `MasterPatchSpec` fails when an edit to a drop-in breaks `derivation.patch`.
`sparkCatalyst` compiles again on 4.3.0 (the `cteRelations` arity and `Ceil`/`Floor` patterns were fixed with the bump).
