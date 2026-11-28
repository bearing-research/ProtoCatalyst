package protocatalyst.encoder.spark

import java.nio.file.{Files, Paths}

import scala.deriving.Mirror

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder}
import org.apache.spark.sql.catalyst.expressions.UnsafeRow

import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder as mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted

/** Byte-level parity: the `UnsafeRow` that Spark's own serializer writes from each compile-time
  * derived `AgnosticEncoder` is **byte-identical** to the one it writes from Spark's reflective
  * `encoderFor` (golden `rows/<name>.row`, generated on Scala 2.13 by `AgnosticParityFixtures`).
  *
  * This is the behavioral counterpart of the structural goldens: the canonical dump compares the
  * encoder *description*; this compares what Spark's codegen actually emits from it. The values are
  * the 2.13 generator's, verbatim. Each row is checked for every derivation that supports the type:
  * the Mirror drop-in (`mirror`), the quoted macro (`quoted`), and the repo's two-layer bridge.
  */
class RowBytesParitySpec extends FunSuite:

  private def hex(enc: AgnosticEncoder[?], v: Any): String =
    val e = ExpressionEncoder(enc.asInstanceOf[AgnosticEncoder[Any]])
    e.createSerializer()(v).asInstanceOf[UnsafeRow].getBytes.map(b => f"$b%02x").mkString

  private def golden(name: String): String =
    val path = Paths.get("encoder-spark/src/test/resources/agnostic-parity/rows", s"$name.row")
    require(Files.exists(path), s"Missing $path — regenerate with AgnosticParityFixtures")
    new String(Files.readAllBytes(path)).trim

  private def check(name: String, v: Any)(encs: (String, AgnosticEncoder[?])*): Unit =
    val expected = golden(name)
    encs.foreach((label, enc) => assertEquals(hex(enc, v), expected, s"$label: $name"))

  private inline def bridge[T](using Mirror.Of[T]): AgnosticEncoder[T] =
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[T])

  private inline def all3[T](name: String, v: T)(using Mirror.Of[T]): Unit =
    check(name, v)("mirror" -> mirror[T], "quoted" -> quoted[T], "bridge" -> bridge[T])
  private inline def dropIns[T](name: String, v: T)(using Mirror.Of[T]): Unit =
    check(name, v)("mirror" -> mirror[T], "quoted" -> quoted[T])

  private val a = Address("Main", 1)

  test("bytes: Person, Primitives, Boxed (incl. all-null)"):
    all3("Person", Person(7, "alice", active = true, score = 1.5))
    all3("Primitives", Primitives(true, 1, 2, 3, 4L, 5.0f, 6.0))
    all3(
      "Boxed",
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
    all3("BoxedNull", Boxed(null, null, null, null, null, null, null))

  test("bytes: Scalars and Temporal"):
    all3(
      "Scalars",
      Scalars(
        "s",
        Array[Byte](1, 2),
        BigDecimal("1.5"),
        new java.math.BigDecimal("2.5"),
        BigInt(7),
        java.math.BigInteger.valueOf(8)
      )
    )
    all3(
      "Temporal",
      Temporal(
        java.time.LocalDate.of(2026, 1, 2),
        java.sql.Date.valueOf("2026-01-02"),
        java.time.Instant.parse("2026-01-02T03:04:05Z"),
        new java.sql.Timestamp(1767323045123L),
        java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5),
        java.time.Duration.ofSeconds(90),
        java.time.Period.of(1, 2, 0)
      )
    )

  test("bytes: Options, collections, maps, nesting, tuples"):
    all3("Opts", Opts(Some(1), Some("y"), Some(java.time.LocalDate.of(2026, 5, 31))))
    all3("OptsNone", Opts(None, None, None))
    all3("Colls", Colls(Seq(1, 2), List("a", "b"), Vector(3L), Set(4, 5), Array(6.0, 7.0)))
    all3("Maps", Maps(Map("a" -> 1, "b" -> 2), Map(1 -> "x")))
    all3("Nested", Nested(1, Address("Main St", 90210)))
    all3("Wrapped", Wrapped(1, Seq(Some(1), None, Some(3))))
    all3(
      "Deep",
      Deep(
        9,
        Seq(Address("A", 1), Address("B", 2)),
        Map("home" -> Address("C", 3)),
        Some(Address("D", 4))
      )
    )
    all3("Tuple3", (1, "x", 2.5))
    all3("HasTuple", HasTuple(3, ("k", 5), (7L, true, 2.5)))
    all3("HasTupleCC", HasTupleCC(3, ("k", Address("Elm", 11))))

  test("bytes: audit corpus (collection subtypes, Spark leaves, Java enums, generics, nesting)"):
    dropIns(
      "MoreColls",
      MoreColls(
        IndexedSeq(1, 2),
        scala.collection.mutable.ArrayBuffer("a"),
        scala.collection.Seq(3),
        scala.collection.immutable.ListSet(4, 5),
        Array("x", null),
        Array(a)
      )
    )
    dropIns(
      "SparkLeaves",
      SparkLeaves(
        org.apache.spark.sql.types.Decimal(BigDecimal("12.5")),
        new org.apache.spark.unsafe.types.CalendarInterval(1, 2, 3L)
      )
    )
    dropIns("BoxInt", Box(1, Seq(2, 3)))
    dropIns(
      "JavaEnums",
      JavaEnums(java.time.DayOfWeek.FRIDAY, java.util.concurrent.TimeUnit.SECONDS)
    )
    dropIns(
      "NestedColls",
      NestedColls(Seq(Seq(1, 2), Seq()), Some(None), Map("k" -> Seq(a)), Some(Seq(a)))
    )

  test("bytes: Enumeration and value-class fields (quoted only; outside the Mirror model)"):
    check("ScalaEnum", ScalaEnum(Level.High))("quoted" -> quoted[ScalaEnum])
    check("ValueClass", ValueClass(1, Meters(2.5)))("quoted" -> quoted[ValueClass])

end RowBytesParitySpec
