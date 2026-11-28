package protocatalyst.encoder.spark

import javax.lang.model.SourceVersion

import scala.quoted.*
import scala.reflect.{ClassTag, NameTransformer}

import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.{DefinedByConstructorParams, JavaTypeInference}
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, Codec, OuterScopes}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.types.{
  Decimal,
  Geography,
  Geometry,
  Metadata,
  SQLUserDefinedType,
  UDTRegistration,
  UserDefinedType
}
import org.apache.spark.unsafe.types.{CalendarInterval, VariantVal}

/** Compile-time derivation of Spark's `AgnosticEncoder[T]` as a `scala.quoted` macro — the second
  * of the two Scala 3 designs (REPORT §11c). `AgnosticDerivation` is the other: a `Mirror`/`inline`
  * walk driven by implicit resolution.
  *
  * This one is a *transliteration* of Spark's reflective `ScalaReflection.encoderFor(tpe, …)`: the
  * same recursive walk over a type, the same case order, the same `<:<` subtype tests, the same
  * error conditions — with `scala.reflect.runtime.universe.Type` replaced by the compiler's own
  * `quotes.reflect.TypeRepr`, and the walk moved from run time to compile time. The macro emits the
  * `AgnosticEncoder` *constructor tree*; the runtime work left is allocating those nodes.
  *
  * What a type walk can do that implicit `Mirror` resolution cannot (each covered in
  * `QuotedAgnosticDerivationSpec`; `MirrorDerivationAuditSpec` pins the Mirror form's side):
  *   - `@SQLUserDefinedType` classes (an annotation — invisible to a `Mirror`) and Spark's
  *     `UDTRegistration` for Spark-provided types (MLlib `Vector`/`Matrix`);
  *   - `scala.Enumeration#Value`, whose owning object is reachable only from the type's prefix;
  *   - Spark's value-class rule: a field typed as a value class encodes as its underlying type;
  *   - Spark's *own* rejections, moved to compile time with Spark's error class and the walked
  *     path: circular references, and every field name that is not a valid Java identifier;
  *   - Spark's `newBuilder` runtime-class rule for `Seq`/`Set` subtypes, checked on the companion;
  *   - `outerPointerGetter` for inner classes, decided statically.
  *
  * Both forms share the rest: every Spark leaf, Java enums, any `Seq`/`Set`/`Map` subtype, and
  * Scala 3 enums / sealed families of case objects decoded through a generated table of the case
  * values rather than reflection.
  *
  * Like `AgnosticDerivation`, the file depends only on Spark's encoder model and the Scala/JDK
  * standard library; the `dropInGuard` module recompiles it under Spark's package, on a Spark-only
  * classpath.
  */
object QuotedAgnosticDerivation:

  /** Derive `AgnosticEncoder[T]` at compile time. `T` must be concrete at the call site. */
  inline def deriveAgnosticEncoder[T]: AgnosticEncoder[T] = ${ deriveImpl[T] }

  def deriveImpl[T: Type](using q: Quotes): Expr[AgnosticEncoder[T]] =
    import q.reflect.*

    // Every node is typed `AgnosticEncoder[Any]` (an erased cast, free at run time) so children of
    // statically-unknown element types can be spliced into the generic constructors.
    type Enc = Expr[AgnosticEncoder[Any]]
    def any(e: Expr[AgnosticEncoder[?]]): Enc = '{ $e.asInstanceOf[AgnosticEncoder[Any]] }

    def is[X: Type](t: TypeRepr): Boolean = t <:< TypeRepr.of[X]
    def classOfExpr(t: TypeRepr): Expr[Class[?]] = Literal(ClassOfConstant(t)).asExprOf[Class[?]]
    def classTagExpr(t: TypeRepr): Expr[ClassTag[Any]] =
      '{ ClassTag[Any](${ classOfExpr(t) }) }
    def show(t: TypeRepr): String = t.show(using Printer.TypeReprShortCode)

    // Spark's `WalkedTypePath`, rendered into compile errors (Spark puts it in its runtime errors).
    def abort(msg: String, path: List[String]): Nothing =
      report.errorAndAbort(msg + path.reverse.map("\n  - " + _).mkString)

    def typeArg(t: TypeRepr, base: Symbol, i: Int): TypeRepr = t.baseType(base).typeArgs(i)

    val SeqSym = TypeRepr.of[scala.collection.Seq[Any]].typeSymbol
    val SetSym = TypeRepr.of[scala.collection.Set[Any]].typeSymbol
    val MapSym = TypeRepr.of[Map[Any, Any]].typeSymbol
    val OptionSym = TypeRepr.of[Option[Any]].typeSymbol
    val ArraySym = TypeRepr.of[Array[Any]].typeSymbol

    // Spark's leaf table, in Spark's order (ScalaReflection.encoderFor). First `<:<` match wins.
    val sparkLeaves: List[(TypeRepr, Enc)] = List(
      TypeRepr.of[Boolean] -> any('{ PrimitiveBooleanEncoder }),
      TypeRepr.of[Byte] -> any('{ PrimitiveByteEncoder }),
      TypeRepr.of[Short] -> any('{ PrimitiveShortEncoder }),
      TypeRepr.of[Int] -> any('{ PrimitiveIntEncoder }),
      TypeRepr.of[Long] -> any('{ PrimitiveLongEncoder }),
      TypeRepr.of[Float] -> any('{ PrimitiveFloatEncoder }),
      TypeRepr.of[Double] -> any('{ PrimitiveDoubleEncoder }),
      TypeRepr.of[java.lang.Boolean] -> any('{ BoxedBooleanEncoder }),
      TypeRepr.of[java.lang.Byte] -> any('{ BoxedByteEncoder }),
      TypeRepr.of[java.lang.Short] -> any('{ BoxedShortEncoder }),
      TypeRepr.of[java.lang.Integer] -> any('{ BoxedIntEncoder }),
      TypeRepr.of[java.lang.Long] -> any('{ BoxedLongEncoder }),
      TypeRepr.of[java.lang.Float] -> any('{ BoxedFloatEncoder }),
      TypeRepr.of[java.lang.Double] -> any('{ BoxedDoubleEncoder }),
      TypeRepr.of[Array[Byte]] -> any('{ BinaryEncoder })
    )
    val sparkScalars: List[(TypeRepr, Enc)] = List(
      TypeRepr.of[String] -> any('{ StringEncoder }),
      TypeRepr.of[Decimal] -> any('{ DEFAULT_SPARK_DECIMAL_ENCODER }),
      TypeRepr.of[BigDecimal] -> any('{ DEFAULT_SCALA_DECIMAL_ENCODER }),
      TypeRepr.of[java.math.BigDecimal] -> any('{ DEFAULT_JAVA_DECIMAL_ENCODER }),
      TypeRepr.of[BigInt] -> any('{ ScalaBigIntEncoder }),
      TypeRepr.of[java.math.BigInteger] -> any('{ JavaBigIntEncoder }),
      TypeRepr.of[CalendarInterval] -> any('{ CalendarIntervalEncoder }),
      TypeRepr.of[java.time.Duration] -> any('{ DayTimeIntervalEncoder }),
      TypeRepr.of[java.time.Period] -> any('{ YearMonthIntervalEncoder }),
      TypeRepr.of[java.sql.Date] -> any('{ STRICT_DATE_ENCODER }),
      TypeRepr.of[java.time.LocalDate] -> any('{ STRICT_LOCAL_DATE_ENCODER }),
      TypeRepr.of[java.sql.Timestamp] -> any('{ STRICT_TIMESTAMP_ENCODER }),
      TypeRepr.of[java.time.Instant] -> any('{ STRICT_INSTANT_ENCODER }),
      TypeRepr.of[java.time.LocalDateTime] -> any('{ LocalDateTimeEncoder }),
      TypeRepr.of[java.time.LocalTime] -> any('{ localTimeEncoder }),
      TypeRepr.of[VariantVal] -> any('{ VariantEncoder }),
      TypeRepr.of[Geography] -> any('{ DEFAULT_GEOGRAPHY_ENCODER }),
      TypeRepr.of[Geometry] -> any('{ DEFAULT_GEOMETRY_ENCODER }),
      TypeRepr.of[Row] -> any('{ UnboundRowEncoder }),
      // Beyond Spark (its reflection rejects these): lossless String-backed TransformingEncoders,
      // the same encoders AgnosticDerivation and AgnosticEncoderBridge produce.
      TypeRepr.of[java.util.UUID] -> any('{ uuidEncoder }),
      TypeRepr.of[java.time.OffsetDateTime] -> any('{ offsetDateTimeEncoder }),
      TypeRepr.of[java.time.ZonedDateTime] -> any('{ zonedDateTimeEncoder })
    )

    def firstMatch(t: TypeRepr, table: List[(TypeRepr, Enc)]): Option[Enc] =
      table.collectFirst { case (leaf, enc) if t <:< leaf => enc }

    /** Spark's `createIterableEncoder`: the runtime class is the type's own class when its
      * companion has a `newBuilder`, else the `fallback` (`scala.collection.Seq` / `Set`).
      */
    def iterable(
        t: TypeRepr,
        base: Symbol,
        fallback: TypeRepr,
        seen: List[TypeRepr],
        path: List[String]
    ): Enc =
      val elemT = typeArg(t, base, 0)
      val elem = walk(elemT, seen, s"array element class: \"${show(elemT)}\"" :: path)
      val companion = t.typeSymbol.companionModule
      val hasNewBuilder =
        !companion.isNoSymbol && companion.moduleClass.methodMember("newBuilder").nonEmpty
      val target = classTagExpr(if hasNewBuilder then t else fallback)
      any('{
        val e = $elem; IterableEncoder(${ target }, e, e.nullable, lenientSerialization = false)
      })

    def enumLike(t: TypeRepr, cases: List[Symbol]): Enc =
      // Reference each case *value* directly — the decode table is generated code, not
      // `Class.forName(…).getMethod("valueOf")`.
      val values: List[Expr[AnyRef]] = cases.map { c =>
        val term = if c.isTerm then c else c.companionModule
        Ref(term).asExprOf[AnyRef]
      }
      val names = Expr(cases.map(_.name.stripSuffix("$")))
      val valuesArr = '{ Array[AnyRef](${ Varargs(values) }*) }
      any('{ namedValuesEncoder(${ classTagExpr(t) }, $names.toArray, () => $valuesArr) })

    def isValueClass(t: TypeRepr): Boolean =
      val s = t.typeSymbol
      s.isClassDef && t.derivesFrom(defn.AnyValClass) && !defn.ScalaPrimitiveValueClasses.contains(
        s
      )

    def product(t: TypeRepr, seen: List[TypeRepr], path: List[String]): Enc =
      if seen.exists(_ =:= t) then
        abort(
          s"[CANNOT_HAVE_CIRCULAR_REFERENCES] Cannot have circular references in class, but got the " +
            s"circular reference of class ${show(t)}.",
          path
        )
      val sym = t.typeSymbol
      if !sym.isClassDef || sym.flags.is(Flags.Trait) || sym.flags.is(Flags.Abstract) then
        abort(s"Cannot find a constructor for ${show(t)}: it is abstract.", path)
      val params = sym.primaryConstructor.paramSymss.dropWhile(_.headOption.exists(_.isType)) match
        case first :: _ => first
        case Nil        => Nil
      val fields: List[Expr[EncoderField]] = params.map { p =>
        val name = p.name
        if SourceVersion.isKeyword(name) || !SourceVersion.isIdentifier(
            NameTransformer.encode(name)
          )
        then
          abort(
            s"[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME] `$name` is not a valid identifier of Java and " +
              "cannot be used as field name.",
            path
          )
        val accessor = sym.fieldMember(name)
        val declT = t.memberType(if accessor.isNoSymbol then p else accessor).widenByName.dealias
        // Spark's getConstructorParameters: a field whose type is a value class (`extends AnyVal`)
        // is replaced by the value class's underlying field type (its erased representation).
        val fieldT =
          if isValueClass(declT) then
            val vSym = declT.typeSymbol
            val under = vSym.primaryConstructor.paramSymss.dropWhile(_.headOption.exists(_.isType))
            declT.memberType(vSym.fieldMember(under.head.head.name))
          else declT
        val child =
          walk(fieldT, t :: seen, s"field (class: \"${show(fieldT)}\", name: \"$name\")" :: path)
        '{ val e = $child; EncoderField(${ Expr(name) }, e, e.nullable, Metadata.empty) }
      }
      val cls = classOfExpr(t)
      // Spark computes `Option(OuterScopes.getOuterScope(cls))` at run time; it is non-null only for
      // a member class of a (non-module) class, which is known statically.
      val owner = sym.maybeOwner
      val outer: Expr[Option[() => AnyRef]] =
        if owner.isClassDef && !owner.flags.is(Flags.Module) then
          '{ Option(OuterScopes.getOuterScope($cls)) }
        else '{ None }
      // Cons cells directly (as the Mirror form does), not `List(…)` — that allocates a varargs array.
      val fieldList =
        fields.foldRight('{ Nil }: Expr[List[EncoderField]])((f, acc) => '{ $f :: $acc })
      any('{ ProductEncoder(ClassTag[Any]($cls), $fieldList, $outer) })

    def walk(t0: TypeRepr, seen: List[TypeRepr], path: List[String]): Enc =
      val t = t0.widenTermRefByName.dealias
      val sym = t.typeSymbol
      if t =:= TypeRepr.of[Nothing] then
        abort("Cannot derive an AgnosticEncoder for Nothing.", path)
      // Spark: "this must be the first case" — everything is a subtype of Null's supertypes.
      else if is[Null](t) then any('{ NullEncoder })
      else
        firstMatch(t, sparkLeaves)
          .orElse {
            if is[java.lang.Enum[?]](t) then Some(any('{ JavaEnumEncoder(${ classTagExpr(t) }) }))
            else if is[Enumeration#Value](t) then
              t match
                case TypeRef(prefix, _) =>
                  val parent = classOfExpr(prefix.termSymbol.moduleClass.typeRef)
                  Some(any('{
                    ScalaEnumEncoder($parent.asInstanceOf[Class[Any]], ${ classTagExpr(t) })
                  }))
                case _ => abort(s"Cannot resolve the Enumeration owning ${show(t)}.", path)
            else None
          }
          .orElse(firstMatch(t, sparkScalars))
          .getOrElse {
            if sym.hasAnnotation(TypeRepr.of[SQLUserDefinedType].typeSymbol) then
              any('{ annotatedUdtEncoder(${ classOfExpr(t) }) })
            else if is[Option[?]](t) then
              val elemT = typeArg(t, OptionSym, 0)
              val elem = walk(elemT, seen, s"option value class: \"${show(elemT)}\"" :: path)
              any('{ OptionEncoder($elem) })
            else if is[Array[?]](t) then
              val elemT = typeArg(t, ArraySym, 0)
              val elem = walk(elemT, seen, s"array element class: \"${show(elemT)}\"" :: path)
              any('{ val e = $elem; ArrayEncoder(e, e.nullable) })
            else if is[scala.collection.Seq[?]](t) then
              iterable(t, SeqSym, TypeRepr.of[scala.collection.Seq[Any]], seen, path)
            else if is[scala.collection.Set[?]](t) then
              iterable(t, SetSym, TypeRepr.of[scala.collection.Set[Any]], seen, path)
            else if is[Map[?, ?]](t) then
              val kT = typeArg(t, MapSym, 0)
              val vT = typeArg(t, MapSym, 1)
              val k = walk(kT, seen, s"map key class: \"${show(kT)}\"" :: path)
              val v = walk(vT, seen, s"map value class: \"${show(vT)}\"" :: path)
              any('{ val ve = $v; MapEncoder(${ classTagExpr(t) }, $k, ve, ve.nullable) })
            // Scala 3 enum / sealed family: before the Product case, because every Scala 3 enum
            // extends `scala.reflect.Enum <: Product` and would otherwise derive as an empty struct.
            else if sym.flags
                .is(Flags.Enum) || (sym.flags.is(Flags.Sealed) && !sym.flags.is(Flags.Case))
            then
              val cases = sym.children
              val singleton = (c: Symbol) => c.isTerm || c.flags.is(Flags.Module)
              if cases.nonEmpty && cases.forall(singleton) then enumLike(t, cases)
              else
                abort(
                  s"Cannot derive an AgnosticEncoder for the data-carrying ADT ${show(t)}: Spark's " +
                    "AgnosticEncoder model has no sum-type representation.",
                  path
                )
            else if is[Product](t) || is[DefinedByConstructorParams](t) then product(t, seen, path)
            // Spark consults UDTRegistration for any unmatched type. Its registry holds Spark's own
            // types (MLlib Vector/Matrix), resolvable only at run time; user types fail here instead.
            else if sym.fullName.startsWith("org.apache.spark.") then
              any('{ registeredUdtEncoder(${ Expr(sym.fullName) }) })
            else
              abort(
                s"[ENCODER_NOT_FOUND] Not found an encoder of the type ${show(t)} to Spark SQL internal " +
                  "representation.",
                path
              )
          }

    val root = TypeRepr.of[T]
    val enc = walk(root, Nil, List(s"root class: \"${show(root)}\""))
    '{ $enc.asInstanceOf[AgnosticEncoder[T]] }
  end deriveImpl

  // === Run-time support called by the generated code. Public only because macro expansions are
  // inlined at the user's call site; not API. ===

  /** Spark's own `LocalTime` leaf, looked up by class: `LocalTimeEncoder` on 4.1.x,
    * `DEFAULT_LOCAL_TIME_ENCODER` (`LocalTimeEncoder(precision)`) on master. A `Class` match, not
    * Scala reflection; it keeps this file source-compatible with both.
    */
  val localTimeEncoder: AgnosticEncoder[java.time.LocalTime] =
    JavaTypeInference.encoderFor(classOf[java.time.LocalTime])
  val uuidEncoder: AgnosticEncoder[java.util.UUID] =
    stringBacked(ClassTag(classOf[java.util.UUID]), _.toString, java.util.UUID.fromString)
  val offsetDateTimeEncoder: AgnosticEncoder[java.time.OffsetDateTime] =
    stringBacked(
      ClassTag(classOf[java.time.OffsetDateTime]),
      _.toString,
      java.time.OffsetDateTime.parse
    )
  val zonedDateTimeEncoder: AgnosticEncoder[java.time.ZonedDateTime] =
    stringBacked(
      ClassTag(classOf[java.time.ZonedDateTime]),
      _.toString,
      java.time.ZonedDateTime.parse
    )

  private def stringBacked[T](
      ct: ClassTag[T],
      enc: Any => String,
      dec: String => Any
  ): AgnosticEncoder[T] =
    val provider: () => Codec[Any, String] = () =>
      new Codec[Any, String]:
        def encode(in: Any): String = enc(in)
        def decode(out: String): Any = dec(out)
    TransformingEncoder(ct.asInstanceOf[ClassTag[Any]], StringEncoder, provider, nullable = true)
      .asInstanceOf[AgnosticEncoder[T]]

  /** Encode a closed set of singleton values (enum cases / case objects) by name. */
  def namedValuesEncoder(
      ct: ClassTag[Any],
      names: Array[String],
      values: () => Array[AnyRef]
  ): AgnosticEncoder[Any] =
    val provider: () => Codec[Any, String] = () => NamedValuesCodec(names, values())
    TransformingEncoder(ct, StringEncoder, provider, nullable = true)

  final class NamedValuesCodec(names: Array[String], values: Array[AnyRef])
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

  def annotatedUdtEncoder(cls: Class[?]): AgnosticEncoder[Any] =
    val udt = cls
      .getAnnotation(classOf[SQLUserDefinedType])
      .udt()
      .getConstructor()
      .newInstance()
      .asInstanceOf[UserDefinedType[Any]]
    val udtClass = udt.userClass.getAnnotation(classOf[SQLUserDefinedType]).udt()
    UDTEncoder(udt, udtClass)

  def registeredUdtEncoder(className: String): AgnosticEncoder[Any] =
    UDTRegistration.getUDTFor(className) match
      case Some(udtClass) =>
        val udt = udtClass.getConstructor().newInstance().asInstanceOf[UserDefinedType[Any]]
        UDTEncoder(udt, udt.getClass)
      case None =>
        throw new UnsupportedOperationException(
          s"[ENCODER_NOT_FOUND] Not found an encoder of the type $className to Spark SQL internal " +
            "representation."
        )

end QuotedAgnosticDerivation
