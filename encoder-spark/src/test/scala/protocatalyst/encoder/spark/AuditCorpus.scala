package protocatalyst.encoder.spark

import java.nio.file.{Files, Paths}

import org.apache.spark.sql.catalyst.encoders.AgnosticEncoder
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.catalyst.util.GenericArrayData
import org.apache.spark.sql.types.{
  ArrayType,
  DataType,
  DoubleType,
  Metadata,
  SQLUserDefinedType,
  UserDefinedType
}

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
    case c: CharEncoder            => s"Char(${c.length})"
    case v: VarcharEncoder         => s"Varchar(${v.length})"
    case j: JavaEnumEncoder[?]     => s"JavaEnum[${cname(j.clsTag.runtimeClass)}]"
    case s: ScalaEnumEncoder[?, ?] =>
      s"ScalaEnum[${cname(s.parent)},${cname(s.clsTag.runtimeClass)}]"
    case t: TransformingEncoder[?, ?] =>
      s"Transforming[${cname(t.clsTag.runtimeClass)},${canonical(t.transformed)}]"
    case u: UDTEncoder[?] => s"UDT[${u.udt.getClass.getSimpleName}]"
    case leaf             => leaf.getClass.getSimpleName.stripSuffix("$")

  private def field(f: EncoderField): String =
    f.name + ":" + canonical(f.enc) + (if f.nullable then "?" else "!") +
      (if f.metadata != Metadata.empty then "{" + f.metadata.json + "}" else "") +
      f.readMethod.fold("")(m => s"<r=$m>") + f.writeMethod.fold("")(m => s"<w=$m>")

  def golden(name: String): String =
    val path = Paths.get("encoder-spark/src/test/resources/agnostic-parity", s"$name.agnostic")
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
      "NestedColls"
    )

/** Enum-typed fields, for end-to-end round-trips of the name-table codec. */
case class Painted(id: Int, color: Color)
