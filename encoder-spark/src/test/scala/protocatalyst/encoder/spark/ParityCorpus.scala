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

/** Spark: runtime `CIRCULAR_CLASS_REFERENCE`. */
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
  object Nested:
    case class InObject(a: Int)
class MirrorOuter:
  case class Inner(a: Int)
  object Nested:
    case class InObject(a: Int)

// === Gap corpus: shapes where a drop-in once differed from Spark. The expected encoders in the specs
// are what Spark 4.3.0's reflective `encoderFor` returns for the same definitions on Scala 2.13.

/** A second parameter list: Spark flattens the lists. */
case class Curried(a: Int)(val b: String)

/** A trait built by its companion's `apply` (Spark: `getCompanionConstructor`). */
trait ViaCompanion extends Product with Serializable:
  def x: Int
  def canEqual(o: Any): Boolean = o.isInstanceOf[ViaCompanion]
  def productArity: Int = 1
  def productElement(i: Int): Any = x
sealed trait SealedViaCompanion extends Product with Serializable:
  def x: Int
  def canEqual(o: Any): Boolean = o.isInstanceOf[SealedViaCompanion]
  def productArity: Int = 1
  def productElement(i: Int): Any = x
object SealedViaCompanion:
  def apply(x: Int): SealedViaCompanion = SealedViaCompanionImpl(x)
final class SealedViaCompanionImpl(val x: Int) extends SealedViaCompanion
object ViaCompanion:
  def apply(x: Int): ViaCompanion = ViaCompanionImpl(x)
class ViaCompanionImpl(val x: Int) extends ViaCompanion

/** A case class with a UDT in `UDTRegistration` instead of an annotation. */
case class Registered(a: Double, b: Double)
class RegisteredUDT extends UserDefinedType[Registered]:
  def sqlType: DataType = ArrayType(DoubleType, containsNull = false)
  def serialize(p: Registered): Any = new GenericArrayData(Array[Any](p.a, p.b))
  def deserialize(datum: Any): Registered =
    val a = datum.asInstanceOf[org.apache.spark.sql.catalyst.util.ArrayData].toDoubleArray()
    Registered(a(0), a(1))
  def userClass: Class[Registered] = classOf[Registered]
case class HasRegistered(r: Registered)

/** Registered classes whose runtime names hold a `$` that is part of the name, or of the nesting.
  */
case class `A+B`(a: Double)
object Enclosing:
  object Deeper:
    case class Member(a: Double)
class NamedUDT[T >: Null](cls: Class[T], make: Double => T) extends UserDefinedType[T]:
  def sqlType: DataType = DoubleType
  def serialize(v: T): Any = v.asInstanceOf[Product].productElement(0)
  def deserialize(datum: Any): T = make(datum.asInstanceOf[Double])
  def userClass: Class[T] = cls
class SymbolicUDT extends NamedUDT(classOf[`A+B`], `A+B`(_))
class RegisteredOuter:
  object Nested:
    case class Member(a: Double)
class InnerMemberUDT extends NamedUDT(classOf[AnyRef], _ => null)
class MemberUDT extends NamedUDT(classOf[Enclosing.Deeper.Member], Enclosing.Deeper.Member(_))

/** Abstract, not a trait: Spark derives it from its constructor, and it cannot be decoded. */
abstract class AbstractProduct(val x: Int) extends Product with Serializable

/** The widest case class the JVM can construct (255 constructor slots, one for `this`). */
case class Wide254(
    f0: Int,
    f1: Int,
    f2: Int,
    f3: Int,
    f4: Int,
    f5: Int,
    f6: Int,
    f7: Int,
    f8: Int,
    f9: Int,
    f10: Int,
    f11: Int,
    f12: Int,
    f13: Int,
    f14: Int,
    f15: Int,
    f16: Int,
    f17: Int,
    f18: Int,
    f19: Int,
    f20: Int,
    f21: Int,
    f22: Int,
    f23: Int,
    f24: Int,
    f25: Int,
    f26: Int,
    f27: Int,
    f28: Int,
    f29: Int,
    f30: Int,
    f31: Int,
    f32: Int,
    f33: Int,
    f34: Int,
    f35: Int,
    f36: Int,
    f37: Int,
    f38: Int,
    f39: Int,
    f40: Int,
    f41: Int,
    f42: Int,
    f43: Int,
    f44: Int,
    f45: Int,
    f46: Int,
    f47: Int,
    f48: Int,
    f49: Int,
    f50: Int,
    f51: Int,
    f52: Int,
    f53: Int,
    f54: Int,
    f55: Int,
    f56: Int,
    f57: Int,
    f58: Int,
    f59: Int,
    f60: Int,
    f61: Int,
    f62: Int,
    f63: Int,
    f64: Int,
    f65: Int,
    f66: Int,
    f67: Int,
    f68: Int,
    f69: Int,
    f70: Int,
    f71: Int,
    f72: Int,
    f73: Int,
    f74: Int,
    f75: Int,
    f76: Int,
    f77: Int,
    f78: Int,
    f79: Int,
    f80: Int,
    f81: Int,
    f82: Int,
    f83: Int,
    f84: Int,
    f85: Int,
    f86: Int,
    f87: Int,
    f88: Int,
    f89: Int,
    f90: Int,
    f91: Int,
    f92: Int,
    f93: Int,
    f94: Int,
    f95: Int,
    f96: Int,
    f97: Int,
    f98: Int,
    f99: Int,
    f100: Int,
    f101: Int,
    f102: Int,
    f103: Int,
    f104: Int,
    f105: Int,
    f106: Int,
    f107: Int,
    f108: Int,
    f109: Int,
    f110: Int,
    f111: Int,
    f112: Int,
    f113: Int,
    f114: Int,
    f115: Int,
    f116: Int,
    f117: Int,
    f118: Int,
    f119: Int,
    f120: Int,
    f121: Int,
    f122: Int,
    f123: Int,
    f124: Int,
    f125: Int,
    f126: Int,
    f127: Int,
    f128: Int,
    f129: Int,
    f130: Int,
    f131: Int,
    f132: Int,
    f133: Int,
    f134: Int,
    f135: Int,
    f136: Int,
    f137: Int,
    f138: Int,
    f139: Int,
    f140: Int,
    f141: Int,
    f142: Int,
    f143: Int,
    f144: Int,
    f145: Int,
    f146: Int,
    f147: Int,
    f148: Int,
    f149: Int,
    f150: Int,
    f151: Int,
    f152: Int,
    f153: Int,
    f154: Int,
    f155: Int,
    f156: Int,
    f157: Int,
    f158: Int,
    f159: Int,
    f160: Int,
    f161: Int,
    f162: Int,
    f163: Int,
    f164: Int,
    f165: Int,
    f166: Int,
    f167: Int,
    f168: Int,
    f169: Int,
    f170: Int,
    f171: Int,
    f172: Int,
    f173: Int,
    f174: Int,
    f175: Int,
    f176: Int,
    f177: Int,
    f178: Int,
    f179: Int,
    f180: Int,
    f181: Int,
    f182: Int,
    f183: Int,
    f184: Int,
    f185: Int,
    f186: Int,
    f187: Int,
    f188: Int,
    f189: Int,
    f190: Int,
    f191: Int,
    f192: Int,
    f193: Int,
    f194: Int,
    f195: Int,
    f196: Int,
    f197: Int,
    f198: Int,
    f199: Int,
    f200: Int,
    f201: Int,
    f202: Int,
    f203: Int,
    f204: Int,
    f205: Int,
    f206: Int,
    f207: Int,
    f208: Int,
    f209: Int,
    f210: Int,
    f211: Int,
    f212: Int,
    f213: Int,
    f214: Int,
    f215: Int,
    f216: Int,
    f217: Int,
    f218: Int,
    f219: Int,
    f220: Int,
    f221: Int,
    f222: Int,
    f223: Int,
    f224: Int,
    f225: Int,
    f226: Int,
    f227: Int,
    f228: Int,
    f229: Int,
    f230: Int,
    f231: Int,
    f232: Int,
    f233: Int,
    f234: Int,
    f235: Int,
    f236: Int,
    f237: Int,
    f238: Int,
    f239: Int,
    f240: Int,
    f241: Int,
    f242: Int,
    f243: Int,
    f244: Int,
    f245: Int,
    f246: Int,
    f247: Int,
    f248: Int,
    f249: Int,
    f250: Int,
    f251: Int,
    f252: Int,
    f253: Int
)
case class Wide40(
    f0: Option[Int],
    f1: Option[Int],
    f2: Option[Int],
    f3: Option[Int],
    f4: Option[Int],
    f5: Option[Int],
    f6: Option[Int],
    f7: Option[Int],
    f8: Option[Int],
    f9: Option[Int],
    f10: Option[Int],
    f11: Option[Int],
    f12: Option[Int],
    f13: Option[Int],
    f14: Option[Int],
    f15: Option[Int],
    f16: Option[Int],
    f17: Option[Int],
    f18: Option[Int],
    f19: Option[Int],
    f20: Option[Int],
    f21: Option[Int],
    f22: Option[Int],
    f23: Option[Int],
    f24: Option[Int],
    f25: Option[Int],
    f26: Option[Int],
    f27: Option[Int],
    f28: Option[Int],
    f29: Option[Int],
    f30: Option[Int],
    f31: Option[Int],
    f32: Option[Int],
    f33: Option[Int],
    f34: Option[Int],
    f35: Option[Int],
    f36: Option[Int],
    f37: Option[Int],
    f38: Option[Int],
    f39: Option[Int]
)

/** Wide and nested: as one expression, more than the JVM's 64 KB method limit. */
case class WideNested(
    n0: Box[(Wide40, Tag0[Wide40])],
    n1: Box[(Wide40, Tag1[Wide40])],
    n2: Box[(Wide40, Tag2[Wide40])],
    n3: Box[(Wide40, Tag3[Wide40])],
    n4: Box[(Wide40, Tag4[Wide40])],
    n5: Box[(Wide40, Tag0[Wide40])],
    n6: Box[(Wide40, Tag1[Wide40])],
    n7: Box[(Wide40, Tag2[Wide40])],
    n8: Box[(Wide40, Tag3[Wide40])],
    n9: Box[(Wide40, Tag4[Wide40])],
    n10: Box[(Wide40, Tag0[Wide40])],
    n11: Box[(Wide40, Tag1[Wide40])],
    n12: Box[(Wide40, Tag2[Wide40])],
    n13: Box[(Wide40, Tag3[Wide40])],
    n14: Box[(Wide40, Tag4[Wide40])],
    n15: Box[(Wide40, Tag0[Wide40])],
    n16: Box[(Wide40, Tag1[Wide40])],
    n17: Box[(Wide40, Tag2[Wide40])],
    n18: Box[(Wide40, Tag3[Wide40])],
    n19: Box[(Wide40, Tag4[Wide40])]
)
case class Tag0[A](value: A)
case class Tag1[A](value: A)
case class Tag2[A](value: A)
case class Tag3[A](value: A)
case class Tag4[A](value: A)

/** Nine levels of nesting. */
case class Level0(a: Int, x: String)
case class Level1(a: Int, x: Level0)
case class Level2(a: Int, x: Level1)
case class Level3(a: Int, x: Level2)
case class Level4(a: Int, x: Level3)
case class Level5(a: Int, x: Level4)
case class Level6(a: Int, x: Level5)
case class Level7(a: Int, x: Level6)
case class Level8(a: Int, x: Level7)
case class Level9(a: Int, x: Level8)

// A Scala 3 enum that is also a Java enum: `JavaEnumEncoder`, at the root and as a field.
enum JavaBased extends java.lang.Enum[JavaBased] { case X, Y }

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
