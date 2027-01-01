# Upstreaming — state, position, checklist

**In plain terms.** "Upstreaming" means getting this work into Apache Spark itself. The proposal is
one source file that builds Spark's encoders at compile time instead of with Scala 2 runtime
reflection, which a Scala 3 Spark cannot use. Some related fixes were already merged into Spark by
someone else, so this document records what is already in Spark, what is left to propose, and the
exact steps. Unfamiliar terms are in the [glossary](GLOSSARY.md).

The single doc for how this work goes to Apache Spark: what is already upstream (§1), the position
this project takes (§2), the step-by-step checklist — *what file you take, where it goes, what lines
you change* (§3), and the small issues still worth filing (§4). The argument for *why* is
[REPORT §11/§11b](REPORT.md); this is the operational version.

The upstream picture changed materially on **2026-08-23**: the de-reflection this project was going
to ask for landed on master that day, independently, so most of what used to be the ask is done.

**Bottom line:** we target master; nothing needs backporting; what is unique to this proposal is the
derivation itself (§3), in either of its two implementations. One small issue is still worth filing on its own, plus an optional
edge-case follow-up (§4). Read §1 before filing anything.

---

## §1. Upstream state

Verified 2026-08-23:

| Piece | master (5.0.0-SNAPSHOT) | branch-4.1 (4.1.4-SNAPSHOT) |
|---|---|---|
| `SparkSession.lookupCompanion` uses `scala.reflect.runtime.currentMirror` | **fixed** — SPARK-58169 | **still reflective** |
| `ScalaReflection` eager `val universe` + `TermName` mangling | **fixed** — SPARK-57548 | **still eager** |
| `DEFAULT_COMPANION` swallows the failure cause | **unfixed** | unfixed |

Both fixes first shipped in **Spark 4.3.0** (2026-10-27), which this repo builds on; 4.1.x and 4.2.x
(through 4.1.4 and 4.2.1) still have both walls. `DEFAULT_COMPANION` is still unfixed in 4.3.0 and on
the 2026-11-27 master nightly (§4).

Landed on master, both on 2026-08-23, both by Emil Ejbyfeldt:

- **[SPARK-58169]** *Use java reflection for finding the SparkSession companions*
  ([PR #57302](https://github.com/apache/spark/pull/57302), `3c9ffb687997`). `lookupCompanion`
  becomes `SparkClassUtils.getCompanionObject(name)`, whose body is
  `classForName(name + "$").getField("MODULE$").get(null)` — the same fix this repo implemented
  independently in `spark-reflection-patch`. Explicitly motivated by scala/scala3#25896.
- **[SPARK-57548]** *Avoid eager `scala.reflect.runtime.universe` initialization in ScalaReflection*
  ([PR #57303](https://github.com/apache/spark/pull/57303), `7df3ac405cf7`). This is the 2-line
  down-payment from Step 3 below, line for line: `val universe` → `lazy val`, and
  `TermName(fieldName).encodedName.toString` → `scala.reflect.NameTransformer.encode(fieldName)`.

**Do not file the de-reflection as new work.** It is done.

The session wall these fixes removed, for the record: from Scala 3.8+ against Spark 4.1.x or 4.2.x,
`SparkSession.builder()` fails because `lookupCompanion` initializes the Scala 2 runtime universe,
which throws `FatalError: class Array does not have a member apply`
([scala/scala3#25896](https://github.com/scala/scala3/issues/25896)). `DEFAULT_COMPANION` swallows
that and reports *"Cannot find a SparkSession implementation on the Classpath"*, though the classpath
is fine. No encoder is involved; any Scala 3 program calling `SparkSession.builder()` fails there
first. Reproduction, stack trace and root cause:
[REPORT §3b](REPORT.md#3b-a-second-wall-upstream-of-the-first-sparksessionbuilder).

Related Scala-3 work now in flight upstream, useful for context when writing to dev@:
[SPARK-58166] `TypeTag` → `ClassTag` on `PhysicalDataType` (merged), [SPARK-58168] `Array[Nothing]`
in `Flatten` (merged), [SPARK-58200] *Add a scala-3 build profile* ([PR #57343](https://github.com/apache/spark/pull/57343), **open**).
That profile pins `scala3.version` 3.3.8, the previous LTS; see §2.

---

## §2. Position — target master, no backports, Scala 3.9 LTS

**Decision: this project targets the latest Spark (master, 5.0.0-SNAPSHOT), with no backports.**

Both fixes are already there, and both first shipped in **4.3.0** (2026-10-27), which the build now
uses. Asking for a 4.1.x or 4.2.x backport would mean spending credibility with
maintainers on a release-management argument — for changes that are, from their side, already done —
right before asking them to consider something much larger (compile-time encoder derivation). The
scarce resource is reviewer attention on the derivation proposal, not access to a released artifact.

What follows from targeting master:

- **The de-reflection is off the ask entirely.** [REPORT §11](REPORT.md) is rescoped: what remains is
  the derivation (one file, either form, plus its call site in `ExpressionEncoder.apply[T]()`) and the `TypeTag`
  bounds that Scala 3 forces regardless. The walls that used to precede both are gone.
- **`spark-reflection-patch` shrank to one change.** While the build was on 4.1.2 it carried both
  fixes so this repo could drive that release from Scala 3. On 4.3.0 both are stock, and the module
  holds only `findConstructor`'s companion-`apply` fallback, which is still reflective in 4.3.0 (an
  edge-case follow-up someone may still file; §4, `FindConstructorFallbackSpec`).
- **Validated (2026-08-23): a Scala 3 driver works on master with no ProtoCatalyst patch** — only
  the two upstream fixes. Run against snapshot `5.0.0-20260823.002322-57`, which predates them, with
  SPARK-58169 + SPARK-57548 re-applied locally to that nightly's own sources
  (`tools/master-probe/apply-upstream-fixes.sh`). With those, `deriveAgnosticEncoder` derives, stock `SparkSession.builder()` returns a Classic session, and a typed
  `filter`/`map`/`collect` pipeline round-trips. **There is no third wall on this path**, and
  `AgnosticDerivation.scala` (the `Mirror` form, then the only one) compiled *unchanged* against
  5.0.0, so the drop-in still applies to master's encoder API. The 2026-11-28 re-run below covers both
  forms. Probe and reproduction: [`tools/master-probe/`](../../tools/master-probe/).
  Caveats at the time: a small workload, and fixes applied to the nightly's sources rather than built
  from master.
- **Re-run unqualified (2026-11-28):** the stock nightly `5.0.0-20261127.012411-103` carries both
  fixes. With nothing applied:
  - both drop-in forms match the goldens master's own reflective `encoderFor` writes, structurally
    and byte for byte (134 checks);
  - `groupByKey`, `joinWith` and parquet round-trips work.

  One encoder-API drift was found and absorbed (`LocalTimeEncoder` became a case class). Details:
  [`tools/master-probe/README.md`](../../tools/master-probe/README.md).
- **Released (2026-10-27):** Spark **4.3.0** is the first release with both fixes; 4.1.4 and 4.2.1
  (October 2026) still have both walls. The build moved to 4.3.0 on 2026-11-28. A Scala 3 driver
  runs on it unpatched (`SparkSessionWallSpec`, `ExecutionWallSpec`), and its reflective
  `encoderFor` matches master's on the whole parity corpus. §4's `DEFAULT_COMPANION` still discards
  the cause in 4.3.0.

**Target Scala version: the 3.9 LTS.** The drop-in files are built and tested on 3.9.0, against both
4.3.0 and the master nightly. The open scala-3 profile ([SPARK-58200]) currently pins 3.3.8; the
reasons for 3.9 are in [REPORT §11](REPORT.md). This is worth raising with the profile's author
before the derivation pitch.

---

## §3. The checklist

Module/package facts below are verified against the Spark 4.3.0 jars this repo builds on (`AgnosticEncoder`
and `ScalaReflection` are in `sql-api`; `ExpressionEncoder` is in `catalyst`). Exact source-directory
conventions for a Scala-3 build are Spark's to decide; everything else is concrete.

> **Prerequisite.** This is the *encoder-derivation* piece of a Scala-3 Spark, not a whole Scala-3 port.
> It assumes Spark is being cross-built for Scala 3 (the broader effort); encoders are *the* structural
> derivation blocker, and this is the piece that unblocks it. Target Scala version: the 3.9 LTS (§2).

### What you take — and what you don't

- **Take: one file**, one of the two implementations of the same derivation:

  | | `scala.quoted` | `Mirror`/`inline` |
  |---|---|---|
  | File | [`QuotedAgnosticDerivation.scala`](../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/QuotedAgnosticDerivation.scala) | [`AgnosticDerivation.scala`](../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/AgnosticDerivation.scala) |
  | Code lines | ~390 | ~320 |
  | Imports beyond Spark's encoder model | `scala.quoted`, `reflect.{ClassTag, NameTransformer}`, `javax.lang.model.SourceVersion` (as Spark uses) | `scala.compiletime`, `deriving.Mirror`, `reflect.ClassTag` |
  | Entry point | `inline def deriveAgnosticEncoder[T]: AgnosticEncoder[T]` | `inline def deriveAgnosticEncoder[T](using Mirror.Of[T]): AgnosticEncoder[T]`, plus `import AgnosticDerivation.given` |

  Both emit the same `AgnosticEncoder` wherever both derive; the quoted form also covers shapes the
  `Mirror` model cannot (`scala.Enumeration`, value classes, MLlib vectors) and raises Spark's own errors
  at compile time. [DERIVATION_COMPARISON.md](DERIVATION_COMPARISON.md) §4 recommends the quoted form;
  which one to propose is still open. The steps below are the same for either. Dependency surface:
  Spark's own encoder model (`AgnosticEncoder`, `AgnosticEncoders.*`, `Codec`, Spark types) plus the
  Scala/JDK standard library. **Zero `protocatalyst` types.**
- **Do *not* take:** `ProtoEncoder`/`ProtoType`, `AgnosticEncoderBridge`, `SparkTypeMapping` (the repo's
  engine-independent IR + its bridge — they exist only because the IR also targets non-Spark backends),
  nor the per-row serializers (`UnsafeRowSerializer`, the `arrow/*` ser/deser — separate work, REPORT §10).

### Step 1 — drop the file into `sql-api`

Place the chosen file in the **`sql-api`** module (where `AgnosticEncoder` already lives),
package **`org.apache.spark.sql.catalyst.encoders`**, as a **Scala-3-only** source. To build
against 4.3.0, the *only* edit to the file is its package line. For Spark master, apply
`tools/spark-master/derivation.patch` instead, which also adds master's UUID and FILE types and rejects what
Spark rejects (Step 5):

```diff
- package protocatalyst.encoder.spark
+ package org.apache.spark.sql.catalyst.encoders
```

That each file compiles as a member of `org.apache.spark.sql.catalyst.encoders` is checked on every
build of this repo (the `dropInGuard` module in `build.sbt` does exactly this rename and compiles the
result against the real `spark-catalyst` jar, on a classpath with nothing but Spark and the Scala/JDK
standard library, so any `protocatalyst.*` reference fails the build). The same rename compiles
against Spark master (`5.0.0-20261127.012411-103`, `-Werror`), and on master both files match the
whole parity corpus byte for byte (`tools/master-probe/`). The `LocalTime` leaf is
`DEFAULT_LOCAL_TIME_ENCODER`, which exists on 4.3.0 and on master (4.1.x had a `LocalTimeEncoder`
object instead).

### Step 2 — call it from `ExpressionEncoder.apply[T]()` (`catalyst`)

Today `ExpressionEncoder.apply[T: TypeTag]()` builds the encoder via `ScalaReflection.encoderFor[T]`.
On the Scala 3 build, call the derivation instead — through the existing no-`TypeTag` overload
`ExpressionEncoder.apply(enc: AgnosticEncoder[T])`, which is the seam:

```scala
// Scala 3 build, scala.quoted form:
import org.apache.spark.sql.catalyst.encoders.QuotedAgnosticDerivation.deriveAgnosticEncoder

inline def apply[T](): ExpressionEncoder[T] =      // inline: T must be concrete at the call site
  ExpressionEncoder(deriveAgnosticEncoder[T])     // was: ExpressionEncoder(ScalaReflection.encoderFor[T])

// Scala 3 build, Mirror form: the same, plus the given leaves and a Mirror bound:
import org.apache.spark.sql.catalyst.encoders.AgnosticDerivation.{deriveAgnosticEncoder, given}

inline def apply[T](using Mirror.Of[T]): ExpressionEncoder[T] =
  ExpressionEncoder(deriveAgnosticEncoder[T])

// Scala 2.13 build: unchanged (ScalaReflection.encoderFor).
```

Same return type, same downstream (`Serializer`/`DeserializerBuildHelper`, whole-stage codegen, Spark
Connect) — they already consume `AgnosticEncoder`.

### Step 3 — de-reflect `ScalaReflection` and `SparkSession` (`sql-api`) — **already upstream**

> **Status: done on master, not by us** — [SPARK-57548] and [SPARK-58169] (§1). **Targeting master,
> this step is complete and is no longer part of the ask.** It remains documented because (a) 4.1.x
> and 4.2.x still carry the reflective code, and (b) it is the diagnosis the rest of the migration
> rests on.

Kept for the record — this was scoped as the down-payment PR before it landed upstream. **The
`ScalaReflection` change is two lines.** Reference diff: the upstream commit `7df3ac405cf7`
([SPARK-57548]); `spark-reflection-patch` carried the same two lines while the build was on 4.1.2.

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

**The session wall** (`SparkSession.lookupCompanion`) is independent of everything encoder-related
and **hit before any of it** (§1, [REPORT §3b](REPORT.md#3b-a-second-wall-upstream-of-the-first-sparksessionbuilder)).
Its fix is a static-field read, since a Scala `object` instance *is* `MODULE$` — SPARK-58169 does it
via a new `SparkClassUtils.getCompanionObject` helper; this repo's version was:

```scala
SparkClassUtils.classForName(name)          // keep: a genuinely absent impl must still fail here
SparkClassUtils.classForName(name + "$")
  .getField("MODULE$").get(null).asInstanceOf[SparkSessionCompanion]
```

Behaviour-preserving on 2.13 (same instance, same failure mode when the implementation is absent),
and it is what makes a Scala 3 driver possible: `SparkSessionWallSpec` builds a session through the
**stock** entry point from Scala 3 and runs a typed `Dataset` query on it. Like the `ScalaReflection`
items this is transitional — a native Scala-3 `sql-api` would not write the mirror version in the
first place — but on the road there, any Scala-3-on-2.13-jars experiment needs it. What remains open
upstream is only the misleading error message this problem produced (§4).

### Step 4 — drop the `~16` `TypeTag` bounds (`sql-api` / `catalyst` / `sql-core`)

`TypeTag` is a scala-reflect construct that does not exist on Scala 3, so the public encoder-producing
signatures that carry `[T: TypeTag]` must change *regardless of how encoders are derived* — this is
Scala-3-inherent, not added by Steps 1–2. Enumerate them in Spark's tree:

```bash
grep -rn "TypeTag" sql/api sql/catalyst sql/core | grep -i "encoder\|product\|Encoders\|implicits"
```

They are roughly: `Encoders.*`, `SparkSession.implicits`/`SQLImplicits`, `ExpressionEncoder.apply`, and
the `Dataset`/`functions`/`Aggregator`/`KeyValueGroupedDataset` methods that thread one. Replace
`[T: TypeTag]` with the derived form (no bound for the quoted form; `Mirror.Of[T]` for the `Mirror`
form) — either per-version source directories, or by moving the bound to
`[T: Encoder]` uniformly so the call sites stay single-source (the version-specific code then lives only
in how the `Encoder` is materialized). See [REPORT §11](REPORT.md) for that design lever. The end-user
`Dataset` usage surface (`spark.createDataset`, `ds.map`, `as[T]`) is unchanged.

### Step 5 — validate against Spark's own tests

On the Scala 3 build:

```bash
build/sbt "catalyst/testOnly *Encoder*"   # Spark's existing encoder suite
# … plus the typed-Dataset suite — the definitive proof Step 3's wall was the last derivation obstacle.
```

These are Spark's *own* tests; passing them is the bar. `DerivedEncoderSuite` already runs their cases
here, on Scala 3 and in ScalaTest, with generated code and with the interpreter. It is written to be
taken into Spark with the derivation; its header says what to change. The other specs in
`encoder-spark` stay here: they use munit, golden files and ProtoCatalyst types.

What it showed (2026-12-31, also run against Spark master `d80ba287`):

- The quoted form passes every case. The `Mirror` form cannot derive 32 of the 148 value cases (value
  classes, `scala.Enumeration`, UDTs, a companion-built trait).
- Spark's SPARK-40385 case (`ScroogeLikeExample`) fails on unpatched Spark in interpreted mode, for
  either form, until `findConstructor` stops using Scala 2 reflection (§4).
  `tools/spark-master/find-constructor.patch` is that change for master, and the case passes with it.
- `tools/spark-master/into-spark.sh` runs the suite in Spark's own sbt build, on `SparkFunSuite`: all
  663 tests pass on master with that patch.
- Spark's `SparkFunSuite` does not compile with Scala 3, because it overrides ScalaTest's `test`, which
  is `inline` there. The Scala 3 port has to change it (`tools/spark-master/README.md`).
- Two of Spark's tests expect a run-time error (a field of type `Any`, a trait with no usable
  companion `apply`). These are compile errors now, so the tests need a Scala 3 version.
- Master has two leaves that 4.3.0 lacks: `UuidEncoder` (when `isUuidTypeEnabled`, and no UDT is
  registered for `UUID`) and `FileRefEncoder`. `tools/spark-master/derivation.patch` adds both to both
  forms, and `MasterTypesSuite` there tests them on master. The patch is the whole edit for Spark's
  tree: the package line, these two leaves, the two rejected types below, and Spark's private
  `ExecutionErrors.cannotFindEncoderForTypeError`.
- The drop-ins store `OffsetDateTime` and `ZonedDateTime` as strings, which is ProtoCatalyst's own
  choice. Spark rejects both types, so the patch does too (decided 2026-12-31). A UDT registered for
  either type still works.
- Spark looks any type it has no encoder for up in `UDTRegistration`, at run time. The drop-ins do
  that only for products and for Spark's own types, and reject other classes at compile time. The
  patch makes both forms look the class up at run time, as Spark does (decided 2027-01-01), so a
  class that is not a case class works once a UDT is registered for it, and is `ENCODER_NOT_FOUND`
  at run time otherwise. `Any`, `AnyRef`, value types, union types and type parameters are still
  compile errors there.

(In this repo the same property is checked, for
each form, by `AgnosticDerivationSpec` / `QuotedAgnosticDerivationSpec` — the derived encoder is
structurally identical to goldens generated from Spark's reflective `ScalaReflection.encoderFor` —
`RowBytesParitySpec` (same `UnsafeRow` bytes), and round-trip tests (`ExecutionWallSpec`, the same corpus
through each form; `SparkSessionWallSpec`, a typed `Dataset` query per form) through Spark's unmodified ser/deser
codegen driving `deriveAgnosticEncoder[T]` **directly** — i.e.
exactly how `Dataset[T]` uses an encoder: `ExpressionEncoder(enc).resolveAndBind().createSerializer()`
/ `createDeserializer()`.)

### At a glance

| Change | Spark module | Size |
|---|---|---|
| Add `QuotedAgnosticDerivation.scala` or `AgnosticDerivation.scala` (with `tools/spark-master/derivation.patch`) | `sql-api` | one file (~390 or ~320 code lines) |
| Wire `ExpressionEncoder.apply[T]()` → `deriveAgnosticEncoder[T]` (Scala 3) | `catalyst` | a few lines |
| ~~De-reflect `ScalaReflection` (#25896)~~ — **upstream: [SPARK-57548]** | `sql-api` | 2 lines, already landed on master |
| Drop the `~16` `TypeTag` bounds (forced by Scala 3) | `sql-api` / `catalyst` / `sql-core` | enumerable |
| *(separate follow-up, §4)* de-reflect `findConstructor`'s `apply` fallback — edge-case, **implemented + tested** | `sql-api` | small, Java-reflection |
| ~~*(follow-up)* de-reflect `SparkSession.lookupCompanion`~~ — **upstream: [SPARK-58169]** | `sql-api` | already landed on master |

With the de-reflection now upstream, **what is unique to this proposal is the derivation itself** —
one file in `sql-api` (either form) plus its call site in `catalyst`. The `TypeTag` spread is the part Scala 3
forces regardless, and the walls that used to sit in front of both are gone on master.

---

## §4. Still worth filing

### `DEFAULT_COMPANION` discards the cause

The only genuinely open issue here, and a good one: **not** Scala-3-specific, still present on
master after SPARK-58169, and independently useful to anyone debugging a session that will not
start. Verified 2026-11-29: still present on the master nightly `5.0.0-20261127.012411-103`
(`SparkSession.scala:887`), and no apache/spark PR mentions it.

```scala
private def DEFAULT_COMPANION =
  Try(CLASSIC_COMPANION).orElse(Try(CONNECT_COMPANION)).getOrElse {
    throw new IllegalStateException(
      "Cannot find a SparkSession implementation on the Classpath.")
  }
```

`Try` catches everything `NonFatal` — and `scala.reflect.internal.FatalError` extends `Exception`, so
despite the name it *is* `NonFatal` and gets swallowed. Any failure inside the lookup is reported as
"not on the classpath": a `LinkageError`-adjacent `ExceptionInInitializerError`, a
`NoClassDefFoundError` from a partial shading job, a security-manager denial, a class-loader
visibility problem, or (pre-58169) the Scala 3 mirror failure. All of them produce the same message,
which sends the reporter to inspect a classpath that is fine.

**Proposed change** — keep the message, attach the cause:

```scala
private def DEFAULT_COMPANION: SparkSessionCompanion =
  Try(CLASSIC_COMPANION).recoverWith { case classicErr =>
    Try(CONNECT_COMPANION).recover { case connectErr =>
      val e = new IllegalStateException(
        "Cannot find a SparkSession implementation on the Classpath.", classicErr)
      e.addSuppressed(connectErr)
      throw e
    }
  }.get
```

Which failure becomes the cause matters. Chaining the result of `orElse` would keep only the
*Connect* lookup's failure, and in a Classic-only deployment that is just "Connect isn't on the
classpath"; the useful cause is Classic's. This version keeps the Classic error as the cause and
attaches the Connect error as suppressed, so both survive and the stack trace leads with the one
that matters.

**Why it is easy to accept.** No behaviour change on the success path, no new dependency, the
existing message is preserved, and it converts a whole class of misdiagnosed reports into
self-service ones. It also has a genuine bug report attached: this is exactly how the Scala 3 failure
presented, and the misdirection cost real debugging time.

**How to file.** Standalone, with a "relates to" link to [SPARK-58169] — not as a sub-task of a
Scala 3 umbrella, since it is not Scala-3-specific and blocks nothing.

**JIRA-ready summary:** *`SparkSession.builder()` reports "Cannot find a SparkSession implementation
on the Classpath" for any lookup failure, discarding the actual cause.*

### `findConstructor`'s reflection fallback (edge-case follow-up)

`findConstructor` (the deserialization-side instantiation helper used by `NewInstance`) has a primary
path that is already pure Java reflection (`ConstructorUtils.getMatchingAccessibleConstructor`) and a
`None` fallback that, in stock Spark, uses the runtime universe (`mirror.staticClass(...).companion` +
`universe.TermName("apply")`) to find a companion-object `apply`. Ordinary case classes resolve via the
Java primary path and never reach it (which is why the 2-line patch suffices and the test corpus proves
it honestly); the fallback only matters for **private-constructor / companion-`apply` "smart
constructor" types**. One of Spark's own encoder tests is such a type (SPARK-40385, §3 Step 5). Still reflective in 4.3.0 and not part of either upstream fix.

**This follow-up is implemented in the reference patch**
([`spark-reflection-patch/…/ScalaReflection.scala`](../../spark-reflection-patch/src/main/scala/org/apache/spark/sql/catalyst/ScalaReflection.scala),
`PROTOCATALYST PATCH (follow-up)`): the
`None` branch is reimplemented with Java reflection — `Class.forName(cls.getName + "$").MODULE$` for the
companion instance and `MethodUtils.getMatchingAccessibleMethod(companionClass, "apply", paramTypes)` for
the method (the `apply`-method analogue of the `getMatchingAccessibleConstructor` already used on the
primary path, with the same assignment-compatible/boxing matching) — removing the *last* runtime-universe
use. `FindConstructorFallbackSpec` drives the fallback directly from a Scala 3 process and confirms it
resolves a companion `apply` (and that a matching constructor still wins over it); without the patch
that spec hits scala/scala3#25896. `tools/spark-master/find-constructor.patch` is the same change for
Spark master, with a test in `ScalaReflectionSuite`. It stays independent of the headline pieces — it isn't the #25896
wall, and neither derivation calls it — so it can land on its own.

---

## §5. Scope discipline

Things to keep out of the §4 tickets, because mixing them in is what turns a small fix into a
6-month thread:

- **The encoder derivation replacement.** That is the substantial proposal
  ([REPORT.md](REPORT.md) §11, and §3 above) and it is unrelated to session
  creation. Nothing upstream currently does compile-time encoder derivation — verified — so it
  remains this project's contribution to make, on its own thread.
- **Anything about ProtoCatalyst.** The `DEFAULT_COMPANION` fix requires adopting nothing from this
  repo; it is a small diagnostics change that stands on its own.
- **Performance.** These changes are not performance work. See [REPORT §10b](REPORT.md) for why the
  encoder story should not be pitched on runtime either.

## §6. Coordination note

Emil Ejbyfeldt ([@eejbyfeldt](https://github.com/eejbyfeldt)) is actively working this exact track —
four Scala-3-enablement PRs merged on 2026-08-23, plus the open scala-3 build profile. He arrived at
the same `MODULE$` fix and the same 2-line `ScalaReflection` change this project did, independently,
which is a useful corroboration of the analysis in [REPORT §3](REPORT.md)/§3b.

The practical implication: the plumbing half of this project's migration path is being cleared by
someone already inside the review process. Reaching out before filing is likely worth more than
filing — both to avoid duplicate tickets and because the derivation work needs exactly the kind of
upstream advocate who has already landed four related patches.

---

## Appendix — verification commands

```bash
# Which upstream versions carry the fix
gh api -X GET repos/apache/spark/commits \
  -f path='sql/api/src/main/scala/org/apache/spark/sql/SparkSession.scala' \
  --jq '.[] | "\(.sha[0:12]) \(.commit.author.date[0:10]) \(.commit.message | split("\n")[0])"'

# The two commits referenced above
gh api repos/apache/spark/commits/3c9ffb687997 --jq '.files[].patch'   # SPARK-58169
gh api repos/apache/spark/commits/7df3ac405cf7 --jq '.files[].patch'   # SPARK-57548

# Confirm branch-4.1 is still affected
curl -s https://raw.githubusercontent.com/apache/spark/branch-4.1/sql/api/src/main/scala/org/apache/spark/sql/SparkSession.scala \
  | grep -A4 'def lookupCompanion'
```

Local check (on 4.3.0 the builder is stock, so this shows the fix, not the failure):

```bash
sbt 'encoderSpark/testOnly *SparkSessionWallSpec'   # stock builder() works from Scala 3, no patch
```

[SPARK-57548]: https://github.com/apache/spark/pull/57303
[SPARK-58166]: https://github.com/apache/spark/pull/57296
[SPARK-58168]: https://github.com/apache/spark/pull/57299
[SPARK-58169]: https://github.com/apache/spark/pull/57302
[SPARK-58200]: https://github.com/apache/spark/pull/57343
