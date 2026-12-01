# Design: A compile-time replacement for Spark's Scala reflection surface

**In plain terms.** Spark builds an *encoder* for every type in a typed `Dataset[T]`: the piece
that converts your objects to Spark's internal rows and back. Today it does that by inspecting the
type at run time with Scala 2 reflection, which Scala 3 does not have. This project builds the same
encoders at compile time. This document is the design reference behind that: the decisions, how
the repo's own derivation (`ProtoEncoder`) is converted into Spark's encoder description (the
*bridge*), how results are checked against Spark, a type-by-type comparison with Spark's encoder
model (§7), and the Scala 3 types Spark cannot encode (§8). For the story and the results, read
[`REPORT.md`](REPORT.md) first; unfamiliar terms are in the [glossary](GLOSSARY.md).

**Status:** implemented. The bridge (M0–M3; M4 partial), the benchmarks (M5), the execution-wall
patch (M6) and the drop-in derivation (M7), in two implementations — `AgnosticDerivation`
(`Mirror`/`inline`) and `QuotedAgnosticDerivation` (`scala.quoted`) — are done; see §10,
[`REPORT.md`](REPORT.md) and [`DERIVATION_COMPARISON.md`](DERIVATION_COMPARISON.md). The design below is kept as the record of how it was planned, together
with the type map against Spark's `AgnosticEncoder` (§7) and the catalog of behaviors beyond
Spark's encoder model (§8).

**Goal.** Demonstrate that Spark's Scala *type*-reflection surface can be replaced by **compile-time
derivation** (Scala 3 `Mirror`/`inline`/quotes), **benchmark** it against Spark's reflective
originals, and **write a report** showing Spark maintainers that Scala 3 is a viable, faster path.
Porting upstream is the *final* step, out of scope here.

**This is not a plugin.** Stock Spark is used only as a **correctness oracle** and **benchmark
baseline** (its Scala 2.13 jars, callable from Scala 3 via `CrossVersion.for3Use2_13`).

**Contents.** §0 Decisions · §1 The engine · §2 The seam (§2.1 secondary surface, §2.1.1 the wall
patch) · §3 The key design decision · §4 Output shapes & rules · §5 Oracle harness and validation
philosophy · §6 Scope · §7 Type map against Spark's `AgnosticEncoder` (4.3.0) · §8 Beyond Spark: the
Scala 3 superset · §9 Benchmark plan · §10 Milestones · §11 Non-goals · §12 Residual questions.

---

## 0. Decisions (resolved 2026-05-30)

- **D1 — lowering approach = (A).** Expose `ProtoEncoder`'s Option/Collection/Map inner encoders
  (sealed ADT / accessors); the bridge is a Spark-side recursive function. Refinement: every
  `ProtoEncoder` node carries `clsTag`, which disambiguates normalized leaves (`BigInt` vs
  `Decimal`, `UUID` vs `String`, `OffsetDateTime` vs `Instant`), so **only those three composite
  kinds need exposing** — leaves (`clsTag` + `catalystType`), products (`fields`), and sums
  (`variants`) are already public.
- **D2 — parity target = structural.** The lowered `AgnosticEncoder` must `==` Spark's on the
  **Spark-supported corpus** (primary bar); round-trip is the backstop. We construct Spark's actual
  `spark-sql-api` case classes, so `==` is genuinely structural.
  - **Corpus split:** extension types Spark's `encoderFor` *rejects* (`UUID`, `OffsetDateTime`,
    `ZonedDateTime`, `java.util.Date`, `LocalTime`/`TimeType`, data-carrying sum types) have no
    golden — excluded from structural parity, validated by round-trip only. A "beyond Spark" beat
    for the report (§8). (`LocalTime` has since gained a golden for the drop-ins, generated with
    the internal `spark.sql.timeType.enabled` on: the `Timed` corpus type; see §7.)
  - **Sharp edges to tune in M3:** corpus is **top-level types only** (`outerPointerGetter` is
    `None` for non-inner classes; inner-class `() => AnyRef` getters won't compare equal);
    collection `clsTag` must match Spark's `createIterableEncoder` runtimeClass choice; defaults
    (Decimal 38/18, strict dates, `lenientSerialization=false`) must align.
- **D3 — extension-mismatch (two layers).** Types neither `ProtoEncoder` nor Spark supports already
  fail at **compile time** via `ProtoEncoder.derived`'s `inline error`. Types `ProtoEncoder`
  supports but Spark cannot represent are handled by the **runtime** bridge: lowered through a real
  Spark `TransformingEncoder` + `Codec` when a sound conversion exists (e.g. `UUID ↔ String`), or
  **rejected at bridge invocation** (a runtime `IllegalArgumentException`) otherwise — never mapped
  directly onto a leaf encoder whose serializer expects a different runtime type. The
  structural-parity corpus excludes all of these.
- **D4 — bridge form/placement:** a plain recursive **runtime function** `ProtoEncoder[T] →
  AgnosticEncoder[T]` (no macro), in **`encoder-spark`** (already has Spark deps +
  `CrossVersion.for3Use2_13` + `SparkTypeMapping`). Rejection is therefore *runtime* (D3); a
  later `inline` wrapper could surface it at compile time if the report wants that claim. (Done:
  both drop-in forms, M7, reject it at compile time.)
- **D5 — derivation scope:** case classes + tuples + existing `ProtoEncoder` givens; **concrete
  types only** (abstract `T` → compile error); non-case-class `DefinedByConstructorParams`
  deferred; **Scala 3 `enum` + Java enum in, `scala.Enumeration#Value` out**. (This is
  `ProtoEncoder`'s scope; the `scala.quoted` drop-in, M7, does derive `Enumeration#Value`, §7.3.)
- **D6 — parity oracle:** goldens from a Scala 2.13 helper (`encoderFor[T: TypeTag]`), structural
  compare. *As implemented:* not case-class `==` (the corpus classes live in different packages on
  each side, so their `ClassTag`s can never be equal) but a canonical dump of every non-closure field
  — library classes by full name, corpus classes by simple name (REPORT §8) — plus byte-level
  `UnsafeRow` goldens (`RowBytesParitySpec`). Case-class `==` is used where both sides are Scala 3
  (`Mirror` drop-in vs `scala.quoted` drop-in vs bridge).

---

## 1. We already have most of the engine — `encoder/`

A substantial compile-time encoder framework exists in the `encoder` module. It is **engine
independent** (the project's "LLVM IR" thesis): it derives into the project's own
`ProtoEncoder`/`ProtoType`/`ProtoSchema`, and a separate Spark-facing bridge lowers that IR to
Spark types. It deliberately mirrors Spark's `AgnosticEncoder` surface.

| Prior art (`encoder/src`) | Mirrors in Spark |
|---|---|
| `ProtoEncoder.derived[T]` (`Mirror`/`inline`/`summonFrom`) | `ScalaReflection.encoderFor` (the reflective derivation) |
| `ProtoEncoder` givens: primitives, boxed, all temporal (+UUID, OffsetDateTime, ZonedDateTime, java.util.Date), Char/Varchar, BigInt | the leaf `AgnosticEncoder`s |
| tuples 2–22; case classes (`Mirror.ProductOf`) | `ProductEncoder` |
| Option; Seq/List/Vector/Set/Array; Map | `OptionEncoder`/`ArrayEncoder`/`IterableEncoder`/`MapEncoder` |
| Scala 3 enums + sealed traits (`SumEncoder`); Java enums | `ScalaEnumEncoder`/`JavaEnumEncoder` (+ a sum-type extension Spark lacks) |
| `ProtoUDT` | `UDTEncoder` |
| `RowEncoder` | `RowEncoder`/`UnboundRowEncoder` |
| `JavaBeanEncoder` | `JavaBeanEncoder` |
| `TransformingEncoder` + `codec/` (Fory/Java/Kryo) | `TransformingEncoder` (+ Kryo/Java codecs) |
| `InlineRowSerializer` / `InlineSumRowSerializer` | the object↔row serializer functions |
| `SparkTypeMapping` (`ProtoType → Spark DataType`) | `schemaFor` / `toArrowType`-style lowering |

**Implication:** the compile-time *derivation* that replaces `ScalaReflection.encoderFor`'s
reflection **already exists** (`ProtoEncoder.derived`), and the **schema** half of the bridge
(`ProtoType → DataType`) exists (`SparkTypeMapping`). The reflection-replacement story is therefore
mostly about *connecting* this engine to Spark's encoder ADT — not re-deriving from scratch.

---

## 2. The seam and the one missing bridge

Spark's entire typed-encoder pipeline funnels through one reflective function
(`ScalaReflection`, `spark-sql-api`):

```scala
val universe = scala.reflect.runtime.universe          // runtime reflection (Scala-3-impossible)
def encoderFor[E: TypeTag]: AgnosticEncoder[E]          // the only reflective entry point
def schemaFor[T: TypeTag]: Schema                       // = (encoderFor[T].dataType, .nullable)
```

`encoderFor` returns `AgnosticEncoder[E]` — a pure ADT — and the downstream (`ExpressionEncoder` →
Catalyst expressions → codegen) is **almost** reflection-free: there is a small **secondary
surface** (§2.1, found in M0) that must be handled too. ~16 other files merely *thread a `TypeTag`*
into `encoderFor`; on Scala 3 those become `[T]`-with-a-derived-given signature swaps (forced —
`TypeTag` doesn't exist).

So the whole replacement reduces to producing `AgnosticEncoder[T]` at compile time. We already
produce `ProtoEncoder[T]` at compile time. **The missing piece is a lowering:**

```scala
ProtoEncoder[T]  ──(new bridge)──►  AgnosticEncoder[T]  ──►  ExpressionEncoder  ──►  codegen
   (exists)                            (Spark's ADT)            (unchanged Spark)
```

This is the encoder-level analog of what `SparkTypeMapping` already does at the schema level
(`ProtoType → DataType`). (That was the plan for the in-repo path. Inside Spark there is no second
IR, so the upstream form, M7, skips the lowering: either drop-in emits `AgnosticEncoder[T]`
directly.)

### 2.1 Secondary reflection surface (found in M0)

M0 surfaced that the downstream is not *entirely* reflection-free. Building an `AgnosticEncoder` and
running its serializer/deserializer through Spark's codegen from a Scala 3 process **crashes**:
`Invoke.encodedFunctionName` calls `ScalaReflection.encodeFieldNameToIdentifier`
(`TermName(name).encodedName` — a `scala.reflect.runtime` use), and merely *touching* the
`ScalaReflection` object eagerly initializes its `val universe = scala.reflect.runtime.universe`,
which cannot initialize against the Scala 3 stdlib (`FatalError: class Array does not have a member
apply`). The same failure is tracked upstream as
[scala/scala3#25896](https://github.com/scala/scala3/issues/25896) (open, high-priority **regression**
on the Scala 3.8+ stdlib, naming Spark) — so this is a worsening compiler regression with no upstream
fix yet, not just a Scala-3 derivation gap. Stock Spark **4.1.x and 4.2.x** cannot run on Scala 3
for this reason; **4.3.0**, which this repo builds on, no longer has the wall (§2.1.1; REPORT §3,
§3b).

A scan of the whole expression/encoder layer for references to the `ScalaReflection` object (each of
which trips that eager `val universe`) finds it in **only 3 files, via 5 members**:

| Member | Site | Kind | Replacement |
|---|---|---|---|
| `encoderFor` | `ExpressionEncoder` | the primary blocker | compile-time derivation: either drop-in (M7), or in-repo `ProtoEncoder` + this bridge |
| `schemaFor` | `literals` (typed `Literal`) | derivation family | falls out (`deriveSchema`) |
| `Schema` | `ExpressionEncoder` | type reference | trivial |
| `encodeFieldNameToIdentifier` | `Invoke` | genuine scala-reflect (name-mangling) | `scala.reflect.NameTransformer.encode` |
| `findConstructor` | `NewInstance` | **Java** reflection + a scala-reflect *fallback* | keep the Java path; replace the companion-`apply` fallback |

The **root cause is the single eager field** `val universe = scala.reflect.runtime.universe` on the
`ScalaReflection` object — it poisons every co-located utility, including ones whose own logic is
pure Java reflection (`findConstructor`'s primary path) or pure string work
(`encodeFieldNameToIdentifier` is just Scala identifier mangling). Removing that field in a Scala-3
port de-poisons them; the two expression-layer utilities are then mechanical to port. So the surface
is: **`encoderFor`/`schemaFor` (the real work) + two trivial expression-layer utilities.**

#### 2.1.1 The wall patch: the wall is removable — demonstrated (`spark-reflection-patch`)

> **Upstream status (2026-08-23):** these two lines have since landed on Spark **master** as
> [SPARK-57548](https://github.com/apache/spark/pull/57303), and the companion `SparkSession.builder()`
> wall as [SPARK-58169](https://github.com/apache/spark/pull/57302) — both reached independently.
> Both first shipped in **Spark 4.3.0**, which this repo now builds on, so the module no longer
> carries them; 4.1.x and 4.2.x still do. What remains in it is `findConstructor`'s companion-`apply`
> fallback, still reflective in 4.3.0. The description below is the module as it was on 4.1.2.
> See [UPSTREAMING §1](UPSTREAMING.md).

The claim above is now backed by a working demonstrator rather than reasoning alone. The module
`spark-reflection-patch` was a **verbatim copy of Spark 4.1.2's `ScalaReflection`** (the `sql-api`
copy) with exactly **two lines** changed:

1. `val universe` → **`lazy val universe`** — the object's `<clinit>` no longer forces runtime
   reflection. The universe is forced only if `encoderFor`/`schemaFor`/`findConstructor`'s fallback
   is *invoked*; the ser/deser execution path invokes none of them.
2. `encodeFieldNameToIdentifier` body → **`scala.reflect.NameTransformer.encode(fieldName)`**
   (scala-library, identical name-mangling) instead of `universe.TermName(_).encodedName`.

`findConstructor` needs no change *for the wall*: its primary `ConstructorUtils` (Java-reflection) path
covers the case classes exercised, and the scala-reflect fallback is never reached for them — which is
why the wall is exactly two lines. As a **separate follow-up**, the module also de-reflects that fallback
(`PROTOCATALYST PATCH (follow-up)`): the companion-`apply` lookup is reimplemented on Java reflection
(`MethodUtils.getMatchingAccessibleMethod` + `MODULE$`), removing the last runtime-universe use for the
private-ctor/"smart constructor" edge case. `FindConstructorFallbackSpec` drives that branch directly
from Scala 3 and confirms it (and that a real constructor still takes precedence). It's independent of
the down-payment, so it can land on its own.

The module is compiled on Scala 2.13 and prepended to `encoder-spark`'s test classpath so it
**shadows** Spark's `ScalaReflection`. With it, `encoder-spark`'s `ExecutionWallSpec` — running in a
**Scala 3** module — builds Spark's serializer/deserializer from our compile-time-derived
`AgnosticEncoder` and round-trips real values (flat/nested products, all primitive widths,
`java.lang` boxed types, `Some`/`None`, maps, collections incl. `Array`, collection/map/option *of* a
case class, tuples; since extended to every scalar/temporal leaf and enums). 29 cases at the time (65 now that both
drop-in forms run the corpus), all green;
the full `encoder-spark` suite stays green (the
patch is behavior-preserving). This is the M0 finding's resolution: the wall is a two-line change,
and structural parity (D6) is thereby upgraded to *observed* behavioral parity for the executed slice.

This is strong report material: it's a concrete, minimal proof that *stock Spark cannot run on
Scala 3*, and it pinpoints the entire surface.

**This patch is scaffolding, not an end-state deliverable.** It exists to run Scala 3 against Spark's
stock **2.13** jars without forking. A Scala-3 Spark has no `scala.reflect.runtime.universe` on the
classpath, so there is no eager `val universe` to make lazy and no `TermName` mangler to swap — that
code simply isn't written. The end-state therefore *deletes* the reflective surface rather than
patching it: `encoderFor` becomes a compile-time macro (either drop-in form, M7), and the two non-derivation utilities relocate
(`encodeFieldNameToIdentifier` → `NameTransformer`, pure string work; `findConstructor` → Java
reflection), after which the `ScalaReflection` object can be removed. So the migration decouples the
typed pipeline from **Scala runtime** reflection by deletion. That scope is exact: *Java* reflection
and Janino runtime codegen stay on the execution path — removing those is the separate AOT track
([`AOT_ROADMAP.md`](AOT_ROADMAP.md)), not part of this migration.

---

## 3. The key design decision (resolved — see §0, D1)

A faithful `AgnosticEncoder` cannot be rebuilt from `ProtoType` alone — Spark's nodes need a
`ClassTag` at every level (`ProductEncoder`/`IterableEncoder`/`MapEncoder`) and need to preserve
distinctions `ProtoType` collapses (`Option[X]` vs nullable-`X`; `Array` vs `Seq` vs `Set`). That
information lives in the `ProtoEncoder` *structure*, but today the recursive inner encoders for
Option/Collection/Map are **private** to their impl classes, so an external bridge can't traverse
them. Three ways to fix that:

- **(A) Expose `ProtoEncoder`'s shape** — make it a sealed ADT (or add structural accessors for
  inner encoders) so a Spark-facing `AgnosticEncoderBridge` can pattern-match it, exactly as
  `SparkTypeMapping` pattern-matches the sealed `ProtoType`. *Keeps `encoder/` Spark-free; consistent
  with the existing layering.* **(recommended)**
- **(B) Parallel derivation** — a separate `inline` derivation in the Spark-facing module that emits
  `AgnosticEncoder` directly. Never lossy, but duplicates ~the whole givens table / dispatch.
- **(C) `def toAgnostic` on `ProtoEncoder`** — co-locate the lowering with each node (total, minimal),
  but couples the engine-independent module to Spark, breaking the IR layering.

**Resolved: (A)** (see §0) — preserves the engine-independent thesis and mirrors how `ProtoType` +
`SparkTypeMapping` already work. The `clsTag` refinement bounds it to exposing the three composite
kinds only. (For the upstream form, M7 later took route (B): inside Spark there is no `ProtoEncoder`
to duplicate, so (B)'s cost disappears. Both drop-ins are such direct derivations.)

---

## 4. Output shapes & rules (verified against Spark source)

The bridge maps each `ProtoEncoder` node to an `AgnosticEncoder` node:

| ProtoEncoder node | AgnosticEncoder |
|---|---|
| primitive / leaf | the matching case object (`PrimitiveIntEncoder`, `StringEncoder`, …) |
| boxed | `Boxed*Encoder` |
| Option(inner) | `OptionEncoder(bridge(inner))` |
| Collection(kind, inner) | `ArrayEncoder` (Array) or `IterableEncoder(clsTag, …, lenient=false)` (Seq/Set) |
| Map(k, v) | `MapEncoder(clsTag, bridge(k), bridge(v), v.nullable)` |
| Product(fields) / tuple | `ProductEncoder(clsTag, fields.map(EncoderField(name, bridge(enc), nullable, Metadata.empty)), None)` |

Rules to match exactly (source-verified): **dispatch order** (Null → primitives → boxed →
`Array[Byte]`→Binary → enums → leaf refs → UDT → Option → Array → Seq → Set → Map → Product);
**nullable = `!isPrimitive`**; **Map detection symbol-based** (`baseType`, not `<:<` — key-invariant);
defaults **Decimal (38,18)**, **strict** date encoders, collections `lenientSerialization = false`;
cycles → compile error.

**Extension mismatches (per D3 — no naive leaf substitution).** `ProtoEncoder` has nodes Spark
lacks. A direct map like `UUID → StringEncoder` is **unsafe**: Spark's `StringEncoder` serializer
expects a `String` at runtime and would fail on a `UUID` field. So each extension is either:
- **lowered via a real `TransformingEncoder(leafEnc, Codec[Ext, Spark])`** when a sound bijective
  conversion exists. Implemented: `UUID`, `OffsetDateTime`, `ZonedDateTime` — all over **`StringEncoder`**
  (ISO-8601 `toString`/`parse`, lossless: an `Instant`/`Timestamp` base would collapse the offset/zone
  to a UTC instant). `java.util.Date` is currently **rejected** (not yet bridged). The project's existing
  `TransformingEncoder` + `codec/` machinery is the vehicle; the codec performs the runtime conversion
  the leaf serializer needs. *(A `TransformingEncoder` golden has no `ScalaReflection` counterpart, so
  these are validated by round-trip, not structural parity.)*
- **or rejected** (D3 runtime error) when no faithful Spark representation exists — `LocalTime`/
  `TimeType` (Spark rejects it unless the internal `spark.sql.timeType.enabled` is set) and the data-carrying **sum-type** encoder (no
  `AgnosticEncoder` equivalent; `SparkTypeMapping` already flags `ProtoType.SumType` as un-lowerable).

Whether to *implement* the codec-wrapped extensions or simply reject all extensions in M1 is an
implementation choice; the corpus and structural-parity claim are unaffected either way. The full
catalog of these extensions, per type, is §8.5.

---

## 5. Oracle harness (stock Spark as ground truth, not integration)

From Scala 3 against Spark's 2.13 jars (`CrossVersion.for3Use2_13`, already used by `encoder-spark`):

1. **Structural parity (primary — and now the behavioral guarantee):**
   `bridge(ProtoEncoder.derived[T])` vs a golden `ScalaReflection.encoderFor[T]` (golden generated by
   a Scala 2.13 helper — the cross-compile fixture pattern we use for Arrow), compared via a
   canonical structural dump (the user case class lives in different packages on each side, so
   corpus `ClassTag`s compare by *simple* name; library classes by full name). Because our
   `AgnosticEncoder` is identical to Spark's, feeding it to `ExpressionEncoder` should yield
   identical expressions/codegen. *Revised:* that inference is only as strong as the dump, which
   originally omitted iterable `lenientSerialization`, field metadata, the outer pointer and full
   library class names. The dump now covers them, and the inference is checked directly rather than
   assumed: `RowBytesParitySpec` compares `UnsafeRow` bytes against Spark's, and `ExecutionWallSpec`
   executes the round-trip (item 3).
2. **Build + schema sanity:** `ExpressionEncoder(ours)` constructs and its `dataType`/schema is
   correct — reflection-free, so it runs fine from Scala 3.
3. **In-process end-to-end execution (now available — §2.1.1):** with the two-line
   `spark-reflection-patch` shadowing `ScalaReflection`, `ExecutionWallSpec` runs Spark's *unmodified*
   ser/deser from a Scala 3 process and round-trips real values. Structural parity is thereby
   *observed*, not just argued, for the executed slice. (On 4.3.0 those two lines are stock, so
   `ExecutionWallSpec` passes without the patch; only `FindConstructorFallbackSpec` still depends on
   the module.)

> **In-process execution oracle (M0 finding RESOLVED, §2.1.1).** Running ser/deser from a Scala 3
> process originally crashed on stock Spark's residual `scala.reflect.runtime` (`Invoke`/`NewInstance`
> → the poisoned `ScalaReflection` object). A two-line patch (lazy `universe`; `NameTransformer`)
> removes the wall, and end-to-end execution now runs against those patched 2.13 jars from a Scala 3
> JVM — no full Scala-3 port of Spark required to demonstrate it. Structural parity remains the broad
> oracle across the full type surface.

### 5.1 Validation philosophy: faithful subset vs superset

Total parity with Spark's Scala-2.13 reflection was never the bar, and is impossible by
construction (§8). We reproduce Spark *where Spark has an encoder*, and **define** sensible behavior
where it doesn't:

- **Faithful subset** (Spark has an encoder): structural parity vs a Scala-2.13 golden generated by
  `ScalaReflection.encoderFor` (canonical class-name-normalized dump), plus the byte goldens and
  round-trips above.
- **Superset** (Spark can't): **self-consistency** — assert the derivation produces the expected
  `AgnosticEncoder` shape (or rejects with the right message). No Spark golden can exist. The
  String-backed extensions and enums are *also* validated by end-to-end round-trips through Spark's
  real ser/deser (`ExecutionWallSpec`, on stock 4.3.0), so "we defined it correctly" is observed,
  not just asserted structurally.

---

## 6. Scope (confirmed: Scala core in, Java beans out)

**In:** the Scala type-reflection core — `ProtoEncoder.derived` coverage lowered to `AgnosticEncoder`
(~33/38 variants) + `schemaFor`. Transitively covers Encoders/Dataset/UDF inference (all call
`encoderFor`).

**Out:** `JavaBeanEncoder`/`JavaTypeInference` (Java reflection — works on Scala 3, *not* a blocker —
even though a `JavaBeanEncoder` analog exists in `encoder/`, it's excluded from the claim);
`Row`/`UnboundRowEncoder` (already reflection-free); `UDTEncoder` (annotation lookup — deferrable);
inner-class `outerPointerGetter`. (This is the scope of the bridge path. The `scala.quoted` drop-in,
M7, later covered `UDTEncoder` and the outer pointer too; the `Mirror` drop-in does not.
[DERIVATION_COMPARISON §1b, §2](DERIVATION_COMPARISON.md).)

---

## 7. Type map: `ProtoEncoder` ↔ Spark's `AgnosticEncoder` (4.3.0)

Cross-references every Spark `AgnosticEncoder` variant against the matching `ProtoEncoder`
derivation in this repo. It was first written against Spark 4.1.2 for the Phase A benchmark
report; the build is now on **Spark 4.3.0**, whose reflective `encoderFor` agrees with 4.1.2 on the
whole parity corpus except `LocalTime` (now `LocalTimeEncoder(6)`), and agrees with Spark master
(REPORT §11c).

- Spark source: `spark-sql-api_2.13:4.3.0` →
  `org/apache/spark/sql/catalyst/encoders/AgnosticEncoder.scala` and
  `org/apache/spark/sql/catalyst/ScalaReflection.scala`.
- ProtoCatalyst source: `encoder/src/main/scala/protocatalyst/encoder/ProtoEncoder.scala`
  and `core/src/main/scala/protocatalyst/types/ProtoType.scala`.
- Live cross-check: `encoder-spark/src/test/.../UnsafeRowSerializerSpec.scala`
  (14 tests, runs on the build's Spark catalyst jars via `CrossVersion.for3Use2_13`).

### 7.1 Spark version deltas worth knowing

- **4.0 → 4.1:** `LocalTimeEncoder` added (`LeafEncoder[LocalTime](TimeType())`). Our
  `given ProtoEncoder[LocalTime] -> TimeType(6)` now matches Spark exactly; this
  was the only "ProtoCatalyst ahead of Spark on a temporal type" gap and it has
  closed.
- **4.0 → 4.1:** `GeographyEncoder` and `GeometryEncoder` added for the new
  `Geography` / `Geometry` spatial types. These follow the same Spark-class
  external-type pattern as `Decimal` / `CalendarInterval` / `VariantVal`, so per
  our triage they stay out of scope for `ProtoEncoder` (the drop-ins carry them; §7.4).
- **4.1.2 → 4.3.0:** `LocalTimeEncoder` became a case class, `LocalTimeEncoder(precision)`, with
  `DEFAULT_LOCAL_TIME_ENCODER` = precision 6. Both drop-ins name that default directly. This was
  the only structural difference across the parity corpus; the bytes were identical
  (REPORT §11c; `MasterGoldenDriftSpec`).

### 7.2 Quick verdict

> **Scope: core `ProtoEncoder` coverage vs the runtime bridge vs the drop-ins.** This catalog maps
> `ProtoEncoder`'s *core* type derivation onto Spark's `AgnosticEncoder` variants. The runtime
> `ProtoEncoder → AgnosticEncoder` bridge (`AgnosticEncoderBridge`) is **narrower**: it lowers
> `UUID`/`OffsetDateTime`/`ZonedDateTime` as String-backed `TransformingEncoder`s, and currently
> **rejects** `java.lang.Character`, Java enums, and `java.util.Date` (no faithful Spark target). Rows
> marked ➕ below describe core `ProtoEncoder` support; see §4 and §8 for which are actually bridged.
> The drop-ins (`AgnosticDerivation`, `QuotedAgnosticDerivation`) emit Spark's own encoders and are
> wider than the bridge: they also cover Java enums, `LocalTime`, and the Spark-class leaves. The
> `scala.quoted` one is wider again: `scala.Enumeration#Value`, `@SQLUserDefinedType`/
> `UDTRegistration`, value-class fields and inner-class outer pointers, which the `Mirror` one
> rejects or gets wrong ([DERIVATION_COMPARISON §1b](DERIVATION_COMPARISON.md)).

- **Type-level parity is effectively complete** for the surface area that
  matters to Dataset[T] users: every primitive, boxed primitive, string,
  binary, decimal family, temporal family, interval, option, array,
  collection, map, tuple, product, and Java enum has a matching encoder
  (at the core/Spark type level; Java enums are not yet lowered by the bridge, but the drop-ins
  have them).
- **ProtoCatalyst's core derivation exceeds Spark** in six places: `OffsetDateTime`,
  `ZonedDateTime`, `java.util.UUID` (these three **are** bridged, as String-backed
  `TransformingEncoder`s), plus `java.util.Date`, `java.lang.Character`, and sealed-trait
  sum types (these three are **core-only — the bridge rejects them**). (`LocalTime` has a
  `LocalTimeEncoder` in Spark's ADT — `LocalTimeEncoder(6)` in 4.3.0 — but `ExpressionEncoder`
  rejects `TimeType` at serializer-construction time unless the internal
  `spark.sql.timeType.enabled` is set, so the bridge has no working Spark target. The drop-ins do
  cover it, against goldens generated with that flag on: the `Timed` corpus type.)
- **Five deliberate gaps** where the Spark-internal class itself is the
  external type — `o.a.s.s.t.Decimal`, `CalendarInterval`, `VariantVal`,
  `Geography`, `Geometry` (the last two are 4.1 additions). Adding these would
  couple `encoder` to Spark, so they should live behind the `spark-catalyst`
  bridge instead. (They are gaps in `ProtoEncoder` only: the drop-ins, which depend on Spark
  anyway, carry Spark's own encoder values for all five.)
- **One semantic divergence**: Spark's lenient flag on
  `Date`/`Timestamp`/`Java BigDecimal` is not modelled. We instead provide
  separate `given`s per external Java/Scala input type and let the implicit
  scope pick. The resulting `DataType` is identical; only the input-type
  flexibility differs.

### 7.3 Type map

Legend: ✅ matches, ✳️ matches with caveat, ➕ ProtoCatalyst has it / Spark doesn't,
➖ Spark has it / ProtoCatalyst doesn't, ⚠ behavioural difference.

#### Primitive leaf encoders

| Spark encoder                | External type           | Spark `DataType` | ProtoCatalyst given             | ProtoType         | Status |
|------------------------------|-------------------------|------------------|---------------------------------|-------------------|--------|
| `PrimitiveBooleanEncoder`    | `Boolean`               | `BooleanType`    | `given ProtoEncoder[Boolean]`   | `BooleanType`     | ✅ |
| `PrimitiveByteEncoder`       | `Byte`                  | `ByteType`       | `given ProtoEncoder[Byte]`      | `ByteType`        | ✅ |
| `PrimitiveShortEncoder`      | `Short`                 | `ShortType`      | `given ProtoEncoder[Short]`     | `ShortType`       | ✅ |
| `PrimitiveIntEncoder`        | `Int`                   | `IntegerType`    | `given ProtoEncoder[Int]`       | `IntegerType`     | ✅ |
| `PrimitiveLongEncoder`       | `Long`                  | `LongType`       | `given ProtoEncoder[Long]`      | `LongType`        | ✅ |
| `PrimitiveFloatEncoder`      | `Float`                 | `FloatType`      | `given ProtoEncoder[Float]`     | `FloatType`       | ✅ |
| `PrimitiveDoubleEncoder`     | `Double`                | `DoubleType`     | `given ProtoEncoder[Double]`    | `DoubleType`      | ✅ |

#### Boxed leaf encoders

| Spark encoder            | External type             | Spark `DataType` | ProtoCatalyst given                       | ProtoType      | Status |
|--------------------------|---------------------------|------------------|-------------------------------------------|----------------|--------|
| `BoxedBooleanEncoder`    | `java.lang.Boolean`       | `BooleanType`    | `boxedBooleanEncoder`                     | `BooleanType`  | ✅ |
| `BoxedByteEncoder`       | `java.lang.Byte`          | `ByteType`       | `boxedByteEncoder`                        | `ByteType`     | ✅ |
| `BoxedShortEncoder`      | `java.lang.Short`         | `ShortType`      | `boxedShortEncoder`                       | `ShortType`    | ✅ |
| `BoxedIntEncoder`        | `java.lang.Integer`       | `IntegerType`    | `boxedIntEncoder`                         | `IntegerType`  | ✅ |
| `BoxedLongEncoder`       | `java.lang.Long`          | `LongType`       | `boxedLongEncoder`                        | `LongType`     | ✅ |
| `BoxedFloatEncoder`      | `java.lang.Float`         | `FloatType`      | `boxedFloatEncoder`                       | `FloatType`    | ✅ |
| `BoxedDoubleEncoder`     | `java.lang.Double`        | `DoubleType`     | `boxedDoubleEncoder`                      | `DoubleType`   | ✅ |
| —                        | `java.lang.Character`     | —                | `boxedCharEncoder`                        | `StringType`   | ➕ |

#### String / binary / null

| Spark encoder       | External type        | Spark `DataType`        | ProtoCatalyst             | ProtoType                  | Status |
|---------------------|----------------------|-------------------------|---------------------------|----------------------------|--------|
| `StringEncoder`     | `String`             | `StringType`            | `given ProtoEncoder[String]` | `StringType`           | ✅ |
| `CharEncoder(n)`    | `String`             | `CharType(n)`           | `ProtoEncoder.charEncoder(n)` | `CharType(n)`         | ✅ |
| `VarcharEncoder(n)` | `String`             | `VarcharType(n)`        | `ProtoEncoder.varcharEncoder(n)` | `VarcharType(n)`   | ✅ |
| `BinaryEncoder`     | `Array[Byte]`        | `BinaryType`            | `given ProtoEncoder[Array[Byte]]` | `BinaryType`      | ✅ |
| `NullEncoder`       | Scala `Null`         | `NullType`              | `voidEncoder` (on `java.lang.Void`) | `NullType`       | ✳️ |

`NullEncoder`'s JVM class is `java.lang.Void`, but Spark's `encoderFor` reaches it only from Scala
`Null` (its first case) and rejects `java.lang.Void` with `ENCODER_NOT_FOUND`. Both drop-ins map
`Null` as Spark does. The quoted form also rejects `Void`, at compile time with the same error
class; the Mirror form and `ProtoEncoder` (`voidEncoder`) accept it, a superset. A `Null` field
encodes but does not decode, in Spark too: the constructor takes `scala.runtime.Null$` and the
deserializer passes `Object`. Checked against Spark 4.3.0 on 2026-11-30; the audit specs
(`MirrorDerivationAuditSpec`, `QuotedAgnosticDerivationSpec`) pin all of it.

#### Decimal family

| Spark encoder                  | External type             | Spark `DataType`            | ProtoCatalyst                  | ProtoType            | Status |
|--------------------------------|---------------------------|-----------------------------|--------------------------------|----------------------|--------|
| `SparkDecimalEncoder`          | `o.a.s.s.t.Decimal`       | `DecimalType.SYSTEM_DEFAULT`| —                              | —                    | ➖ deliberate (Spark coupling); drop-ins: `DEFAULT_SPARK_DECIMAL_ENCODER` |
| `ScalaDecimalEncoder`          | `BigDecimal`              | `DecimalType(38,18)`        | `given ProtoEncoder[BigDecimal]`  | `DecimalType(38,18)` | ✅ |
| `JavaDecimalEncoder` (lenient) | `java.math.BigDecimal`    | `DecimalType(38,18)`        | `javaBigDecimalEncoder`        | `DecimalType(38,18)` | ✳️ lenient flag not modelled |
| `ScalaBigIntEncoder`           | `BigInt`                  | `DecimalType(38,0)`         | `scalaBigIntEncoder`           | `DecimalType(38,0)`  | ✅ |
| `JavaBigIntEncoder`            | `java.math.BigInteger`    | `DecimalType(38,0)`         | `javaBigIntegerEncoder`        | `DecimalType(38,0)`  | ✅ |

#### Temporal family

| Spark encoder                       | External type             | Spark `DataType`                 | ProtoCatalyst                      | ProtoType                  | Status |
|-------------------------------------|---------------------------|----------------------------------|------------------------------------|----------------------------|--------|
| `DateEncoder(lenient)`              | `java.sql.Date`           | `DateType`                       | `javaSqlDateEncoder`               | `DateType`                 | ✳️ lenient flag not modelled |
| `LocalDateEncoder(lenient)`         | `java.time.LocalDate`     | `DateType`                       | `given ProtoEncoder[LocalDate]`    | `DateType`                 | ✳️ lenient flag not modelled |
| `TimestampEncoder(lenient)`         | `java.sql.Timestamp`      | `TimestampType`                  | `javaSqlTimestampEncoder`          | `TimestampType`            | ✳️ lenient flag not modelled |
| `InstantEncoder(lenient)`           | `java.time.Instant`       | `TimestampType`                  | `given ProtoEncoder[Instant]`      | `TimestampType`            | ✳️ lenient flag not modelled |
| `LocalDateTimeEncoder`              | `java.time.LocalDateTime` | `TimestampNTZType`               | `given ProtoEncoder[LocalDateTime]`| `TimestampNTZType`         | ✅ |
| `LocalTimeEncoder(precision)` (`DEFAULT_LOCAL_TIME_ENCODER` = 6 in 4.3.0) | `java.time.LocalTime`     | `TimeType(6)`| `given ProtoEncoder[LocalTime]`    | `TimeType(6)`              | ✅ encoder added in Spark 4.1; **but** `SerializerBuildHelper` throws `UNSUPPORTED_TIME_TYPE` unless the internal `spark.sql.timeType.enabled` is set — Spark hasn't lit up the default write path. ProtoCatalyst's `UnsafeRowSerializer` writes nanos-since-midnight today; cross-validate once Spark closes the gap. The drop-ins match Spark's golden (`Timed`, generated with the flag on); the bridge rejects. |
| —                                   | `java.time.OffsetDateTime`| —                                | `given ProtoEncoder[OffsetDateTime]`| `TimestampType`            | ➕ ProtoCatalyst normalises to UTC `Instant` |
| —                                   | `java.time.ZonedDateTime` | —                                | `given ProtoEncoder[ZonedDateTime]`| `TimestampType`            | ➕ ProtoCatalyst normalises to UTC `Instant` |
| —                                   | `java.util.Date`          | —                                | `javaUtilDateEncoder`              | `TimestampType`            | ➕ |

#### Intervals & variants

| Spark encoder                | External type                 | Spark `DataType`               | ProtoCatalyst                    | ProtoType                  | Status |
|------------------------------|-------------------------------|--------------------------------|----------------------------------|----------------------------|--------|
| `DayTimeIntervalEncoder`     | `java.time.Duration`          | `DayTimeIntervalType()`        | `given ProtoEncoder[Duration]`   | `DayTimeIntervalType`      | ✅ |
| `YearMonthIntervalEncoder`   | `java.time.Period`            | `YearMonthIntervalType()`      | `given ProtoEncoder[Period]`     | `YearMonthIntervalType`    | ✅ |
| `CalendarIntervalEncoder`    | `o.a.s.unsafe.CalendarInterval` | `CalendarIntervalType`       | — (only `ProtoType` + `LiteralValue`) | `CalendarIntervalType` | ➖ deliberate (Spark coupling); drop-ins: `CalendarIntervalEncoder` |
| `VariantEncoder`             | `o.a.s.unsafe.VariantVal`     | `VariantType`                  | — (only `ProtoType`)             | `VariantType`              | ➖ deliberate (Spark coupling); drop-ins: `VariantEncoder` |
| `GeographyEncoder` (Spark 4.1+) | `o.a.s.s.t.Geography`         | `GeographyType(srid)`          | —                                | —                          | ➖ deliberate (Spark coupling); drop-ins: `DEFAULT_GEOGRAPHY_ENCODER` |
| `GeometryEncoder` (Spark 4.1+)  | `o.a.s.s.t.Geometry`          | `GeometryType(srid)`           | —                                | —                          | ➖ deliberate (Spark coupling); drop-ins: `DEFAULT_GEOMETRY_ENCODER` |

#### Special / extras

| Spark encoder                                 | External type                       | Notes                                                                                        | Status |
|-----------------------------------------------|-------------------------------------|----------------------------------------------------------------------------------------------|--------|
| —                                             | `java.util.UUID`                    | ProtoCatalyst maps to `StringType` (canonical 36-char form).                                 | ➕ |
| `ScalaEnumEncoder`                            | `Enumeration#Value`                 | Scala-2 `object Foo extends Enumeration { val Bar = Value }`. Irrelevant in Scala 3. The quoted drop-in derives it (`ScalaEnum` golden); the Mirror drop-in rejects it at compile time. | ➖ N/A |
| `JavaEnumEncoder`                             | `E <: java.lang.Enum[E]`            | `javaEnumEncoder` (`StringType`). The drop-ins emit `JavaEnumEncoder` (`JavaEnums` golden); the bridge rejects. | ✅ |
| Scala 3 enum / sealed singleton variants      | —                                   | Treated as Java enum → `StringType` via `makeEnumEncoder` when every variant is a singleton; lowered to Spark as a `TransformingEncoder` over `StringEncoder` (§8.2). | ✳️ Spark has no first-class Scala-3 enum support; behaviour aligns when used through a singleton-only enum. |
| —                                             | sealed trait with data variants     | `SumType(discriminator, variants)` (§8.3).                                                   | ➕ no Spark equivalent in `DataType` |

#### Compound encoders

| Spark encoder                                    | ProtoCatalyst              | Notes                                                                                   | Status |
|--------------------------------------------------|----------------------------|-----------------------------------------------------------------------------------------|--------|
| `OptionEncoder[E]`                               | `optionEncoder[T]`         | `nullable = true`, same inner `DataType`.                                               | ✅ |
| `ArrayEncoder[E]`                                | `arrayEncoder[T]`          | `ArrayType(elem, containsNull = elem.nullable)`.                                        | ✅ |
| `IterableEncoder[C, E]` (Seq/List/Set/Vector/…)  | `seqEncoder/listEncoder/vectorEncoder/setEncoder` | `ArrayType(elem, containsNull = elem.nullable)`. ProtoCatalyst lacks `lenientSerialization`; mostly relevant for `Row` encoders. | ✳️ |
| `MapEncoder[C, K, V]`                            | `mapEncoder[K, V]`         | `MapType(k, v, valueContainsNull = v.nullable)`.                                        | ✅ |
| `ProductEncoder[K]` (case classes & tuples)      | `ProtoEncoder.derived[T]` (via Scala 3 `Mirror.ProductOf`) + explicit Tuple2..22 givens | Spark uses Scala-2 `TypeTag` reflection; ProtoCatalyst uses compile-time `Mirror`. Same resulting `StructType`. Drop-ins: both emit `ProductEncoder`; only the `scala.quoted` one follows Spark on value-class fields (the `Mirror` one rejects them) and fills the inner-class outer pointer (the `Mirror` one leaves it `None`). | ✅ |
| `RowEncoder(fields)` / `UnboundRowEncoder`       | `RowEncoder` (over `ProtoRow`) | We model rows over our `ProtoRow`, not `org.apache.spark.sql.Row`. Bridge in `spark-catalyst`. | ✳️ |
| `JavaBeanEncoder`                                | `JavaBeanEncoder.apply[T](beanClass)` | Runtime introspection in both; same `StructType` layout.                          | ✅ |
| `UDTEncoder[E]` (annotation + registry)          | `ProtoUDT[T]` + `udtEncoder` | Equivalent shape; ProtoCatalyst registers via given UDT in scope instead of Java annotation. Drop-ins: the `scala.quoted` one emits `UDTEncoder` for `@SQLUserDefinedType` and for `UDTRegistration`'s Spark-provided types; the `Mirror` one derives an annotated class as a plain struct (wrong schema) and rejects registry types. | ✳️ |
| `TransformingEncoder[I, O]` (Kryo, Java serialization) | `TransformingEncoder[T]` with `BinaryCodec` (Kryo, Java serialization, Fory) | Both produce `BinaryType` storage. ProtoCatalyst adds Fory; Spark does not.       | ✳️ |

### 7.4 Semantic divergences (worth calling out in the report)

1. **Lenient serialization flag.** Spark's `DateEncoder`, `LocalDateEncoder`,
   `TimestampEncoder`, `InstantEncoder`, and `JavaDecimalEncoder` carry a
   `lenientSerialization` flag that, when set, allows the *other* compatible
   external types as input. ProtoCatalyst's design provides distinct `given`
   instances per external type, so the implicit scope at the call site
   decides which input is accepted — there is no runtime "be lenient" switch.
   The materialised `DataType` is identical; only the input-flexibility
   surface differs. For the report, this is a *design choice*, not a gap.

2. **Sealed traits with data.** ProtoCatalyst lifts Scala 3 `enum` /
   `sealed trait` ADTs into `SumType(discriminatorField, variants)` — a
   first-class IR concept with no Spark `DataType` equivalent (§8.3). Spark would
   require representing the same shape as a UDT or as a manually-discriminated
   struct. This is an *additional capability* of ProtoCatalyst that does not
   serialize losslessly into a Spark schema; cover in the qualitative
   section of the report, not the perf table.

3. **Spark-class external types.** Five Spark types use Spark-internal
   classes as their external representation: `o.a.s.s.t.Decimal`,
   `CalendarInterval`, `VariantVal`, and (4.1+) `Geography`, `Geometry`.
   ProtoCatalyst intentionally does not add `given ProtoEncoder` instances
   for these because doing so would couple the `encoder` Scala 3 module to
   Spark. The corresponding `ProtoType` cases exist for the first three
   (`DecimalType`, `CalendarIntervalType`, `VariantType`); the spatial
   types have no IR representation at all. A `spark-catalyst` bridge is
   the right home for these if we ever need them. The drop-ins live in `encoder-spark`, which
   depends on Spark anyway, and carry Spark's own encoders for all five (`SparkLeaves` golden for
   `Decimal` and `CalendarInterval`).

4. **`Row` vs `ProtoRow`.** Spark's `RowEncoder` operates over
   `org.apache.spark.sql.Row`. ProtoCatalyst's `RowEncoder` operates over our
   own `ProtoRow` to keep the `encoder` module Spark-free. Parity at the
   *schema* level is exact; runtime row instances differ.

### 7.5 Open items from the parity audit

- [x] Audit confirms type parity. Carry the result into Phase A.
- [x] Machine-checked parity test (was Task #2). Done, and stronger than the planned
      `StructType`/`DataType` equality: `AgnosticDerivationSpec`, `AgnosticEncoderBridgeSpec` and
      `QuotedAgnosticDerivationSpec` compare the whole `AgnosticEncoder` against goldens written by
      Spark's own `encoderFor`, and `RowBytesParitySpec` compares `UnsafeRow` bytes (§5). Cells
      of the matrix still without a golden: `VariantVal`, `Geography`, `Geometry`, `Char`/`Varchar`,
      `NullEncoder` (the last is pinned by the audit specs instead; see the note under §7.3's
      String / binary / null table).
- [x] Spark-coupling for `Decimal`/`CalendarInterval`/`VariantVal` (was Task #3): `ProtoEncoder`
      stays Spark-free; the drop-ins carry Spark's own encoders (§7.4 item 3).
- [ ] Document lenient-flag design choice in the report's "Spark semantics
      preserved" sidebar so it isn't read as a missing feature.

---

## 8. Beyond Spark: the Scala 3 superset

§7 covers the **faithful subset** — where our compile-time derivation reproduces Spark's reflective
`ScalaReflection.encoderFor` structurally (§5). The derivation exists in three forms: two drop-ins,
either of which could replace `encoderFor` upstream — `AgnosticDerivation.deriveAgnosticEncoder`
(`Mirror`/`inline`) and `QuotedAgnosticDerivation.deriveAgnosticEncoder` (`scala.quoted`; the form
[DERIVATION_COMPARISON §4](DERIVATION_COMPARISON.md) recommends) — and the repo's two-layer
`ProtoEncoder → AgnosticEncoder` bridge, which stays in-repo. Where they behave differently, the
entries below say so.
This section catalogs the **Scala-3 superset**: behaviors that diverge from, or exceed, Spark's
encoder model *because of Scala 3*.

**Why a superset exists at all.** The goal is to run Spark on Scala 3, and total parity with Spark's
Scala-2.13 reflection is impossible by construction: Scala 3 has language features (notably `enum`)
that the 2.13 type world cannot even reference, so there is nothing to be "parity" with. These
entries are validated by self-consistency (§5.1). Each states: what Spark does, what we do, why,
where it's implemented, and how it's validated.

### 8.1 The derivation mechanism itself (the root divergence)

| | |
|---|---|
| **Spark** | `ScalaReflection.encoderFor[T: TypeTag]`, driven by `scala.reflect.runtime.universe`. |
| **Ours** | Compile-time derivation, in one of three forms. The two drop-ins emit `AgnosticEncoder` directly: `AgnosticDerivation.deriveAgnosticEncoder[T]` resolves `given` leaves and `scala.deriving.Mirror.ProductOf`/`SumOf` with `inline` (`summonInline`, `erasedValue`, `constValue`); `QuotedAgnosticDerivation.deriveAgnosticEncoder[T]` is a `scala.quoted` macro that walks `TypeRepr.of[T]` in `encoderFor`'s case order, with its `<:<` tests and error conditions. In-repo, `ProtoEncoder.derived[T]` (also `Mirror`/`inline`) is lowered by the bridge. No `TypeTag`, no runtime reflection. |
| **Why Scala 3** | `TypeTag` and `scala.reflect.runtime.universe` **do not exist for Scala 3 types** — `ScalaReflection` cannot run as-is, only be re-derived at compile time (by `Mirror`s, or by a `scala.quoted` walk of the same cases). This is *the* structural blocker for Spark-on-Scala-3 and the reason the project exists. |
| **Impl** | Drop-ins: `encoder-spark/…/AgnosticDerivation.scala`, `encoder-spark/…/QuotedAgnosticDerivation.scala`. Two-layer: `encoder/…/ProtoEncoder.scala` (`derived`, `deriveProduct`, `deriveEnum`, `summonEncoder`); `encoder-spark/…/AgnosticEncoderBridge.scala` (`toAgnostic`). |
| **Validation** | The entire faithful-subset parity suite (`AgnosticDerivationSpec` and `QuotedAgnosticDerivationSpec` for the drop-ins, `AgnosticEncoderBridgeSpec` for the bridge, same goldens; `RowBytesParitySpec` for the bytes) — every structurally-identical result (canonical dump, modulo class-name normalization) is produced with zero `TypeTag`. |

> Corollary: even *running* Spark's serializer codegen from a Scala 3 process crashed on stock
> 4.1.x and 4.2.x, because of the eager `val universe` (§2.1); 4.3.0 no longer has that wall
> (§2.1.1).

### 8.2 Scala 3 `enum` — simple (all-singleton)

```scala
enum Color { case Red, Green, Blue }
```

| | |
|---|---|
| **Spark** | **No encoder.** `ScalaReflection` knows only `scala.Enumeration#Value` (the Scala-2 enum); a Scala 3 `enum` is a different construct (sealed abstract class + singletons) the 2.13 type world can't reference. |
| **Ours** | `TransformingEncoder(clsTag, StringEncoder, name-codec, nullable = true)`. Also for a sealed family of `case object`s (both drop-ins). |
| **Why this shape** | Faithful round-trip: a bare `StringEncoder` would deserialize to a `String`, losing the enum. The codec maps `Color ↔ "Red"` by case name. The bridge's codec uses **Java** reflection (`Color$.MODULE$.valueOf`) — *not* the `scala.reflect.runtime` we eliminate — at ser/deser time; both drop-ins use a table of the case values generated at compile time, with no reflection at all. |
| **Impl** | Bridge: `AgnosticEncoderBridge.scala`: `StringType` case detects `scala.reflect.Enum.isAssignableFrom(clsTag.runtimeClass)` → `scala3EnumEncoder`. `ProtoEncoder` side: `deriveEnum` → all-singleton → `makeEnumEncoder` (`StringType`). Drop-ins: `AgnosticDerivation.deriveSum`, and the enum / sealed-family case of `QuotedAgnosticDerivation`'s type walk (checked before the product case), emit the same `TransformingEncoder`-over-String shape for an all-singleton sum; the codec is built at compile time rather than calling `valueOf` through Java reflection (see the files). |
| **Validation** | Self-consistency: `canonical(Color) == "Transforming[Color,StringEncoder]"` for the bridge and both drop-in forms (`AgnosticEncoderBridgeSpec`, `AgnosticDerivationSpec`, `QuotedAgnosticDerivationSpec`), and round-trips of an enum and a sealed case-object family through Spark's ser/deser (`ExecutionWallSpec`, `MirrorDerivationAuditSpec`, `QuotedAgnosticDerivationSpec`). No Spark golden possible. |

### 8.3 Scala 3 `enum` (data-carrying) / sealed-trait ADTs — sum types

```scala
enum Shape { case Circle(r: Double); case Square(s: Double) }   // or a sealed trait of case classes
```

| | |
|---|---|
| **Spark** | **No representation.** `AgnosticEncoder` has only `ProductEncoder` (struct) — there is *no sum-type encoder* in Spark's model at all. |
| **ProtoEncoder (own engine)** | **Does** encode them: `makeSumEncoder` → `ProtoType.SumType("_type", variants)` with a discriminated-union schema (`_type: String`, `_ordinal: Int`, plus per-variant data). This is a Scala-3 capability *beyond* Spark, usable by the project's own engine/serializers. |
| **Drop-ins → Spark** | **Compile-time rejection**, in both forms. `AgnosticDerivation.deriveSum` calls `scala.compiletime.error` for a sum with any data-carrying case; `QuotedAgnosticDerivation` aborts the macro with "Cannot derive an AgnosticEncoder for the data-carrying ADT …" and the field path. Either way `deriveAgnosticEncoder[Shape]` does not compile. |
| **Bridge → Spark** | **Clean rejection, at runtime.** `ProtoEncoder` derives the sum type, so the failure comes at invocation, when the bridge lowers the `SumType` and throws `IllegalArgumentException` with: *"data-carrying Scala 3 enum / sealed-trait ADT — Spark's AgnosticEncoder has no sum-type representation (a Scala-3 capability Spark's encoder model would need to grow)."* |
| **Why reject (not coerce)** | Faking a sum type as a nullable struct-of-all-variants would be lossy/ambiguous. The honest signal is: this is a real gap *in Spark's model*, not in ours — a concrete item a Scala-3-ported Spark would add. |
| **Impl** | Drop-ins: `AgnosticDerivation.deriveSum`; the enum / sealed-family case in `QuotedAgnosticDerivation`. Bridge: `AgnosticEncoderBridge.scala` `SumType` case (reject); `ProtoEncoder.makeSumEncoder` / `SumEncoder`. |
| **Validation** | Drop-ins: `AgnosticDerivationSpec` and `QuotedAgnosticDerivationSpec` assert the call fails to type-check. Bridge: it throws `IllegalArgumentException` containing `"sum-type"`. |

### 8.4 Collection / `Option` / `Map` of a case class (inline-given composition)

```scala
case class Deep(tags: Seq[Address], lookup: Map[String, Address], maybe: Option[Address])
```

| | |
|---|---|
| **Spark** | Handles `Seq[CaseClass]` etc. via runtime reflection on the element type. |
| **Ours (the subtlety)** | The element of a collection/option/map may be a *case class*, which has **no freely-summonable** `ProtoEncoder` given (case classes derive via `ProtoEncoder.derived`, not as a given). A plain `using ProtoEncoder[E]` can't reach derivation. The fix is a **Scala 3 metaprogramming** one: the collection/option/map givens are `inline given` that resolve the element via the inline `summonEncoder`, whose `Mirror.ProductOf → derived` branch composes the case class (history: M2, §10). |
| **Drop-ins** | The `Mirror` form uses the same pattern: its `Option`/collection/`Map` `inline given`s resolve the element through `summonAgnostic`, whose `Mirror.ProductOf` branch derives a case class. The `scala.quoted` form needs no such device: its type walk recurses into the element type, as `encoderFor` does. |
| **Why Scala 3** | This "inline given that derives its type argument on demand" pattern is specific to Scala 3 inline metaprogramming; it replaces what Spark does with reflection. A blanket auto-derive given would collide with the tuple/collection givens, so the targeted `inline`-`summonEncoder` route is used. |
| **Impl** | `ProtoEncoder.scala`: `inline given seqEncoder/listEncoder/vectorEncoder/setEncoder/arrayEncoder/optionEncoder/mapEncoder`, constructing via public `makeOptionEncoder`/`makeCollectionEncoder`/`makeMapEncoder` factories (inline can't reference the private encoder classes at external call sites). |
| **Validation** | Faithful-subset parity (`Deep`, for the bridge and both drop-ins) — this one *does* have a Spark golden, since `Seq[CaseClass]` is in Spark's world. |

### 8.5 Types beyond Spark (superset, but not Scala-3-language-specific)

`ProtoEncoder` supports several types Spark's `encoderFor` outright rejects
(`cannotFindEncoderForTypeError`):

| Type | ProtoEncoder maps to | Spark | Bridge today | Drop-ins |
|---|---|---|---|---|
| `java.util.UUID` | `StringType` | reject | **`TransformingEncoder` over String** (`uuid ↔ toString`/`fromString`) ✅ | same `TransformingEncoder` ✅ |
| `java.time.OffsetDateTime` | `TimestampType` | reject | **`TransformingEncoder` over String** (ISO-8601, lossless — preserves offset) ✅ | same `TransformingEncoder` ✅ |
| `java.time.ZonedDateTime` | `TimestampType` | reject | **`TransformingEncoder` over String** (ISO-8601, lossless — preserves zone id) ✅ | same `TransformingEncoder` ✅ |
| `java.util.Date` | `TimestampType` | reject | reject — could wrap `↔ Timestamp` (not yet bridged) | not supported (compile error) |
| `java.time.LocalTime` | `TimeType(6)` | has `LocalTimeEncoder` in the ADT but **rejects `TimeType` at `ExpressionEncoder` build** (`[UNSUPPORTED_TIME_TYPE]`) | reject | `DEFAULT_LOCAL_TIME_ENCODER` (`Timed` golden) |

These are part of the superset (we encode more than Spark) but are **not** Scala-3 language features
— they'd be just as derivable in Scala 2.13. UUID/OffsetDateTime/ZonedDateTime are bridged as
**String-backed `TransformingEncoder`s** that we *define* (no Spark oracle), with the plain
`toString`/`parse` codec and String base described in §4 (no `scala.reflect.runtime`; lossless where
a Timestamp base would drop the offset/zone). Validated by **self-consistent end-to-end round-trips**
through Spark's real ser/deser (`ExecutionWallSpec`, on stock 4.3.0) plus a structural shape
assertion. `java.util.Date` and `LocalTime` remain unbridged (`LocalTime` has a `LocalTimeEncoder`
in Spark's ADT, but `ExpressionEncoder` rejects `TimeType` at serializer-construction time unless the
internal `spark.sql.timeType.enabled` is set). The drop-in derivations do cover `LocalTime`.

### 8.6 Summary

| Behavior | Spark | Ours | Validation |
|---|---|---|---|
| Derivation engine | `TypeTag` + runtime reflection | compile time (`Mirror`/`inline` or `scala.quoted`), no reflection | whole parity suite |
| Simple Scala 3 `enum`, sealed `case object` family | none | `TransformingEncoder` over String (name codec) | self-consistency + round-trip |
| Data-carrying ADT / sum type | none | engine: discriminated union; to Spark: compile error (both drop-ins) / runtime reject (bridge) | self-consistency |
| Collection/Option/Map of case class | reflection | `inline given` + an inline summon (bridge, `Mirror` form); a recursive type walk (`scala.quoted` form) | parity (has golden) |
| UUID / OffsetDateTime / ZonedDateTime | reject | **`TransformingEncoder` over String** (lossless codec) | self-consistency + e2e round-trip |
| java.util.Date / LocalTime | reject | reject (not bridged); the drop-ins cover `LocalTime` | n/a (`LocalTime` in the drop-ins: `Timed` golden) |

---

## 9. Benchmark plan

- **Headline — derivation cost.** Reflective `ScalaReflection.encoderFor[T]()` /
  `ExpressionEncoder[T]()` first-call cost and **global `ScalaReflectionLock` contention** under N
  threads, vs our path. The honest claim is **no Scala reflection, no `TypeTag`, no
  `ScalaReflectionLock`** — *not* "zero runtime": `ProtoEncoder.derived` + the bridge still do
  plain object construction at runtime (cheap, allocation-bounded, lock-free, and amortized to once
  per type when held in a `given`/`val`, exactly as Spark caches `ExpressionEncoder`). Benchmark
  that exact path (first-call and cached) rather than claiming it away.
- **Support — serialization throughput/allocation.** The existing UnsafeRow / Arrow
  microbenchmarks (the lambda encoders; REPORT §10), cross-arch (EC2 work) for credibility.
- **Corpus.** TPC-H schemas + nested fixtures (Struct/List/Map/Option) + primitives/boxed/temporal/
  decimal/enum.

### 9.1 Results (M5)

The exact lock is `ScalaSubtypeLock.synchronized { t1 <:< t2 }` in `ScalaReflection.isSubtype`,
taken on **every** subtype check in `encoderFor`'s dispatch — because Scala 2's `<:<` is not
thread-safe (scala/bug#10766). So Spark serializes all encoder derivation on one global lock;
compile-time Scala 3 derivation has no runtime `<:<` and no lock.

`SparkEncoderDerivationBenchmarks` (`ScalaReflection.encoderFor[Lineitem]`, Scala 2.13) and
`EncoderDerivationBenchmarks` (`toAgnostic(ProtoEncoder.derived[Lineitem])`, Scala 3) derive the same
16-field `AgnosticEncoder`; the `deriveMixed` variant (8 distinct types/op, no repeat) closes the
"it's cached" loophole. The result: the compile-time path is orders of magnitude faster, and
Spark's derivation gets *slower* with more threads (lock contention) while ours scales with cores;
how far Spark degrades depends on the CPU. This measures **derivation** (building the encoder), not
execution, and ours is plain lock-free object construction, not "zero runtime". The figures, hosts
and caveats are in [REPORT §9](REPORT.md) (compile-time `scalac` cost in §9c); the drop-in forms
are measured in [DERIVATION_COMPARISON §3](DERIVATION_COMPARISON.md).

---

## 10. Milestones (each independently reviewable)

- **M0 — Bridge spike — ✅ DONE.** `AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Person])`
  is **structurally identical** to Spark's `ScalaReflection.encoderFor[Person]` (golden:
  `Product[Person](id:PrimitiveIntEncoder!,name:StringEncoder?,active:PrimitiveBooleanEncoder!,score:PrimitiveDoubleEncoder!)`).
  Two findings: (a) `ProtoEncoder`'s `PrimitiveEncoder.nullable` is hardcoded `false` for *all*
  leaves (so `String` came out non-nullable) — the bridge takes nullability from the lowered child's
  `.nullable` (Spark's `!isPrimitive` rule) instead; the `ProtoEncoder` bug should be fixed at source
  in M1. (b) the §2.1 secondary-surface / no-in-process-execution finding (**since resolved** — see
  M6 and §2.1.1).
- **M1 — Leaf coverage — ✅ DONE.** All leaf nodes lowered with `clsTag` disambiguation, structural
  parity green for `Primitives` (7 unboxed), `Boxed` (7 boxed), `Scalars` (String/Binary/Scala+Java
  Decimal at `(38,18)`/BigInt), `Temporal` (Date/LocalDate/Timestamp/Instant/LocalDateTime/Duration/
  Period, all `lenient=false`). The canonical dump now captures decimal precision/scale and
  `lenientSerialization`. Extensions `UUID`/`OffsetDateTime`/`ZonedDateTime` are now lowered as
  String-backed `TransformingEncoder`s (M4, done); `java.util.Date`, `LocalTime`, boxed `Char`, and
  Java enums remain rejected by the bridge (D3 — no faithful Spark target).
  *Deferred:* fixing `ProtoEncoder.PrimitiveEncoder.nullable` at source — the bridge takes
  nullability from the lowered child's `.nullable` (Spark-correct) regardless, and changing the core
  `encoder/` module carries UnsafeRow/Arrow regression risk; tracked as a separate follow-up.
- **M2 — Recursive — ✅ DONE (partial).** D1=A landed: `ProtoEncoder` now exposes `optionElement`/
  `collectionElement`/`mapKeyValue` (additive; no regressions — `encoder` 268, `encoder-spark` 157).
  Bridge lowers Option (checked first — its `catalystType` hides it), Array→`ArrayEncoder`,
  Seq/List/Vector/Set→`IterableEncoder` (clsTag simple names matched Spark's with no alignment
  needed), Map→`MapEncoder`, nested Product, and combinations (`Seq[Option[Int]]`). containsNull/
  valueContainsNull taken from the lowered child's `.nullable`. Structural parity green for
  Opts/Colls/Maps/Nested/Wrapped.
  **Engine gap — ✅ FIXED.** `ProtoEncoder` now derives *collection/option/map of a case class*
  (`Seq[Address]`, `Map[String,Address]`, `Option[Address]`). The collection/option/map givens were
  changed from `given X(using ProtoEncoder[element])` to **`inline given`** that resolve the element
  via the existing inline `summonEncoder` (§8.4). The previous design only worked when the element
  used `derives ProtoEncoder` (companion given); the bridge derives via `ProtoEncoder.derived[T]` (no
  companion givens), so it hit the gap. Because the inline givens construct private encoder
  classes, construction is routed through public `makeOptionEncoder`/`makeCollectionEncoder`/
  `makeMapEncoder` factories (else the private class isn't accessible when the given inlines at an
  external call site). `Deep` (Seq/Map/Option of `Address`) now passes structural parity. No
  regressions: `encoder` 268, `encoder-spark` 158, `arrow` 158, `query` 166. *(Tuple-of-case-class —
  e.g. a field `(String, Address)` — also works: the generic `Mirror.ProductOf` path derives it as
  `Product[Tuple2]` with `_1`/`_2`, byte-identical to Spark's golden; the explicit tuple givens are
  bypassed for it. Locked in by `HasTupleCC` parity + an end-to-end round-trip in
  `ExecutionWallSpec`.)*
- **M3 — Parity harness — ✅ DONE.** Structural parity vs `ScalaReflection.encoderFor` over the
  corpus: goldens generated on 2.13 by `AgnosticParityFixtures`, asserted on Scala 3 by
  `AgnosticEncoderBridgeSpec` (bridge), `AgnosticDerivationSpec` and `QuotedAgnosticDerivationSpec`
  (the two drop-ins, M7). The schema of an
  `ExpressionEncoder` built from the derived encoder is checked for `Person`.
- **M4 — Tail / Scala-3 superset — partial.** Reproduce Spark where it has an encoder, define
  behavior where it doesn't (§5.1); the per-behavior catalog is §8.
  - ✅ **Scala 3 `enum` (simple, all-singleton)** → `TransformingEncoder` over `StringEncoder` with a
    name codec (§8.2). Test asserts `Transforming[Color,StringEncoder]`.
  - ✅ **Data-carrying Scala 3 enum / sealed-trait ADT** → clean rejection (§8.3).
  - ✅ **String-backed extensions** `UUID`, `OffsetDateTime`, `ZonedDateTime` → `TransformingEncoder`
    over `StringEncoder`, validated by round-trip (§8.5).
    Java enums (`JavaEnumEncoder`) are now in both drop-ins, parity-tested with
    JDK enums (`DayOfWeek`, `TimeUnit`), so no shared `.java` enum was needed; the bridge still lacks
    them. Still deferred: `java.util.Date`.
- **M5 — Benchmark — ✅ DONE (`-f3`).** `SparkEncoderDerivationBenchmarks` (2.13) +
  `EncoderDerivationBenchmarks` (Scala 3), plus a `deriveMixed` pair (8 distinct types/op, no repeat
  — closes the "encoders are cached" loophole) that confirms the degradation is the lock
  (`ScalaSubtypeLock`), not per-type cost. Results in §9.1 and [REPORT §9](REPORT.md). These
  numbers are for the bridge path; both drop-ins are measured separately (`DerivationApproachBenchmarks`,
  REPORT §11c, [DERIVATION_COMPARISON §3](DERIVATION_COMPARISON.md)). Compile-time cost:
  `scripts/compile-bench/` (REPORT §9c, §11c). Remaining: cross-arch EC2 sweep.
- **M6 — Break the execution wall — ✅ DONE (§2.1.1; upstream, stock since Spark 4.3.0).**
  `spark-reflection-patch` was Spark 4.1.2's `ScalaReflection` with two lines changed (lazy `universe`; `encodeFieldNameToIdentifier` via
  `NameTransformer.encode`), compiled on 2.13 and shadowing Spark's copy on `encoder-spark`'s test
  classpath. `ExecutionWallSpec` then round-trips real values (29 cases across the corpus then; 65 now, through
  the bridge and each drop-in form) through
  Spark's **unmodified** codegen ser/deser **from a Scala 3 process** — turning structural parity
  into observed behavioral parity. Full `encoder-spark` suite stays green.
- **M7 — Single-macro upstream form — ✅ DONE (REPORT §11b, §11c).** The in-repo path is two layers
  (`ProtoEncoder.derived` → `AgnosticEncoderBridge.toAgnostic`) only because `ProtoEncoder` also
  targets non-Spark backends. Inside Spark there is no second IR, so the upstream artifact collapses to
  a *single* macro that emits `AgnosticEncoder` directly — no `ProtoType`, no bridge. It exists in two
  implementations, both in `encoder-spark`:
  - `AgnosticDerivation.deriveAgnosticEncoder[T]` — `Mirror`/`inline`: implicit resolution over
    `given` leaves plus `Mirror.ProductOf`/`SumOf`; the call site needs `import AgnosticDerivation.given`
    and a `Mirror.Of[T]`. `AgnosticDerivationSpec` validates it against the **same** goldens the
    bridge passes (§5; full corpus + Scala-3 enum + UUID/Offset/Zoned extensions, 20 cases at the
    time), and `MirrorDerivationAuditSpec` pins where it still differs from Spark.
  - `QuotedAgnosticDerivation.deriveAgnosticEncoder[T]` — `scala.quoted`: a compile-time `TypeRepr`
    walk that transliterates `encoderFor` case for case (same order, `<:<` tests and error
    conditions); no import, no `Mirror` bound. It also covers what a `Mirror` cannot see
    (`@SQLUserDefinedType`/`UDTRegistration`, `scala.Enumeration`, value-class fields, outer
    pointers, Spark's `newBuilder` rule) and raises Spark's run-time rejections at compile time with
    the error class and path. `QuotedAgnosticDerivationSpec` validates it against the same goldens
    and asserts `==` with the `Mirror` form wherever both derive.

  Both depend only on Spark's encoder model and the stdlib, both are recompiled under Spark's
  package by `dropInGuard`, both match the byte goldens (`RowBytesParitySpec`) and both pass on the
  master nightly (`tools/master-probe`). `ExpressionEncoder` builds from either. One improvement the
  out-of-tree runtime bridge can't make: a data-carrying ADT is rejected at **compile time**, not at
  invocation. Either file is what a `spark-sql-encoder-3` module would ship in place of `encoderFor`;
  [DERIVATION_COMPARISON §4](DERIVATION_COMPARISON.md) recommends the `scala.quoted` form and keeps
  the `Mirror` form as the simpler alternative. (Both still consume Spark's `AgnosticEncoder` from
  the 2.13 jars via `for3Use2_13`; compiling `spark-sql-api` itself on Scala 3 — whose encoder
  closure couples through `DataType` to the SQL parser + json4s — is the larger, separate step in
  REPORT §13.)

---

## 11. Non-goals (this phase)

- **Not a plugin / not integration.** Stock Spark = oracle + baseline only.
- **Upstreaming / forking Spark** — the final, separate phase; M0–M5 stand against stock jars.
- **Java-bean inference, `Row` encoders** — out of scope (not Scala-3 blockers).
- The lambda (`InlineRowSerializer` / UnsafeRow / Arrow) encoders remain benchmark artifacts; this
  initiative adds the *derivation-to-Spark* bridge.

---

## 12. Residual questions (post-decisions)

All load-bearing decisions are resolved in §0. The two details left for implementation are both
answered:
- ~~Exact collection `clsTag` Spark's `createIterableEncoder` produces per declared type (Seq/List/
  Vector/Set) — align `ProtoEncoder`'s collection givens to match (M3).~~ **Answered (M2):** the
  `clsTag` simple names already matched Spark's with no alignment needed; the `Colls` parity golden
  locks it in.
- ~~Scala 3 `enum` → `ScalaEnumEncoder` parent-`Class` capture specifics (M4).~~ **Answered (M4):**
  moot. `ScalaEnumEncoder` is for `scala.Enumeration`; a simple Scala 3 `enum` is encoded as a
  `TransformingEncoder` over `StringEncoder` instead (§8.2).
