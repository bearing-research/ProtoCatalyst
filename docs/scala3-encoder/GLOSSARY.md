# Glossary

Plain-language definitions of the terms the encoder documents use. It assumes you know Scala, but
not Spark's internals. Terms are grouped so they can be read top to bottom as a short primer.

---

## The problem

**Spark.** Apache Spark, a distributed data-processing engine. It is written mostly in Scala, and
today it is built and published only for **Scala 2.13**.

**Scala 2 vs Scala 3.** Scala 3 is the current major version of the language. It can use most
Scala 2.13 libraries, but some Scala 2 features have no Scala 3 equivalent. Runtime reflection
(below) is the one that matters here.

**Scala 3.9 LTS.** The long-term-support release line of Scala 3, and the version this project
targets. It ships the new standard library introduced in Scala 3.8.

**`Dataset[T]`.** Spark's typed API. You work with your own classes, for example
`Dataset[Person]` with `ds.filter(_.age > 18)`, instead of untyped rows.

**Encoder.** The piece that converts between your objects (a `Person`) and Spark's internal binary
row format, in both directions. Every `Dataset[T]` needs one for `T`. To build it, Spark must know
`T`'s shape: its field names, field types, which fields can be null, and how to construct a `T`.

**Derivation (encoder derivation).** Working out an encoder from the type `T` automatically, so the
user never writes one by hand. This is the step this project replaces.

**Runtime reflection.** Inspecting types while the program runs. Spark's current derivation uses
Scala 2's runtime-reflection library, `scala.reflect.runtime`. Its central object is called the
**universe**.

**`TypeTag[T]`.** A Scala 2 value, supplied by the compiler, that carries the full type `T` into the
running program so runtime reflection can inspect it. Spark's typed APIs ask for one (written
`[T: TypeTag]`). **Scala 3 has no `TypeTag`.**

**`ScalaReflection.encoderFor`.** The Spark function that derives an encoder today. It takes a
`TypeTag[T]` and uses runtime reflection to walk the type. It lives in the Spark object
`ScalaReflection`.

**scala/scala3#25896.** An open Scala 3 compiler bug. On Scala 3.8 and later (the 3.9 LTS
included), the Scala 2 reflection universe crashes as soon as it starts, with
`FatalError: class Array does not have a member apply`. So a Scala 3.8+ program cannot use Spark's
reflective derivation at all, not even by accident.

**Global lock.** Scala 2's subtype check is not thread-safe, so Spark guards every check inside
`encoderFor` with one lock shared by the whole JVM. Threads deriving encoders at the same time wait
for each other.

**Cold start.** The one-time cost a fresh JVM pays before useful work. For reflection this includes
starting the universe. Short-lived jobs (serverless functions, CI runs) pay it on every run.

## What Spark has that we reuse

**`AgnosticEncoder[T]`.** Spark's plain-data *description* of an encoder: a tree of nodes giving each
field's name, data type and nullability. It contains no reflection and no code. Spark's
`encoderFor` produces one, and everything after that step works only from this description. That
makes it the seam this project replaces at.

**`ExpressionEncoder`.** The working encoder Spark builds from an `AgnosticEncoder`. Its constructor
`ExpressionEncoder(agnosticEncoder)` needs no `TypeTag`, so it can be called from Scala 3.

**Serializer / deserializer.** The two halves of an encoder: object → row and row → object.

**Codegen.** Spark generates Java code for serializers and deserializers at run time and compiles it
(with Janino) for speed. This part is unchanged by this project.

**`UnsafeRow`.** Spark's internal binary row format, the "row" an encoder writes and reads.

**Catalyst.** Spark's query optimizer and the module that holds the encoder machinery.

**Spark Connect.** Spark's client-server mode. The client builds encoders and sends their
`AgnosticEncoder` description to the server.

**Spark master / nightly.** The development branch of Spark (the future 5.0.0), and the snapshot
builds published from it each night.

**SPARK-NNNNN.** A ticket in Spark's JIRA issue tracker. For example, SPARK-57548 made the
`ScalaReflection` object load on Scala 3; it shipped in Spark 4.3.0.

## What this project builds

**Compile-time derivation.** Working out the encoder while your code is compiled, not while it
runs. The compiler already knows `T` fully, so no `TypeTag`, no runtime reflection and no lock are
needed.

**`deriveAgnosticEncoder[T]`.** This project's replacement for `encoderFor`. It produces the same
`AgnosticEncoder` Spark would, at compile time. It exists in two forms.

**The two forms (drop-in implementations).** Two independent ways to write
`deriveAgnosticEncoder`, each one self-contained source file. They give equal results wherever both
work:
- **The `scala.quoted` form** (`QuotedAgnosticDerivation.scala`). A **macro**: code that runs inside
  the compiler. It walks the type the same way `encoderFor` does, case for case, so a reviewer can
  compare the two side by side.
- **The `Mirror` form** (`AgnosticDerivation.scala`). Built from Scala 3's typeclass features:
  `given` instances for the basic types, `inline` methods, and **`Mirror`**, a compiler-provided
  description of a case class or enum's fields. Shorter, but it cannot see some shapes (see
  DERIVATION_COMPARISON §1).

**Drop-in.** Either file can be copied into Spark with only its `package` line changed. It
depends on nothing but Spark's encoder model and the Scala/JDK standard library.

**`dropInGuard`.** A build module that checks the drop-in claim on every build. It compiles a copy
of each file under Spark's own package name, with only Spark and the standard library available.

**`ProtoEncoder` and the bridge.** This repo's own, older derivation path. `ProtoEncoder` derives an
engine-independent encoder (it also serves non-Spark backends), and the **bridge**
(`AgnosticEncoderBridge`) converts it into Spark's `AgnosticEncoder` at run time. It is tested like
the two forms but **does not go upstream**.

**`spark-reflection-patch`.** A copy of Spark's `ScalaReflection` with one small change, used only
by one test here. It once carried the two-line fix that is now SPARK-57548.

## How it is checked

**Oracle.** The reference that defines "correct". Here it is stock Spark: its own reflective
`encoderFor`, run on Scala 2.13.

**Golden (golden file).** A saved output of the oracle, checked into the repo. Tests compare this
project's output against it.

**Structural parity.** The `AgnosticEncoder` tree we derive equals the one Spark derives for the
same type, node by node. Checked against 22 structural goldens.

**Byte parity.** Spark writes the same `UnsafeRow` bytes for a value whether it uses our encoder or
its own. Checked against 24 byte goldens.

**Round trip.** Encoding a value and decoding it back through Spark's real serializer and
deserializer, and getting the same value.

**Corpus.** The set of test types: case classes with every kind of field Spark supports, from
`Int` to nested collections.

## Terms from the history

**The walls.** Two crashes that stopped a Scala 3 program from using Spark at all, both caused by
#25896:
- **The `ScalaReflection` wall.** Running any encoder touched the `ScalaReflection` object, which
  started the reflection universe as soon as it loaded. Fixed upstream by SPARK-57548.
- **The `SparkSession` wall.** `SparkSession.builder()` itself used runtime reflection to find its
  implementation. Fixed upstream by SPARK-58169.

Both fixes first shipped in Spark 4.3.0, which this repo builds on.

**`findConstructor` fallback.** A rarely used path in `ScalaReflection` that is still reflective in
Spark 4.3.0. It is the one change `spark-reflection-patch` still carries.

**`DEFAULT_COMPANION`.** The value in Spark's `SparkSession` code that picks the session
implementation. Its error handling hides the real cause of the `SparkSession` wall and reports
"Cannot find a SparkSession implementation on the Classpath" instead. Still unfixed upstream;
UPSTREAMING §4.

## Scala shapes that come up

**Case class / product.** A Scala `case class`. Spark encodes it as a struct with one column per
field.

**Scala 3 `enum`, sealed family.** A closed set of cases. Spark has no encoder for Scala 3 enums.
Both forms encode simple enums (cases with no data) as their name. Enums whose cases carry data are
**sum types** (or ADTs). Spark's encoder model cannot represent them, so both forms reject them at
compile time.

**`scala.Enumeration`.** The older Scala 2 enum library. Spark supports it. Only the quoted form
does too.

**Value class.** A class that `extends AnyVal` to wrap one value. Spark encodes the wrapped value.
Only the quoted form does too.

**UDT (user-defined type).** A class with its own Spark encoding, attached with
`@SQLUserDefinedType` or registered in `UDTRegistration`. The `Mirror` form handles only UDTs that are case classes.

## Benchmarks

**JMH.** The standard Java microbenchmark tool. "ops/s" means encoders derived per second.

**`Lineitem`.** The largest table schema in the TPC-H benchmark (16 fields), used as the standard
test type.

**TPC-H.** A standard database benchmark with a fixed schema and queries. Used for realistic types
and for the real-query benchmark.

**Pod run.** The benchmarks behind every cited figure ran on a rented cloud machine (a RunPod
`cpu5c` pod) with nothing else running. RUNNING §3 has the procedure.
