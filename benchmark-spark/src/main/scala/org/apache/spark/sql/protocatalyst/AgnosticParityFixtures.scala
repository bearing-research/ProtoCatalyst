// Lives under `org.apache.spark.sql.*` for parity with the other fixture generators; uses only
// the public `ExpressionEncoder` API.
package org.apache.spark.sql.protocatalyst

import java.io.{File, PrintWriter}

import scala.reflect.runtime.universe.TypeTag

import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder}
import org.apache.spark.sql.catalyst.expressions.UnsafeRow
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders._
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{CharType, Metadata, VarcharType}

/** Generates golden `AgnosticEncoder` structural dumps from Spark's reflective
  * `ScalaReflection.encoderFor` (via `ExpressionEncoder[T]().encoder`). The Scala 3 side
  * (`AgnosticEncoderBridgeSpec`) derives the same case class with `ProtoEncoder.derived` + the
  * `AgnosticEncoderBridge` and asserts the canonical dump matches — the structural-parity oracle
  * (design doc D2/D6). `encoderFor[T: TypeTag]` is Scala-2.13-only, so the golden must be produced
  * here, not on the Scala 3 side.
  *
  * The dump uses **simple** names for user classes so it is stable across the 2.13/Scala-3 module
  * boundary (the user case class lives in different packages on each side), and full names for
  * library classes.
  *
  * Re-run: `sbt 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.AgnosticParityFixtures'`
  * (the build's Spark release, into `agnostic-parity/`). The same file, unchanged, generates the
  * Spark-master set (`agnostic-parity-master/`) through `tools/master-goldens`, so it must compile
  * against both: no member that exists on only one of them.
  */
// Top-level (not nested in the object) so Spark derives them with `outerPointerGetter = None`,
// matching the Scala 3 spec. Structural mirrors of the spec's case classes.
case class Person(id: Int, name: String, active: Boolean, score: Double)

// M1 leaf-coverage corpus.
case class Primitives(b: Boolean, by: Byte, sh: Short, i: Int, l: Long, f: Float, d: Double)
case class Boxed(
    b: java.lang.Boolean,
    by: java.lang.Byte,
    sh: java.lang.Short,
    i: java.lang.Integer,
    l: java.lang.Long,
    f: java.lang.Float,
    d: java.lang.Double
)
case class Timed(id: Int, at: java.time.LocalTime)
case class Scalars(
    s: String,
    bin: Array[Byte],
    dec: BigDecimal,
    jdec: java.math.BigDecimal,
    bi: BigInt,
    jbi: java.math.BigInteger
)
case class Temporal(
    ld: java.time.LocalDate,
    sd: java.sql.Date,
    inst: java.time.Instant,
    ts: java.sql.Timestamp,
    ldt: java.time.LocalDateTime,
    dur: java.time.Duration,
    per: java.time.Period
)

// M2 recursive corpus.
case class Address(street: String, zip: Int)
case class Opts(oi: Option[Int], os: Option[String], od: Option[java.time.LocalDate])
case class Colls(
    ints: Seq[Int],
    strs: List[String],
    vec: Vector[Long],
    set: Set[Int],
    arr: Array[Double]
)
case class Maps(m1: Map[String, Int], m2: Map[Int, String])
case class Nested(id: Int, addr: Address)
case class Wrapped(id: Int, nums: Seq[Option[Int]])
// Collection/map/option OF a case class — the M2 ProtoEncoder gap fixed by the inline-given change.
case class Deep(id: Int, tags: Seq[Address], lookup: Map[String, Address], maybe: Option[Address])
// Tuples (Spark ProductEncoder with _1/_2/… fields): top-level and as fields.
case class HasTuple(id: Int, pair: (String, Int), triple: (Long, Boolean, Double))
// Tuple whose element is a *case class* — exercises the generic Mirror path (the explicit tuple
// givens can't summon a bare case-class element); Spark encodes it as Product[Tuple2] with _1/_2.
case class HasTupleCC(id: Int, pair: (String, Address))

// Audit corpus (REPORT §11c): Spark-supported shapes the 14 originals did not exercise. Spark's
// `encoderFor` dispatches by *subtype*, so collection subtypes and the Spark-only leaves matter.
case class MoreColls(
    iseq: IndexedSeq[Int],
    buf: scala.collection.mutable.ArrayBuffer[String],
    cseq: scala.collection.Seq[Int],
    lset: scala.collection.immutable.ListSet[Int],
    arrS: Array[String],
    arrA: Array[Address]
)
case class SparkLeaves(
    dec: org.apache.spark.sql.types.Decimal,
    ci: org.apache.spark.unsafe.types.CalendarInterval
)
case class Box[A](value: A, items: Seq[A])
case class JavaEnums(day: java.time.DayOfWeek, unit: java.util.concurrent.TimeUnit)
object Level extends Enumeration {
  type Level = Value
  val Low, High = Value
}
case class ScalaEnum(level: Level.Level)
case class Meters(v: Double) extends AnyVal
case class ValueClass(id: Int, m: Meters)
case class NestedColls(
    grid: Seq[Seq[Int]],
    oo: Option[Option[String]],
    mo: Map[String, Seq[Address]],
    os: Option[Seq[Address]]
)

object AgnosticParityFixtures {

  /** Canonical structural dump of an AgnosticEncoder. Kept in sync with the identical helper in the
    * Scala 3 spec (`ParityCanonical`).
    *
    * Every field of every node is rendered except closures (`Codec` providers, the outer-pointer
    * function itself — only its presence). Library classes (`scala.*`, `java.*`) are rendered by
    * full name, so `collection.Seq` and `immutable.Seq` differ; user classes by simple name,
    * because the corpus lives in a different package on each side of the 2.13/Scala-3 boundary.
    */
  def cname(c: Class[_]): String =
    if (c.getName.startsWith("scala.") || c.getName.startsWith("java.")) c.getName
    else c.getSimpleName

  def canonical(e: AgnosticEncoder[_]): String = e match {
    case p: ProductEncoder[_] =>
      "Product[" + cname(p.clsTag.runtimeClass) + "](" +
        p.fields.map(field).mkString(",") + ")" + (if (p.outerPointerGetter.isDefined) "^outer"
                                                   else "")
    case o: OptionEncoder[_]      => "Option[" + canonical(o.elementEncoder) + "]"
    case a: ArrayEncoder[_]       => "Array[" + canonical(a.element) + ",cn=" + a.containsNull + "]"
    case i: IterableEncoder[_, _] =>
      "Iterable[" + cname(i.clsTag.runtimeClass) + "," + canonical(i.element) +
        ",cn=" + i.containsNull + ",len=" + i.lenientSerialization + "]"
    case m: MapEncoder[_, _, _] =>
      "Map[" + cname(m.clsTag.runtimeClass) + "," + canonical(m.keyEncoder) + "," +
        canonical(m.valueEncoder) + ",vcn=" + m.valueContainsNull + "]"
    // Parametric leaves: capture precision/scale and lenientSerialization so the dump is rigorous.
    case d: ScalaDecimalEncoder => "ScalaDecimal(" + d.dt.precision + "," + d.dt.scale + ")"
    case d: JavaDecimalEncoder  =>
      "JavaDecimal(" + d.dt.precision + "," + d.dt.scale + ",len=" + d.lenientSerialization + ")"
    case d: SparkDecimalEncoder => "SparkDecimal(" + d.dt.precision + "," + d.dt.scale + ")"
    case e: DateEncoder         => "Date(len=" + e.lenientSerialization + ")"
    case e: LocalDateEncoder    => "LocalDate(len=" + e.lenientSerialization + ")"
    case e: TimestampEncoder    => "Timestamp(len=" + e.lenientSerialization + ")"
    case e: InstantEncoder      => "Instant(len=" + e.lenientSerialization + ")"
    // Via the data type: newer Spark replaced the `length` member with a `dt`; both have it.
    case c: CharEncoder            => "Char(" + c.dataType.asInstanceOf[CharType].length + ")"
    case v: VarcharEncoder         => "Varchar(" + v.dataType.asInstanceOf[VarcharType].length + ")"
    case j: JavaEnumEncoder[_]     => "JavaEnum[" + cname(j.clsTag.runtimeClass) + "]"
    case s: ScalaEnumEncoder[_, _] =>
      "ScalaEnum[" + cname(s.parent) + "," + cname(s.clsTag.runtimeClass) + "]"
    case t: TransformingEncoder[_, _] =>
      "Transforming[" + cname(t.clsTag.runtimeClass) + "," + canonical(t.transformed) + "]"
    case u: UDTEncoder[_] => "UDT[" + u.udt.getClass.getSimpleName + "]"
    // A parametric leaf not matched above renders its parameters (`LocalTimeEncoder(precision)`
    // since Spark 4.3; a case object before).
    case leaf: Product if leaf.productArity > 0 =>
      leaf.getClass.getSimpleName + leaf.productIterator.mkString("(", ",", ")")
    case leaf => leaf.getClass.getSimpleName.stripSuffix("$")
  }

  private def field(f: EncoderField): String =
    f.name + ":" + canonical(f.enc) + (if (f.nullable) "?" else "!") +
      (if (f.metadata != Metadata.empty) "{" + f.metadata.json + "}" else "") +
      f.readMethod.fold("")(m => "<r=" + m + ">") + f.writeMethod.fold("")(m => "<w=" + m + ">")

  /** Byte-level oracle: the `UnsafeRow` bytes Spark's reflective encoder writes for one fixed value
    * per corpus type. The Scala 3 side (`RowBytesParitySpec`) serializes the *same* values through
    * `ExpressionEncoder(<derived AgnosticEncoder>)` and asserts identical bytes. Values avoid
    * time-zone dependence (the `Timestamp` is built from epoch millis). Kept in sync with
    * `RowBytesParitySpec.values`.
    */
  private def rowHex[T: TypeTag](v: T): String = {
    val row = ExpressionEncoder[T]().createSerializer()(v).asInstanceOf[UnsafeRow]
    row.getBytes.map(b => f"$b%02x").mkString
  }

  private def writeRows(dir: File): Unit = {
    val a = Address("Main", 1)
    def w(name: String, hex: String): Unit = write(dir, name, hex, "row")
    w("Person", rowHex(Person(7, "alice", active = true, score = 1.5)))
    w("Primitives", rowHex(Primitives(true, 1, 2, 3, 4L, 5.0f, 6.0)))
    w(
      "Boxed",
      rowHex(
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
    )
    w("BoxedNull", rowHex(Boxed(null, null, null, null, null, null, null)))
    w(
      "Scalars",
      rowHex(
        Scalars(
          "s",
          Array[Byte](1, 2),
          BigDecimal("1.5"),
          new java.math.BigDecimal("2.5"),
          BigInt(7),
          java.math.BigInteger.valueOf(8)
        )
      )
    )
    w(
      "Temporal",
      rowHex(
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
    )
    w("Opts", rowHex(Opts(Some(1), Some("y"), Some(java.time.LocalDate.of(2026, 5, 31)))))
    w("OptsNone", rowHex(Opts(None, None, None)))
    w("Colls", rowHex(Colls(Seq(1, 2), List("a", "b"), Vector(3L), Set(4, 5), Array(6.0, 7.0))))
    w("Maps", rowHex(Maps(Map("a" -> 1, "b" -> 2), Map(1 -> "x"))))
    w("Nested", rowHex(Nested(1, Address("Main St", 90210))))
    w("Wrapped", rowHex(Wrapped(1, Seq(Some(1), None, Some(3)))))
    w(
      "Deep",
      rowHex(
        Deep(
          9,
          Seq(Address("A", 1), Address("B", 2)),
          Map("home" -> Address("C", 3)),
          Some(Address("D", 4))
        )
      )
    )
    w("Tuple3", rowHex((1, "x", 2.5)))
    w("HasTuple", rowHex(HasTuple(3, ("k", 5), (7L, true, 2.5))))
    w("HasTupleCC", rowHex(HasTupleCC(3, ("k", Address("Elm", 11)))))
    w(
      "MoreColls",
      rowHex(
        MoreColls(
          IndexedSeq(1, 2),
          scala.collection.mutable.ArrayBuffer("a"),
          scala.collection.Seq(3),
          scala.collection.immutable.ListSet(4, 5),
          Array("x", null),
          Array(a)
        )
      )
    )
    w(
      "SparkLeaves",
      rowHex(
        SparkLeaves(
          org.apache.spark.sql.types.Decimal(BigDecimal("12.5")),
          new org.apache.spark.unsafe.types.CalendarInterval(1, 2, 3L)
        )
      )
    )
    w("BoxInt", rowHex(Box(1, Seq(2, 3))))
    w(
      "JavaEnums",
      rowHex(JavaEnums(java.time.DayOfWeek.FRIDAY, java.util.concurrent.TimeUnit.SECONDS))
    )
    w("ScalaEnum", rowHex(ScalaEnum(Level.High)))
    w("ValueClass", rowHex(ValueClass(1, Meters(2.5))))
    w("Timed", rowHex(Timed(1, java.time.LocalTime.of(12, 34, 56, 789000000))))
    w(
      "NestedColls",
      rowHex(NestedColls(Seq(Seq(1, 2), Seq()), Some(None), Map("k" -> Seq(a)), Some(Seq(a))))
    )
  }

  private def write(dir: File, name: String, dump: String, ext: String = "agnostic"): Unit = {
    dir.mkdirs()
    val f = new File(dir, s"$name.$ext")
    val w = new PrintWriter(f)
    try w.write(dump)
    finally w.close()
    println(s"Wrote ${f.getPath}: ${dump.take(160)}")
  }

  /** The Spark build the goldens came from (`spark-version-info.properties`, in common-utils). */
  private def sparkBuild(): String = {
    val props = new java.util.Properties()
    val in = classOf[SQLConf].getClassLoader.getResourceAsStream("spark-version-info.properties")
    try props.load(in)
    finally in.close()
    Seq("version", "revision", "branch", "date")
      .map(k => s"$k=${props.getProperty(k)}")
      .mkString("\n")
  }

  def main(args: Array[String]): Unit = {
    val outDir =
      if (args.nonEmpty) new File(args(0))
      else new File("encoder-spark/src/test/resources/agnostic-parity")
    // TIME is gated (internal conf, off by default outside Spark's own tests) when its serializer
    // is built. No session here, so this is the thread's fallback conf.
    SQLConf.get.setConfString("spark.sql.timeType.enabled", "true")
    write(outDir, "SPARK_BUILD", sparkBuild(), "txt")
    write(outDir, "Person", canonical(ExpressionEncoder[Person]().encoder))
    write(outDir, "Primitives", canonical(ExpressionEncoder[Primitives]().encoder))
    write(outDir, "Boxed", canonical(ExpressionEncoder[Boxed]().encoder))
    write(outDir, "Scalars", canonical(ExpressionEncoder[Scalars]().encoder))
    write(outDir, "Temporal", canonical(ExpressionEncoder[Temporal]().encoder))
    write(outDir, "Opts", canonical(ExpressionEncoder[Opts]().encoder))
    write(outDir, "Colls", canonical(ExpressionEncoder[Colls]().encoder))
    write(outDir, "Maps", canonical(ExpressionEncoder[Maps]().encoder))
    write(outDir, "Nested", canonical(ExpressionEncoder[Nested]().encoder))
    write(outDir, "Wrapped", canonical(ExpressionEncoder[Wrapped]().encoder))
    write(outDir, "Deep", canonical(ExpressionEncoder[Deep]().encoder))
    write(outDir, "Tuple3", canonical(ExpressionEncoder[(Int, String, Double)]().encoder))
    write(outDir, "HasTuple", canonical(ExpressionEncoder[HasTuple]().encoder))
    write(outDir, "HasTupleCC", canonical(ExpressionEncoder[HasTupleCC]().encoder))
    write(outDir, "MoreColls", canonical(ExpressionEncoder[MoreColls]().encoder))
    write(outDir, "SparkLeaves", canonical(ExpressionEncoder[SparkLeaves]().encoder))
    write(outDir, "BoxInt", canonical(ExpressionEncoder[Box[Int]]().encoder))
    write(outDir, "JavaEnums", canonical(ExpressionEncoder[JavaEnums]().encoder))
    write(outDir, "ScalaEnum", canonical(ExpressionEncoder[ScalaEnum]().encoder))
    write(outDir, "ValueClass", canonical(ExpressionEncoder[ValueClass]().encoder))
    write(outDir, "NestedColls", canonical(ExpressionEncoder[NestedColls]().encoder))
    write(outDir, "Timed", canonical(ExpressionEncoder[Timed]().encoder))
    writeRows(new File(outDir, "rows"))
    println("Done.")
  }
}
