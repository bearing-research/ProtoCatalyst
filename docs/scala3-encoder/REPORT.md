# Replacing Spark's Reflective Encoder Derivation: A Compile-Time Path to Scala 3

**In one paragraph.** Apache Spark is built only for Scala 2.13. Its typed API, `Dataset[T]`, needs
an *encoder* for every type `T`: the piece that converts your objects to Spark's internal rows and
back. Spark builds encoders by inspecting `T` while the program runs, with Scala 2's runtime
reflection. Scala 3 has no equivalent, and on Scala 3.8+ that reflection library crashes on start.
This report shows that the encoders can instead be built **at compile time**, by a Scala 3 macro,
producing exactly the description Spark already uses internally (`AgnosticEncoder`), so the rest of
Spark runs unchanged. The replacement matches Spark's own output, is thousands of times faster to
build, and is one self-contained file Spark could adopt.

**Reading this report.** It assumes you know Scala, not Spark's internals. Each Spark term is
explained where it first appears, and the [glossary](GLOSSARY.md) collects them all. Part 1
explains the problem, Part 2 the replacement, Part 3 the results, and Part 4 what Spark would
change.

## Summary

The replacement exists in two interchangeable forms, each one self-contained file (§11b–§11c
compare them):
- a `scala.quoted` macro that walks the type the same way Spark's `encoderFor` does, case for case
  (`QuotedAgnosticDerivation.scala`);
- a `Mirror`/`inline` typeclass derivation (`AgnosticDerivation.scala`).

What the report shows, with section references:

- **It produces the same encoder (§8).** For every test type, the derived `AgnosticEncoder` equals
  the one Spark's reflective `encoderFor` builds: same tree, field names, nullability, decimal
  precision and flags. Class names are compared by normalized simple name.
- **It is much cheaper to build (§9).** Single-threaded, the `scala.quoted` form derives an encoder
  ~3,900× faster than Spark and the `Mirror` form ~2,400× faster (benchmark type `Lineitem`). The
  repo's own older path, the bridge, is ~240× faster. Across three runs on two CPUs the ratios stay
  within 3,850–6,200× (`scala.quoted`), 2,400–3,950× (`Mirror`) and 237–308× (bridge).
- **Each fresh JVM starts sooner (§10b).** The first encoder in a new JVM costs ~0.9 s with
  reflection and ~0.56 s at compile time, ~0.36 s saved. Short-lived jobs (serverless functions,
  AWS Glue, CI) pay this on every run.
- **It takes no global lock (§4, §9d).** Spark's reflective derivation takes one JVM-wide lock, so
  threads deriving encoders at the same time wait for each other.
- **It covers Scala 3 types (§7).** It encodes simple Scala 3 `enum`s, which Spark cannot. Enums
  whose cases carry data have no representation in Spark's encoder model; both forms reject them
  at compile time instead of encoding them wrongly.
- **It runs on stock Spark (§3).** Until Spark 4.3.0, two crashes stopped a Scala 3 program from
  using Spark at all. Both were fixed upstream ([SPARK-57548], [SPARK-58169]) and first shipped in
  **Spark 4.3.0**, which this repo builds on. On it, compile-time encoders round-trip values through
  Spark's unmodified serializer and deserializer from a Scala 3 program. What is left to propose is
  the derivation itself.

The code is in this repository, and stock Spark is the reference for correctness and the baseline
for every benchmark. Companion documents: [`DESIGN.md`](DESIGN.md) (design, the full type
comparison, Scala-3-specific behavior), [`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) (the
two forms compared), [`UPSTREAMING.md`](UPSTREAMING.md) (upstream state and the step-by-step
checklist), [`RUNNING.md`](RUNNING.md) (how to build, test and benchmark, and the measurement
rules), and [`GLOSSARY.md`](GLOSSARY.md).

**Versions and machine.** Every correctness check runs on **Spark 4.3.0**, the latest release, and
on Spark's development branch, master (§11c), with **Scala 3.9.0**, the 3.9 long-term-support
release (§11). Every benchmark figure in §9–§10b and §11c comes from one run on 2026-11-30 (Spark
4.3.0, Scala 3.9.0) on a rented cloud machine with nothing else running: a RunPod `cpu5c` pod, 16
vCPUs of an AMD EPYC 4564P (`scripts/encoder-bench-pod.sh`; artifacts in
[`data/20261130-encoder-bench-runpod-cpu5c-scala390/`](data/20261130-encoder-bench-runpod-cpu5c-scala390/)).
Two earlier runs of the same pod type landed on a different CPU, an AMD EPYC 9575F with 8 dedicated
cores: one on 2026-11-28 (Spark 4.1.2, quiet host) and one on 2026-11-29 (Spark 4.3.0, busy host;
[`data/20261129-encoder-bench-runpod-cpu5c-spark430/`](data/20261129-encoder-bench-runpod-cpu5c-spark430/)).
Both used Scala 3.8.1, and they are kept as a cross-check. The single-threaded figures agree across
all three runs to within a factor of about 1.6. The multi-threaded figures depend on the CPU, in
both directions; §9 shows both CPUs side by side. Earlier drafts also cited an Apple M1 run (Spark
4.1.2); it showed the same orderings and is kept in git history.

> **Scope.** A separate piece of work makes the per-row serializers themselves faster, with
> compile-time-specialized `UnsafeRow` and Arrow encoders. It is neither required for, nor a
> consequence of, the derivation replacement. §10 summarizes it, and the archived
> [`REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md) documents it.
>
> **Broader context.** This encoder work sits inside a larger compile-time query compiler whose
> intermediate representation is designed to be engine-independent. That is tested separately, by
> compiling a query once and running the same plan on two unrelated engines (a local Arrow executor
> and DataFusion) and comparing results; see [`../compiler/CROSS_BACKEND.md`](../compiler/CROSS_BACKEND.md).
> Nothing in this report depends on it.

---

# Part 1 — The blocker

## §1. The Scala-3 blocker: encoder derivation

**What an encoder is.** In Spark's typed API you work with your own classes: a `Dataset[Person]`,
filtered with `ds.filter(_.age > 18)`. Internally, Spark stores data in its own binary row format,
`UnsafeRow`. An **encoder** converts between the two: it *serializes* a `Person` into a row and
*deserializes* a row back into a `Person`. To build one, Spark needs to know `Person`'s shape: its
field names and types, which fields may be null, and how to construct a `Person`.

**How Spark builds encoders today.** Spark works out that shape automatically, a step called
*encoder derivation*, in the function `ScalaReflection.encoderFor[T: TypeTag]`. The `TypeTag[T]` is
a value the Scala 2 compiler supplies that carries the full type into the running program. At run
time, `encoderFor` inspects it with Scala 2's runtime-reflection library, `scala.reflect.runtime`,
and walks the type field by field.

**Why this blocks Scala 3.** `TypeTag` and `scala.reflect.runtime` are Scala 2 features with no
Scala 3 equivalent. So a Scala 3 Spark cannot keep `encoderFor` and must derive encoders some other
way. Spark 4.x is still published only for Scala 2.13, and this requirement, not the size of the
codebase, is the structural obstacle for the typed API. It is the subject of this report.

The good news is that the obstacle is contained. Spark's encoder pipeline already has a step that
uses no reflection, the `AgnosticEncoder` description (§2). Only the derivation in front of it is
reflective.

## §2. The pipeline, and where the reflection lives

An encoder is built in stages. Only the first stage uses reflection:

```
T  ──ScalaReflection.encoderFor[T: TypeTag]──►  AgnosticEncoder[T]  ──ExpressionEncoder(_)──►  Catalyst Expression trees  ──►  whole-stage codegen
   ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^      (plain data)          (no reflection)               (no reflection)
       the only reflective step
```

- **`AgnosticEncoder[T]`** is a plain data structure that *describes* the encoder: a tree of nodes
  giving each field's name, Spark `DataType`, nullability and nested encoder, plus a `ClassTag`. It
  contains no reflection and no executable code.
- **`ExpressionEncoder`** turns that description into a working encoder. It builds Catalyst
  expression trees (Catalyst is Spark's query engine), from which Spark generates and compiles Java
  code for the serializer and deserializer at run time ("codegen").

None of the later stages analyzes types reflectively. There is one caveat, made precise in §3: the
generated code calls two small helper functions that happen to live in the same `ScalaReflection`
object (`encodeFieldNameToIdentifier`, which escapes field names, and `findConstructor`). So that
object still had to be made loadable on Scala 3, even though no type analysis happens after the
first stage. The reflective derivation itself is confined to producing the `AgnosticEncoder`:

```scala
// org.apache.spark.sql.catalyst.ScalaReflection  (spark-sql-api)
val universe = scala.reflect.runtime.universe              // Scala-2 runtime reflection
def encoderFor[E: TypeTag]: AgnosticEncoder[E] = { … }     // the only reflective entry point
```

Crucially, `AgnosticEncoder` is also where Spark accepts an encoder *without* a `TypeTag`:

```scala
object ExpressionEncoder {
  def apply[T](enc: AgnosticEncoder[T]): ExpressionEncoder[T] = { … }   // no TypeTag required
}
```

So if the `AgnosticEncoder[T]` can be produced at compile time, `ExpressionEncoder(ours)` and
everything after it in Spark are reused as they are. `encoderFor` is the one function that has to
be replaced.

Around it, about 16 files (`Encoders`, `Dataset`, `SparkSession`, `functions`, `UDFRegistration`,
`literals`, …) only *pass a `TypeTag` along* to `encoderFor`. On Scala 3 their signatures change
from `[T: TypeTag]` to a type parameter with a compile-time-derived encoder. That change is forced
anyway, since `TypeTag` does not exist in Scala 3, and needs no new logic. `encoderFor` is the only
function that needs a real reimplementation.

**Is it really just `encoderFor`? A check across all of Spark.** A scan of the sources of all 22
Spark modules confirms how narrow the problem is. First, Spark SQL and Spark core contain **no
Scala 2 `def` macros at all**. Those are the one Scala 2 construct that would force a genuine
rewrite, and they are absent. Second, every other use of `scala.reflect.runtime` or `TypeTag` is
one of two easy kinds:

- **Code that only calls `encoderFor` and is fixed with it.** MLlib's typed API does not derive
  encoders itself; it calls this one. `UnaryTransformer[IN: TypeTag, OUT: TypeTag]` carries those
  tags only to pass them to `functions.udf(createTransformFunc)`, which calls `encoderFor`, and
  `checkSchema[Data: TypeTag]` calls `ScalaReflection.schemaFor[Data]` directly. Once `udf` and
  `schemaFor` change, both get the same mechanical signature change, with no new logic.
- **Two independent uses, both mechanical to replace.** `PhysicalDataType.tag` in Catalyst (about
  20 `typeTag[InternalType]` sites) exists only to get a runtime `Class` for allocating an array at
  one call site (`collectionOperations`). A `ClassTag` replaces it, and on master that is already
  done ([SPARK-58166], merged, moved `PhysicalDataType` to `ClassTag`). And three
  `runtimeMirror(...).staticClass(...)` calls that load a class by name (the HBase token provider,
  MLlib's `FPGrowth` and `PrefixSpan`) can use `Class.forName` instead. Neither is a second
  `encoderFor`.

So the derivation is the *only* structural Scala 3 refactor. Everything else is mechanical, and the
worst case, `def` macros, does not occur in Spark at all.

## §3. Running Spark's serializer from Scala 3: the `ScalaReflection` initialization failure

> **Upstream status: fixed.** This section and §3b describe two crashes ("walls") that stopped a
> Scala 3 program from using Spark at all. Both were fixed on Spark's master branch on 2026-08-23,
> independently of this project and by the same reasoning: **[SPARK-57548]** for this section (the
> same two lines described below) and **[SPARK-58169]** for §3b. Both first shipped in **Spark
> 4.3.0** (2026-10-27); 4.1.x and 4.2.x (through 4.1.4 and 4.2.1) still crash. This repo builds on
> 4.3.0, so its end-to-end tests (`ExecutionWallSpec`, `SparkSessionWallSpec`) run on stock Spark,
> and fixing the walls is **no longer part of this proposal**; §11 is scoped accordingly. The
> analysis stays here as the diagnosis. One reflective path remains in 4.3.0, the companion-`apply`
> fallback in `findConstructor` (§11b), which `spark-reflection-patch` now carries alone. Details,
> and the one issue still open upstream: [UPSTREAMING.md](UPSTREAMING.md) §1 and §4.

**The question.** Before the replacement can be tested, a Scala 3 program has to be able to run
Spark's serializer at all. One might expect to build an `AgnosticEncoder` some other way and hand
it to Spark's `ExpressionEncoder`, skipping `encoderFor` entirely. Before Spark 4.3.0 that did not
work: Spark's generated serializer code touches the `ScalaReflection` object, and that object could
not load on Scala 3.

Building and running an encoder's serializer from a Scala 3 program crashed:

```
java.lang.ExceptionInInitializerError
  at o.a.s.s.catalyst.expressions.objects.Invoke.encodedFunctionName(objects.scala:468)
  at o.a.s.s.catalyst.encoders.ExpressionEncoder$Serializer.apply(...)
Caused by: scala.reflect.internal.FatalError: class Array does not have a member apply
  at scala.reflect.runtime.JavaUniverseForce.force(...)
  at o.a.s.s.catalyst.ScalaReflection.<clinit>(...)
```

**The cause, step by step.**
1. Every serializer and deserializer with a `String` or object field calls
   `Invoke.encodedFunctionName`.
2. That calls `ScalaReflection.encodeFieldNameToIdentifier`, a helper that escapes a field name,
   implemented as `TermName(name).encodedName`, which uses `scala.reflect.runtime.universe`.
3. Touching the `ScalaReflection` object at all runs its initializer, which eagerly starts the
   reflection library: `val universe = scala.reflect.runtime.universe`.
4. Starting that library against the Scala 3 standard library throws
   `FatalError: class Array does not have a member apply`.

**This is a known Scala bug, not something specific to this setup.** It is tracked as
[scala/scala3#25896](https://github.com/scala/scala3/issues/25896), an open, high-priority
*regression*: Scala 2's runtime reflection fails to start on the Scala 3.8+ standard library, with
the same `JavaUniverseForce.force` trace and the same "class `Array` does not have a member `apply`"
message, and the issue names Apache Spark as affected. Because it is a regression (this worked on
earlier Scala 3 versions), it gets worse as the ecosystem moves to 3.8 and later, the 3.9 LTS
included. So replacing the reflective path is not only about enabling Scala 3; it is also the
practical way around a compiler bug that, as of writing, has no fix.

**The problem is narrow.** Not only is `encoderFor` reflective; the whole `ScalaReflection` object
failed to load because of one eagerly initialized field. A scan of Spark's whole expression and
encoder layer finds `ScalaReflection` referenced in only **3 files, through 5 members**:
`encoderFor`, `schemaFor`, `Schema`, `encodeFieldNameToIdentifier` (replaceable by
`scala.reflect.NameTransformer.encode`), and `findConstructor` (Java reflection, with a small
fallback that uses Scala reflection). Removing the eager field makes the small helpers usable again;
the real work is `encoderFor` and `schemaFor`. (Detail: `DESIGN.md` §2.1.)

**The fix: two lines.** Changing exactly the two lines that cause the crash removes it:

1. `val universe` → **`lazy val universe`**. Loading the object no longer starts runtime reflection.
   It starts only if `encoderFor`, `schemaFor` or `findConstructor`'s fallback is actually *called*,
   and the serializer and deserializer never call them.
2. `encodeFieldNameToIdentifier` uses **`scala.reflect.NameTransformer.encode`**, a standard-library
   function that escapes names identically, instead of `universe.TermName(_).encodedName`.

The `lazy val` *postpones* the crash; it does not cure it. It keeps the crash inside the members
that need the universe, so running serializers works, but any call to `encoderFor[T: TypeTag]` or
`schemaFor[T]` still starts the universe and still hits
[scala/scala3#25896](https://github.com/scala/scala3/issues/25896). The only **complete** fix is
not to need runtime reflection at all, which is what compile-time derivation (§6) provides: it
produces an `AgnosticEncoder` without ever touching `scala.reflect.runtime`. The patch let
serializers run; the derivation removes the dependency.

**Verified.** We checked this on Spark 4.1.2. There, `spark-reflection-patch` was a verbatim copy of
Spark's `ScalaReflection` with only those two lines changed, compiled on Scala 2.13 and placed ahead
of Spark's own jar on the test classpath, so it replaced Spark's copy. (On 4.3.0 those lines are
already in Spark, and the same test runs without the patch.) With it, `ExecutionWallSpec`, which
runs in a **Scala 3** module, round-trips real values through Spark's **unmodified** generated
serializer and deserializer: flat and nested case classes, every primitive width, `java.lang` boxed
types, every scalar and date/time type in the §8 test set (Scala and Java decimals,
`BigInt`/`BigInteger`, binary, `java.sql` and `java.time` dates and timestamps, intervals),
`Some`/`None`, maps, collections including `Array`, `Seq[Option[_]]`, collections, maps and options
*of* a case class, tuples, and simple enums. 65 cases, all passing: 14 through the repo's bridge,
the same 24 through each of the two forms, and 3 through the `scala.quoted` form alone, for shapes
the `Mirror` form cannot handle (`scala.Enumeration`, a value-class field, a
`@SQLUserDefinedType` field). `SparkSessionWallSpec` also runs a typed `Dataset` query on a stock
session with each form's encoders, plus one query over those quoted-only shapes.

This turns the correctness argument from structural into **observed**. The `AgnosticEncoder`
derived at compile time (no `TypeTag`, no reflection, §6) drives Spark's real serializer and
deserializer and gets the input back. Structural parity (§8) remains the broad check across all
supported types; this test shows that identical structure does give identical behavior at run time,
and that the wall was a two-line change, not a rewrite.

The patch was always *transitional*. It was needed only to run Scala 3 against Spark's published
**Scala 2.13** jars. A Spark built for Scala 3 would have no eager `val universe` to postpone and no
`TermName` call to swap, because that code would not be written. So the migration does not "patch
the wall"; a Scala 3 Spark simply deletes the reflective code (§12, *End-state vs. transitional*).
The two lines show how shallow the coupling after derivation is, not a fix Spark must carry.

## §3b. A second wall, upstream of the first: `SparkSession.builder()`

The `ScalaReflection` wall (§3) is the one the encoder path hits. There was an earlier one, hit
before any encoder exists: **a Scala 3 program could not create a `SparkSession` at all.**

A `SparkSession` is the entry point to every Spark program. Through Spark 4.2.x,
`org.apache.spark.sql.SparkSession` (in `sql-api`) found its implementation, either "Classic" or
Spark Connect, using Scala 2's runtime reflection:

```scala
private[this] def lookupCompanion(name: String): SparkSessionCompanion = {
  val cls = SparkClassUtils.classForName(name)
  val mirror = scala.reflect.runtime.currentMirror   // <- #25896 dies here
  val module = mirror.classSymbol(cls).companion.asModule
  mirror.reflectModule(module).instance.asInstanceOf[SparkSessionCompanion]
}
```

From Scala 3 this throws the same `FatalError: class Array does not have a member apply` for both
implementations. Two things made it worse than §3:

1. **The error message points the wrong way.** `DEFAULT_COMPANION` wraps the lookup in
   `Try(...).orElse(...)`. `scala.reflect.internal.FatalError` extends `Exception`, so it counts as
   non-fatal and is silently swallowed. The user sees only
   `IllegalStateException: Cannot find a SparkSession implementation on the Classpath.` That blames
   the classpath, when the classpath is correct and the implementation class loads fine.
2. **It is not about encoders.** No `Dataset[T]`, typed operation or encoder is involved. Any
   Scala 3 program that calls `SparkSession.builder()` fails here first.

The fix has the same shape as the one for `findConstructor` (§11b; UPSTREAMING §3, Step 3). A Scala
`object` is stored in a static field named `MODULE$`, so reading that field directly does the same
job as the reflection calls:

```scala
SparkClassUtils.classForName(name)                              // implementation must still exist
SparkClassUtils.classForName(name + "$")
  .getField("MODULE$").get(null).asInstanceOf[SparkSessionCompanion]
```

**[SPARK-58169]** fixed it upstream with exactly this `MODULE$` read (master, 2026-08-23; first
released in 4.3.0). 4.1.x and 4.2.x still use reflection. The demonstration below predates that fix
and is what this repo used while it built on 4.1.2; on 4.3.0 `SparkSessionWallSpec` runs on stock
Spark.

With the patched file on the classpath, `SparkSessionWallSpec` showed that **stock
`SparkSession.builder()` returns a working session in a Scala 3 program**, which then runs a typed
`Dataset` query (a parquet scan, a typed `filter`, a typed `map`, `collect`) driven end to end by
compile-time-derived encoders. The same caveat as §3 applies: this was a *transitional* patch for
running Scala 3 against Spark's 2.13 jars. It matters because it changes the migration story:
clearing the encoder wall alone was not enough to run a Scala 3 program, and this four-line call
site had to change too.

## §4. A global lock serializes encoder derivation

Even on Scala 2.13, `encoderFor` has a cost that is easy to miss. It decides how to encode each type
through a long chain of subtype checks, `case t if isSubtype(t, localTypeOf[X])`, one per supported
type, and **every check takes the same global lock**:

```scala
// org.apache.spark.sql.catalyst.ScalaReflection
private[catalyst] object ScalaSubtypeLock
private[catalyst] def isSubtype(tpe1: Type, tpe2: Type): Boolean =
  ScalaSubtypeLock.synchronized { tpe1 <:< tpe2 }
//   ^ "This operator is not thread safe in any current version of scala" — scala/bug#10766
```

Scala 2's subtype check (`<:<`) is not thread-safe, so Spark must run *all* encoder derivation in a
JVM through this one lock. With one thread the lock costs little, since nobody else wants it. It
only matters when one JVM derives encoders on many threads at once, and that is **rarer than it
sounds**:
- the Spark Connect *server* does not derive encoders reflectively (the client builds the encoder
  and sends it; §9d);
- JDBC/Thrift traffic is untyped SQL and uses no encoders.

The real case is a *long-running, multi-threaded application that builds typed `Dataset`s
concurrently*, for example a query-serving service on a shared `SparkSession`, or one that submits
jobs from several threads. Compile-time derivation does the type analysis when the code is
compiled, so there is no subtype check at run time and no lock. §9d measures the lock's effect; the
costs that apply more widely are single-threaded derivation and cold start (§9).

---

# Part 2 — The replacement

## §5. The seam: replace only `encoderFor`

The replacement plugs in at the existing seam and nowhere else:

```scala
// today (Scala 2.13, reflective):
val enc: ExpressionEncoder[T] = ExpressionEncoder[T]()              // uses ScalaReflection.encoderFor

// proposed (Scala 3, compile-time):
val agnostic: AgnosticEncoder[T] = deriveAgnosticEncoder[T]        // our macro — no reflection, no TypeTag
val enc: ExpressionEncoder[T]    = ExpressionEncoder(agnostic)     // unchanged Spark code
```

Because `ExpressionEncoder.apply(AgnosticEncoder)`, `Dataset`, and `SparkSession` are ordinary JVM
classes, this is callable from Scala 3 against Spark's 2.13 jars (`CrossVersion.for3Use2_13`), which
is how we test it without forking Spark.

## §6. Compile-time derivation, and the bridge to `AgnosticEncoder`

The derivation runs at compile time. The repo has it in three forms, which produce the same
`AgnosticEncoder` and are checked against the same §8 goldens:

```scala
// 1. The drop-in, in two forms: one file each, emitting Spark's AgnosticEncoder nodes directly (§11b)
AgnosticDerivation.deriveAgnosticEncoder[T]        // Mirror/inline: given leaves + Mirror.ProductOf/SumOf
QuotedAgnosticDerivation.deriveAgnosticEncoder[T]  // scala.quoted: TypeRepr walk, encoderFor case for case

// 2. The repo's own two-layer path (not proposed upstream)
ProtoEncoder.derived[T]                 // compile-time Mirror derivation → ProtoEncoder[T] (own IR)
AgnosticEncoderBridge.toAgnostic(_)     // runtime lowering ProtoEncoder[T] → Spark's AgnosticEncoder[T]
```

Both drop-in files (`encoder-spark`) depend only on Spark's encoder model and the Scala/JDK
standard library. In the `Mirror`/`inline` form (`AgnosticDerivation.scala`, `summonInline`,
`erasedValue`, `constValue`), leaf types resolve through `given`s, and products and simple enums are
derived from their `Mirror`; the call site needs `import AgnosticDerivation.given` and a
`Mirror.Of[T]`. The `scala.quoted` form (`QuotedAgnosticDerivation.scala`) walks the type's
`TypeRepr` at compile time in `encoderFor`'s own case order, with the same `<:<` tests and error
conditions, and needs neither the import nor the `Mirror` bound. §11c compares the two. The
two-layer path exists because `ProtoEncoder`, with
its own engine-independent `ProtoType`/`ProtoSchema` IR, also targets non-Spark backends; it is the
path §9 benchmarks. Most of the bridge's work, described next, is recovering what that IR normalized
away. Neither drop-in discards it, so neither needs that recovery (§11b).

`toAgnostic` is a plain recursive function (no macro): it dispatches on the `ProtoType` shape plus
`clsTag.runtimeClass`, building Spark's own `AgnosticEncoder` nodes. Three details make it faithful:

- **`clsTag` disambiguates normalized leaves.** `ProtoEncoder` normalizes `BigInt` and `BigDecimal`
  both to a Decimal `ProtoType`, `UUID` and `String` both to String — but each node carries its
  `ClassTag`, so the bridge recovers the exact Spark node (`BigInt → ScalaBigIntEncoder`, not a
  generic Decimal). This matters: Spark's `ScalaBigIntEncoder` round-trips `BigInt ↔ Decimal`, where
  a plain Decimal node would mishandle a `BigInt` field.
- **Nullability follows Spark's rule.** Field nullability is taken from the *lowered child's*
  `.nullable` (`= !isPrimitive` in Spark's model), not from `ProtoEncoder`'s flag — exactly Spark's
  `EncoderField(name, enc, enc.nullable)`.
- **Collections compose case-class elements.** Deriving `Seq[Address]` requires the element to be a
  case class, which has no freely-summonable given. The collection/`Option`/`Map` givens are
  therefore `inline given`s that resolve the element through the inline `summonEncoder`, whose
  `Mirror.ProductOf → derived` branch composes the case class — a Scala 3 metaprogramming pattern
  that replaces what Spark does with reflection.

The dispatch order, leaf mapping, decimal/temporal defaults (`DecimalType(38,18)`, strict dates),
and cycle handling all mirror `ScalaReflection.encoderFor` exactly; the full design is in
`DESIGN.md`.

## §7. Scala 3 types outside Spark's encoder model

Parity is only the *subset* where Spark has an encoder. Because the derivation is Scala 3 native, it
also handles types Spark's 2.13 reflection cannot. Here we *define* behavior (there is no Spark to
match), and the bridge does so honestly:

- **Simple `enum`** (`enum Color { case Red, Green, Blue }`), and a sealed family of `case object`s →
  `TransformingEncoder(clsTag, StringEncoder, name-codec, nullable = true)`: a faithful round-trip by
  case name. Both drop-in forms build the codec from a table of the case values generated at
  compile time (no reflection of any kind); the bridge looks up the companion's `valueOf` (Java reflection, *not*
  the `scala.reflect.runtime` we remove, and Scala 3 `enum`s only). A bare `StringEncoder` would be
  lossy — deserialize would yield a `String`, not the enum.
- **Data-carrying `enum` / sealed-trait ADT** (`enum Shape { case Circle(r); case Square(s) }`) → a
  **clean rejection** (a compile-time error in either drop-in's `deriveAgnosticEncoder`; an
  `IllegalArgumentException` at invocation in the runtime bridge): Spark's `AgnosticEncoder` model has *no sum-type
  representation at all*. This is a concrete gap in Spark's encoder model that a Scala-3 port would
  grow — surfaced, not hidden.

Separately, the bridge also encodes types Spark's reflection *rejects outright* even on 2.13 —
`java.util.UUID`, `java.time.OffsetDateTime`, `java.time.ZonedDateTime` — as String-backed
`TransformingEncoder`s with a plain `toString`/`parse` codec (ISO-8601, so the offset/zone survives;
a Timestamp base would not). These aren't Scala-3-specific, but they show the derivation is
*extensible* where Spark's is closed. Like the `enum`, they have no Spark golden, so they're
validated by self-consistent end-to-end round-trips (§3).

The full catalog of Scala-3 behaviors and their implementations is in `DESIGN.md` §8.

---

# Part 3 — Results

## §8. Faithfulness: structural parity of the derived `AgnosticEncoder`

Correctness is established by showing the compile-time `AgnosticEncoder` is *structurally identical*
to the one Spark's reflective `encoderFor` produces — same nodes, field names, nullability, field
metadata, decimal precision/scale, every `lenientSerialization` flag (leaves and `IterableEncoder`),
container `containsNull`, the presence of an outer pointer, and `clsTag`s: full names for library
classes (so `collection.Seq` and `immutable.Seq` differ), simple names for the corpus's own classes,
which live in a different package on each side — so Spark's unchanged downstream behaves identically.
The only fields not compared are closures (codec providers, the outer-pointer function itself).

`encoderFor[T: TypeTag]` exists only in Scala 2.13, so goldens are generated there
(`AgnosticParityFixtures`) and compared on the Scala 3 side (`AgnosticDerivationSpec` and
`QuotedAgnosticDerivationSpec` for the two drop-in forms, `AgnosticEncoderBridgeSpec` for the bridge)
via a canonical, class-name-normalized structural dump — the cross-compile fixture pattern this project
uses throughout (the same approach validates the Arrow wire format byte-for-byte). For example,
Spark and our bridge both produce, for a flat `Person(id: Int, name: String, active: Boolean, score:
Double)`:

```
Product[Person](id:PrimitiveIntEncoder!, name:StringEncoder?, active:PrimitiveBooleanEncoder!, score:PrimitiveDoubleEncoder!)
```

The 22 corpus types match Spark's canonical structural dump:

| Group | Coverage |
|---|---|
| Primitives | 7 unboxed (`Primitive*Encoder`) + 7 boxed (`Boxed*Encoder`) |
| Scalars | `String`, `Array[Byte]`, Scala/Java `BigDecimal` at `DecimalType(38,18)`, Scala/Java `BigInt` at `(38,0)` |
| Temporal | `LocalDate`/`java.sql.Date`, `Instant`/`java.sql.Timestamp`, `LocalDateTime`, `Duration`, `Period` (all `lenient=false`) |
| Composite | `Option`, `Seq`/`List`/`Vector`/`Set`/`Array`, `Map`, nested case classes, tuples |
| Combinations | `Seq[Option[Int]]`, collection/map/option **of a case class** (`Seq[Address]`, `Map[String,Address]`, `Option[Address]`), and a **tuple of a case class** (`(String, Address)` → `Product[Tuple2]`) |
| Audit additions (§11c) | `Seq`/`Set` subtypes (`IndexedSeq`, `ArrayBuffer`, `collection.Seq`, `ListSet`), `Array[String]`/`Array[CaseClass]`, Spark `Decimal`/`CalendarInterval`, Java enums, `scala.Enumeration`, value-class fields, a generic case class, `Seq[Seq[_]]`/`Option[Option[_]]`/`Map[_, Seq[CaseClass]]`. The quoted form matches all; the Mirror form all but `Enumeration` and value-class fields, which it rejects at compile time |

The disambiguations a reviewer reaches for first all hold: `BigInt` vs `BigDecimal` (same Decimal
type, different node), `LocalDate` vs `java.sql.Date`, `Instant` vs `java.sql.Timestamp`,
boxed vs unboxed, exact decimal precision/scale, and `Seq[CaseClass]`. (Full corpus and design:
`DESIGN.md`.)

Structural identity is the broad oracle here, but it is not the only evidence. With the two-line
`ScalaReflection` patch on the test classpath:
- **Bytes.** `RowBytesParitySpec` serializes one fixed value per corpus type through
  `ExpressionEncoder(<derived encoder>)` and compares the `UnsafeRow` bytes with those Spark's
  reflective encoder writes for the same value on 2.13 (golden `rows/<name>.row`, generated by
  `AgnosticParityFixtures`). They are byte-identical for every type, for both drop-in forms
  (`Mirror` and `scala.quoted`) and the bridge.
- **Round-trips.** `ExecutionWallSpec` (§3) drives the corpus through Spark's unmodified codegen
  ser/deser from a Scala 3 process and back, confirming that identical structure does produce
  identical runtime behavior.

## §9. Derivation cost

Two JMH suites, Throughput mode, derive the *same* `AgnosticEncoder[Lineitem]` (16 fields) — an
apples-to-apples "type → encoder description" comparison. `SparkEncoderDerivationBenchmarks` (Scala
2.13) times `ScalaReflection.encoderFor[Lineitem]`; `EncoderDerivationBenchmarks` (Scala 3) times
`AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Lineitem])` — **the repo's two-layer bridge
path, not either drop-in form proposed upstream**. The table below is that original pair, at the
classes' publication defaults (`-f3 -wi5 -i10`); the two drop-in forms are measured after it.

| Threads | Spark `encoderFor` (ops/s) | Bridge path (ops/s) | Speedup |
|---:|---:|---:|---:|
| 1 | 4,837 ± 48 | 1,121,250 ± 2.3k | **~232×** |
| 8 | 3,514 ± 144 | 5,041,311 ± 50k | ~1,435× |

Single-threaded, the bridge path is ~230× faster: no reflection walk, only object construction
plus the bridge's runtime lowering. (The EPYC 9575F run of 2026-11-29 measured ~276× at 1 thread
and ~5,900× at 8; an Apple M1 with Spark 4.1.2, ~389× and ~2,365×. The 8-thread figure is the one
that moves between hosts; see the cross-host check below.)

**The drop-in forms** skip that lowering and are roughly another 10× (`Mirror`) and 16×
(`scala.quoted`) faster.
`DerivationApproachBenchmarks` measures both beside the bridge, against the same Spark baseline in
the same session (JMH `-f 3 -wi 5 -i 5`; full tables in
[`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) §3):

| `Lineitem`, ops/s | 1 thread | vs Spark | 8 threads | vs Spark |
|---|---:|---:|---:|---:|
| Spark `encoderFor` | 4,767 ± 98 | 1× | 3,611 ± 99 | 1× |
| Bridge (`ProtoEncoder` → `toAgnostic`) | 1.13 M | 237× | 5.05 M | 1,400× |
| **Drop-in, `Mirror` (`AgnosticDerivation`)** | **11.5 M** | **2,410×** | **21.4 M** | **5,920×** |
| **Drop-in, `scala.quoted` (`QuotedAgnosticDerivation`)** | **18.4 M** | **3,850×** | **21.6 M** | **5,970×** |

Allocation per `Lineitem` encoder: 63,250 B (Spark), 4,448 B (bridge), 1,056 B (both drop-in
forms). This holds for every typed-`Dataset` program and assumes no concurrency. (The 8-thread
row shows a second effect — Spark's throughput falls with more threads while the compile-time path
scales — which applies only to concurrent derivation; see §9d.)

**Cross-host check.** The same pod type has landed on two CPUs. The single-threaded figures agree
across all three runs to within a factor of about 1.6. The 8-thread figures do not:

| `Lineitem`, ops/s | EPYC 4564P, quiet (cited) | EPYC 9575F, quiet | EPYC 9575F, busy |
|---|---:|---:|---:|
| Run | 2026-11-30, 4.3.0, Scala 3.9.0 | 2026-11-28, 4.1.2, Scala 3.8.1 | 2026-11-29, 4.3.0, Scala 3.8.1 |
| Host load average | 1.6–8 | 9–17 | 80–147 |
| Spark, 1 thread | 4,767 | 3,503 | 3,429 |
| Spark, 8 threads | 3,611 (0.76×) | 821 (0.23×) | 821 (0.24×) |
| Mirror drop-in, 1 → 8 threads | 11.5 M → 21.4 M | 13.8 M → 58.5 M | 12.4 M → 37.5 M |
| quoted, 1 → 8 threads | 18.4 M → 21.6 M | 21.7 M → 60.5 M | 16.6 M → 36.0 M |
| quoted vs Spark, 1 thread | 3,850× | 6,190× | 4,830× |
| quoted vs Spark, 8 threads | 5,970× | 73,700× | 43,900× |

Two effects move in opposite directions, and their likely causes were not separately measured.

- **Spark's global lock (§9d) costs much more on the 9575F.** There 8 threads keep under a quarter
  of the single-threaded throughput, on the quiet and the busy host alike. On the 4564P they keep
  three quarters, plausibly because handing a contended lock between cores is cheaper on the smaller part.
- **The compile-time forms stop scaling on the 4564P.** They allocate about 1 KB per encoder, so
  21.5 M encoders per second is about 23 GB/s. The 4564P is a single-socket part with two DDR5
  channels; the 9575F has twelve and reached about 60 M. The busy 9575F host, whose neighbours
  shared that bandwidth, landed in between at 37 M. Spark's reflective walk allocates more per
  encoder but runs about 4,000× fewer encoders per second, so it does not reach either ceiling.

Read the single-threaded ratios as stable to within a factor of two. Read the 8-thread ratios as
hardware-dependent: from about 6,000× to about 74,000× on the hosts measured, at least three orders
of magnitude on every one.

**Cold-start.** The first reflective derivation in a fresh JVM forces `scala.reflect.runtime.universe`
to build its symbol table, a one-time per-JVM cost on top of the derivation. Measured
(`ColdStartProbe`, reflective side only, 5 fresh JVMs): the first `ExpressionEncoder[T]()` takes
~1.01 s (0.99–1.02 s), versus a warm steady-state of ~0.8 ms. Not all of that is reflection: it
also includes class loading and constructing the first `ExpressionEncoder`, which the compile-time
path pays too. Timing the first encoder on both sides in fresh bare JVMs (§10b) gives ~0.92–0.93 s
reflective vs ~0.56–0.57 s compile-time, so the part compile-time derivation avoids (universe init
plus the reflective walk; the analysis happens at `scalac`) is **~0.36 s per JVM**. This cost applies
without concurrency: short-lived drivers (serverless Spark, AWS Glue, CI jobs, frequent small
batches) restart frequently and do not amortize it. For a 30 s job ~0.36 s is ~1.2% overhead per run;
for a 5 s job, ~7%. (The 9575F run of 2026-11-29 measured ~0.5 s, from 1.22–1.27 s against
0.73–0.74 s.)

**Scope and caveats.** Two x86 CPUs, both AMD EPYC (see the cross-host check above). The original
pair is at publication time-axis fidelity (`-f3 -wi5 -i10`, 30 iterations); the earlier M1 run gave
the same shape on ARM, and a Graviton/Intel sweep is still pending (§13). These measure *derivation*
(building the encoder description), not execution; the compile-time side is *not* "zero runtime" —
it is lock-free object construction, and a user who hoists an encoder into a `val` amortizes either
path to once per type. The compile-time path is also not free at build: it costs `scalac` time,
measured in §9c.

## §9b. The derivation path is uncached

The natural objection to §9 is "encoders are cached, so derivation runs once and the lock never
matters." At the level of a single held `val`, true. But the *typed-API surface* re-derives on every
call, with no cache anywhere in Spark. The chain is short and verifiable (line numbers from Spark
4.0.0 sources; structurally unchanged in 4.3.0, where the two definitions are at
`SQLImplicits.scala:317` and `Encoders.scala:341` and `ScalaSubtypeLock` is still taken):

```scala
// SQLImplicits.scala:306 — an implicit *def*, so it materializes fresh on every summon
implicit def newProductEncoder[T <: Product: TypeTag]: Encoder[T] = Encoders.product[T]
// Encoders.scala:319
def product[T <: Product: TypeTag]: Encoder[T] = ScalaReflection.encoderFor[T]   // → the global lock
```

This `def` satisfies the context-bound `Encoder[T]` on the public typed ops — `Dataset.as[U: Encoder]`
(`Dataset.scala:522`), `map[U: Encoder]` (`:1392`), `groupByKey[K: Encoder]` (`:962`),
`SparkSession.createDataset[T: Encoder]` (`:359`) — **whenever the element type routes through the
reflective implicits**: product case classes (`newProductEncoder`), plus the `Seq`/`Map`/`Set`,
product-array, and Java-enum implicits, all of which call `encoderFor` (`SQLImplicits.scala`). It does
*not* cover built-in scalars — primitives, boxed primitives, `String`, decimals, temporals, and
primitive arrays resolve to pre-built `Encoders.*` constants with no reflective walk and no lock. So
the recurrence is real for the **case-class / collection / map / set / Java-enum** surface — which is
exactly what §9 measures (all eight TPC-H types are products) — and not for, say, a `Dataset[Int]`.
Within that surface there is no memoization: a grep of every Spark SQL source referencing
`ExpressionEncoder` for `ConcurrentHashMap | computeIfAbsent | getOrElseUpdate | memoiz | CacheBuilder`
returns **zero hits**, so each such typed op re-runs `encoderFor` under the global `ScalaSubtypeLock`
every time.

This has two consequences. **First**, the per-derivation cost of §9 is
*not* a one-time accident a cache quietly hides: it recurs on **every** such
typed op (over a case class / collection / map / set / Java enum) unless the user manually hoists the
encoder into a `val`. **Second**, because `ScalaSubtypeLock`
is a single JVM-static monitor, concurrent derivation in one JVM serializes on it. That second effect
is **narrower than it first appears**, and earlier drafts of this report overstated it: the Spark
Connect *server* does not reflectively derive (the client builds the `AgnosticEncoder` and ships it in
the request; the server only deserializes it — verified in `SparkConnectPlanner`), and Thrift/JDBC is
untyped SQL with no encoders. The genuine concurrent case is a *multi-threaded application building
typed `Dataset`s* — a query-serving service on a shared `SparkSession`, or threaded job submission —
treated honestly in §9d.

To isolate that concurrency effect with the "it's cached" loophole closed, a second benchmark pair
(`deriveMixed`) derives **all 8 distinct TPC-H encoders per op, no type ever repeating** — so even a
hypothetical per-type cache could not help; the only thing shared across threads is the lock itself:

| Threads | Spark `encoderFor`, 8 distinct types (ops/s) | Compile-time (ops/s) | Speedup |
|---:|---:|---:|---:|
| 1 | 1,116.7 ± 14 | 257,625 ± 2.0k | **~231×** |
| 2 | 914.5 ± 33 | 500,232 ± 5.2k | **~547×** |
| 4 | 848.0 ± 19 | 912,348 ± 13k | **~1,076×** |
| 8 | **815.3 ± 22** | 1,166,090 ± 3.6k | **~1,430×** |
| scaling 1→8 | **0.73× (slower)** | 4.53× | — |

The trend is consistent: as threads rise 1→2→4→8, Spark's throughput moves 1,117 → 915 → 848 → 815
ops/s. It falls at every step, to under three quarters of its single-threaded rate, because every
worker queues on one monitor regardless of type. The compile-time path, doing the identical work,
climbs 258k → 500k → 912k → 1.17M (4.53×). On the EPYC 9575F (2026-11-29) the same pair fell much
further, 801 → 503 → 382 → 235 (0.29×), against 5.87× for the compile-time path; how hard the lock
bites depends on the CPU (§9, cross-host check). This confirms the
degradation is the **lock**, not per-type cost — but it only manifests when a single JVM derives on
many threads, which (per above) is a specific application shape, not a universal one. §9d measures
that shape through the public API and adds the tail-latency view. (`-f3 -wi5 -i10`; the 1→8
degradation is far outside the ±CIs, while the 4→8 step is about one and a half CIs wide. On the
M1 with 4.1.2, Spark fell 538 → 402 and flattened from 4 threads, at 0.75×.)

## §9c. Measurement validity

The two suites live in different modules and Scala versions (the baseline `encoderFor[T: TypeTag]`
exists only on 2.13; the compile-time path only on Scala 3 — see `RUNNING.md`), so it is
worth stating why the comparison is sound and what the harness does and does not contribute.

- **The harness is excluded from the measurement.** Both suites are JMH `Throughput`, run with
  `Jmh / fork := true`. JMH launches a *fresh* JVM per fork; sbt only starts it. The warmup
  iterations (`-wi`) run before any timed iteration, so class-loading, JIT compilation to
  steady-state, and one-time initialization are not counted. The numbers are steady-state per-op
  throughput, not wall-clock that includes launcher latency.

- **The cold-start exclusion is conservative *against* us.** Spark's first-derivation cold start
  (~1.0 s in a fresh JVM on the cited host, 1.4–1.5 s on the 9575F, of which ~0.36 s is
  reflective cost the compile-time path avoids; §9, §10b)
  happens during warmup, so it does not appear in the reported Spark per-op figure. Real workloads
  pay it; the compile-time path pays only the non-reflective part. The reported ratios therefore
  understate the
  end-to-end difference rather than inflate it.

- **Same machine, JDK, and JMH parameters on both sides.** The only intended difference between the
  two forks is the operation under test — reflective vs compile-time production of the *same*
  `AgnosticEncoder`. Both return the constructed encoder (an `AnyRef` / `Array[AnyRef]`) so the JIT
  cannot dead-code-eliminate the work; no `Blackhole` is needed. Thread scaling uses `-t N` within a
  single fork, so the global `ScalaSubtypeLock` contention (§4) is genuinely exercised.

- **The one asymmetry, stated plainly, and its measured cost.** `ProtoEncoder.derived[T]` performs
  the *type analysis* at `scalac` time; the runtime benchmark on our side therefore measures only the
  residual work — the bridge's recursive lowering plus `AgnosticEncoder` object construction —
  whereas Spark's `encoderFor[T]` does the whole walk at runtime. This is not a measurement trick; it
  *is* the thesis ("move the analysis to compile time"). The cost does not vanish — it shifts to
  compilation. We measured it: against an identical no-derivation baseline (so JVM/`scalac` fixed
  cost cancels), deriving *k* 12-field case classes adds **~1.0 s fixed + ~20 ms per type** of
  `scalac` time (least-squares slope over *k* ∈ {16, 32, 64, 128}, min-of-5, on the Apple M1).
  That figure is the bridge path. The §11c compile harness (`scripts/compile-bench/run.sh`, the
  cited pod, Scala 3.9.0) puts the `Mirror` drop-in at **~12 ms per type warm / ~33 ms cold**, the
  `scala.quoted` drop-in at **~5.4 ms / ~21 ms**, and the bridge at ~10 ms / ~31 ms
  ([`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md) §3b).

  The honest reading: 5–20 ms of *compile* time per type is **larger than a single Spark runtime
  derivation** (~0.2 ms at 1 thread on the pod). If an encoder is derived exactly once per JVM, the
  compile-time path is roughly even-to-slightly-worse on pure derivation time. It is favorable on the
  realistic paths, which do not derive once: the typed-API surface re-derives *per call, uncached*
  (§9b), so the compile cost is paid once against many runtime derivations; the ~0.36 s reflective
  part of the per-JVM cold start (§9, §10b) is removed, which exceeds the build delta for
  short-lived drivers; and Scala 3 is
  supported at all. The `scalac` delta is the cost side of the tradeoff; TASTy/bytecode-size impact is not
  yet measured.

- **Fidelity caveat (as in §9).** The original pair runs at `-f3 -wi5 -i10` (3 forks × 10 measured
  iterations = 30 data points, inter-JVM variance captured per JMH's ≥3-fork guidance), the
  comparison with both drop-in forms at `-f3 -wi5 -i5`. Two architectures agree on the shape: x86
  (the EPYC pod, cited) and ARM (the earlier Apple M1 run). The cited run is on a quiet host. The single-threaded figures
  agree across two x86 CPUs, and the 8-thread figures depend on the CPU (§9, cross-host check). The
  remaining gap is a sweep across more machines (Graviton/Intel, §13).

## §9d. Concurrent typed-plan construction

This is the concurrency effect, secondary to §9. **Where it does not apply:** the Spark Connect
server (the client derives the encoder and ships it; the server only deserializes —
`SparkConnectPlanner` calls `encoderFor(agnosticEncoder)`, never `encoderFor[T: TypeTag]`) and
Thrift/JDBC (untyped SQL). **Where it does:** a long-lived, multi-threaded JVM that constructs typed
`Dataset`s concurrently — a query-serving service on a shared `SparkSession`, or threaded
(FAIR-scheduler) job submission. Even there it is material only for high-rate, short typed requests,
since derivation is microseconds-to-ms against query execution measured in seconds. Within those
limits, the effect is quantified below.

A small load generator (`MultiTenantDerivation`) runs `S` threads, each deriving an
`ExpressionEncoder[T]` via the **real public API** — Spark's `ExpressionEncoder[T: TypeTag]()`
(→ `encoderFor` → the lock) versus our `ExpressionEncoder(toAgnostic(derived[T]))` — cycling the 8
TPC-H types. After a 2 s warmup we measure throughput and request-latency percentiles over 5 s
(the cited pod, 16 vCPUs;
[`multitenant-*.txt`](data/20261130-encoder-bench-runpod-cpu5c-scala390/)):

| Sessions | Spark thrpt (op/s) | Ours thrpt | Spark p50 / p99 (µs) | Ours p50 / p99 (µs) |
|---:|---:|---:|---:|---:|
| 1 | 6,702 | 52,979 | 141 / 346 | 18 / 42 |
| 2 | 6,923 | 102,446 | 274 / 574 | 18 / 43 |
| 4 | 6,344 | 168,947 | 484 / 2,316 | 21 / 60 |
| 8 | 6,011 | 214,417 | 976 / 6,045 | 32 / 117 |
| 16 | 5,673 | 211,106 | 2,159 / 12,871 | 53 / 299 |
| 32 | 5,586 | 204,592 | 4,617 / 23,869 | 53 / 3,291 |

Two effects appear. Throughput does not scale: Spark peaks at 2 sessions (6,923/s) and then falls to
5,586/s at 32, because the global lock serializes every derivation, so adding sessions or cores does
not help. Latency rises with session count: p50 grows from 141 µs to 4.6 ms (33×) and p99 from
346 µs to 23.9 ms (69×), since each request waits behind the others on one monitor. The
compile-time path scales throughput 4.0× to 8 sessions, then plateaus, and keeps p99
sub-millisecond through 16 sessions. At 8 sessions that is 36× the aggregate throughput and 52×
lower p99; at 32 sessions, 7× lower p99. On the EPYC 9575F (2026-11-29), where the lock bites
harder, Spark fell to a quarter of its peak and the same comparison gave 70× and 126× at 8
sessions.

For this application shape, the §4 lock becomes a throughput ceiling and a source of growing tail
latency; the compile-time path has neither. The shape — concurrent, high-rate, short typed requests
in one JVM — is a subset of Spark usage rather than the common case, so the single-thread cost and
cold-start (§9) apply more broadly. (Caveats: 16 vCPUs, so *S* = 32 mixes lock contention
with CPU oversubscription, which is where our p99 jumps to 3.3 ms; the divergence is already clear at
*S* ≤ 8. This is a custom harness, not JMH, so it carries no inter-fork CIs, though the effect size
exceeds run-to-run variance. The earlier M1 run with 4.1.2 showed the same shape: Spark flat near
~3k/s, ours 4.1× to the core count.)

## §10. Per-row serializers (separate work)

The derivation replacement reuses Spark's serializer codegen, so it does not change per-row
speed. A separate change does: emitting specialized, monomorphic per-row code instead of routing
through Catalyst's `DataType` machinery. This project implements two such encoders, both faster than
Spark on the hot path:

- **`UnsafeRowSerializer[T]`** — byte-identical to `ExpressionEncoder`'s `UnsafeRow` output, geomean
  **1.16×** faster across 12 microbenchmarks (validated cross-arch on EC2 x86_64).
- **Arrow `ArrowRowSerializer`/`Deserializer`** — byte-identical to Spark Connect's
  `ArrowSerializer` on the wire, geomean **0.92×** (≈8% faster) with **~43% less** per-row
  allocation.

Their adoptability for Spark differs, and conflating them overstates the case:

- The **Arrow encoder is directly adoptable by Spark Connect.** The client's `ArrowSerializer` /
  `ArrowDeserializers` are *closure-based*, not fused into Catalyst codegen, so a compile-time Arrow
  serializer drops in as a byte-identical, faster, lower-allocation, AOT-friendly replacement on the
  client.
- The **`UnsafeRow` serializer is *not* a core drop-in.** Spark's `UnsafeRow` path is fused into
  whole-stage codegen, and a hand-emitted lambda does not fuse. Its value is as *evidence* that
  compile-time specialization matches or exceeds Spark's runtime codegen per row, and for the
  interpreted-fallback path (wide schemas above `spark.sql.codegen.maxFields`). Capturing its per-row
  advantage *inside* fused Dataset codegen would mean replacing whole-stage codegen itself — a
  separate, far larger AOT project.

Full data, methodology (Georges et al., OOPSLA 2007), cross-arch validation, and the end-to-end
query tax that motivates per-row optimization are in the archived
[`REPORT_encoder_perf.md`](archive/REPORT_encoder_perf.md).

## §10b. What the replacement is worth in a real query

§9 measures derivation in isolation and §10 measures per-row serializers. Neither answers the
question a Spark user actually asks: *what does this change do to my job?* This section measures
that directly, and the answer is deliberately unflattering in places.

**Setup.** Two short-lived drivers, same data (TPC-H parquet, SF=1), same queries, differing in
exactly one thing — where `Encoder[T]` comes from. Baseline: Scala 2.13, stock Spark,
`ScalaReflection.encoderFor`. Replacement: Scala 3, stock Spark, `deriveAgnosticEncoder`. The
harness now runs each drop-in form as its own side (`proto` is the `Mirror` form, `quoted` the
`scala.quoted` one). The cited run predates the `quoted` side, so the figures below are the `Mirror`
form's. Each is a
fresh JVM (`scripts/query-bench.sh`, 5 reps interleaved, one discarded settling run), because the
costs at issue are paid once per JVM and are invisible to a warmed-up in-process harness. Two
workloads: `q6` (TPC-H Q6 predicate as a typed lambda over `lineitem` — one type, scan-heavy) and
`wide` (all 8 TPC-H tables as typed `Dataset`s — eight types).

**Result (median of 5, ms):**

| phase | baseline (reflect) | replacement (compile) | |
|---|---:|---:|---|
| encoder: 1st type, cold JVM | 921–930 | 561–566 | **~1.6–1.7×** |
| encoder: per additional type | 2.9 | 1.5 | ~2× |
| encoder: 1st after session\* | 44–47 | 37 | ~equal |
| steady-state, per iteration | 796 / 1495 | 764 / 1497 | at parity |
| **total to first result** | **5004 / 6677** | **4615 / 6131** | **−389 / −546** |

(Pairs are `q6` / `wide`. Same pod as §9: EPYC 4564P, 16 vCPUs, Spark 4.3.0 unpatched on both
sides, Scala 3.9.0 on the replacement side.
[`query-sf1/`](data/20261130-encoder-bench-runpod-cpu5c-scala390/query-sf1/) holds the raw
CSV, the per-phase summary and the disclosure.)

\* Spark's one-time init on first encoder use in a live session. Both sides pay it; it is not a
derivation cost, and reporting it as one would be reading JVM warmup as a result.

**What this does and does not show.**

- **Steady-state is at parity, as designed.** The derived `AgnosticEncoder` drives Spark's own
  serializer/deserializer codegen, so the row path is byte-identical (§8, `RowBytesParitySpec`) and
  throughput must not move. It doesn't. The few percent either way is the typed lambda bodies being
  compiled by two different Scala compilers — a confound inherent to comparing a 2.13 baseline with a
  Scala 3 replacement, not an encoder effect. **This benchmark is a no-regression check, not a
  speedup claim.**
- **The win is one-off cost, and it is modest in absolute terms.** ~355–380 ms of encoder cost per
  JVM (the attributable figure across the two workloads: 355 ms of 5004 and 378 ms of 6677), ~6–7%
  of total-to-first-result for a short-lived driver; the measured total delta is 389 and 546 ms
  (~8% each). The harness prints the attributable
  share explicitly (`attributable to encoder derivation: N ms of the M ms total improvement`) so the
  headline cannot quietly absorb noise from phases both sides share. In the `wide` run the shared
  path was itself 168 ms faster on the replacement side (mostly the first action, −146 ms). On the
  9575F run it was 321 ms slower. That is noise of the same order as the effect, in either
  direction, which is exactly why the attributable line exists.
- **§9's per-derivation ratios (~240× for the bridge, ~2,400× and ~3,900× for the two drop-in
  forms) do not survive into a query.** In a real job the per-type cost is
  dominated by `ExpressionEncoder` construction (building serializer/deserializer expression trees),
  which is Spark's own code and identical on both sides. Derivation is the small part. The ratio that
  survives into a job is ~1.6–2×, on a few ms per type.

**The gain is a constant, not a rate.** This is the most important thing to get right about these
numbers, and the easiest to get wrong. The saving is a fixed cost per JVM (universe init + first-type
derivation) plus a small per-*type* term (~1.4 ms per additional type). Neither has a rows or bytes
term in it. So the absolute saving stays flat as data grows and its share of runtime decays to
nothing:

| job duration | ~370 ms as a share |
|---|---:|
| 5 s (the short driver measured above) | ~7% |
| 30 s | 1.2% |
| 5 min | 0.12% |
| 1 h | 0.010% |
| 10 h | 0.0010% |

A ten-hour query finishes about **a third of a second** earlier — unmeasurable against that job's own
variance, and structurally so: at that scale the time is per-row work in executors, where the derived
encoder produces byte-identical codegen (§8). There is no per-row term for this change to affect.
What the saving *does* scale with is **process count and type count**, not data size: 500 CI test
JVMs each starting a session is ~3 minutes of wall clock returned; a job touching 50 case classes
saves ~70 ms of derivation.

Concretely, do not scale the steady-state column. Reading the `q6` ratio (baseline/replacement
1.043) as real and applying it to a 10 h job would "predict" ~25 minutes *gained*. The sign is not
even stable across runs: here q6 sits at 1.043 and wide at 0.999, the 9575F run put both just below
1 (0.985, 0.966), and the earlier M1 run with 4.1.2 put them at 1.055 and 0.998. That is what a compiler and environment
confound looks like, rather than an effect.

**Who this actually matters for.** A long-running driver amortizes all of it to zero. The population
that feels it is short-lived and many-JVM: CI suites spinning a session per test, notebook/REPL
restarts, per-request or per-batch drivers, and the multi-tenant case in §9d where derivation
contends on a global lock. For a single long-running ETL job, the honest answer is: **you will not
notice, and that is the point** — the correctness and Scala-3 story is the reason to take this, not
throughput.

**How to pitch it, therefore.** Never lead with job runtime. The claim that survives contact with a
committer running it on their own ETL job is: *Scala 3 support with no throughput regression, and
here is the byte-parity evidence* — plus a startup benefit for short-lived and many-JVM workloads.
Pitched as a performance win, the first person to measure a long job finds nothing, and the parity
work loses the credibility it earned.

Reproduce: `./scripts/query-bench.sh 1 5 10` (see [RUNNING.md](RUNNING.md) §3.7). Raw CSV,
per-phase summary and a disclosure header land in `results/<timestamp>-query-sf<SF>/`. The run
cited above was step 5 of `scripts/encoder-bench-pod.sh` and is committed as
[`data/20261130-encoder-bench-runpod-cpu5c-scala390/query-sf1/`](data/20261130-encoder-bench-runpod-cpu5c-scala390/query-sf1/).
Its disclosure says `Git SHA: unknown` because the pod received a `git archive` tarball with no
`.git`. The source was `31e8405`, recorded in the directory's `SOURCE` file.

---

# Part 4 — Migration

## §11. Argument and proposal

> **Operational checklist** (which file, which module, which lines): [UPSTREAMING.md](UPSTREAMING.md) §3. This section is the *argument*; that doc is the *how*.

The migration argument is narrower than "the encoder is faster." The central claim is about the
*derivation*: it is the structural Scala-3 blocker (§1–§3) and a globally-locked bottleneck (§4), and
it can be replaced faithfully (§8) at lower cost (§9). The change is scoped — but, importantly, the
larger part of it is **work Scala 3 forces regardless**, not cost this proposal adds (see below). It is
not "one tidy module"; it is three parts of very different size.

> **Proposal — three parts, in increasing size:**
>
> 1. ~~**De-reflect the `ScalaReflection` object** so it loads on Scala 3.~~ **Already upstream.**
>    The two lines this proposal scoped as its down-payment — `val universe` → `lazy val`, and
>    `encodeFieldNameToIdentifier` → `scala.reflect.NameTransformer.encode` — landed on master as
>    **[SPARK-57548]** on 2026-08-23, together with **[SPARK-58169]** for the session-builder wall
>    (§3b). Both were reached independently, which corroborates the diagnosis but removes the ask:
>    targeting master, **this part is done**, and the proposal is the two parts below.
>    (`findConstructor`'s rarely-hit companion-`apply` fallback still uses the runtime universe
>    upstream; it is *not* reached by ordinary case classes, and is de-reflected in this repo's
>    reference module and proven by `FindConstructorFallbackSpec` — an edge-case follow-up someone
>    may still want to file.)
> 2. **Provide the Scala-3 derivation** — `deriveAgnosticEncoder[T]`, emitting Spark's
>    `AgnosticEncoder` directly at compile time, in either of two drop-in forms: `Mirror`/`inline`
>    or `scala.quoted` (§11b; §11c compares them and recommends the quoted form). One Scala-3-only
>    file either way; the reflective body stays for 2.13. Because the output is the *same* `AgnosticEncoder`, **everything downstream of the
>    encoder — `ExpressionEncoder`, the serializer/deserializer codegen — is untouched.**
> 3. **Change the ~16 `TypeTag` context bounds** in the public encoder-producing signatures
>    (`Encoders`, `SparkSession.implicits`, `ExpressionEncoder.apply`, and the
>    `Dataset`/`functions`/`Aggregator` methods that thread one) from `[T: TypeTag]` to the derived
>    form. These span `sql-api` / `catalyst` / `sql-core`, handled with per-version sources. With the
>    `Mirror` form the call site in `ExpressionEncoder.apply[T]()` needs a `Mirror.Of[T]` bound; the
>    `scala.quoted` form needs none.

**Part 3 is not cost this proposal introduces — it is inherent to Scala 3.** `TypeTag` is a
scala-reflect construct that does not exist on Scala 3, so *any* Scala-3 build of those APIs must drop
it from the signatures regardless of how encoders are derived. What this proposal uniquely supplies is
the thing the rewritten signatures derive *into*; without it you remove `TypeTag` and have **nothing**
to replace the derivation — which is exactly why encoders are *the* structural blocker (§1–§3), not one
among many. So the honest framing is "we supply the missing derivation that the inevitable signature
change needs," not "we add the change."

There is a design lever for how contained Part 3 is, and it is Spark's call:
(a) per-version source directories (`scala-2.13` / `scala-3`) in each affected module — the standard
cross-build mechanism Spark already uses; or (b) move the bound from `[T: TypeTag]` to `[T: Encoder]`
uniformly, keeping the call sites single-source and isolating all version-specific code to the
*materialization* of the `Encoder` (reflection-derive on 2.13, compile-time derive on 3). (b) is cleaner
but a larger API-shape decision; either is bounded and enumerable.

The end-user `Dataset` *usage* surface is unchanged — `spark.createDataset(seq)`, `ds.map(f)`, `as[T]`
all keep compiling; what changes is the implicit derivation mechanism behind the context bound, not the
call. Spark Connect's wire protocol is unaffected — it already uses `AgnosticEncoder` as its interchange
shape, which the macro produces from `T` exactly as `encoderFor` does. Frameless's `TypedEncoder`
continues to work on 2.13 and could port to Scala 3 by delegating to the macro.

**Target Scala version: the 3.9 LTS.** A Scala-3 Spark should ship on a long-term-support line, and
the proposal targets 3.9 (3.9.0, 2026-09-03), not the older 3.3 LTS. This repo builds and tests on
3.9.0. On 3.9.0 the full suite passes, and so does the master probe: 134/134 parity checks, plus a
stock session and typed workloads with no patch. 3.9 ships the new standard library introduced in
3.8. So scala/scala3#25896 (§3) applies to it: on the LTS Spark would actually adopt, the Scala 2
runtime universe cannot initialize. On 3.3, which still runs on the 2.13 standard library, the
universe initializes, but Scala 3 still never synthesizes a `TypeTag`, so `encoderFor` has nothing to
derive from on either line. The open scala-3 build profile ([SPARK-58200]) currently pins 3.3.8.
Proposing 3.9 there is a version choice, separate from this proposal, but the derivation is what
makes 3.9 viable.

The migration is therefore incremental rather than coordinated: the de-reflection (1) has already
landed on its own ([SPARK-57548], master); ship the derivation (2) into the Scala-3 cross-build's
already-changing signatures (3); and the
per-user cross-version workarounds disappear one user at a time.

## §11b. Concrete mapping: one file upstream

**The artifact upstream takes is a single self-contained file**, and it exists in two forms in
`encoder-spark`: `AgnosticDerivation.scala` (`Mirror`/`inline`, ~280 code lines) and
`QuotedAgnosticDerivation.scala` (`scala.quoted`, ~355 code lines).
Each one's entire dependency surface is Spark's own `AgnosticEncoder` model plus the Scala/JDK
standard library (`scala.compiletime`/`deriving.Mirror` or `scala.quoted`, and `reflect.ClassTag`).
Neither contains **any ProtoCatalyst types** — no `ProtoEncoder`, no `ProtoType`, no bridge. Rename
the package of either and it is the reflection-free `encoderFor`; the `dropInGuard` build module
does exactly that on every compile, on a Spark-only classpath. There is no IR to adopt. Which form
is proposed is open; §11c compares them and recommends the quoted one.

The mapping below shows how the repo's *production* path (a two-layer IR) **collapses** to that
single file, in either form. The two layers exist in-repo only because `ProtoEncoder`/`ProtoType` is engine-independent and
also targets non-Spark backends; inside Spark there is no second backend, so the bridge's whole job —
re-splitting what `ProtoType` normalized away — disappears. The mapping is deliberately narrow: it
replaces the *derivation* and de-reflects the `ScalaReflection` object, and **reuses everything
downstream of `AgnosticEncoder` unchanged** (rather than replacing `ExpressionEncoder`):

| This project | Replaces / touches in Spark | Role |
|---|---|---|
| `ProtoEncoder.derived[T]` (Scala 3 `Mirror`/`inline`) | the type-analysis half of `ScalaReflection.encoderFor[T]` | compile-time type → IR |
| `AgnosticEncoderBridge.toAgnostic` | the node-building half of `encoderFor` | lower IR → Spark's `AgnosticEncoder` |
| *(unchanged)* | `ExpressionEncoder`, `Serializer`/`DeserializerBuildHelper`, whole-stage codegen | downstream — no reflective *derivation*; the small `ScalaReflection` utilities it calls are de-reflected separately (§2, §3) |
| `lazy val universe`; `NameTransformer.encode` (2-line down-payment) | the eager `val universe` + the `encodeFieldNameToIdentifier` utility in `ScalaReflection` | de-poison the object for Scala 3 (§3); `findConstructor`'s fallback is de-reflected separately (Java reflection) as an edge-case follow-up |

**One layer upstream, not two.** The first two rows are split only because this project is *out of
tree*: `ProtoEncoder`/`ProtoType` is an engine-independent IR (it also targets non-Spark backends)
and `AgnosticEncoderBridge` lowers it to Spark. Inside Spark there is no second backend and no reason
for a second IR — **`AgnosticEncoder` already *is* Spark's reflection-free encoder description**. So
the upstream `deriveAgnosticEncoder[T]` is a *single* compile-time derivation (either form) that
emits `AgnosticEncoder` nodes directly, collapsing `ProtoType` + bridge into one pass. This is strictly *simpler* than the
in-repo code, not an extra step: the bridge only exists to recover what `ProtoType` normalized away —
re-splitting `BigInt`/`BigDecimal`, `UUID`/`String`, `Array`/`Seq` via `clsTag`, and overriding
nullability back to Spark's `EncoderField(name, enc, enc.nullable)` rule. Deriving `AgnosticEncoder`
straight from the type (its `Mirror`, or its `TypeRepr`) never discards that information, so all of
that recovery disappears. Spark inherits one new file that maps 1:1 onto `encoderFor` — not a new
type system. The reusable IP is the *derivation algorithm* (the compile-time walk over the type —
in the `Mirror` form, the inline-given that composes case-class elements — cycle handling,
decimal/temporal defaults); only its output target changes.

This collapsed form is implemented and validated in-repo, twice, not just argued: `AgnosticDerivation`
(`Mirror`/`inline`) and `QuotedAgnosticDerivation` (`scala.quoted`), both in `encoder-spark`, each
provide `deriveAgnosticEncoder[T]`, which emits Spark's `AgnosticEncoder` directly — no `ProtoType`,
no bridge. `AgnosticDerivationSpec` and `QuotedAgnosticDerivationSpec` check their output against the
**same** Scala-2.13 goldens (`ScalaReflection.encoderFor`) that the two-layer bridge passes in §8,
across the full corpus (primitives boxed/unboxed, decimals, temporal, `Option`, collections, `Map`,
nested products, tuples, tuple-of-case-class) plus the Scala-3 enum and extension types. The quoted
form matches all 22 structural goldens. The `Mirror` form matches 20 of them; the other two
(`scala.Enumeration` and value-class fields) it rejects at compile time, a limit of the `Mirror`
model (§11c). Wherever both derive, they emit `==` encoders. Both also take the one improvement the
out-of-tree runtime bridge cannot: a data-carrying ADT (§7) is rejected at **compile time**
(`scala.compiletime.error` in the `Mirror` form, `report.errorAndAbort` in the quoted one), not at
invocation. Either file is the artifact a `spark-sql-encoder-3` module would ship in place of
`encoderFor`.

The step-by-step checklist (which file goes in which Spark module, the call site in
`ExpressionEncoder.apply[T]()`, the `TypeTag` bounds, and the validation against Spark's own suites)
is in [UPSTREAMING.md](UPSTREAMING.md) §3. Of its five steps, the de-reflection of `ScalaReflection`
is already upstream ([SPARK-57548], [SPARK-58169]), and `findConstructor`'s companion-`apply`
fallback is an edge-case follow-up done in this repo's reference patch.

A reflection-free path also moves failures earlier: a type `deriveAgnosticEncoder` cannot derive is
a **compile error** rather than a runtime exception from `encoderFor`. That includes a type Spark's
`AgnosticEncoder` model cannot represent (a data-carrying ADT, §7), which both drop-in forms
reject at compile time. Only the repo's two-layer path rejects it at runtime: `ProtoEncoder` derives the sum type, and the bridge then throws `IllegalArgumentException`
at invocation. (Earlier integration sketches that routed through a bespoke
`InlineRowSerializer` instead of Spark's `AgnosticEncoder` are superseded by the bridge approach above.)

## §11c. Two compile-time designs: `Mirror`/`inline` vs `scala.quoted`

Scala 3 has two reflection-free ways to write the derivation, and §11b's two drop-in files are one
of each. `AgnosticDerivation` is the **`Mirror`/`inline`** form: implicit resolution over leaf
`given`s. `QuotedAgnosticDerivation` is a **`scala.quoted` macro** that walks `TypeRepr` at compile
time. It is a case-for-case transliteration of `encoderFor(tpe, seenTypeSet, path)`: Spark's order, Spark's
`<:<` dispatch, Spark's error classes. Both are single dependency-free files under the same
`dropInGuard` build check. Both emit identical `AgnosticEncoder` trees and allocate identical bytes
at run time: 1,056 B per 16-field `Lineitem`, against 63,250 B for Spark's reflective derivation.

An audit against an extended corpus (21 Spark structural goldens, up from 14, plus 23 `UnsafeRow`
byte goldens; 22 and 24 since `LocalTime` joined) found gaps in the `Mirror` form. Most were fixed:
- **Fixed:** `Seq`/`Set`/`Map` subtypes (`IndexedSeq`, `ArrayBuffer`, `ListSet`, …), the Spark
  leaves (`Decimal`, `CalendarInterval`, `LocalTime`, `VariantVal`, `Geometry`/`Geography`, `Row`),
  Java enums, Java-keyword field names (now a compile error with Spark's error class), and a decode
  failure on sealed families of case objects. Enums and case objects now decode through a generated
  value table, with no reflection at all.
- **Fixed later (2026-12-29):** case classes that are UDTs, outer pointers of member classes,
  digit-led field names, and the width limit (about 28 fields at the default `-Xmax-inlines`).
- **Limits of the model, still open:** `scala.Enumeration`, value classes and UDTs that are not case
  classes (MLlib's `Vector`) are rejected at compile time, and a recursive type is rejected with a
  generic message. A `Mirror` cannot see type prefixes or value-class underlying fields, so these
  need a type walk.
- **The quoted form** matches all 22 structural and all 24 byte goldens, round-trips through Spark's
  real ser/deser, and reports Spark's own run-time rejections at compile time with the walked type
  path. A later review fixed value classes held as type arguments, MLlib vectors, and the JVM method
  size limit on wide nested types ([DERIVATION_COMPARISON §1b](DERIVATION_COMPARISON.md)).

Benchmarks on the cited pod (RunPod `cpu5c`, EPYC 4564P; Spark 4.3.0, Scala 3.9.0), single-threaded
`Lineitem`: Spark 4,767 ops/s, Mirror 11.5 M (2,410×), quoted 18.4 M (3,850×). The quoted form is
faster on every run so far (on the EPYC 9575F, 6,190× against 3,950× on a quiet host). It also
compiles in under half the Mirror form's `scalac` time per type (~5.4 vs ~12 ms warm), with ~10%
less bytecode per call site (re-measured after the 2026-12-29 fixes; the timings predate them).

**The quoted form is the stronger upstream candidate:** it matches Spark everywhere the corpus
looks, its failures are Spark's, and it costs less on both axes. The `Mirror` form remains the
simpler alternative (fewer lines, ordinary implicit resolution); which form is proposed upstream is
still open. Full audit, tables and caveats: [`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md).

**Both forms hold on Spark master.** The stock nightly `5.0.0-20261127.012411-103` carries
[SPARK-57548] and [SPARK-58169], with no ProtoCatalyst patch. On it:
- both files compile under Spark's package with `-Werror`;
- both match the goldens written by **master's own** reflective `encoderFor` (same commit),
  structurally and byte for byte (134/134);
- both drive typed `groupByKey`, `joinWith` and parquet workloads from a Scala 3 process.

Master's reflective `encoderFor` agrees with 4.3.0's on every corpus type, structurally and byte for
byte ([`tools/master-goldens/`](../../tools/master-goldens/README.md)). Against 4.1.2 the bytes were
identical too, and the structure differed only in `LocalTime`: the leaf became
`LocalTimeEncoder(precision)`, with `DEFAULT_LOCAL_TIME_ENCODER` = precision 6. Both drop-ins name
that default directly ([`tools/master-probe/`](../../tools/master-probe/README.md)).
`MasterGoldenDriftSpec` fails on any difference between the release and master golden sets.

## §12. What this unlocks — and what it doesn't

**Unlocks.** Spark can begin publishing Scala 3 artifacts for the typed API; the community can use
Scala 3 language features (enums, opaque types, better inlining) in `Dataset` code; and the global
derivation lock and the per-JVM reflection cold-start go away. It also clears the *first* of the
**Spark Connect client**'s native-image blockers — the realistic near-term AOT target (≈6 client-side
blockers in total, the remainder individually tractable; inventory in [`AOT_ROADMAP.md`](AOT_ROADMAP.md)).
That is "moves within reach," not "done."

**End-state vs. transitional.** The two-line de-reflected `ScalaReflection` (§3) is *transitional
scaffolding*: it exists only to run Scala-3-derived encoders against Spark's stock **2.13** jars
without forking. A Scala-3 Spark has no such object to patch — `scala.reflect.runtime.universe` is not
on the classpath, so `encoderFor`'s reflective body is *replaced* by the macro, and its two
non-derivation utilities relocate (`encodeFieldNameToIdentifier` is pure identifier mangling →
`NameTransformer`; `findConstructor` is *Java* reflection) — the `ScalaReflection` object is then
deleted. So the migration does not "patch Spark"; its end-state *removes* the object, fully decoupling
the typed pipeline from **Scala runtime** reflection. The scope of that decoupling is exactly that
much: *Java* reflection and Janino runtime codegen remain on the execution path.

**Does not unlock.** Removing those — the path to a native-image binary — is a separate, much larger
track. The encoder is one of ~15 native-image blockers in Spark 4.1 (`AOT_ROADMAP.md` §3); the
structural one, Catalyst whole-stage codegen via Janino, is untouched here and has **no** drop-in
workaround (interpreted-only is 3–10× slower; a compile-time-codegen rewrite is typed-query-only and
hits a hard cliff on dynamic SQL; a Truffle re-expression is research-grade). So full-Spark
native-image is **not** a near-term outcome of this work, and the report does not claim it. Likewise,
capturing the per-row *serializer* advantage (§10) inside Spark core would require replacing that same
codegen. This report's claim is bounded: the *derivation* is the Scala-3 blocker, and replacing it is
narrow in scope, faithful, and low-cost — the AOT/native gains are downstream and separately scoped.

## §12b. Related work

**Compile-time encoders for Spark.** Frameless's `TypedEncoder` is the closest prior art: a
type-class–based, compile-time derivation of Spark encoders that backs a type-safe `TypedDataset`
API. Two differences matter here. First, Frameless is built on Scala 2 with shapeless `Generic`, so it
does not address — and cannot itself run on — the Scala-3 blocker; it is gated on a Scala 3 port
rather than enabling one. Second, it sits *beside* Spark: it derives a `TypedEncoder` that ultimately
produces a stock `ExpressionEncoder`, layering safety on top of the reflective machinery rather than
replacing it. This work instead targets the upstream derivation seam (`encoderFor`) directly, is
Scala-3 native, and proposes the in-tree change that would also let Frameless drop its own derivation
and delegate (§11).

**Generic-derivation mechanisms.** The derivation uses Scala 3's own metaprogramming directly —
`scala.deriving.Mirror` with `inline`/`summonInline` in one form, `scala.quoted` in the other — not
a derivation library such as Magnolia or shapeless-3 (both of which abstract derivation across
Scala versions behind one API). That is deliberate: the derivation must map onto Spark's *exact*
`AgnosticEncoder` node set — re-splitting `BigInt`/`BigDecimal`, recovering `ClassTag` leaves,
matching Spark's `EncoderField` nullability rule (§6) — and a thin hand-written walk keeps that
mapping explicit and dependency-free. The reusable IP is the walk itself
(§11b), not a new abstraction layer over it.

**Spark's reflection-free seam.** `AgnosticEncoder` — the pure-ADT encoder description this work
targets — exists precisely to decouple the encoder *description* from reflective derivation, and is
what makes Spark Connect's "derive on the client, ship the ADT, deserialize on the server" model
possible (§9b, §9d). This report is a direct continuation of that decoupling: Spark already built the
reflection-free *downstream*; what is missing is a reflection-free *front end* so the seam is reachable
without a `TypeTag`. Spark Connect is therefore both the strongest evidence that the seam is real and
the first concrete beneficiary — a native-image Connect client (§12).

**Scala 3 migration of Spark.** Cross-building Spark for Scala 3 has been a standing community goal,
and the typed-encoder derivation is the structural obstacle repeatedly identified; the rest of the
`TypeTag`/reflection surface is mechanical (§2). This report scopes the problem to exactly that
obstacle and shows it is removable, rather than attempting the whole port.

**AOT / native-image.** Eliminating runtime reflection is the precondition for GraalVM `native-image`
and the broader ahead-of-time push in the JVM ecosystem (framework-level AOT in Quarkus, Spring, and
similar). Removing reflective derivation is one such step for Spark's typed API — necessary but not
sufficient, since Catalyst's Janino whole-stage codegen remains (§12). The wider blocker inventory is
in [`AOT_ROADMAP.md`](AOT_ROADMAP.md).

## §13. Future work

- **Cross-architecture benchmark sweep** (Graviton/Intel): every §9–§10b and §11c figure is now
  from one quiet x86 host (AMD EPYC 4564P, Spark 4.3.0, Scala 3.9.0). Two runs on an AMD EPYC 9575F
  and an earlier Apple M1 run (Spark 4.1.2) gave the same orderings (bridge 232× here, 276× on the
  9575F, 389× on the M1). The single-threaded ratios agree across these hosts to within a factor of
  two. The 8-thread ratios do not: they range from ~6,000× to ~74,000× with the CPU's memory
  bandwidth and lock-handoff cost (§9). A wider sweep would map that range rather than pin one
  number. The sweep tooling is in place (`RUNNING.md` §3.10). The TPC-H per-row suites (§10) have
  not been re-run on 4.3.0.
- **Tail of the type surface**: the faithful Scala subset is now complete through tuple-of-case-class
  (§8), and the bridge adds the beyond-Spark extensions UUID/OffsetDateTime/ZonedDateTime as
  String-backed `TransformingEncoder`s (§7). What remains for the bridge is *out of scope*: Java-bean and Java-enum
  inference (`JavaTypeInference`, Java reflection — already works on Scala 3), UDTs, and types with no
  working Spark counterpart to match against — `java.util.Date`, and `LocalTime` for the bridge:
  Spark *derives* a `LocalTimeEncoder`, but its `ExpressionEncoder` rejects `TimeType` at
  serializer-construction time (`[UNSUPPORTED_TIME_TYPE]`) unless the internal
  `spark.sql.timeType.enabled` is set. (The drop-ins do cover `LocalTime`, against goldens generated
  with that flag on: the `Timed` corpus type.)
- **Upstream**: the single-file drop-in the upstream module would ship is now built and
  golden-verified in both forms (`AgnosticDerivation`, `QuotedAgnosticDerivation`; §11b, §11c), and
  both compile on Spark master with only the package renamed. The remaining step is to compile the
  chosen form *inside* a Scala-3 build of
  `spark-sql-api` (rather than against the 2.13 jars via `for3Use2_13`) and run the typed-`Dataset`
  test suite — the definitive end-to-end validation that §3's wall is the last derivation-side
  obstacle. (Scoping note: `spark-sql-api`'s encoder closure couples through `DataType` to the SQL
  parser and json4s, so compiling the whole module on Scala 3 is a larger task than the encoder
  derivation itself.)

[SPARK-57548]: https://github.com/apache/spark/pull/57303
[SPARK-58169]: https://github.com/apache/spark/pull/57302
[SPARK-58166]: https://github.com/apache/spark/pull/57296
[SPARK-58200]: https://github.com/apache/spark/pull/57343
