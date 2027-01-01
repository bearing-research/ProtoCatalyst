package protocatalyst.encoder.spark

import java.lang.reflect.Modifier

import scala.compiletime.*
import scala.compiletime.ops.int.>
import scala.compiletime.ops.string.Matches
import scala.deriving.Mirror
import scala.reflect.{ClassTag, classTag}

import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, Codec, OuterScopes}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.types.{
  Decimal,
  DecimalType,
  Geography,
  Geometry,
  Metadata,
  SQLUserDefinedType,
  UDTRegistration,
  UserDefinedType
}
import org.apache.spark.unsafe.types.{CalendarInterval, VariantVal}

/** Derives Spark's `AgnosticEncoder[T]` at compile time from a Scala 3 `Mirror`, with `inline`
  * methods and `given`s. It is one of two drop-in forms; `QuotedAgnosticDerivation` is the other,
  * and `DERIVATION_COMPARISON.md` compares them.
  *
  * It builds the same encoders as Spark's reflective `encoderFor`, which `AgnosticDerivationSpec`
  * and `MirrorDerivationAuditSpec` check against goldens written by Spark. Two of Spark's run-time
  * errors become compile errors: a data-carrying ADT, and a field name Java does not allow.
  *
  * A `Mirror` cannot see `scala.Enumeration` values, value classes, or UDTs that are not case
  * classes, so those are rejected. A recursive type is rejected without naming the cycle.
  *
  * The file depends only on Spark and the standard library. To upstream it, change the `package`
  * line to `org.apache.spark.sql.catalyst.encoders` (`docs/scala3-encoder/UPSTREAMING.md`). The
  * `dropInGuard` module compiles it that way on every build.
  */
object AgnosticDerivation:

  /** Derive `AgnosticEncoder[T]`. Upstream, `ExpressionEncoder.apply[T]()` would call this in place
    * of `encoderFor`.
    *
    * A case class, tuple or Scala 3 enum derives from its `Mirror`, and a `given` for `T` itself is
    * ignored, so `given AgnosticEncoder[Foo] = deriveAgnosticEncoder[Foo]` is safe. `Option`,
    * collections and Java enums also have a `Mirror`, but they are not products to Spark, so they
    * use the `given`s below, like every other type.
    */
  inline def deriveAgnosticEncoder[T]: AgnosticEncoder[T] =
    summonFrom {
      case _: (T <:< Nothing) =>
        error("Cannot derive an AgnosticEncoder for Nothing. Is the type argument missing?")
      case _: (T <:< (Option[Any] | Iterable[Any] | AnyJavaEnum)) => summonAgnostic[T]
      case p: Mirror.ProductOf[T] => deriveProduct[T](p, summonInline[ClassTag[T]])
      case s: Mirror.SumOf[T]     => deriveSum[T](s, summonInline[ClassTag[T]])
      case _                      => summonAgnostic[T]
    }

  // An alias, because a `?` written in a `summonFrom` pattern never matches.
  private type AnyJavaEnum = java.lang.Enum[?]

  /** The encoder of a field or element: a `given` if there is one, otherwise the `Mirror`. */
  private inline def summonAgnostic[T]: AgnosticEncoder[T] =
    summonFrom {
      case enc: AgnosticEncoder[T] => enc
      case p: Mirror.ProductOf[T]  => deriveProduct[T](p, summonInline[ClassTag[T]])
      case s: Mirror.SumOf[T]      => deriveSum[T](s, summonInline[ClassTag[T]])
      case _                       =>
        error(
          "Cannot find or derive an AgnosticEncoder for this type. Supported: primitives (boxed and " +
            "unboxed), String, Array[Byte], Scala/Java/Spark decimals, BigInt/BigInteger, " +
            "CalendarInterval, temporal (LocalDate/Date/Instant/Timestamp/LocalDateTime/LocalTime/" +
            "Duration/Period), VariantVal, Geometry/Geography, Row, UUID, Offset/ZonedDateTime, Java " +
            "enums, Option, Array, any Seq/Set/Map subtype, case classes, tuples, Scala 3 " +
            "enums and sealed families of case objects. Not supported: value-class fields, " +
            "scala.Enumeration, recursive types."
        )
    }

  // === Product (case class / tuple) ===

  // Fields are built in local methods, so a wide or nested type stays under the JVM's 64 KB method
  // limit.
  private inline def deriveProduct[T](m: Mirror.ProductOf[T], ct: ClassTag[T]): AgnosticEncoder[T] =
    summonFrom {
      // These have a `Mirror`, but no class that Spark can build.
      case _: (T <:< NamedTuple.AnyNamedTuple) =>
        error("Cannot derive an AgnosticEncoder for a named tuple. Use a case class.")
      case _: (T <:< Tuple) =>
        inline if constValue[Tuple.Size[m.MirroredElemTypes] > 22] then
          error("Cannot derive an AgnosticEncoder: Spark encodes tuples of up to 22 elements.")
      case _ => ()
    }
    def fields(): List[EncoderField] = deriveFields[m.MirroredElemTypes, m.MirroredElemLabels]
    // A UDT replaces the struct, so fields are built only when there is none.
    val udt = udtOf(ct)
    if udt != null then udt else product(ct, fields())

  // A `Mirror` does not say whether a class is a UDT or needs an outer pointer. Both are read
  // from the runtime class, as `encoderFor` does.

  private def udtOf[T](ct: ClassTag[T]): AgnosticEncoder[T] | Null =
    val facts = classFacts.get(ct.runtimeClass)
    if facts.annotatedUdt != null then
      val udt = newUdt(facts.annotatedUdt)
      UDTEncoder(udt, udt.userClass.getAnnotation(classOf[SQLUserDefinedType]).udt())
        .asInstanceOf[AgnosticEncoder[T]]
    else if UDTRegistration.exists(facts.sparkName) then
      val udt = newUdt(UDTRegistration.getUDTFor(facts.sparkName).get)
      UDTEncoder(udt, udt.getClass).asInstanceOf[AgnosticEncoder[T]]
    else null

  private def product[T](ct: ClassTag[T], fields: List[EncoderField]): AgnosticEncoder[T] =
    val cls = ct.runtimeClass
    val outer =
      if classFacts.get(cls).hasOuter then Option(OuterScopes.getOuterScope(cls)) else None
    ProductEncoder(ct, fields, outer)

  private def newUdt(cls: Class[?]): UserDefinedType[Any] =
    cls.getConstructor().newInstance().asInstanceOf[UserDefinedType[Any]]

  /** Facts about a class that cannot change, so each class is inspected once. */
  private final class ClassFacts(cls: Class[?]):
    val sparkName: String = scalaName(cls)
    val annotatedUdt: Class[?] | Null =
      val annotation = cls.getAnnotation(classOf[SQLUserDefinedType])
      if annotation == null then null else annotation.udt()
    val hasOuter: Boolean = cls.isMemberClass && !Modifier.isStatic(cls.getModifiers)

  /** The name `UDTRegistration` uses: the Scala full name, with `.` in place of the `$` of an
    * enclosing class or object. A `$` inside a name (`A$plusB`) stays.
    */
  private def scalaName(cls: Class[?]): String =
    val name = cls.getName
    val outer = cls.getDeclaringClass
    if outer == null then name
    else
      val inOuter = name.substring(outer.getName.length)
      if isObject(outer, name) then scalaName(outer).stripSuffix("$") + "." + inOuter
      else scalaName(outer) + "." + inOuter.stripPrefix("$")

  // An object's class name ends in `$`. A member's name starts right after it.
  private def isObject(cls: Class[?], member: String): Boolean =
    val name = cls.getName
    name.endsWith("$") && (
      cls.getFields.exists(_.getName == "MODULE$") ||
        (cls.getDeclaringClass != null && !member.startsWith(name + "$"))
    )

  private val classFacts: ClassValue[ClassFacts] = new ClassValue[ClassFacts]:
    override def computeValue(cls: Class[?]): ClassFacts = ClassFacts(cls)

  // Fields are taken 16 at a time, then 4, then the rest. One at a time, each field would add a
  // nested inline, and about 29 fields would pass the default `-Xmax-inlines` of 32.
  private inline def deriveFields[Types <: Tuple, Labels <: Tuple]: List[EncoderField] =
    inline (erasedValue[Types], erasedValue[Labels]) match
      case (
            _: (t0 *: t1 *: t2 *: t3 *: t4 *: t5 *: t6 *: t7 *: t8 *: t9 *: t10 *: t11 *: t12 *:
              t13 *: t14 *: t15 *: ts),
            _: (l0 *: l1 *: l2 *: l3 *: l4 *: l5 *: l6 *: l7 *: l8 *: l9 *: l10 *: l11 *: l12 *:
              l13 *: l14 *: l15 *: ls)
          ) =>
        def more(): List[EncoderField] = deriveFields[ts, ls]
        encoderField(fieldName[l0], summonAgnostic[t0]) ::
          encoderField(fieldName[l1], summonAgnostic[t1]) ::
          encoderField(fieldName[l2], summonAgnostic[t2]) ::
          encoderField(fieldName[l3], summonAgnostic[t3]) ::
          encoderField(fieldName[l4], summonAgnostic[t4]) ::
          encoderField(fieldName[l5], summonAgnostic[t5]) ::
          encoderField(fieldName[l6], summonAgnostic[t6]) ::
          encoderField(fieldName[l7], summonAgnostic[t7]) ::
          encoderField(fieldName[l8], summonAgnostic[t8]) ::
          encoderField(fieldName[l9], summonAgnostic[t9]) ::
          encoderField(fieldName[l10], summonAgnostic[t10]) ::
          encoderField(fieldName[l11], summonAgnostic[t11]) ::
          encoderField(fieldName[l12], summonAgnostic[t12]) ::
          encoderField(fieldName[l13], summonAgnostic[t13]) ::
          encoderField(fieldName[l14], summonAgnostic[t14]) ::
          encoderField(fieldName[l15], summonAgnostic[t15]) ::
          more()
      case (_: (t0 *: t1 *: t2 *: t3 *: ts), _: (l0 *: l1 *: l2 *: l3 *: ls)) =>
        encoderField(fieldName[l0], summonAgnostic[t0]) ::
          encoderField(fieldName[l1], summonAgnostic[t1]) ::
          encoderField(fieldName[l2], summonAgnostic[t2]) ::
          encoderField(fieldName[l3], summonAgnostic[t3]) ::
          deriveFields[ts, ls]
      case (_: (t0 *: t1 *: t2 *: EmptyTuple), _: (l0 *: l1 *: l2 *: EmptyTuple)) =>
        encoderField(fieldName[l0], summonAgnostic[t0]) ::
          encoderField(fieldName[l1], summonAgnostic[t1]) ::
          encoderField(fieldName[l2], summonAgnostic[t2]) :: Nil
      case (_: (t0 *: t1 *: EmptyTuple), _: (l0 *: l1 *: EmptyTuple)) =>
        encoderField(fieldName[l0], summonAgnostic[t0]) ::
          encoderField(fieldName[l1], summonAgnostic[t1]) :: Nil
      case (_: (t0 *: EmptyTuple), _: (l0 *: EmptyTuple)) =>
        encoderField(fieldName[l0], summonAgnostic[t0]) :: Nil
      case (_: EmptyTuple, _: EmptyTuple) => Nil

  // Spark's rule: a field is nullable unless its encoder is primitive.
  private def encoderField(name: String, enc: AgnosticEncoder[?]): EncoderField =
    EncoderField(name, enc, enc.nullable, Metadata.empty)

  /** Spark's field-name check (`INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME`), at compile time: no Java
    * keyword, and no name that starts with a character an identifier cannot start with (`1st`).
    */
  private inline def fieldName[L]: String =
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
      case _ =>
        inline if constValue[Matches[L & String, NotIdentifierStart]] then
          error(
            "[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME] " + codeOf(constValue[L]) +
              " is not a valid identifier of Java and cannot be used as field name."
          )
        else constValue[L & String]

  private type NotIdentifierStart =
    "(?s)[\\p{javaJavaIdentifierPart}&&[^\\p{javaJavaIdentifierStart}]].*"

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

  /** True if every case is a single value: a parameterless enum case or a `case object`. */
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

  /** A simple Scala 3 `enum` or a sealed family of `case object`s is stored as its case name. The
    * decode table is generated at compile time. Spark's reflection has no encoder for these, so
    * this goes beyond Spark.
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

  // === Leaf encoders ===
  // Boxed and unboxed types get different encoders, as in Spark.

  given AgnosticEncoder[Boolean] = PrimitiveBooleanEncoder
  given AgnosticEncoder[Byte] = PrimitiveByteEncoder
  given AgnosticEncoder[Short] = PrimitiveShortEncoder
  given AgnosticEncoder[Int] = PrimitiveIntEncoder
  given AgnosticEncoder[Long] = PrimitiveLongEncoder
  given AgnosticEncoder[Float] = PrimitiveFloatEncoder
  given AgnosticEncoder[Double] = PrimitiveDoubleEncoder

  // Named, because the names the compiler would give these collide with the primitives' names.
  given boxedBoolean: AgnosticEncoder[java.lang.Boolean] = BoxedBooleanEncoder
  given boxedByte: AgnosticEncoder[java.lang.Byte] = BoxedByteEncoder
  given boxedShort: AgnosticEncoder[java.lang.Short] = BoxedShortEncoder
  given boxedInt: AgnosticEncoder[java.lang.Integer] = BoxedIntEncoder
  given boxedLong: AgnosticEncoder[java.lang.Long] = BoxedLongEncoder
  given boxedFloat: AgnosticEncoder[java.lang.Float] = BoxedFloatEncoder
  given boxedDouble: AgnosticEncoder[java.lang.Double] = BoxedDoubleEncoder

  given AgnosticEncoder[String] = StringEncoder
  given AgnosticEncoder[Array[Byte]] = BinaryEncoder
  // Spark maps `Null` to `NullEncoder`, with the same cast. `java.lang.Void` has no encoder.
  given AgnosticEncoder[Null] = NullEncoder.asInstanceOf[AgnosticEncoder[Null]]
  // `Nothing` is the element type of `None` and `Nil`.
  given AgnosticEncoder[Nothing] = NullEncoder.asInstanceOf[AgnosticEncoder[Nothing]]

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

  // Beyond Spark, which rejects these unless a UDT is registered: stored as strings, as
  // `AgnosticEncoderBridge` does. `DummyImplicit` makes each a method, so the registry is read at
  // every derivation.
  given uuid(using DummyImplicit): AgnosticEncoder[java.util.UUID] = registeredOr(uuidString)
  given offsetDateTime(using DummyImplicit): AgnosticEncoder[java.time.OffsetDateTime] =
    registeredOr(offsetDateTimeString)
  given zonedDateTime(using DummyImplicit): AgnosticEncoder[java.time.ZonedDateTime] =
    registeredOr(zonedDateTimeString)

  private def registeredOr[T](enc: AgnosticEncoder[T]): AgnosticEncoder[T] =
    val udt = udtOf(enc.clsTag)
    if udt != null then udt else enc

  private val uuidString: AgnosticEncoder[java.util.UUID] =
    stringBacked(classTag[java.util.UUID], _.toString, s => java.util.UUID.fromString(s))
  private val offsetDateTimeString: AgnosticEncoder[java.time.OffsetDateTime] =
    stringBacked(
      classTag[java.time.OffsetDateTime],
      _.toString,
      s => java.time.OffsetDateTime.parse(s)
    )
  private val zonedDateTimeString: AgnosticEncoder[java.time.ZonedDateTime] =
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

  // === Option / collections / Map ===
  // The element goes through `summonAgnostic`, so it may be a case class. `containsNull` follows
  // the element encoder's `nullable`, as in Spark.

  inline given optionAgnostic[T]: AgnosticEncoder[Option[T]] =
    OptionEncoder(summonAgnostic[T])
  // Spark treats any `Option` subtype as an option. Without these, `Some` and `None` would
  // derive from their `Mirror`s, as structs.
  inline given someAgnostic[T]: AgnosticEncoder[Some[T]] =
    OptionEncoder(summonAgnostic[T]).asInstanceOf[AgnosticEncoder[Some[T]]]
  given AgnosticEncoder[None.type] =
    OptionEncoder(NullEncoder).asInstanceOf[AgnosticEncoder[None.type]]

  // Spark accepts any `Seq`, `Set` or `Map` subtype, mutable or not, and keeps the type's own class.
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

  inline given mapAgnostic[C[k, v] <: scala.collection.Map[k, v], K, V]: AgnosticEncoder[C[K, V]] =
    mapEnc(summonAgnostic[K], summonAgnostic[V], summonInline[ClassTag[C[K, V]]])
  private def mapEnc[C, K, V](
      k: AgnosticEncoder[K],
      v: AgnosticEncoder[V],
      ct: ClassTag[C]
  ): AgnosticEncoder[C] = MapEncoder(ct, k, v, v.nullable)
