# ProtoCatalyst

**Helping Apache Spark move to Scala 3 by building Spark's encoders at compile time instead of with
runtime reflection.**

New to the terms below? The [glossary](docs/scala3-encoder/GLOSSARY.md) explains each one in plain
language.

## The problem

Apache Spark is built only for Scala 2.13. The largest single obstacle to a Scala 3 build is in its
typed API, `Dataset[T]`.

To store your objects, say a `Dataset[Person]`, Spark needs an **encoder**: the piece that converts
a `Person` to Spark's internal row format and back. Spark builds encoders automatically, in a
function called `ScalaReflection.encoderFor`. That function inspects `Person` **while the program
runs**, using Scala 2's runtime-reflection library and a compiler-supplied `TypeTag[Person]`.

Scala 3 has neither. It has no `TypeTag`, and on Scala 3.8 and later the Scala 2 reflection library
crashes as soon as it starts ([scala/scala3#25896](https://github.com/scala/scala3/issues/25896), an
open compiler bug that names Spark). So a Scala 3 Spark needs another way to build encoders.

## What this project does

It builds the same encoders **at compile time**. The compiler already knows every field of
`Person`, so a Scala 3 macro can work out the encoder while your code compiles. Nothing is
inspected at run time.

The trick is where it plugs in. Spark's `encoderFor` produces a plain description of the encoder,
an `AgnosticEncoder`, and everything after that step uses only the description. This project
produces the **same `AgnosticEncoder`**, so the rest of Spark runs unchanged.

```scala
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder
import org.apache.spark.sql.catalyst.encoders.ExpressionEncoder

case class Address(street: String, city: String, zip: String)
case class Person(name: String, age: Int, address: Address)

// Worked out by the compiler. Equal to what ScalaReflection.encoderFor[Person] builds at run
// time, with no runtime reflection and no TypeTag.
val enc: ExpressionEncoder[Person] = ExpressionEncoder(deriveAgnosticEncoder[Person])
```

`ExpressionEncoder` is Spark's working encoder. Spark's serializer, deserializer and Spark Connect
take it from here exactly as they would with a reflective one.

### Two implementations

`deriveAgnosticEncoder` exists in two forms. Each is one self-contained file, and the two give equal
results wherever both work. Which one to propose to Spark is still open.

| | `scala.quoted` form | `Mirror` form |
|---|---|---|
| File | [`QuotedAgnosticDerivation.scala`](encoder-spark/src/main/scala/protocatalyst/encoder/spark/QuotedAgnosticDerivation.scala) (~390 code lines) | [`AgnosticDerivation.scala`](encoder-spark/src/main/scala/protocatalyst/encoder/spark/AgnosticDerivation.scala) (~310 code lines) |
| How it works | A macro that walks the type the same way `encoderFor` does, case for case. A reviewer can read the two side by side. | Scala 3's typeclass machinery: a `given` encoder for each basic type, and the compiler's `Mirror` description of each case class. |
| How you call it | `deriveAgnosticEncoder[T]` | `import AgnosticDerivation.given`, then `deriveAgnosticEncoder[T]` |
| Extra coverage | Also handles `scala.Enumeration`, value classes, user-defined types (UDTs) that are not case classes, and reports Spark's own errors at compile time | None. Those shapes are invisible to a `Mirror`. |

[DERIVATION_COMPARISON.md](docs/scala3-encoder/DERIVATION_COMPARISON.md) compares them in detail
and recommends the `scala.quoted` form.

### How we know it is right

Stock Spark is the reference. The tests compare this project's output with what Spark's own
reflective `encoderFor` produces, run on Scala 2.13:

- **Same description.** For every test type, the derived `AgnosticEncoder` equals the one Spark
  builds, node by node: primitives, decimals, dates and times, `Option`, collections, `Map`, nested
  case classes, tuples, Scala 3 enums.
- **Same bytes.** Spark writes byte-for-byte the same internal rows with either encoder.
- **Real execution.** On stock Spark 4.3.0, values go through Spark's unmodified serializer and back
  (`ExecutionWallSpec`), and a real typed `Dataset` query runs on a stock `SparkSession` with each
  form's encoders (`SparkSessionWallSpec`). On the Spark development branch (master), both forms
  also pass typed `groupByKey`, `joinWith` and parquet workloads (`tools/master-probe`).

---

## What Spark would change

There is nothing of ProtoCatalyst to adopt. Spark would take **one file**, either form, and change
only its `package` line. Each file depends on Spark's encoder model and the Scala/JDK standard
library, nothing else. A build check (`dropInGuard`) compiles each file under Spark's own package
name on every build, so that claim stays true.

Adopting it means three changes:

1. **Call `deriveAgnosticEncoder[T]` instead of `encoderFor[T]`** in Spark's Scala 3 build. The
   output is the same, so nothing downstream changes. The Scala 2.13 build keeps `encoderFor`.
2. ~~**Make the `ScalaReflection` object load on Scala 3.**~~ **Already done upstream.** Two small
   fixes landed on Spark's master branch on 2026-08-23, independently of this project:
   [SPARK-57548](https://github.com/apache/spark/pull/57303) (the `ScalaReflection` object) and
   [SPARK-58169](https://github.com/apache/spark/pull/57302) (`SparkSession.builder()`). Both ship
   in **Spark 4.3.0**, which this repo builds on. One rarely used fallback is still reflective; see
   [UPSTREAMING.md](docs/scala3-encoder/UPSTREAMING.md) §4.
3. **Remove `TypeTag` from about 16 public signatures** (`Encoders`, `SparkSession.implicits`,
   `ExpressionEncoder.apply`, and the `Dataset`, `functions` and `Aggregator` methods that pass one
   along). With the `scala.quoted` form nothing replaces it; with the `Mirror` form it becomes
   `Mirror.Of[T]`.

Change 3 is not a cost of this approach. `TypeTag` does not exist in Scala 3, so any Scala 3 Spark
must remove it. This project supplies what those signatures then need. User code (`createDataset`,
`ds.map`, `as[T]`) does not change.

The exact steps (which file goes in which module, which lines change) are in
[UPSTREAMING.md](docs/scala3-encoder/UPSTREAMING.md) §3. The full argument is
[REPORT.md](docs/scala3-encoder/REPORT.md) §11.

---

## Results

Measured on 2026-11-30 against Spark 4.3.0 with Scala 3.9.0, on a quiet rented cloud machine (RunPod
`cpu5c`, 16 vCPUs, AMD EPYC 4564P). Method and caveats: [REPORT.md](docs/scala3-encoder/REPORT.md)
§9–§10b.

- **Building an encoder is ~3,900× faster** with the `scala.quoted` form and **~2,400× faster** with
  the `Mirror` form than with Spark's `encoderFor`, single-threaded. (The repo's own older path, the
  bridge, is ~240× faster.) On a second CPU, an EPYC 9575F, the same ratios were 4,800–6,200×,
  3,600–3,950× and 270–310×.
- **Each fresh JVM starts ~0.36 s sooner.** The first encoder costs ~0.92 s with reflection and
  ~0.56 s at compile time. Short-lived jobs pay this on every run.
- **No global lock.** Spark's reflective derivation takes one JVM-wide lock, so threads deriving
  encoders at once wait for each other. Compile-time derivation has none.
- Separately, this repo has faster per-row serializers that produce identical bytes:
  `UnsafeRowSerializer` is ~1.16× faster (geometric mean of 12 microbenchmarks), and the Arrow
  serializer ~8% faster with ~43% less allocation per row (REPORT §10). They are not part of the
  proposal.

---

## Also in this repo

These grew alongside the encoder work and share the IR, but are **not** the headline:

- **A compile-time query compiler** — SQL / a `quote { }` DSL → an engine-independent IR
  (`ProtoLogicalPlan`) → a 41-rule optimizer → serialized artifacts that Spark (or other backends) can
  execute. Type-safe and fully checked at compile time; feature-complete and mostly frozen.
  ```scala
  val q = quote { Table[User]("users").filter(_.age > 18).select(u => (u.name, u.salary)) }
  val bytes: Array[Byte] = q.toBytes        // → Spark via SparkQueryRunner.execute(bytes, spark)
  ```
  See [DSL_REFERENCE](docs/compiler/DSL_REFERENCE.md), [DESIGN](docs/compiler/DESIGN.md),
  [OPTIMIZER_PLAN](docs/compiler/OPTIMIZER_PLAN.md).

- **A Truffle execution backend (research prototype)** — the IR compiled to a GraalVM Truffle AST and
  run over Arrow. A *case study*, **not** a Spark throughput competitor: its contribution is **cold
  start** — a runtime-planned SQL query executing in a native image with zero runtime bytecode
  generation, ~47× faster to first result than Spark at small scale. Honest characterization (incl.
  where it loses) in **[TRUFFLE_BACKEND.md](docs/compiler/TRUFFLE_BACKEND.md)**.

---

## Repo map

The encoder/reflection thesis lives in `encoder`, `encoder-spark`, `spark-reflection-patch`,
`benchmark-spark` (+ `core` for the shared IR). The rest is the query compiler and exploration.

| Module | Scala | Description |
|--------|-------|-------------|
| `encoder` | 3 | Compile-time encoder derivation (`ProtoEncoder`, `InlineRowSerializer`) |
| `encoder-spark` | 3 | `deriveAgnosticEncoder` / `ProtoEncoder → AgnosticEncoder` bridge (Spark 2.13 jars via `for3Use2_13`) |
| `spark-reflection-patch` | 2.13 | Spark 4.3.0's `ScalaReflection` with one change, a `findConstructor` fallback on Java reflection (the 2-line down-payment it once carried is upstream as SPARK-57548; REPORT §3) |
| `benchmark-spark` | 2.13 | Spark comparison benchmarks + the parity-golden generator |
| `core` | 3 | Shared IR (types, schema, `ProtoExpr`/plans), 41-rule optimizer, JSON + Protobuf codec |
| `proto` | Java | Protobuf schema definitions (consumed by both Scala versions) |
| `arrow` | 3 | Arrow columnar format integration |
| `query` | 3 | Type-safe DSL (`quote { }`), compiled query artifacts |
| `sql-parser` | 3 | Compile-time SQL parsing + AST → IR transform |
| `executor` | 3 | Standalone Arrow executor + DataFusion backend |
| `spark-catalyst` | 2.13 | Spark execution bridge (`SparkQueryRunner`) + parity tests |
| `truffle-exec` / `truffle-backend` | Java / 3 | The Truffle execution-backend exploration (GraalVM) |
| `ml-core` / `ml-query` | 3 | Tensor IR, ML-in-SQL (`Predict`/`Fit`) |
| `benchmarks` | 3 | JMH benchmarks (Scala 3 side) |

> Two Scala versions on purpose: the baseline `encoderFor[T: TypeTag]` exists only on 2.13, the
> replacement only on 3; both live in one build via `CrossVersion.for3Use2_13` and the no-`TypeTag`
> `ExpressionEncoder.apply(enc: AgnosticEncoder)` seam. See
> [RUNNING.md](docs/scala3-encoder/RUNNING.md) §1.

---

## Building

```bash
sbt compile                                   # all modules, both Scala versions
sbt 'encoderSpark/testOnly *AgnosticDerivationSpec *QuotedAgnosticDerivationSpec'  # both drop-ins vs Spark's reflective goldens
sbt 'encoderSpark/testOnly *ExecutionWallSpec'        # end-to-end round-trip through Spark's codegen
sbt test                                      # everything (~2,800 tests)
```

Requirements: **Scala 3.9.0** (the 3.9 LTS) / 2.13.18 (Spark modules), **JDK 21+**, **sbt 1.12+**. Spark 4.3.0.

## Documentation

Full index: **[docs/README.md](docs/README.md)**.

**Encoder / reflection replacement (the thesis):**
- **[REPORT.md](docs/scala3-encoder/REPORT.md)** — the write-up: the blocker (§1–§3, incl. the #25896
  crash), the replacement (§5–§7), faithfulness + cost results (§8–§10), and migration (§11). *Start here.*
- [GLOSSARY.md](docs/scala3-encoder/GLOSSARY.md) — every term the encoder docs use, in plain language
- [UPSTREAMING.md](docs/scala3-encoder/UPSTREAMING.md) — upstream state, position, the step-by-step checklist
- [DESIGN.md](docs/scala3-encoder/DESIGN.md) — bridge design, type map, beyond-Spark superset, the wall patch (§2.1.1, now upstream)
- [DERIVATION_COMPARISON.md](docs/scala3-encoder/DERIVATION_COMPARISON.md) — the two implementations (`scala.quoted` vs `Mirror`): audit, benchmarks, recommendation
- [RUNNING.md](docs/scala3-encoder/RUNNING.md) — cross-version build topology, how to run everything, methodology
- [ENCODER_DEEP_DIVE.md](docs/scala3-encoder/archive/ENCODER_DEEP_DIVE.md) — a beginner-friendly encoder guide (archived)

**Query compiler & Truffle backend (secondary):** see [docs/compiler/](docs/compiler/) —
notably [DESIGN.md](docs/compiler/DESIGN.md) and [TRUFFLE_BACKEND.md](docs/compiler/TRUFFLE_BACKEND.md).

## License

Apache 2.0
