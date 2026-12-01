package protocatalyst.encoder.spark

import java.nio.file.{Files, Paths}

import org.apache.spark.sql.catalyst.encoders.AgnosticEncoder
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.catalyst.util.GenericArrayData
import org.apache.spark.sql.types.{
  ArrayType,
  CharType,
  DataType,
  DoubleType,
  Metadata,
  SQLUserDefinedType,
  UserDefinedType,
  VarcharType
}

// The parity corpus: structural mirrors of `AgnosticParityFixtures`' Scala 2.13 definitions (the
// goldens are generated from those), plus Scala-3-only fixtures. Plain definitions, no test framework,
// so `tools/master-probe` compiles this same file against Spark master.

// === Original corpus (REPORT §8).
// Top-level (NOT nested in the spec class): Spark's NewInstance needs an outer-scope pointer for
// inner classes; top-level types have `outerPointerGetter = None`, matching our bridge. Structural
// mirror of AgnosticParityFixtures.Person.
case class Person(id: Int, name: String, active: Boolean, score: Double)

// M1 leaf-coverage corpus — structural mirrors of AgnosticParityFixtures.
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

// M2 recursive corpus — mirrors AgnosticParityFixtures.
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
// `nums: Seq[Option[Int]]` exercises a collection of a nullable wrapper (still leaf-backed).
case class Wrapped(id: Int, nums: Seq[Option[Int]])
// Collection/map/option OF a case class — derivable after the inline-given ProtoEncoder fix.
case class Deep(id: Int, tags: Seq[Address], lookup: Map[String, Address], maybe: Option[Address])
case class HasTuple(id: Int, pair: (String, Int), triple: (Long, Boolean, Double))
// Tuple whose element is a case class — derived via the generic Mirror path, not the tuple givens.
case class HasTupleCC(id: Int, pair: (String, Address))

// Scala 3 enums — a feature Spark's reflection cannot encode (no oracle). The bridge DEFINES
// behavior: a simple enum round-trips via a TransformingEncoder over String; a data-carrying ADT
// is rejected (Spark's AgnosticEncoder has no sum-type representation).
enum Color:
  case Red, Green, Blue
enum Shape:
  case Circle(r: Double)
  case Square(s: Double)

// === Audit corpus (REPORT §11c) — structural mirrors of AgnosticParityFixtures' 2.13 definitions.
// Spark-supported shapes the original 14 goldens did not exercise.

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
object Level extends Enumeration:
  type Level = Value
  val Low, High = Value
case class ScalaEnum(level: Level.Level)
case class Meters(v: Double) extends AnyVal
case class ValueClass(id: Int, m: Meters)
case class NestedColls(
    grid: Seq[Seq[Int]],
    oo: Option[Option[String]],
    mo: Map[String, Seq[Address]],
    os: Option[Seq[Address]]
)
// TIME: the one leaf Spark master changed (`LocalTimeEncoder` → `LocalTimeEncoder(precision)`).
case class Timed(id: Int, at: java.time.LocalTime)

// === Scala-3-side-only fixtures: Spark rejects these at run time, or has no counterpart.

/** Spark: runtime `CANNOT_HAVE_CIRCULAR_REFERENCES`. */
case class Tree(v: Int, kids: Seq[Tree])

/** Spark: runtime `INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME` (`class` is a Java keyword). */
case class Kw(`class`: Int)

/** Spark: runtime `INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME` — not a keyword, but not a Java
  * identifier even after `NameTransformer.encode` (which rewrites `a b` to `a$u0020b`, but leaves a
  * digit).
  */
case class DigitLed(`1st`: Int)

/** Spark: `NullEncoder` for a Scala `Null` field (`encoderFor`'s first case). */
case class NullField(id: Int, n: Null)

/** Spark: runtime `ENCODER_NOT_FOUND`. `NullEncoder`'s JVM class is `java.lang.Void`, but
  * `encoderFor` only reaches it from Scala `Null`.
  */
case class VoidField(id: Int, v: java.lang.Void)

/** A sealed family of case objects — not a Scala 3 `enum`, so it has no `valueOf`. */
sealed trait Suit
case object Hearts extends Suit
case object Spades extends Suit
case class Card(rank: Int, suit: Suit)

/** A user-defined type via Spark's `@SQLUserDefinedType` annotation (Spark: `UDTEncoder`). */
@SQLUserDefinedType(udt = classOf[GeoPointUDT])
case class GeoPoint(lat: Double, lon: Double)
class GeoPointUDT extends UserDefinedType[GeoPoint]:
  def sqlType: DataType = ArrayType(DoubleType, containsNull = false)
  def serialize(p: GeoPoint): Any = new GenericArrayData(Array[Any](p.lat, p.lon))
  def deserialize(datum: Any): GeoPoint =
    val a = datum.asInstanceOf[org.apache.spark.sql.catalyst.util.ArrayData].toDoubleArray()
    GeoPoint(a(0), a(1))
  def userClass: Class[GeoPoint] = classOf[GeoPoint]
case class Located(name: String, at: GeoPoint)

/** A member class of a (non-module) class: Spark sets `outerPointerGetter` for it. */
class Outer:
  case class Inner(a: Int)

/** Shared canonical dump + golden loader for the parity specs (same yardstick as
  * `AgnosticParityFixtures.canonical` on the 2.13 side, plus Scala-3-only node kinds).
  */
/** The two golden sets, both written by `AgnosticParityFixtures` from Spark's reflective
  * `encoderFor`: on the Spark release the build uses (`sbt benchmarkSpark/runMain …`) and on Spark
  * master (`tools/master-goldens`). Each holds a `SPARK_BUILD.txt` naming the Spark commit. Paths
  * are repository-relative.
  */
object ParityGoldens:
  val release: String = "encoder-spark/src/test/resources/agnostic-parity"
  val master: String = "encoder-spark/src/test/resources/agnostic-parity-master"

  /** The `key=value` lines of a golden set's `SPARK_BUILD.txt` (version, revision, branch, date).
    */
  def build(root: String): Map[String, String] =
    val lines = Files.readAllLines(Paths.get(root, "SPARK_BUILD.txt")).toArray.map(_.toString)
    lines.flatMap(_.split("=", 2) match { case Array(k, v) => Some(k -> v); case _ => None }).toMap

object ParityCanonical:
  def cname(c: Class[?]): String =
    if c.getName.startsWith("scala.") || c.getName.startsWith("java.") then c.getName
    else c.getSimpleName

  def canonical(e: AgnosticEncoder[?]): String = e match
    case p: ProductEncoder[?] =>
      "Product[" + cname(p.clsTag.runtimeClass) + "](" + p.fields.map(field).mkString(",") + ")" +
        (if p.outerPointerGetter.isDefined then "^outer" else "")
    case o: OptionEncoder[?]      => "Option[" + canonical(o.elementEncoder) + "]"
    case a: ArrayEncoder[?]       => "Array[" + canonical(a.element) + ",cn=" + a.containsNull + "]"
    case i: IterableEncoder[?, ?] =>
      "Iterable[" + cname(i.clsTag.runtimeClass) + "," + canonical(i.element) +
        ",cn=" + i.containsNull + ",len=" + i.lenientSerialization + "]"
    case m: MapEncoder[?, ?, ?] =>
      "Map[" + cname(m.clsTag.runtimeClass) + "," + canonical(m.keyEncoder) + "," +
        canonical(m.valueEncoder) + ",vcn=" + m.valueContainsNull + "]"
    case d: ScalaDecimalEncoder => s"ScalaDecimal(${d.dt.precision},${d.dt.scale})"
    case d: JavaDecimalEncoder  =>
      s"JavaDecimal(${d.dt.precision},${d.dt.scale},len=${d.lenientSerialization})"
    case d: SparkDecimalEncoder    => s"SparkDecimal(${d.dt.precision},${d.dt.scale})"
    case e: DateEncoder            => s"Date(len=${e.lenientSerialization})"
    case e: LocalDateEncoder       => s"LocalDate(len=${e.lenientSerialization})"
    case e: TimestampEncoder       => s"Timestamp(len=${e.lenientSerialization})"
    case e: InstantEncoder         => s"Instant(len=${e.lenientSerialization})"
    case c: CharEncoder            => s"Char(${c.dataType.asInstanceOf[CharType].length})"
    case v: VarcharEncoder         => s"Varchar(${v.dataType.asInstanceOf[VarcharType].length})"
    case j: JavaEnumEncoder[?]     => s"JavaEnum[${cname(j.clsTag.runtimeClass)}]"
    case s: ScalaEnumEncoder[?, ?] =>
      s"ScalaEnum[${cname(s.parent)},${cname(s.clsTag.runtimeClass)}]"
    case t: TransformingEncoder[?, ?] =>
      s"Transforming[${cname(t.clsTag.runtimeClass)},${canonical(t.transformed)}]"
    case u: UDTEncoder[?] => s"UDT[${u.udt.getClass.getSimpleName}]"
    // A parametric leaf not matched above renders its parameters (`LocalTimeEncoder(precision)`
    // since Spark 4.3; a case object before).
    case leaf: Product if leaf.productArity > 0 =>
      leaf.getClass.getSimpleName + leaf.productIterator.mkString("(", ",", ")")
    case leaf => leaf.getClass.getSimpleName.stripSuffix("$")

  private def field(f: EncoderField): String =
    f.name + ":" + canonical(f.enc) + (if f.nullable then "?" else "!") +
      (if f.metadata != Metadata.empty then "{" + f.metadata.json + "}" else "") +
      f.readMethod.fold("")(m => s"<r=$m>") + f.writeMethod.fold("")(m => s"<w=$m>")

  def golden(name: String, root: String = ParityGoldens.release): String =
    val path = Paths.get(root, s"$name.agnostic")
    require(Files.exists(path), s"Missing golden $path — regenerate with AgnosticParityFixtures")
    new String(Files.readAllBytes(path)).trim

  /** Every golden in the corpus, by name. */
  val originalGoldens: List[String] = List(
    "Person",
    "Primitives",
    "Boxed",
    "Scalars",
    "Temporal",
    "Opts",
    "Colls",
    "Maps",
    "Nested",
    "Wrapped",
    "Deep",
    "Tuple3",
    "HasTuple",
    "HasTupleCC"
  )
  val auditGoldens: List[String] =
    List(
      "MoreColls",
      "SparkLeaves",
      "BoxInt",
      "JavaEnums",
      "ScalaEnum",
      "ValueClass",
      "NestedColls",
      "Timed"
    )

/** Enum-typed fields, for end-to-end round-trips of the name-table codec. */
case class Painted(id: Int, color: Color)
