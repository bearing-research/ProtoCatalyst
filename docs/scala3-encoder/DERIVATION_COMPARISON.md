# Two compile-time derivations of `AgnosticEncoder`: `Mirror`/`inline` vs `scala.quoted`

**Status (2026-11-28):** both implemented, both checked against Spark-generated structural and
byte-level goldens, both benchmarked on dedicated cores. Companion to REPORT §11b (the single-file
drop-in) and §11c (this comparison).

Scala 3 offers two reflection-free ways to replace Spark's `ScalaReflection.encoderFor[T: TypeTag]`:

| | **A — `Mirror`/`inline`** | **B — `scala.quoted` macro** |
|---|---|---|
| File | `encoder-spark/…/AgnosticDerivation.scala` | `encoder-spark/…/QuotedAgnosticDerivation.scala` |
| Mechanism | Implicit resolution: `summonFrom`/`summonInline` over `given AgnosticEncoder[X]` leaves, `Mirror.ProductOf`/`SumOf` for structure | A compile-time recursive walk over `quotes.reflect.TypeRepr`, emitting the `AgnosticEncoder` constructor tree |
| Relation to Spark's code | A new algorithm (typeclass-style) | A transliteration of `encoderFor(tpe, seenTypeSet, path)`: the same case order, the same `<:<` tests and the same error conditions, with `universe.Type` replaced by `TypeRepr` |
| Call site | `import AgnosticDerivation.given`; `deriveAgnosticEncoder[T]` (needs `Mirror.Of[T]`) | `deriveAgnosticEncoder[T]`; no import, no `Mirror` bound |
| Size | 306 lines (197 non-comment) | 365 lines (285 non-comment); Spark's `encoderFor` body is ~142 |
| Dependencies | Spark encoder model + stdlib | Spark encoder model + stdlib + `javax.lang.model.SourceVersion` (as Spark uses) |
| Drop-in guard | ✅ `dropInGuard` module: recompiled under `org.apache.spark.sql.catalyst.encoders` on a Spark-only classpath | ✅ same module |

Wherever both derive, they emit the same `AgnosticEncoder` value. `QuotedAgnosticDerivationSpec`
asserts `==` node for node on all 8 TPC-H schemas and the nested corpus. `RowBytesParitySpec`
asserts that both make Spark write the same `UnsafeRow` bytes as its reflective encoder.

---

## 1. Audit of the `Mirror` form (A) against Spark's `encoderFor`

Method: the parity corpus was extended from 14 to 21 Spark-generated goldens. The new goldens cover
shapes Spark's `encoderFor` supports but the original corpus never exercised
(`AgnosticParityFixtures`: `MoreColls`, `SparkLeaves`, `BoxInt`, `JavaEnums`, `ScalaEnum`,
`ValueClass`, `NestedColls`). Scala-3-side fixtures cover behavior Spark rejects or defines at run
time (`ParityCorpus.scala`). The canonical dump was also tightened. It now renders every non-closure
field: field metadata, iterable `lenientSerialization`, the presence of an outer pointer, Map and
enum classes, and full names for library classes (`collection.Seq` ≠ `immutable.Seq`). There are
also 23 byte-level goldens: the `UnsafeRow` Spark writes for a fixed value of each corpus type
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
| Only `Seq`/`List`/`Vector`/`Set`/`Map` exactly; `IndexedSeq`, `ArrayBuffer`, `collection.Seq`, `ListSet` rejected | any `collection.Seq`/`collection.Set`/immutable `Map` subtype, with the type's own runtime class |
| `Decimal`, `CalendarInterval`, `LocalTime`, `VariantVal`, `Geometry`, `Geography`, `Row` rejected | leaf `given`s, Spark's own encoder values |
| Java enums rejected | `given` for any `E <: java.lang.Enum[E]` → `JavaEnumEncoder` |
| **Bug:** a sealed family of `case object`s compiled, then failed at decode (its codec called `valueOf` on a companion a trait does not have) | Scala 3 enums and sealed case-object families decode through a table of the case values generated at compile time: no `Class.forName`/`getMethod`, so also no `native-image` reflection config |
| A field named with a Java keyword was accepted (Spark: `INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME`) | compile error with Spark's error class and the field name (an `inline match` on the label) |

Runtime cost of the fixes: none on the benchmarked shapes. Allocation per TPC-H encoder is
unchanged (§3), and bytecode per call site is unchanged.

### 1b. Limits of the model — still differs from Spark
Spark-supported, but rejected at compile time (safe, but an API regression if A replaced
`encoderFor`):

| Type | Spark's encoder | Why A cannot |
|---|---|---|
| `scala.Enumeration#Value` | `ScalaEnumEncoder(parent, …)` | the owning object is reachable only from the type's prefix; Scala 3 rejects type projection on an abstract type, so no `given` can bind it |
| A field typed as a value class (`m: Meters`, `Meters extends AnyVal`) | the underlying type | no `Mirror` is synthesized for a value class, so its underlying field is invisible |
| A Spark type registered in `UDTRegistration` (MLlib `Vector`/`Matrix`) | `UDTEncoder` | a run-time registry, no `Mirror` |

A recursive type (`Tree(kids: Seq[Tree])`) is rejected, as Spark does too, but with the generic
"Cannot find or derive" text. The message names no type, no field and no cycle.

Compiles, but differs from Spark (silent):

| Case | Spark | A |
|---|---|---|
| `@SQLUserDefinedType` class | `UDTEncoder` (the UDT's `sqlType`) | a plain struct of the class's fields: wrong schema, silently (annotations are invisible to a `Mirror`) |
| Member class of a class (notebook / test-class style) | `outerPointerGetter = Option(OuterScopes.getOuterScope(cls))` | always `None`, so deserialization cannot construct it even with the outer scope registered |
| A field name that is not a Java identifier after `NameTransformer.encode`, e.g. `` `1st` `` | rejected | accepted (only Java keywords are caught at compile time) |
| `java.lang.Void` | not encodable | `NullEncoder` (harmless superset) |

### 1c. Everything else checks out
All 21 Spark goldens except `ScalaEnum` and `ValueClass` match, structurally and byte for byte.
Every corpus type round-trips through Spark's real serializer and deserializer. The full
`encoderSpark` suite passes (282 tests).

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
7. `Seq`/`Set` subtypes, using Spark's `newBuilder` runtime-class rule; immutable `Map`;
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
[CANNOT_HAVE_CIRCULAR_REFERENCES] Cannot have circular references in class, but got the circular reference of class Tree.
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
registered outer scope.

**Deliberate deviations from Spark (documented in the source):**
- `UDTRegistration` is consulted only for types under `org.apache.spark.`. Spark's registry holds
  its own types (MLlib `Vector`/`Matrix`). A user type registered there at run time would derive
  as a product (if it is one) or fail to compile. Spark checks the registry before products,
  at run time.
- Opaque type aliases are not seen through. Public `quotes.reflect` has no API to expand an opaque
  alias outside its scope (`translucentSuperType` is compiler-internal), so this was dropped rather
  than shipped half-working. A cannot see through them either.

---

## 3. Benchmarks

**Machine.** RunPod `cpu5c` CPU pod (Secure Cloud, EUR-IS-1). It has 16 vCPU, which are
**8 dedicated physical cores** of an AMD EPYC 9575F: the container's cpuset pins both SMT siblings
of 8 cores. Linux x86-64, Temurin JDK 21.0.13, Scala 3.8.1, Spark 4.3.0, run on 2026-11-29.
Driver: `scripts/derivation-bench-pod.sh` (step 1 of `scripts/encoder-bench-pod.sh`), strictly
sequential. Committed artifacts (JMH JSON, `compile-bench.txt`, `machine.txt`, the load log):
[`data/20261129-encoder-bench-runpod-cpu5c-spark430/`](data/20261129-encoder-bench-runpod-cpu5c-spark430/).
The source was `24a9c7f`, sent as a `git archive` tarball.

**Two runs, one busy host.** The same script ran on 2026-11-28 on the same pod type with Spark
4.1.2 ([`data/20261128-derivation-runpod-cpu5c/`](data/20261128-derivation-runpod-cpu5c/)). That
host's load average was 9–17. On this run it was 80–147. Spark's figures agree between the two
runs within 2% at 1 thread (3,503 vs 3,429 ops/s) and exactly at 8 (821), so the Spark bump did
not move the baseline. The compile-time forms were up to 31% slower at 1 thread and up to 40% slower
at 8 threads here (the drop-ins on `Lineitem` the most), and `scalac` was 15–30% slower. Every ordering below holds in both runs. The
ratios are order-of-magnitude figures, not two-significant-figure ones. A local run on the 8-core
Apple M1 also gave the same orderings; it was taken under external load
(`results/20261128T223334Z-derivation-approaches-quiet/`, not cited).

### 3a. Run time: building the `AgnosticEncoder`

**Allocation per op** (JMH `-prof gc`, `gc.alloc.rate.norm`):

| | Lineitem (16 fields) | Mixed (8 TPC-H types) |
|---|---:|---:|
| Spark reflective `encoderFor` | 63,701 B | 278,380 B |
| Bridge (`ProtoEncoder` → `toAgnostic`) | 4,544 B | 19,896 B |
| **A — Mirror** | **1,056 B** | **4,208 B** |
| **B — quoted** | **1,056 B** | **4,208 B** |

A and B allocate *exactly* the same bytes: they build the same node graph, and no type analysis is
left at run time. Both allocate **60–66×** less than Spark, and **4.3–4.7×** less than the bridge.

**Throughput** (ops/s, JMH `-f 3 -wi 5 -i 5`, ± 99.9% CI; single-threaded errors are 1–7%):

| | Lineitem, 1 thr | Mixed, 1 thr | Lineitem, 8 thr | Mixed, 8 thr |
|---|---:|---:|---:|---:|
| Spark reflective | 3,429 ± 60 | 812 ± 18 | 821 ± 28 | 208 ± 60 |
| Bridge | 0.93 M ± 0.05 M | 261 K ± 3 K | 5.74 M ± 0.60 M | 1.54 M ± 0.16 M |
| **A — Mirror** | **12.4 M ± 0.8 M** | **1.83 M ± 0.06 M** | **37.5 M ± 2.4 M** | **8.14 M ± 0.54 M** |
| **B — quoted** | **16.6 M ± 1.1 M** | **1.94 M ± 0.09 M** | **36.0 M ± 4.7 M** | **10.2 M ± 0.7 M** |

Speed-ups over Spark's `encoderFor`:

| | Lineitem, 1 thr | Mixed, 1 thr | Lineitem, 8 thr | Mixed, 8 thr |
|---|---:|---:|---:|---:|
| Bridge | 270× | 321× | 7,000× | 7,400× |
| A — Mirror | **3,630×** | **2,250×** | 45,700× | 39,100× |
| B — quoted | **4,830×** | **2,380×** | 43,900× | 49,100× |

Reading:
- **The drop-in is ~3,600× faster than Spark single-threaded, not ~270×.** The REPORT §9 headline
  table measures the bridge, which is the repo's two-layer path and is not proposed upstream (270×
  here; 389× on the M1 with 4.1.2). The file proposed upstream is about **13×** faster again than
  the bridge.
- Spark's throughput *falls* from 1 to 8 threads (3,429 → 821) because its derivation serializes on
  a global lock (REPORT §9d). The compile-time forms scale 2.2–6.2× (2.8–6.7× on the quiet
  host).
- **B is faster than A single-threaded: 1.33× on Lineitem, 1.06× on Mixed** (1.56× and 1.09× on the
  quiet host). The allocation and the output are identical. The local M1 run showed the same
  direction (B 10.9 M vs A 8.7 M on Lineitem). The cause is code shape, not work, and was not
  investigated further. At 8 threads the two are within the error bars on Lineitem; B leads by 25%
  on Mixed.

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
| A — Mirror | 1,668 B | 10.4 / 9.6 ms | 13.2 ms | 42.1 ms |
| **B — quoted** | **1,157 B (−31%)** | **5.3 / 5.1 ms** | **9.4 ms** | **24.6 ms** |
| Bridge | 2,087 B | 9.9 / 9.5 ms | 12.4 ms | 38.5 ms |

B compiles in about **half A's time** warm and **~0.6×** cold, and emits ~30% less bytecode per
call site. (The quiet-host run on 4.1.2 measured A 9.0 / B 4.4 ms warm and 31.9 / 20.7 ms cold;
same ratios.) The reason: B makes one direct tree walk, while A runs an implicit search per field
(`summonFrom` over every `given`) and an inline expansion. For scale: REPORT §9c's "~20 ms per type"
is the M1's order of magnitude. On this machine every form costs about 5–10 ms per type warm and
25–42 ms cold.

### 3c. Summary

| | A — Mirror | B — quoted |
|---|---|---|
| Spark parity, 22 structural goldens | 20 / 22 (`Enumeration`, value-class fields compile-rejected) | ✅ 22 / 22 |
| Spark parity, `UnsafeRow` bytes | ✅ every type it derives (22 / 24) | ✅ 24 / 24 |
| Silent divergences from Spark (§1b) | 3 (UDT schema, no outer pointer, digit-led field names) | 0 known (2 documented deviations, §2) |
| Error messages | generic, no type/path (keyword field names: Spark's error class + name) | Spark's error class + `WalkedTypePath` |
| Spark's run-time rejections at compile time | data-carrying ADT, keyword field names | ADT, cycles, all invalid field names, unsupported types |
| Enum / case-object codec | generated value table | generated value table |
| Run-time allocation / output | 1,056 B, identical tree | 1,056 B, identical tree |
| Throughput, 1 thread (Lineitem / Mixed) | 12.4 M / 1.83 M ops/s | 16.6 M / 1.94 M ops/s |
| Bytecode per call site | 1,668 B | 1,157 B |
| Warm scalac per type | ~10 ms | ~5.3 ms |
| Source size | 197 code lines | 285 code lines |
| Call-site ceremony | `import …AgnosticDerivation.given` + `Mirror.Of[T]` | none |
| User-supplied leaf `given`s | yes (implicit search) | no (like Spark's `encoderFor`) |

---

## 4. Recommendation

**Propose B (the `scala.quoted` walk) as the upstream `encoderFor` replacement. Keep A as the
documented simpler alternative.**

- **Reviewability.** B *is* `encoderFor`, case for case, in the same order. A Spark reviewer can
  diff it against `ScalaReflection.scala` line by line. A is a different algorithm, so its
  equivalence has to be argued from tests.
- **No API regression.** Every Spark-supported shape in the corpus derives identically under B.
  Under A, `Dataset[T]` code using `scala.Enumeration` or value-class fields would stop compiling,
  and UDT-annotated classes would change schema silently. These are limits of the `Mirror` model
  (§1b), not bugs left unfixed.
- **Better failures.** Spark's own error classes, plus the walked path, at compile time.
- **Costs nothing at run time and less at compile time.** Same tree, same bytes allocated, faster
  single-threaded; about half A's scalac time, and ~30% less bytecode.
- **What B costs.** ~45% more code lines than A; the `scala.quoted` API rather than the simpler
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
