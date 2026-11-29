# Migrating to Spark — a concrete checklist

A step-by-step for actually upstreaming this: *what file you take, where it goes, what lines you
change.* The argument for *why* is [REPORT §11/§11b](REPORT.md); this is the operational version.

Module/package facts below are verified against the Spark 4.3.0 jars this repo builds on (`AgnosticEncoder`
and `ScalaReflection` are in `sql-api`; `ExpressionEncoder` is in `catalyst`). Exact source-directory
conventions for a Scala-3 build are Spark's to decide; everything else is concrete.

> **Prerequisite.** This is the *encoder-derivation* piece of a Scala-3 Spark, not a whole Scala-3 port.
> It assumes Spark is being cross-built for Scala 3 (the broader effort); encoders are *the* structural
> derivation blocker, and this is the piece that unblocks it.
>
> **Target Scala version: the 3.9 LTS.** The drop-in files are built and tested on 3.9.0, against both
> 4.3.0 and the master nightly. The open scala-3 profile ([SPARK-58200]) currently pins 3.3.8; the
> reasons for 3.9 are in [REPORT §11](REPORT.md).

## What you take — and what you don't

- **Take: one file** —
  [`encoder-spark/…/AgnosticDerivation.scala`](../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/AgnosticDerivation.scala).
  Its entire dependency surface is Spark's own encoder model (`AgnosticEncoder`, `AgnosticEncoders.*`,
  `Codec`, `DecimalType`, `Metadata`) plus the Scala standard library
  (`scala.compiletime`/`deriving.Mirror`/`reflect.ClassTag`). **Zero `protocatalyst` types.**
- **Do *not* take:** `ProtoEncoder`/`ProtoType`, `AgnosticEncoderBridge`, `SparkTypeMapping` (the repo's
  engine-independent IR + its bridge — they exist only because the IR also targets non-Spark backends),
  nor the per-row serializers (`UnsafeRowSerializer`, the `arrow/*` ser/deser — separate work, REPORT §10).

---

## Step 1 — drop the file into `sql-api`

Place `AgnosticDerivation.scala` in the **`sql-api`** module (where `AgnosticEncoder` already lives),
package **`org.apache.spark.sql.catalyst.encoders`**, as a **Scala-3-only** source. The *only* edit to
the file is its package line:

```diff
- package protocatalyst.encoder.spark
+ package org.apache.spark.sql.catalyst.encoders
```

That this file compiles as a member of `org.apache.spark.sql.catalyst.encoders` is checked on every
build of this repo (the `dropInGuard` module in `build.sbt` does exactly this rename and compiles the
result against the real `spark-catalyst` jar, on a classpath with nothing but Spark and the Scala/JDK
standard library, so any `protocatalyst.*` reference fails the build). The same rename compiles
against Spark master (`5.0.0-20261127.012411-103`, `-Werror`), and on master the file matches the
whole parity corpus byte for byte (`tools/master-probe/`). The `LocalTime` leaf is
`DEFAULT_LOCAL_TIME_ENCODER`, which exists on 4.3.0 and on master (4.1.x had a `LocalTimeEncoder`
object instead). The same applies to `QuotedAgnosticDerivation.scala`, the alternative candidate (REPORT §11c). The Mirror form's entry
point:

```scala
inline def deriveAgnosticEncoder[T](using m: Mirror.Of[T]): AgnosticEncoder[T]
```

## Step 2 — call it from `ExpressionEncoder.apply[T]()` (`catalyst`)

Today `ExpressionEncoder.apply[T: TypeTag]()` builds the encoder via `ScalaReflection.encoderFor[T]`.
On the Scala 3 build, call the derivation instead — through the existing no-`TypeTag` overload
`ExpressionEncoder.apply(enc: AgnosticEncoder[T])`, which is the seam:

```scala
// Scala 3 build:
import org.apache.spark.sql.catalyst.encoders.AgnosticDerivation.{deriveAgnosticEncoder, given}

inline def apply[T](using Mirror.Of[T]): ExpressionEncoder[T] =   // inline: T must be concrete at the call site
  ExpressionEncoder(deriveAgnosticEncoder[T])     // was: ExpressionEncoder(ScalaReflection.encoderFor[T])
// Scala 2.13 build: unchanged (ScalaReflection.encoderFor).
```

Same return type, same downstream (`Serializer`/`DeserializerBuildHelper`, whole-stage codegen, Spark
Connect) — they already consume `AgnosticEncoder`.

## Step 3 — de-reflect `ScalaReflection` (`sql-api`) — **already upstream**

> **Status (2026-08-23): done on master, not by us.** These two lines landed as
> **[SPARK-57548](https://github.com/apache/spark/pull/57303)** (`7df3ac405cf7`), and the companion
> `SparkSession` wall as **[SPARK-58169](https://github.com/apache/spark/pull/57302)**. Both were
> arrived at independently — same file, same two lines. **Targeting master, this step is complete
> and is no longer part of the ask.** Both first shipped in **Spark 4.3.0**, which this repo builds
> on. It remains documented because (a) 4.1.x and 4.2.x still carry the reflective code, and (b) it
> is the diagnosis the rest of the migration rests on. See
> [UPSTREAM_SESSION_BUILDER.md](UPSTREAM_SESSION_BUILDER.md).

Kept for the record — this was scoped as the down-payment PR before it landed upstream. **The change
is two lines.** Reference diff:
[`spark-reflection-patch/…/ScalaReflection.scala`](../../spark-reflection-patch/src/main/scala/org/apache/spark/sql/catalyst/ScalaReflection.scala)
(changes marked `PROTOCATALYST PATCH (1/2)` / `(2/2)`):

1. **`val universe` → `lazy val universe`.** Stops the object's `<clinit>` from forcing
   `scala.reflect.runtime.universe`, so merely *touching* `ScalaReflection` from Scala 3 no longer
   crashes (#25896). On its own this only *moves* the crash — see (2).
2. **`encodeFieldNameToIdentifier(name)` → `scala.reflect.NameTransformer.encode(name)`** — identical
   identifier mangling, from scala-library, no runtime reflection. This is the one the ser/deser hot path
   actually calls (`Invoke.encodedFunctionName`, for every String/object field) and which itself forces
   the universe in stock Spark — so without it, `lazy` alone still crashes on the first serialize.

Together (1)+(2) are the proven minimum: the in-repo `ExecutionWallSpec` runs Spark's *2.13*
`ScalaReflection` from a Scala 3 process and round-trips the whole §8 corpus on exactly these two lines.

**Scope note — `lazy val` is a cross-version accommodation, not a native-Scala-3 need.** `universe`
matters only where it *exists* — the **2.13** object, including when Spark's 2.13 jars are consumed from
a Scala 3 process (the `CrossVersion.for3Use2_13` interop available *today*, before Spark itself
cross-builds). On a **native Scala-3 build it is moot**: `universe` — and `encoderFor`/`schemaFor`, which
are `TypeTag`-based — live only in the 2.13 source set, so the Scala-3 `ScalaReflection` has no
`universe` field to force. Change (2) (`NameTransformer`) is the one that's intrinsically required, since
that utility survives on the Scala-3 build. Both are behavior-preserving on 2.13.

### Separate follow-up — `findConstructor`'s reflection fallback (not in the 2-line patch)

`findConstructor` (the deserialization-side instantiation helper used by `NewInstance`) has a primary
path that is already pure Java reflection (`ConstructorUtils.getMatchingAccessibleConstructor`) and a
`None` fallback that, in stock Spark, uses the runtime universe (`mirror.staticClass(...).companion` +
`universe.TermName("apply")`) to find a companion-object `apply`. Ordinary case classes resolve via the
Java primary path and never reach it (which is why the 2-line patch suffices and the test corpus proves
it honestly); the fallback only matters for **private-constructor / companion-`apply` "smart
constructor" types**.

**This follow-up is now implemented in the reference patch** (`PROTOCATALYST PATCH (follow-up)`): the
`None` branch is reimplemented with Java reflection — `Class.forName(cls.getName + "$").MODULE$` for the
companion instance and `MethodUtils.getMatchingAccessibleMethod(companionClass, "apply", paramTypes)` for
the method (the `apply`-method analogue of the `getMatchingAccessibleConstructor` already used on the
primary path, with the same assignment-compatible/boxing matching) — removing the *last* runtime-universe
use. `FindConstructorFallbackSpec` drives the fallback directly from a Scala 3 process and confirms it
resolves a companion `apply` (and that a matching constructor still wins over it). It stays independent
of both headline pieces — it isn't the #25896 wall, and `AgnosticDerivation` never calls it — so it can
land separately from the 2-line down-payment.

### Separate follow-up — `SparkSession.lookupCompanion` (`sql-api`), the session wall — **already upstream**

> **Status: fixed on master by [SPARK-58169](https://github.com/apache/spark/pull/57302)**, using the
> same `MODULE$` read described below (via a new `SparkClassUtils.getCompanionObject` helper). First
> released in 4.3.0; still present in 4.1.x and 4.2.x. What remains open upstream is only the misleading error message this problem
> produced — see [UPSTREAM_SESSION_BUILDER.md](UPSTREAM_SESSION_BUILDER.md) §4.

Independent of everything encoder-related, and **hit before any of it**: `SparkSession.builder()`
resolves the Classic/Connect implementation through `scala.reflect.runtime.currentMirror`
([REPORT §3b](REPORT.md#3b-a-second-wall-upstream-of-the-first-sparksessionbuilder)), so a Scala 3
process cannot create a session at all. Worse, `DEFAULT_COMPANION` catches the failure with `Try` —
`FatalError` is `NonFatal` — and rethrows it as *"Cannot find a SparkSession implementation on the
Classpath"*, which sends the reporter after a phantom classpath bug.

Reference diff:
[`spark-reflection-patch/…/SparkSession.scala`](../../spark-reflection-patch/src/main/scala/org/apache/spark/sql/SparkSession.scala)
(`PROTOCATALYST PATCH (SparkSession wall)`). The body becomes a static-field read, since a Scala
`object` instance *is* `MODULE$`:

```scala
SparkClassUtils.classForName(name)          // keep: a genuinely absent impl must still fail here
SparkClassUtils.classForName(name + "$")
  .getField("MODULE$").get(null).asInstanceOf[SparkSessionCompanion]
```

Behaviour-preserving on 2.13 (same instance, same failure mode when the implementation is absent),
and it is what makes a Scala 3 driver possible: `SparkSessionWallSpec` builds a session through the
**stock** entry point from Scala 3 and runs a typed `Dataset` query on it. Like the `ScalaReflection`
items this is transitional — a native Scala-3 `sql-api` would not write the mirror version in the
first place — but on the road there, any Scala-3-on-2.13-jars experiment needs it, so it is worth
landing on its own. Small, self-contained, and it removes a genuinely misleading error message for
everyone.

## Step 4 — drop the `~16` `TypeTag` bounds (`sql-api` / `catalyst` / `sql-core`)

`TypeTag` is a scala-reflect construct that does not exist on Scala 3, so the public encoder-producing
signatures that carry `[T: TypeTag]` must change *regardless of how encoders are derived* — this is
Scala-3-inherent, not added by Steps 1–2. Enumerate them in Spark's tree:

```bash
grep -rn "TypeTag" sql/api sql/catalyst sql/core | grep -i "encoder\|product\|Encoders\|implicits"
```

They are roughly: `Encoders.*`, `SparkSession.implicits`/`SQLImplicits`, `ExpressionEncoder.apply`, and
the `Dataset`/`functions`/`Aggregator`/`KeyValueGroupedDataset` methods that thread one. Replace
`[T: TypeTag]` with the derived form — either per-version source directories, or by moving the bound to
`[T: Encoder]` uniformly so the call sites stay single-source (the version-specific code then lives only
in how the `Encoder` is materialized). See [REPORT §11](REPORT.md) for that design lever. The end-user
`Dataset` usage surface (`spark.createDataset`, `ds.map`, `as[T]`) is unchanged.

## Step 5 — validate against Spark's own tests

On the Scala 3 build:

```bash
build/sbt "catalyst/testOnly *Encoder*"   # Spark's existing encoder suite
# … plus the typed-Dataset suite — the definitive proof Step 3's wall was the last derivation obstacle.
```

These are Spark's *own* tests; passing them is the bar. (In this repo the same property is checked by
`AgnosticDerivationSpec` — the derived encoder is structurally identical to goldens generated from
Spark's reflective `ScalaReflection.encoderFor` — and `ExecutionWallSpec`, which round-trips real values
through Spark's unmodified ser/deser codegen driving `deriveAgnosticEncoder[T]` **directly** — i.e.
exactly how `Dataset[T]` uses an encoder: `ExpressionEncoder(enc).resolveAndBind().createSerializer()`
/ `createDeserializer()`.)

---

## At a glance

| Change | Spark module | Size |
|---|---|---|
| Add `AgnosticDerivation.scala` (rename package only) | `sql-api` | one file (~210 lines) |
| Wire `ExpressionEncoder.apply[T]()` → `deriveAgnosticEncoder[T]` (Scala 3) | `catalyst` | a few lines |
| ~~De-reflect `ScalaReflection` (#25896)~~ — **upstream: [SPARK-57548]** | `sql-api` | 2 lines, already landed on master |
| Drop the `~16` `TypeTag` bounds (forced by Scala 3) | `sql-api` / `catalyst` / `sql-core` | enumerable |
| *(separate follow-up)* de-reflect `findConstructor`'s `apply` fallback — edge-case, **implemented + tested** | `sql-api` | small, Java-reflection |
| ~~*(follow-up)* de-reflect `SparkSession.lookupCompanion`~~ — **upstream: [SPARK-58169]** | `sql-api` | already landed on master |

With the de-reflection now upstream, **what is unique to this proposal is the derivation itself** —
one file in `sql-api` plus its call site in `catalyst`. The `TypeTag` spread is the part Scala 3
forces regardless, and the walls that used to sit in front of both are gone on master.

[SPARK-57548]: https://github.com/apache/spark/pull/57303
[SPARK-58169]: https://github.com/apache/spark/pull/57302
[SPARK-58200]: https://github.com/apache/spark/pull/57343
