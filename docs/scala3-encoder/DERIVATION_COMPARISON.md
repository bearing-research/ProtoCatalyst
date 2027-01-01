# Two compile-time derivations of `AgnosticEncoder`: `Mirror`/`inline` vs `scala.quoted`

**In plain terms.** This project replaces Spark's reflective `encoderFor`, which builds encoders at
run time, with a function that builds the same encoder description (`AgnosticEncoder`) at compile
time. There are two ways to write that function in Scala 3, and the repo has both:
- **A** uses Scala 3's typeclass features (`given` instances and the compiler's `Mirror` description
  of a case class);
- **B** is a `scala.quoted` macro, code that runs inside the compiler and walks the type the same way
  Spark's `encoderFor` does.

This document checks each against Spark's own output (§1–§2), measures both (§3), and recommends
one (§4). Unfamiliar terms are in the [glossary](GLOSSARY.md).

**Status (2026-11-30):** both implemented, both checked against Spark-generated structural and
byte-level goldens, both benchmarked on dedicated cores. Companion to REPORT §11b (the single-file
drop-in, which either form can be) and §11c (this comparison).

Scala 3 offers two reflection-free ways to replace Spark's `ScalaReflection.encoderFor[T: TypeTag]`:

| | **A — `Mirror`/`inline`** | **B — `scala.quoted` macro** |
|---|---|---|
| File | `encoder-spark/…/AgnosticDerivation.scala` | `encoder-spark/…/QuotedAgnosticDerivation.scala` |
| Mechanism | Implicit resolution: `summonFrom`/`summonInline` over `given AgnosticEncoder[X]` leaves, `Mirror.ProductOf`/`SumOf` for structure | A compile-time recursive walk over `quotes.reflect.TypeRepr`, emitting the `AgnosticEncoder` constructor tree |
| Relation to Spark's code | A new algorithm (typeclass-style) | A transliteration of `encoderFor(tpe, seenTypeSet, path)`: the same case order, the same `<:<` tests and the same error conditions, with `universe.Type` replaced by `TypeRepr` |
| Call site | `import AgnosticDerivation.given`; `deriveAgnosticEncoder[T]` | `deriveAgnosticEncoder[T]`; no import, no `Mirror` bound |
| Size | 434 lines (321 non-comment) | 487 lines (389 non-comment); Spark's `encoderFor` body is ~142 |
| Dependencies | Spark encoder model + stdlib | Spark encoder model + stdlib + `javax.lang.model.SourceVersion` (as Spark uses) |
| Drop-in guard | ✅ `dropInGuard` module: recompiled under `org.apache.spark.sql.catalyst.encoders` on a Spark-only classpath | ✅ same module |

Wherever both derive, they emit the same `AgnosticEncoder` value. `QuotedAgnosticDerivationSpec`
asserts `==` node for node on all 8 TPC-H schemas and the nested corpus. `RowBytesParitySpec`
asserts that both make Spark write the same `UnsafeRow` bytes as its reflective encoder.

---

## 1. Audit of the `Mirror` form (A) against Spark's `encoderFor`

Method: the parity corpus was extended from 14 to 21 Spark-generated goldens (22 since `Timed`, for
`LocalTime`, joined). The new goldens cover
shapes Spark's `encoderFor` supports but the original corpus never exercised
(`AgnosticParityFixtures`: `MoreColls`, `SparkLeaves`, `BoxInt`, `JavaEnums`, `ScalaEnum`,
`ValueClass`, `NestedColls`). Scala-3-side fixtures cover behavior Spark rejects or defines at run
time (`ParityCorpus.scala`). The canonical dump was also tightened. It now renders every non-closure
field: field metadata, iterable `lenientSerialization`, the presence of an outer pointer, Map and
enum classes, and full names for library classes (`collection.Seq` ≠ `immutable.Seq`). There are
also 23 byte-level goldens (24 now): the `UnsafeRow` Spark writes for a fixed value of each corpus type
(plus all-null and all-`None` variants). Every finding below is pinned by a test in
`MirrorDerivationAuditSpec`, so a change shows up as a deliberate test change.

**Root cause of the gaps.** Spark dispatches by *subtype* over an open set of types while walking
one type tree. A dispatches by *implicit resolution*: its `given`s can match subtypes (the
collection and Java-enum `given`s now do), but there is no type walk. So there is nowhere to keep a
seen-set, read an annotation, inspect a type's prefix or owner, or test a name character by
character.

### 1a. Fixed in this audit
These gaps were found by the audit and fixed in A. Each fix is checked against the Spark golden,
the byte golden and a round-trip through Spark's ser/deser.

| Was | Now |
|---|---|
| Only `Seq`/`List`/`Vector`/`Set`/`Map` exactly; `IndexedSeq`, `ArrayBuffer`, `collection.Seq`, `ListSet` rejected | any `collection.Seq`/`collection.Set`/`collection.Map` subtype (mutable maps since 2026-12-31), with the type's own runtime class |
| `Decimal`, `CalendarInterval`, `LocalTime`, `VariantVal`, `Geometry`, `Geography`, `Row` rejected | leaf `given`s, Spark's own encoder values |
| Java enums rejected | `given` for any `E <: java.lang.Enum[E]` → `JavaEnumEncoder` |
| **Bug:** a sealed family of `case object`s compiled, then failed at decode (its codec called `valueOf` on a companion a trait does not have) | Scala 3 enums and sealed case-object families decode through a table of the case values generated at compile time: no `Class.forName`/`getMethod`, so also no `native-image` reflection config |
| A field named with a Java keyword was accepted (Spark: `INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME`) | compile error with Spark's error class and the field name (an `inline match` on the label) |

Runtime cost of the fixes: none on the benchmarked shapes. Allocation per TPC-H encoder is
unchanged (§3), and bytecode per call site was unchanged at the time.

### 1b. Fixed on 2026-12-29 (both forms)
A second review ran more shapes through Spark 4.3.0's reflective `encoderFor` on Scala 2.13 and
through both forms. The fixes are pinned by tests in `MirrorDerivationAuditSpec` and
`QuotedAgnosticDerivationSpec`. Their expected encoders are written in the specs, taken from that
2.13 run. They are not in the golden sets yet, because both sets must hold the same corpus and the
master set was not regenerated.

| Gap | Form | Was | Now |
|---|---|---|---|
| Value class as a type argument, e.g. `(Int, Meters)` | B | derived as `Double`, then a `ClassCastException` at encode | a product, as Spark; only a field *declared* as a value class is unwrapped |
| MLlib `Vector` and `Matrix` | B | rejected as data-carrying ADTs (they are sealed traits) | `UDTEncoder`, checked against Spark's own MLlib 4.3.0 |
| Case class with a user's UDT in `UDTRegistration` | A, B | a plain struct, silently | `UDTEncoder` |
| Second parameter list | B | its fields dropped, then a failure at decode | all lists become fields |
| Trait built by its companion's `apply`, sealed or not | B | rejected | derived, as Spark does |
| Abstract class extending `Product` | B | rejected at compile time | derived from its constructor, as Spark does; in Spark too, it cannot be decoded |
| Class in an object in a class | A, B | no outer pointer | outer pointer |
| `Option[Nothing]`, the type of `None` | B | rejected | `OptionEncoder(NullEncoder)` (Spark throws a `MatchError` on `None.type` itself) |
| Wide and nested types | A, B | one method per call site: "Method too large" | one local method per nested product and per 16 (A) or 32 (B) further fields. B emits each distinct product type once |
| Width at the default `-Xmax-inlines` | A | failed at 29 `Int` or 28 `Option` fields | 254 fields, the JVM's constructor limit |
| Nesting at the default `-Xmax-inlines` (two-field classes) | A | 6 classes deep | 10 classes deep |
| `@SQLUserDefinedType` case class | A | a plain struct, silently | `UDTEncoder` (the annotation is read from the runtime class) |
| Member class of a class | A | no outer pointer | outer pointer |
| Digit-led field name (`` `1st` ``), `java.lang.Void` | A | accepted | rejected at compile time |
| `Some[T]`, `None.type` | A | structs | `OptionEncoder` |

### 1c. Limits of the model — still differs from Spark
Spark-supported, but rejected at compile time (safe, but an API regression if A replaced
`encoderFor`):

| Type | Spark's encoder | Why A cannot |
|---|---|---|
| `scala.Enumeration#Value` | `ScalaEnumEncoder(parent, …)` | the owning object is reachable only from the type's prefix; Scala 3 rejects type projection on an abstract type, so no `given` can bind it |
| A value class (`m: Meters`, `(Int, Meters)`, `Meters extends AnyVal`) | the underlying type for a field declared so, a product elsewhere | no `Mirror` is synthesized for a value class, so its underlying field is invisible |
| A UDT that is not a case class (MLlib `Vector`/`Matrix`) | `UDTEncoder` | no `Mirror` |

A recursive type (`Tree(kids: Seq[Tree])`) is rejected, as Spark does too, but with the generic
"Cannot find or derive" text. The message names no type, no field and no cycle.

Both forms expand a case class's fields at compile time, before the run-time UDT check. So a case class
that is a UDT must still have fields that derive, with one exception: B sees the annotation and skips
the fields of a `@SQLUserDefinedType` class. Spark never looks at a UDT's fields.

No silent difference is known. Until 2026-12-31 the root type went straight to its `Mirror`, so
`Some[T]` at the root derived as a struct, `Option[T]`, `Seq[T]` and `Int` at the root were rejected,
and a Scala 3 enum extending `java.lang.Enum` got a different encoder at the root than as a field.
Those root types now go to the `given`s, as they do in a field. A case class at the root still
derives from its `Mirror` without looking for a `given` of its own type, so
`given AgnosticEncoder[Foo] = deriveAgnosticEncoder[Foo]` is safe. `Option[Nothing]` and
`Seq[Nothing]` fields were rejected too, and now get `NullEncoder` elements, as in Spark.

### 1d. Everything else checks out
All 22 Spark goldens except `ScalaEnum` and `ValueClass` match, structurally and byte for byte.
Every corpus type round-trips through Spark's real serializer and deserializer. The full
`encoderSpark` suite passes (999 tests).

---

## 2. The `scala.quoted` form (B)

`QuotedAgnosticDerivation.deriveAgnosticEncoder[T]` is a `${ … }` macro. At compile time it walks
`TypeRepr.of[T]` exactly as Spark's `encoderFor` walks `universe.Type`, in Spark's order:

1. `Null` → `NullEncoder`;
2. primitives, boxed primitives, `Array[Byte]`;
3. Java enums, `Enumeration#Value`;
4. scalar leaves, from `String` through `Row`, plus String-backed extensions for `UUID`,
   `OffsetDateTime` and `ZonedDateTime` (the same encoders A emits);
5. `@SQLUserDefinedType`;
6. `Option`, `Array`;
7. `Seq`/`Set` subtypes, using Spark's `newBuilder` runtime-class rule; `scala.collection.Map` subtypes;
8. Scala 3 enums and sealed families;
9. products (`Product` or `DefinedByConstructorParams`), with a seen-set, field-name validation,
   the value-class rule and the inner-class outer pointer;
10. `UDTRegistration` for Spark-provided types;
11. a compile error.

It emits only the `AgnosticEncoder` constructor tree. At run time it allocates the same nodes A
does, and no type analysis is left.

**Parity:** all 22 structural goldens and all 24 byte goldens.

**Spark's run-time rejections at compile time, with Spark's error class and `WalkedTypePath`:**
```
[CIRCULAR_CLASS_REFERENCE] Cannot have circular references in class, but got the circular reference of class Tree.
  - root class: "Tree"
  - field (class: "Seq[Tree]", name: "kids")
  - array element class: "Tree"

[ENCODER_NOT_FOUND] Not found an encoder of the type List[Int] to Spark SQL internal representation.
  - root class: "Box[List[Int]]"
  - field (class: "List[Int]", name: "value")
```
Field names: both Java keywords (`` `class` ``) and non-identifiers (`` `1st` ``) are rejected, as
Spark rejects them. (`` `a b` `` is accepted by both Spark and B: `NameTransformer.encode` turns it
into `a$u0020b`.)

**Execution.** Spark's real serializer and deserializer run on B's encoders (the same patched test
classpath as `ExecutionWallSpec`). The round-trips cover: TPC-H `Lineitem`, every Spark scalar and
temporal leaf, nested collections, collection subtypes (which rebuild as `ArrayBuffer`/`ListSet`),
Spark `Decimal` + `CalendarInterval`, Java and Scala enums, value-class fields, a
`@SQLUserDefinedType` field, Scala 3 enum and sealed-case-object fields, and an inner class with a
registered outer scope. `ExecutionWallSpec` also runs its whole corpus through B as well as A, plus
B's `Enumeration`, value-class and UDT shapes. `SparkSessionWallSpec` runs a typed `Dataset` query on
a stock session with each form's encoders, and one over B-only shapes.

**Deliberate deviations from Spark (documented in the source):**
- `UDTRegistration` is consulted at run time for every product and for every type under
  `org.apache.spark.` (MLlib `Vector`/`Matrix`). A user type that is neither is a compile error even
  if it will be registered, because the registry is not known at compile time. The version for Spark
  master (`tools/spark-master/derivation.patch`) does as Spark does: both forms look such a class up
  at run time, and it has no encoder only then.
- Opaque type aliases are not seen through. Public `quotes.reflect` has no API to expand an opaque
  alias outside its scope (`translucentSuperType` is compiler-internal), so this was dropped rather
  than shipped half-working. A cannot see through them either.

---

## 3. Benchmarks

**The timings predate the changes in §1b; the bytecode figures do not.** Bytecode per call site
does not depend on the machine, so it was re-measured on the merged code (2026-12-30, same harness,
N=100): A went from 1,656 B to 1,473 B and B from 1,157 B to 1,330 B. A quick check on a shared
4-vCPU container (2026-12-29, not citable) found allocation unchanged (1,056 B for `Lineitem`), and
run time and warm `scalac` time unchanged within noise. The next pod run should replace the timings.

**Machine.** RunPod `cpu5c` CPU pod (Secure Cloud, EUR-IS-1), 16 vCPU of an AMD EPYC 4564P
(16 cores / 32 threads, two DDR5 channels). The container's cpuset was not readable, so whether those
vCPUs are dedicated cores is not recorded. The host was quiet: load average 1.6–8 throughout. Linux
x86-64, Temurin JDK 21.0.13, **Scala 3.9.0**, Spark 4.3.0, run on 2026-11-30. Driver:
`scripts/derivation-bench-pod.sh` (step 1 of `scripts/encoder-bench-pod.sh`), strictly sequential.
Committed artifacts (JMH JSON, `compile-bench.txt`, `machine.txt`, the load log):
[`data/20261130-encoder-bench-runpod-cpu5c-scala390/`](data/20261130-encoder-bench-runpod-cpu5c-scala390/).
The source was `31e8405`, sent as a `git archive` tarball. Single-threaded errors are 0.3–3%.

**Three runs, two CPUs.** The same script ran twice before on the same pod type, both times on 8
dedicated cores of an AMD EPYC 9575F with Scala 3.8.1:
- 2026-11-28, Spark 4.1.2, quiet host, load 9–17
  ([`data/20261128-derivation-runpod-cpu5c/`](data/20261128-derivation-runpod-cpu5c/));
- 2026-11-29, Spark 4.3.0, busy host, load 80–147
  ([`data/20261129-encoder-bench-runpod-cpu5c-spark430/`](data/20261129-encoder-bench-runpod-cpu5c-spark430/)).

The single-threaded figures agree across all three to within a factor of about 1.6, and every
ordering below holds in all three. The 8-thread figures depend on the CPU, in both directions:
- Spark's lock-bound derivation keeps 0.76× of its single-threaded rate at 8 threads here, against
  0.23× on the 9575F.
- The compile-time forms stop near 21.5 M ops/s here, about 23 GB/s of allocation, against about
  60 M on the quiet 9575F.

So the 8-thread speed-ups are about 6,000× here and up to about 74,000× on the 9575F. REPORT §9
(cross-host check) has the side-by-side table. A local run on the 8-core Apple M1 also gave the same
orderings; it was taken under external load (`results/20261128T223334Z-derivation-approaches-quiet/`,
not cited).

### 3a. Run time: building the `AgnosticEncoder`

**Allocation per op** (JMH `-prof gc`, `gc.alloc.rate.norm`):

| | Lineitem (16 fields) | Mixed (8 TPC-H types) |
|---|---:|---:|
| Spark reflective `encoderFor` | 63,250 B | 275,367 B |
| Bridge (`ProtoEncoder` → `toAgnostic`) | 4,448 B | 19,256 B |
| **A — Mirror** | **1,056 B** | **4,208 B** |
| **B — quoted** | **1,056 B** | **4,208 B** |

A and B allocate *exactly* the same bytes: they build the same node graph, and no type analysis is
left at run time. Both allocate **60–65×** less than Spark, and **4.2–4.6×** less than the bridge.

**Throughput** (ops/s, JMH `-f 3 -wi 5 -i 5`, ± 99.9% CI; single-threaded errors are 0.3–3%):

| | Lineitem, 1 thr | Mixed, 1 thr | Lineitem, 8 thr | Mixed, 8 thr |
|---|---:|---:|---:|---:|
| Spark reflective | 4,767 ± 98 | 1,109 ± 22 | 3,611 ± 99 | 845 ± 26 |
| Bridge | 1.13 M ± 0.004 M | 252 K ± 8 K | 5.05 M ± 0.03 M | 1.17 M ± 0.01 M |
| **A — Mirror** | **11.5 M ± 0.09 M** | **1.93 M ± 0.01 M** | **21.4 M ± 0.28 M** | **5.40 M ± 0.03 M** |
| **B — quoted** | **18.4 M ± 0.12 M** | **2.26 M ± 0.04 M** | **21.6 M ± 0.08 M** | **5.39 M ± 0.04 M** |

Speed-ups over Spark's `encoderFor`:

| | Lineitem, 1 thr | Mixed, 1 thr | Lineitem, 8 thr | Mixed, 8 thr |
|---|---:|---:|---:|---:|
| Bridge | 237× | 228× | 1,400× | 1,380× |
| A — Mirror | **2,410×** | **1,740×** | 5,920× | 6,390× |
| B — quoted | **3,850×** | **2,040×** | 5,970× | 6,380× |

Reading:
- **The drop-in is ~2,400× faster than Spark single-threaded, not ~240×.** The REPORT §9 headline
  table measures the bridge, which is the repo's two-layer path and is not proposed upstream (237×
  here, 270–308× on the 9575F, 389× on the M1 with 4.1.2). The file proposed upstream is about **10×**
  faster again than the bridge (16× for B).
- Spark's throughput *falls* from 1 to 8 threads (4,767 → 3,611) because its derivation serializes
  on a global lock (REPORT §9d). On the 9575F it fell much further, 3,429 → 821. The compile-time
  forms scale 1.2–4.6× here, likely capped by memory bandwidth, and 2.8–6.7× on the quiet 9575F.
- **B is faster than A single-threaded: 1.60× on Lineitem, 1.17× on Mixed** (1.56× and 1.09× on the
  quiet 9575F, 1.33× and 1.06× on the busy one). The allocation and the output are identical. The
  local M1 run showed the same direction (B 10.9 M vs A 8.7 M on Lineitem). The cause is code
  shape, not work, and was not investigated further. At 8 threads here the two are equal, both at
  the bandwidth ceiling; on the quiet 9575F B led by 3% on Lineitem and 10% on Mixed.

### 3b. Compile time: what the user pays in scalac

`scripts/compile-bench/run.sh`. N TPC-H-shaped case classes (12 fields: nested case class,
`Option`, `Seq`, `Map`, `BigDecimal`, `java.time`) are precompiled once. Then only the call sites
are compiled against them, one `def eN = derive[CN]` per type. "none" references the types without
deriving, and subtracting it isolates derivation. Warm = one JVM, 3 warm-up rounds plus 5 measured,
round-robin over the variants (what sbt/zinc sees). Cold = a fresh JVM per compile, 3 JVMs per
variant (a clean CI build).

**Per derived type** (variant − none):

| | Bytecode per call site | Warm, N=100 (median / best) | Warm, N=25 (median) | Cold, N=100 (median) |
|---|---:|---:|---:|---:|
| A — Mirror | 1,473 B | 11.7 / 11.6 ms | 14.2 ms | 32.9 ms |
| **B — quoted** | **1,330 B (−10%)** | **5.4 / 5.2 ms** | **7.9 ms** | **20.5 ms** |
| Bridge | 2,075 B | 10.4 / 10.4 ms | 12.7 ms | 30.9 ms |

B compiles in under **half A's time** warm and **~0.6×** cold, and emits ~10% less bytecode per
call site. (Scala 3.9.0; on 3.8.1 the quiet 9575F run measured A 9.0 / B 4.4 ms warm and
31.9 / 20.7 ms cold, and the busy one 10.4 / 5.3 ms and 42.1 / 24.6 ms; same ratios. 3.9.0 emits
about 1% less bytecode for A and the same for B.) The reason: B makes one direct tree walk, while A runs an implicit search per field
(`summonFrom` over every `given`) and an inline expansion. For scale: REPORT §9c's "~20 ms per type"
is the M1's order of magnitude. On this machine every form costs about 5–12 ms per type warm and
20–33 ms cold.

### 3c. Summary

| | A — Mirror | B — quoted |
|---|---|---|
| Spark parity, 22 structural goldens | 20 / 22 (`Enumeration`, value-class fields compile-rejected) | ✅ 22 / 22 |
| Spark parity, `UnsafeRow` bytes | ✅ every type it derives (22 / 24) | ✅ 24 / 24 |
| Silent divergences from Spark (§1c) | 0 known | 0 known (2 documented deviations, §2) |
| Error messages | generic, no type/path (keyword field names: Spark's error class + name) | Spark's error class + `WalkedTypePath` |
| Spark's run-time rejections at compile time | data-carrying ADT, all invalid field names | ADT, cycles, all invalid field names, unsupported types |
| Enum / case-object codec | generated value table | generated value table |
| Run-time allocation / output | 1,056 B, identical tree | 1,056 B, identical tree |
| Throughput, 1 thread (Lineitem / Mixed) | 11.5 M / 1.93 M ops/s | 18.4 M / 2.26 M ops/s |
| Bytecode per call site | 1,473 B | 1,330 B |
| Warm scalac per type | ~12 ms | ~5.4 ms |
| Source size | 321 code lines | 389 code lines |
| Call-site ceremony | `import …AgnosticDerivation.given` | none |
| User-supplied leaf `given`s | yes (implicit search) | no (like Spark's `encoderFor`) |

---

## 4. Recommendation

**Propose B (the `scala.quoted` walk) as the upstream `encoderFor` replacement. Keep A as the
documented simpler alternative.**

- **Reviewability.** B *is* `encoderFor`, case for case, in the same order. A Spark reviewer can
  diff it against `ScalaReflection.scala` line by line. A is a different algorithm, so its
  equivalence has to be argued from tests.
- **No API regression.** Every Spark-supported shape in the corpus derives identically under B.
  Under A, `Dataset[T]` code using `scala.Enumeration`, value classes or MLlib vectors would stop
  compiling. These are limits of the `Mirror` model (§1c), not bugs left unfixed.
- **Better failures.** Spark's own error classes, plus the walked path, at compile time.
- **Costs nothing at run time and less at compile time.** Same tree, same bytes allocated, faster
  single-threaded; about half A's scalac time.
- **What B costs.** ~25% more code lines than A; the `scala.quoted` API rather than the simpler
  `Mirror`; and no user `given` hook (the same as Spark today; it could be added as an
  `Expr.summon` before the walk).

**On Spark master:** both forms were checked against the stock nightly `5.0.0-20261127.012411-103`
(`tools/master-probe/`).
- Both compile under Spark's package name.
- Both match the goldens master's own reflective `encoderFor` writes (`tools/master-goldens`),
  structurally and byte for byte (134 checks). Those equal 4.3.0's on the whole corpus.
- Both pass typed `Dataset` workloads: groupByKey, joinWith, parquet.

The only API drift since 4.1.2 was `LocalTimeEncoder`, which became a case class (in 4.3.0 and on
master). Both files now name `DEFAULT_LOCAL_TIME_ENCODER`, which both have.

---

## Reproduce

```bash
sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.AgnosticParityFixtures'   # release goldens (structural + rows/)
scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master  # master goldens
scala-cli run tools/master-probe                    # both forms on Spark master, against master's goldens
sbt 'encoderSpark/testOnly *QuotedAgnosticDerivationSpec *MirrorDerivationAuditSpec *AgnosticDerivationSpec *RowBytesParitySpec'
sbt dropInGuard/compile
scripts/derivation-bench-pod.sh <repo> <out>      # the whole benchmark sequence (§3), on a quiet Linux box
# or individually:
sbt 'benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 1 DerivationApproachBenchmarks'
sbt 'benchmarkSpark/Jmh/run -f 3 -wi 5 -i 5 -t 1 SparkEncoderDerivationBenchmarks.derive(Lineitem|Mixed)'
scripts/compile-bench/run.sh <out_dir> 25 100
```
