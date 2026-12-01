# ProtoCatalyst documentation

The docs are split into two tracks.

- **[`scala3-encoder/`](scala3-encoder/)** — the headline initiative: replacing Spark's
  runtime reflection-based encoder derivation with Scala 3 compile-time derivation, to unblock
  Spark's Scala 3 migration. This is the publication/upstreaming work.
- **[`compiler/`](compiler/)** — the broader query-compiler project: the compile-time Catalyst /
  optimizer, the query DSL, the SQL parser, and Spark-internals references.

Architecture decision records ([`decisions/`](decisions/)) are cross-cutting and apply to both.

---

## Scala 3 / compile-time encoder (the reflection-replacement thesis)

Six documents and a glossary. Start with the report; if a term is unfamiliar, the
[glossary](scala3-encoder/GLOSSARY.md) explains it in plain language. Benchmark figures live only in
REPORT §9–§10b and DERIVATION_COMPARISON §3, and the other documents link there.

| Doc | What it is |
|---|---|
| **[scala3-encoder/REPORT.md](scala3-encoder/REPORT.md)** | The writeup: blocker → replacement → results → migration argument. **The artifact.** |
| **[scala3-encoder/UPSTREAMING.md](scala3-encoder/UPSTREAMING.md)** | How this goes upstream: current upstream state (SPARK-57548 / SPARK-58169), the position (Spark master, no backports, Scala 3.9 LTS), the step-by-step checklist, and the small issues still worth filing. |
| [scala3-encoder/DESIGN.md](scala3-encoder/DESIGN.md) | The design reference: decisions, the seam, the bridge, output rules, the oracle harness, the type map against Spark's `AgnosticEncoder`, behaviors beyond Spark's model, milestones. Includes the execution-wall patch (§2.1.1), now upstream. |
| [scala3-encoder/DERIVATION_COMPARISON.md](scala3-encoder/DERIVATION_COMPARISON.md) | The two compile-time designs (`Mirror`/`inline` vs `scala.quoted`): audit against Spark, run-time and compile-time benchmarks, recommendation. |
| [scala3-encoder/RUNNING.md](scala3-encoder/RUNNING.md) | Cross-version (Scala 3 ↔ 2.13) build topology, **how to build, test and run every benchmark** (including the pod run), and the methodology rules. |
| [scala3-encoder/GLOSSARY.md](scala3-encoder/GLOSSARY.md) | Plain-language definitions of every term the encoder documents use, readable top to bottom as a primer. |
| [scala3-encoder/AOT_ROADMAP.md](scala3-encoder/AOT_ROADMAP.md) | GraalVM `native-image` follow-up: what else blocks AOT beyond the encoder. |

Archived, kept for reference: [scala3-encoder/archive/REPORT_encoder_perf.md](scala3-encoder/archive/REPORT_encoder_perf.md)
(the original per-row "ceiling" study, with its UnsafeRow/Arrow serializer data) and
[scala3-encoder/archive/ENCODER_DEEP_DIVE.md](scala3-encoder/archive/ENCODER_DEEP_DIVE.md) (an early
beginner's guide to encoders; its figures predate the current suite).

## General query-compiler

| Doc | What it is |
|---|---|
| [compiler/DESIGN.md](compiler/DESIGN.md) | Overall architecture and design decisions. |
| [compiler/OPTIMIZER_PLAN.md](compiler/OPTIMIZER_PLAN.md) | The compile-time Catalyst optimizer (rules + implementation). |
| [compiler/COMPILE_TIME_DSL.md](compiler/COMPILE_TIME_DSL.md) | How compile-time query optimization works. |
| [compiler/DSL_REFERENCE.md](compiler/DSL_REFERENCE.md) | The query DSL / IR / optimizer API, with Spark Catalyst comparison. |
| [compiler/SQL_PARSER.md](compiler/SQL_PARSER.md) | The compile-time SQL parser. |
| [compiler/CROSS_BACKEND.md](compiler/CROSS_BACKEND.md) | One plan, two engines: the cross-backend TPC-H harness (Local Arrow vs DataFusion) — evidence for the engine-independent-compiler thesis. |
| [compiler/TRUFFLE_BACKEND.md](compiler/TRUFFLE_BACKEND.md) | **The case-study write-up** (start here): the Truffle execution backend — architecture, how it works, where we are, future direction. A runtime-planned engine in a native image (cold-start ~47× vs Spark); honestly *not* a throughput competitor. |
| [compiler/TRUFFLE_EXPLORATION.md](compiler/TRUFFLE_EXPLORATION.md) | Truffle backend — phased design history, decisions, and per-phase status notes (the detail behind the write-up). |
| [compiler/BENCHMARK_RESULTS.md](compiler/BENCHMARK_RESULTS.md) | Cross-engine TPC-H benchmark: cold-start + steady-state, Truffle vs interpreter vs Spark, with methodology and the optimization arc. |
| [compiler/SPARK_CATALYST_REFERENCE.md](compiler/SPARK_CATALYST_REFERENCE.md) | Spark Catalyst internals reference. |
| [compiler/SPARK_TEST_PATTERNS_ANALYSIS.md](compiler/SPARK_TEST_PATTERNS_ANALYSIS.md) | Spark Catalyst test patterns vs ours. |

## Decisions (ADRs)

| ADR | Decision |
|---|---|
| [decisions/ADR-001-no-runtime-codegen.md](decisions/ADR-001-no-runtime-codegen.md) | Compile-time derivation over runtime codegen. |
| [decisions/ADR-002-independent-ir.md](decisions/ADR-002-independent-ir.md) | An independent IR rather than building on Substrait. |
| [decisions/ADR-003-protocatalyst-vs-substrait-ir.md](decisions/ADR-003-protocatalyst-vs-substrait-ir.md) | ProtoCatalyst IR vs Substrait, in depth. |
