package protocatalyst.encoder.spark

import java.nio.file.{Files, Paths}

import scala.deriving.Mirror

import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder}
import org.apache.spark.sql.catalyst.expressions.UnsafeRow
import org.apache.spark.sql.internal.SQLConf

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder as mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted

/** One fixed value of a corpus type and the drop-in encoders derived for it. `name` keys both
  * goldens: `<name>.agnostic` (structural; absent for the all-null / all-`None` variants) and
  * `rows/<name>.row` (the `UnsafeRow` Spark's reflective encoder writes for `value`).
  */
final case class Sample(name: String, value: Any, encoders: List[(String, AgnosticEncoder[?])]):
  def structuralGolden: Option[String] =
    Option.when(!name.endsWith("Null") && !name.endsWith("None"))(name)

/** The values `AgnosticParityFixtures.writeRows` serializes on Scala 2.13, verbatim, with every
  * drop-in derivation that supports each type: the Mirror form (`mirror`) and the `scala.quoted`
  * form (`quoted`). Shared by `RowBytesParitySpec` and `tools/master-probe`, so the probe checks
  * Spark master against exactly what the sbt suite checks on the release.
  */
object ParitySamples:

  private inline def both[T](name: String, v: T)(using Mirror.Of[T]): Sample =
    Sample(name, v, List("mirror" -> mirror[T], "quoted" -> quoted[T]))

  /** Outside the Mirror model (`DERIVATION_COMPARISON.md` §1b): only the quoted form derives it. */
  private inline def quotedOnly[T](name: String, v: T): Sample =
    Sample(name, v, List("quoted" -> quoted[T]))

  private val a = Address("Main", 1)

  val all: List[Sample] = List(
    both("Person", Person(7, "alice", active = true, score = 1.5)),
    both("Primitives", Primitives(true, 1, 2, 3, 4L, 5.0f, 6.0)),
    both(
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
    ),
    both("BoxedNull", Boxed(null, null, null, null, null, null, null)),
    both(
      "Scalars",
      Scalars(
        "s",
        Array[Byte](1, 2),
        BigDecimal("1.5"),
        new java.math.BigDecimal("2.5"),
        BigInt(7),
        java.math.BigInteger.valueOf(8)
      )
    ),
    both(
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
    ),
    both("Opts", Opts(Some(1), Some("y"), Some(java.time.LocalDate.of(2026, 5, 31)))),
    both("OptsNone", Opts(None, None, None)),
    both("Colls", Colls(Seq(1, 2), List("a", "b"), Vector(3L), Set(4, 5), Array(6.0, 7.0))),
    both("Maps", Maps(Map("a" -> 1, "b" -> 2), Map(1 -> "x"))),
    both("Nested", Nested(1, Address("Main St", 90210))),
    both("Wrapped", Wrapped(1, Seq(Some(1), None, Some(3)))),
    both(
      "Deep",
      Deep(
        9,
        Seq(Address("A", 1), Address("B", 2)),
        Map("home" -> Address("C", 3)),
        Some(Address("D", 4))
      )
    ),
    both("Tuple3", (1, "x", 2.5)),
    both("HasTuple", HasTuple(3, ("k", 5), (7L, true, 2.5))),
    both("HasTupleCC", HasTupleCC(3, ("k", Address("Elm", 11)))),
    // Audit corpus (REPORT §11c)
    both(
      "MoreColls",
      MoreColls(
        IndexedSeq(1, 2),
        scala.collection.mutable.ArrayBuffer("a"),
        scala.collection.Seq(3),
        scala.collection.immutable.ListSet(4, 5),
        Array("x", null),
        Array(a)
      )
    ),
    both(
      "SparkLeaves",
      SparkLeaves(
        org.apache.spark.sql.types.Decimal(BigDecimal("12.5")),
        new org.apache.spark.unsafe.types.CalendarInterval(1, 2, 3L)
      )
    ),
    both("BoxInt", Box(1, Seq(2, 3))),
    both("JavaEnums", JavaEnums(java.time.DayOfWeek.FRIDAY, java.util.concurrent.TimeUnit.SECONDS)),
    both(
      "NestedColls",
      NestedColls(Seq(Seq(1, 2), Seq()), Some(None), Map("k" -> Seq(a)), Some(Seq(a)))
    ),
    both("Timed", Timed(1, java.time.LocalTime.of(12, 34, 56, 789000000))),
    quotedOnly("ScalaEnum", ScalaEnum(Level.High)),
    quotedOnly("ValueClass", ValueClass(1, Meters(2.5)))
  )

  val byName: Map[String, Sample] = all.map(s => s.name -> s).toMap

  /** Spark gates building a TIME serializer/deserializer on `spark.sql.timeType.enabled` (internal,
    * off by default outside Spark's own tests), as the golden generator does. Sets it on the
    * current conf for the duration of `f`.
    */
  private def withTimeType[A](f: => A): A =
    val conf = SQLConf.get
    val key = "spark.sql.timeType.enabled"
    val old = conf.getConfString(key, null)
    conf.setConfString(key, "true")
    try f
    finally if old == null then conf.unsetConf(key) else conf.setConfString(key, old)

  /** Hex of the `UnsafeRow` Spark's own serializer writes for `v` through `enc`. */
  def rowHex(enc: AgnosticEncoder[?], v: Any): String = withTimeType:
    val e = ExpressionEncoder(enc.asInstanceOf[AgnosticEncoder[Any]])
    e.createSerializer()(v).asInstanceOf[UnsafeRow].getBytes.map(b => f"$b%02x").mkString

  /** Serialize, deserialize, serialize again: the second row's hex (a round-trip check that needs
    * no `equals` on arrays).
    */
  def roundTripHex(enc: AgnosticEncoder[?], v: Any): String = withTimeType:
    val e = ExpressionEncoder(enc.asInstanceOf[AgnosticEncoder[Any]]).resolveAndBind()
    val back = e.createDeserializer()(e.createSerializer()(v).copy())
    rowHex(enc, back)

  def rowGolden(name: String, root: String = ParityGoldens.release): String =
    val path = Paths.get(root, "rows", s"$name.row")
    require(Files.exists(path), s"Missing $path — regenerate with AgnosticParityFixtures")
    new String(Files.readAllBytes(path)).trim
