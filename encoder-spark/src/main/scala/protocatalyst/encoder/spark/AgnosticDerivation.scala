package protocatalyst.encoder.spark

import scala.compiletime.*
import scala.deriving.Mirror
import scala.reflect.{ClassTag, classTag}

import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, Codec}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.types.{Decimal, DecimalType, Geography, Geometry, Metadata}
import org.apache.spark.unsafe.types.{CalendarInterval, VariantVal}

/** Single-pass compile-time derivation of Spark's `AgnosticEncoder[T]`, directly from a Scala 3
  * `Mirror`: one of the two drop-in implementations for upstream Spark (REPORT §11b, "one layer,
  * not two"). `QuotedAgnosticDerivation` is the other; DERIVATION_COMPARISON.md compares them.
  *
  * In this repo the production path is `AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[T])`:
  * a `Mirror` walk that builds the engine-independent `ProtoEncoder`/`ProtoType` IR, then a runtime
  * bridge that lowers it to Spark's `AgnosticEncoder`. The two layers exist only because
  * `ProtoEncoder` also targets non-Spark backends; the bridge's whole job is re-splitting what
  * `ProtoType` normalized away (`BigInt`/`BigDecimal`, `Array`/`Seq`, `UUID`/`String`) and
  * restoring Spark's nullability rule.
  *
  * Inside Spark there is no second backend and no second IR — `AgnosticEncoder` already *is*
  * Spark's reflection-free encoder description. So the upstream `deriveAgnosticEncoder[T]` is a
  * *single* macro that emits `AgnosticEncoder` nodes directly, never discarding the information the
  * bridge has to recover. This object is that single pass, written with `Mirror`s and implicit
  * resolution.
  *
  * It produces structurally identical `AgnosticEncoder`s to Spark's reflective `encoderFor`;
  * `AgnosticDerivationSpec` and `MirrorDerivationAuditSpec` assert that against the Spark-generated
  * goldens. Two of Spark's run-time rejections move to **compile time**
  * (`scala.compiletime.error`): a data-carrying ADT, and a field named with a Java keyword.
  *
  * Limits of the `Mirror`/implicit model (`DERIVATION_COMPARISON.md` §1; `QuotedAgnosticDerivation`
  * has none of them): `@SQLUserDefinedType` annotations and `UDTRegistration`, `scala.Enumeration`
  * values, value-class fields, the inner-class outer pointer, and a named error for a recursive
  * type are out of reach without a type walk.
  *
  * To upstream this form: take this one file. Change only its `package` line to
  * `org.apache.spark.sql.catalyst.encoders` and follow `docs/scala3-encoder/UPSTREAMING.md`. There
  * are no `protocatalyst.*` dependencies; a build guard (the `dropInGuard` module) compiles this
  * file under that exact package, on a Spark-only classpath, on every build to keep that true.
  */
object AgnosticDerivation:

  /** Derive `AgnosticEncoder[T]` for a product (case class / tuple) or sum (Scala 3 enum) from its
    * `Mirror` — no `TypeTag`, no reflection. Leaf types resolve through the `given`s below. With
    * this form upstream, this is the entry `ExpressionEncoder.apply[T]()` would call in place of
    * `encoderFor`.
    */
  inline def deriveAgnosticEncoder[T](using m: Mirror.Of[T]): AgnosticEncoder[T] =
    inline m match
      case p: Mirror.ProductOf[T] => deriveProduct[T](p, summonInline[ClassTag[T]])
      case s: Mirror.SumOf[T]     => deriveSum[T](s, summonInline[ClassTag[T]])

  /** Resolve a leaf `given` if one exists, otherwise derive a product / sum via its `Mirror`. Used
    * for fields and for the `Option`/collection/`Map` `inline given`s' *element* — so a collection
    * of a case class derives that element (which has no summonable given).
    */
  private inline def summonAgnostic[T]: AgnosticEncoder[T] =
    summonFrom {
      case enc: AgnosticEncoder[T] => enc
      case _: Mirror.ProductOf[T]  => deriveAgnosticEncoder[T]
      case _: Mirror.SumOf[T]      => deriveAgnosticEncoder[T]
      case _                       =>
        error(
          "Cannot find or derive an AgnosticEncoder for this type. Supported: primitives (boxed and " +
            "unboxed), String, Array[Byte], Scala/Java/Spark decimals, BigInt/BigInteger, " +
            "CalendarInterval, temporal (LocalDate/Date/Instant/Timestamp/LocalDateTime/LocalTime/" +
            "Duration/Period), VariantVal, Geometry/Geography, Row, UUID, Offset/ZonedDateTime, Java " +
            "enums, Option, Array, any Seq/Set/immutable Map subtype, case classes, tuples, Scala 3 " +
            "enums and sealed families of case objects. Not supported: value-class fields, " +
            "scala.Enumeration, recursive types."
        )
    }

  // === Product (case class / tuple) ===

  private inline def deriveProduct[T](m: Mirror.ProductOf[T], ct: ClassTag[T]): AgnosticEncoder[T] =
    ProductEncoder(ct, deriveFields[m.MirroredElemTypes, m.MirroredElemLabels], None)

  private inline def deriveFields[Types <: Tuple, Labels <: Tuple]: List[EncoderField] =
    inline (erasedValue[Types], erasedValue[Labels]) match
      case (_: EmptyTuple, _: EmptyTuple) => Nil
      case (_: (t *: ts), _: (l *: ls))   =>
        checkFieldName[l]
        val child = summonAgnostic[t]
        // Field nullability is Spark's authoritative rule — `EncoderField(name, enc, enc.nullable)`,
        // where `enc.nullable = !isPrimitive` — taken from the lowered child, not a separate flag.
        EncoderField(constValue[l].toString, child, child.nullable, Metadata.empty) ::
          deriveFields[ts, ls]

  /** Spark rejects a field whose name is a Java keyword (`SourceVersion.isKeyword`; its error
    * `INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME`), at run time. The label is a compile-time constant,
    * so the keyword half of that check runs here, at compile time. (Spark's other half — a name
    * that is not a Java identifier even after `NameTransformer.encode`, i.e. one starting with a
    * digit — needs a character test that an `inline match` on the label cannot express.)
    */
  private inline def checkFieldName[L]: Unit =
    inline constValue[L] match
      case "abstract" | "assert" | "boolean" | "break" | "byte" | "case" | "catch" | "char" |
          "class" | "const" | "continue" | "default" | "do" | "double" | "else" | "enum" |
          "extends" | "final" | "finally" | "float" | "for" | "goto" | "if" | "implements" |
          "import" | "instanceof" | "int" | "interface" | "long" | "native" | "new" | "package" |
          "private" | "protected" | "public" | "return" | "short" | "static" | "strictfp" |
          "super" | "switch" | "synchronized" | "this" | "throw" | "throws" | "transient" | "try" |
          "void" | "volatile" | "while" | "true" | "false" | "null" | "_" =>
        error(
          "[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME] " + codeOf(constValue[L]) +
            " is not a valid identifier of Java and cannot be used as field name."
        )
      case _ => ()

  // === Sum (Scala 3 enum / sealed trait) ===

  private inline def deriveSum[T](m: Mirror.SumOf[T], ct: ClassTag[T]): AgnosticEncoder[T] =
    inline if allSingletons[m.MirroredElemTypes] then
      namedValues[T](
        ct,
        labels[m.MirroredElemLabels],
        () => singletonValues[m.MirroredElemTypes].toArray
      )
    else
      error(
        "Cannot derive an AgnosticEncoder for a data-carrying Scala 3 enum / sealed-trait ADT: " +
          "Spark's AgnosticEncoder model has no sum-type representation. (A Scala-3 capability Spark's " +
          "encoder model would need to grow; rejected here at compile time.)"
      )

  /** True iff every case of the sum type is a singleton value (an enum case without parameters, or
    * a `case object`) — exactly the cases that have a `ValueOf`.
    */
  private transparent inline def allSingletons[Types <: Tuple]: Boolean =
    inline erasedValue[Types] match
      case _: EmptyTuple => true
      case _: (t *: ts)  => isSingleton[t] && allSingletons[ts]

  private transparent inline def isSingleton[T]: Boolean =
    summonFrom {
      case _: ValueOf[T] => true
      case _             => false
    }

  private inline def labels[Labels <: Tuple]: List[String] =
    inline erasedValue[Labels] match
      case _: EmptyTuple => Nil
      case _: (l *: ls)  => constValue[l].toString :: labels[ls]

  /** The case values themselves, referenced directly by the generated code. */
  private inline def singletonValues[Types <: Tuple]: List[AnyRef] =
    inline erasedValue[Types] match
      case _: EmptyTuple => Nil
      case _: (t *: ts)  =>
        summonInline[ValueOf[t]].value.asInstanceOf[AnyRef] :: singletonValues[ts]

  /** A simple Scala 3 `enum`, or a sealed family of `case object`s, round-trips as a
    * `TransformingEncoder` over `StringEncoder` whose codec maps each case to its name through a
    * table of the case values generated at compile time — no `Class.forName`/`getMethod`. Spark's
    * reflection has no encoder for either, so this DEFINES the behavior (a defined superset, not
    * parity).
    */
  private def namedValues[T](
      ct: ClassTag[T],
      names: List[String],
      values: () => Array[AnyRef]
  ): AgnosticEncoder[T] =
    val nameArr = names.toArray
    val codecProvider: () => Codec[Any, String] = () => NamedValuesCodec(nameArr, values())
    TransformingEncoder(
      ct.asInstanceOf[ClassTag[Any]],
      StringEncoder,
      codecProvider,
      nullable = true
    )
      .asInstanceOf[AgnosticEncoder[T]]

  private final class NamedValuesCodec(names: Array[String], values: Array[AnyRef])
      extends Codec[Any, String]:
    def encode(in: Any): String =
      var i = 0
      while i < values.length && !(values(i) eq in.asInstanceOf[AnyRef]) do i += 1
      if i == values.length then throw new IllegalArgumentException(s"Not a known case: $in")
      names(i)
    def decode(out: String): Any =
      val i = names.indexOf(out)
      if i < 0 then throw new IllegalArgumentException(s"Unknown case name: $out")
      values(i)

  // === Leaf encoders — Scala type → Spark's leaf node ===
  // The boxed/unboxed split is by type (Int vs java.lang.Integer), exactly as Spark distinguishes
  // PrimitiveIntEncoder from BoxedIntEncoder.

  given AgnosticEncoder[Boolean] = PrimitiveBooleanEncoder
  given AgnosticEncoder[Byte] = PrimitiveByteEncoder
  given AgnosticEncoder[Short] = PrimitiveShortEncoder
  given AgnosticEncoder[Int] = PrimitiveIntEncoder
  given AgnosticEncoder[Long] = PrimitiveLongEncoder
  given AgnosticEncoder[Float] = PrimitiveFloatEncoder
  given AgnosticEncoder[Double] = PrimitiveDoubleEncoder

  // Explicit names: a boxed wrapper has the same *simple* name as its primitive (`java.lang.Boolean`
  // vs `scala.Boolean`), so the compiler-synthesized given names would collide. The types are still
  // distinct, so resolution picks the right one per field type.
  given boxedBoolean: AgnosticEncoder[java.lang.Boolean] = BoxedBooleanEncoder
  given boxedByte: AgnosticEncoder[java.lang.Byte] = BoxedByteEncoder
  given boxedShort: AgnosticEncoder[java.lang.Short] = BoxedShortEncoder
  given boxedInt: AgnosticEncoder[java.lang.Integer] = BoxedIntEncoder
  given boxedLong: AgnosticEncoder[java.lang.Long] = BoxedLongEncoder
  given boxedFloat: AgnosticEncoder[java.lang.Float] = BoxedFloatEncoder
  given boxedDouble: AgnosticEncoder[java.lang.Double] = BoxedDoubleEncoder

  given AgnosticEncoder[String] = StringEncoder
  given AgnosticEncoder[Array[Byte]] = BinaryEncoder
  // Spark maps Scala `Null` to `NullEncoder`, whose JVM class is `java.lang.Void` (hence the cast,
  // which `encoderFor`'s own `asInstanceOf[AgnosticEncoder[T]]` also makes). `encoderFor` rejects
  // `java.lang.Void` itself; this form accepts it, a superset.
  given AgnosticEncoder[Null] = NullEncoder.asInstanceOf[AgnosticEncoder[Null]]
  given AgnosticEncoder[java.lang.Void] = NullEncoder

  given scalaDecimal: AgnosticEncoder[BigDecimal] = ScalaDecimalEncoder(DecimalType(38, 18))
  given AgnosticEncoder[BigInt] = ScalaBigIntEncoder
  given javaDecimal: AgnosticEncoder[java.math.BigDecimal] =
    JavaDecimalEncoder(DecimalType(38, 18), lenientSerialization = false)
  given AgnosticEncoder[java.math.BigInteger] = JavaBigIntEncoder

  given AgnosticEncoder[java.time.LocalDate] = LocalDateEncoder(lenientSerialization = false)
  given AgnosticEncoder[java.sql.Date] = DateEncoder(lenientSerialization = false)
  given AgnosticEncoder[java.time.Instant] = InstantEncoder(lenientSerialization = false)
  given AgnosticEncoder[java.sql.Timestamp] = TimestampEncoder(lenientSerialization = false)
  given AgnosticEncoder[java.time.LocalDateTime] = LocalDateTimeEncoder
  given AgnosticEncoder[java.time.LocalTime] = DEFAULT_LOCAL_TIME_ENCODER
  given AgnosticEncoder[java.time.Duration] = DayTimeIntervalEncoder
  given AgnosticEncoder[java.time.Period] = YearMonthIntervalEncoder

  // Spark-only leaves.
  given sparkDecimal: AgnosticEncoder[Decimal] = DEFAULT_SPARK_DECIMAL_ENCODER
  given AgnosticEncoder[CalendarInterval] = CalendarIntervalEncoder
  given AgnosticEncoder[VariantVal] = VariantEncoder
  given AgnosticEncoder[Geography] = DEFAULT_GEOGRAPHY_ENCODER
  given AgnosticEncoder[Geometry] = DEFAULT_GEOMETRY_ENCODER
  given AgnosticEncoder[Row] = UnboundRowEncoder

  /** Java enums (Spark: `JavaEnumEncoder`), for any `E <: java.lang.Enum[E]`. */
  given javaEnum[E <: java.lang.Enum[E]](using ct: ClassTag[E]): AgnosticEncoder[E] =
    JavaEnumEncoder(ct)

  // Beyond-Spark extensions (Spark's reflection rejects these outright): lossless String-backed
  // TransformingEncoders, mirroring AgnosticEncoderBridge.
  given AgnosticEncoder[java.util.UUID] =
    stringBacked(classTag[java.util.UUID], _.toString, s => java.util.UUID.fromString(s))
  given AgnosticEncoder[java.time.OffsetDateTime] =
    stringBacked(
      classTag[java.time.OffsetDateTime],
      _.toString,
      s => java.time.OffsetDateTime.parse(s)
    )
  given AgnosticEncoder[java.time.ZonedDateTime] =
    stringBacked(
      classTag[java.time.ZonedDateTime],
      _.toString,
      s => java.time.ZonedDateTime.parse(s)
    )

  private def stringBacked[T](
      ct: ClassTag[T],
      encode0: Any => String,
      decode0: String => Any
  ): AgnosticEncoder[T] =
    val codecProvider: () => Codec[Any, String] = () =>
      new Codec[Any, String]:
        def encode(in: Any): String = encode0(in)
        def decode(out: String): Any = decode0(out)
    TransformingEncoder(
      ct.asInstanceOf[ClassTag[Any]],
      StringEncoder,
      codecProvider,
      nullable = true
    )
      .asInstanceOf[AgnosticEncoder[T]]

  // === Option / collections / Map — inline givens resolving the element through `summonAgnostic` ===
  // (so the element may be a case class, which has no summonable given). `containsNull` /
  // `valueContainsNull` follow the element/value encoder's `.nullable` — Spark's rule.

  inline given optionAgnostic[T]: AgnosticEncoder[Option[T]] =
    OptionEncoder(summonAgnostic[T])

  // Spark dispatches on *any* `scala.collection.Seq`/`Set` subtype (`List`, `IndexedSeq`,
  // `ArrayBuffer`, `ListSet`, …) and on any immutable `Map` subtype, with the type's own runtime
  // class. (Spark falls back to `collection.Seq`/`Set` when the companion has no `newBuilder`; every
  // standard collection has one, so the fallback only matters for a hand-written subclass.)
  inline given seqAgnostic[C[x] <: scala.collection.Seq[x], T]: AgnosticEncoder[C[T]] =
    iterable(summonAgnostic[T], summonInline[ClassTag[C[T]]])
  inline given setAgnostic[C[x] <: scala.collection.Set[x], T]: AgnosticEncoder[C[T]] =
    iterable(summonAgnostic[T], summonInline[ClassTag[C[T]]])

  private def iterable[C, E](e: AgnosticEncoder[E], ct: ClassTag[C]): AgnosticEncoder[C] =
    IterableEncoder(ct, e, e.nullable, lenientSerialization = false)

  inline given arrayAgnostic[T]: AgnosticEncoder[Array[T]] =
    array(summonAgnostic[T])
  private def array[E](e: AgnosticEncoder[E]): AgnosticEncoder[Array[E]] =
    ArrayEncoder(e, e.nullable)

  inline given mapAgnostic[C[k, v] <: Map[k, v], K, V]: AgnosticEncoder[C[K, V]] =
    mapEnc(summonAgnostic[K], summonAgnostic[V], summonInline[ClassTag[C[K, V]]])
  private def mapEnc[C, K, V](
      k: AgnosticEncoder[K],
      v: AgnosticEncoder[V],
      ct: ClassTag[C]
  ): AgnosticEncoder[C] = MapEncoder(ct, k, v, v.nullable)
