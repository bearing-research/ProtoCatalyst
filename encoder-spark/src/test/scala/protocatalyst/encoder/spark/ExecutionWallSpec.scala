package protocatalyst.encoder.spark

import java.time.{OffsetDateTime, ZonedDateTime}
import java.util.UUID

import scala.deriving.Mirror

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder}

import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder as mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted

// Beyond-Spark extension types (Spark's own reflection has no encoder for these); the bridge adds
// them as String-backed TransformingEncoders, so a successful round-trip is their self-consistency
// oracle.
case class HasExtensions(id: UUID, when: OffsetDateTime, zoned: ZonedDateTime)

/** End-to-end execution from a **Scala 3 process** against Spark's real encoder runtime.
  *
  * On Spark 4.1.x and 4.2.x every case here crashes the moment Spark builds the serializer:
  * `Invoke.encodedFunctionName` -> `ScalaReflection.encodeFieldNameToIdentifier` forces
  * `ScalaReflection`'s `<clinit>`, whose eager `val universe = scala.reflect.runtime.universe`
  * cannot initialize on the Scala 3 stdlib (`FatalError: class Array does not have a member
  * apply`). That is the Scala-3 execution wall (docs/scala3-encoder/REPORT.md §3, DESIGN.md §2.1).
  *
  * Spark 4.3.0 ships the 2-line fix (SPARK-57548: lazy `universe`; `encodeFieldNameToIdentifier`
  * via `NameTransformer.encode`), so Spark's stock serializer/deserializer run here. The test
  * classpath's `spark-reflection-patch` changes only `findConstructor`'s companion-`apply`
  * fallback, which no case below reaches (`FindConstructorFallbackSpec` covers it).
  *
  * This is the strongest evidence in the initiative: the encoder description we derive at compile
  * time (no `TypeTag`, no reflection) drives Spark's actual codegen ser/deser and round-trips real
  * values — turning the structural-parity oracle (`AgnosticEncoderBridgeSpec`) into *observed*
  * behavioral parity. The same corpus runs through the repo's two-layer path (`roundTrip`) and
  * through **each** drop-in form, `Mirror` and `scala.quoted` (`dropIn`, one test per form), so the
  * file a Spark maintainer would take is proven end-to-end whichever form it is, not validated by
  * proxy. The shapes only the quoted form derives (`scala.Enumeration`, value-class fields, UDTs)
  * round-trip at the end.
  */
class ExecutionWallSpec extends FunSuite:

  /** Build Spark's runtime ser/deser from *our* compile-time-derived encoder and round-trip
    * `value`.
    *
    * `ExpressionEncoder(agnostic).resolveAndBind()` then `createSerializer()` (T → `InternalRow`) /
    * `createDeserializer()` (`InternalRow` → T) is **exactly how Spark uses an encoder** — it is
    * the path `Dataset[T]` drives internally. The two helpers differ only in where the
    * `AgnosticEncoder` comes from.
    */
  private inline def roundTrip[T](value: T)(using Mirror.Of[T]): T =
    val agnostic =
      AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[T]) // the repo's two-layer path
    val enc = ExpressionEncoder(agnostic).resolveAndBind()
    val row = enc.createSerializer()(value)
    enc.createDeserializer()(row)

  /** Same round-trip from an `AgnosticEncoder` a **drop-in** derived directly: no bridge, no
    * `ProtoEncoder`/`ProtoType`. This exercises the file upstream would take (only its package line
    * changed) through Spark's real ser/deser, not by proxy through the bridge.
    */
  private def roundTripWith[T](agnostic: AgnosticEncoder[T], value: T): T =
    val enc = ExpressionEncoder(agnostic).resolveAndBind()
    enc.createDeserializer()(enc.createSerializer()(value))

  /** Registers one test per drop-in form, `Mirror` and `scala.quoted`, each deriving `T`'s encoder
    * at its own call site and handing the round-tripped value to `check`.
    */
  private inline def dropIn[T](name: String, value: T)(using Mirror.Of[T])(check: T => Unit): Unit =
    test(s"DROP-IN (Mirror): $name")(check(roundTripWith(mirror[T], value)))
    test(s"DROP-IN (quoted): $name")(check(roundTripWith(quoted[T], value)))

  /** The common case: the round-tripped value `==` the original. */
  private inline def dropInEq[T](name: String, value: T)(using Mirror.Of[T]): Unit =
    dropIn(name, value)(back => assertEquals(back, value))

  /** For shapes outside the `Mirror` model (`DERIVATION_COMPARISON.md` §1b): the quoted form only.
    */
  private inline def quotedOnlyEq[T](name: String, value: T): Unit =
    test(s"DROP-IN (quoted): $name")(assertEquals(roundTripWith(quoted[T], value), value))

  test("flat product round-trips through Spark's real ser/deser"):
    val p = Person(7, "alice", active = true, score = 1.5)
    assertEquals(roundTrip(p), p)

  test("all primitive widths round-trip"):
    val p = Primitives(b = true, by = 1, sh = 2, i = 3, l = 4L, f = 5.0f, d = 6.0)
    assertEquals(roundTrip(p), p)

  test("boxed (java.lang) nullable scalars round-trip"):
    val b = Boxed(
      java.lang.Boolean.TRUE,
      java.lang.Byte.valueOf(1.toByte),
      java.lang.Short.valueOf(2.toShort),
      java.lang.Integer.valueOf(3),
      java.lang.Long.valueOf(4L),
      java.lang.Float.valueOf(5.0f),
      java.lang.Double.valueOf(6.0)
    )
    assertEquals(roundTrip(b), b)

  test("options (Some and None) round-trip"):
    val full = Opts(Some(1), Some("y"), Some(java.time.LocalDate.of(2026, 5, 31)))
    val empty = Opts(None, None, None)
    assertEquals(roundTrip(full), full)
    assertEquals(roundTrip(empty), empty)

  test("nested product round-trips"):
    val n = Nested(1, Address("Main St", 90210))
    assertEquals(roundTrip(n), n)

  test("maps round-trip"):
    val m = Maps(Map("a" -> 1, "b" -> 2), Map(1 -> "x"))
    assertEquals(roundTrip(m), m)

  test("collection/map/option of case class round-trips"):
    val d = Deep(
      id = 9,
      tags = Seq(Address("A", 1), Address("B", 2)),
      lookup = Map("home" -> Address("C", 3)),
      maybe = Some(Address("D", 4))
    )
    assertEquals(roundTrip(d), d)

  test("tuple fields round-trip"):
    val t = HasTuple(3, ("k", 5), (7L, true, 2.5))
    assertEquals(roundTrip(t), t)

  test("tuple whose element is a case class round-trips"):
    val t = HasTupleCC(3, ("k", Address("Elm", 11)))
    assertEquals(roundTrip(t), t)

  test("beyond-Spark extension types (UUID, OffsetDateTime, ZonedDateTime) round-trip"):
    val v = HasExtensions(
      UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
      OffsetDateTime.parse("2026-05-31T10:15:30+01:00"),
      ZonedDateTime.parse("2026-05-31T10:15:30+01:00[Europe/Paris]")
    )
    assertEquals(roundTrip(v), v)

  test("collections (incl. Array) round-trip with structural equality"):
    val c = Colls(Seq(1, 2), List("a", "b"), Vector(3L), Set(4, 5), Array(6.0, 7.0))
    val back = roundTrip(c)
    assertEquals(back.ints, c.ints)
    assertEquals(back.strs, c.strs)
    assertEquals(back.vec, c.vec)
    assertEquals(back.set, c.set)
    assertEquals(back.arr.toSeq, c.arr.toSeq)

  // === The same corpus, driven by each drop-in form directly (no bridge): the file a Spark ===
  // === maintainer would take, proven end-to-end through Spark's codegen. ===

  dropInEq(
    "flat product round-trips through Spark's real ser/deser",
    Person(7, "alice", active = true, score = 1.5)
  )
  dropInEq(
    "all primitive widths round-trip",
    Primitives(b = true, by = 1, sh = 2, i = 3, l = 4L, f = 5.0f, d = 6.0)
  )
  dropInEq(
    "boxed (java.lang) nullable scalars round-trip",
    Boxed(
      java.lang.Boolean.TRUE,
      java.lang.Byte.valueOf(1.toByte),
      java.lang.Short.valueOf(2.toShort),
      java.lang.Integer.valueOf(3),
      java.lang.Long.valueOf(4L),
      java.lang.Float.valueOf(5.0f),
      java.lang.Double.valueOf(6.0)
    )
  )
  dropInEq("boxed scalars, all null, round-trip", Boxed(null, null, null, null, null, null, null))
  dropInEq(
    "options (Some) round-trip",
    Opts(Some(1), Some("y"), Some(java.time.LocalDate.of(2026, 5, 31)))
  )
  dropInEq("options (None) round-trip", Opts(None, None, None))
  dropInEq("nested product round-trips", Nested(1, Address("Main St", 90210)))
  dropInEq("maps round-trip", Maps(Map("a" -> 1, "b" -> 2), Map(1 -> "x")))
  dropInEq(
    "collection/map/option of case class round-trips",
    Deep(
      9,
      Seq(Address("A", 1), Address("B", 2)),
      Map("home" -> Address("C", 3)),
      Some(Address("D", 4))
    )
  )
  dropInEq(
    "tuple whose element is a case class round-trips",
    HasTupleCC(3, ("k", Address("Elm", 11)))
  )
  dropInEq(
    "beyond-Spark extension types (UUID, OffsetDateTime, ZonedDateTime) round-trip",
    HasExtensions(
      UUID.fromString("550e8400-e29b-41d4-a716-446655440000"),
      OffsetDateTime.parse("2026-05-31T10:15:30+01:00"),
      ZonedDateTime.parse("2026-05-31T10:15:30+01:00[Europe/Paris]")
    )
  )
  private val colls = Colls(Seq(1, 2), List("a", "b"), Vector(3L), Set(4, 5), Array(6.0, 7.0))
  dropIn("collections (incl. Array) round-trip with structural equality", colls): back =>
    assertEquals(back.ints, colls.ints)
    assertEquals(back.strs, colls.strs)
    assertEquals(back.vec, colls.vec)
    assertEquals(back.set, colls.set)
    assertEquals(back.arr.toSeq, colls.arr.toSeq)

  // === Leaves and shapes the cases above never executed (audit, REPORT §11c): every Spark scalar and
  // === temporal leaf in the parity corpus, Seq[Option], tuples, and the Scala-3 enum superset. ===

  private val scalars = Scalars(
    "s",
    Array[Byte](1, 2),
    BigDecimal("1.5"),
    new java.math.BigDecimal("2.5"),
    BigInt(7),
    java.math.BigInteger.valueOf(8)
  )
  private def assertScalars(back: Scalars): Unit =
    // Spark's default Decimal(38,18) rescales java.math.BigDecimal; its equals is scale-sensitive.
    assertEquals(back.copy(bin = null, jdec = null), scalars.copy(bin = null, jdec = null))
    assertEquals(back.jdec.compareTo(scalars.jdec), 0)
    assertEquals(back.bin.toSeq, scalars.bin.toSeq)
  private val temporal = Temporal(
    java.time.LocalDate.of(2026, 1, 2),
    java.sql.Date.valueOf("2026-01-02"),
    java.time.Instant.parse("2026-01-02T03:04:05Z"),
    java.sql.Timestamp.valueOf("2026-01-02 03:04:05"),
    java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5),
    java.time.Duration.ofSeconds(90),
    java.time.Period.of(1, 2, 0) // Spark normalizes P14M → P1Y2M
  )
  private val wrapped = Wrapped(1, Seq(Some(1), None, Some(3)))
  private val tuple3 = (1, "x", 2.5)
  private val hasTuple = HasTuple(3, ("k", 5), (7L, true, 2.5))

  test("scalars (String, Binary, Scala/Java decimal, BigInt/BigInteger) round-trip"):
    assertScalars(roundTrip(scalars))
  test("temporal leaves round-trip"):
    assertEquals(roundTrip(temporal), temporal)
  test("Seq[Option[Int]] and a top-level tuple round-trip"):
    assertEquals(roundTrip(wrapped), wrapped)
    assertEquals(roundTrip(tuple3), tuple3)

  dropIn("scalars (String, Binary, Scala/Java decimal, BigInt/BigInteger) round-trip", scalars)(
    assertScalars
  )
  dropInEq("temporal leaves round-trip", temporal)
  dropInEq("Seq[Option[Int]] round-trips", wrapped)
  dropInEq("a top-level tuple round-trips", tuple3)
  dropInEq("tuple fields round-trip", hasTuple)
  dropInEq("simple Scala 3 enum, top-level, round-trips", Color.Green: Color)
  dropInEq("simple Scala 3 enum as a field round-trips", Painted(1, Color.Blue))
  dropInEq("sealed family of case objects round-trips", Card(10, Spades))
  dropInEq("generic case class (Box[Int]) round-trips", Box(1, Seq(2, 3)))
  dropInEq(
    "Java enums round-trip",
    JavaEnums(java.time.DayOfWeek.FRIDAY, java.util.concurrent.TimeUnit.SECONDS)
  )
  dropInEq(
    "Spark leaves (Decimal, CalendarInterval) round-trip",
    SparkLeaves(
      org.apache.spark.sql.types.Decimal(BigDecimal("12.5")),
      new org.apache.spark.unsafe.types.CalendarInterval(1, 2, 3L)
    )
  )
  dropInEq(
    "nested collections and options round-trip",
    NestedColls(
      Seq(Seq(1, 2), Seq()),
      Some(None),
      Map("k" -> Seq(Address("A", 1))),
      Some(Seq(Address("B", 2)))
    )
  )

  // === Outside the Mirror model: only the quoted form derives these (DERIVATION_COMPARISON §1b). ===

  quotedOnlyEq("scala.Enumeration field round-trips", ScalaEnum(Level.High))
  quotedOnlyEq(
    "value-class field (encoded as its underlying type) round-trips",
    ValueClass(1, Meters(2.5))
  )
  quotedOnlyEq(
    "@SQLUserDefinedType field (UDTEncoder) round-trips",
    Located("home", GeoPoint(48.85, 2.35))
  )
