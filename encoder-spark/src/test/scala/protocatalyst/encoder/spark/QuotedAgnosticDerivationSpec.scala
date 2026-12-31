package protocatalyst.encoder.spark

import java.time.{DayOfWeek, Duration, Instant, LocalDate, LocalDateTime, Period}
import java.util.concurrent.TimeUnit

import scala.collection.immutable.ListSet
import scala.collection.mutable.ArrayBuffer
import scala.compiletime.testing.typeCheckErrors

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder, OuterScopes}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.*
import org.apache.spark.sql.types.{Decimal, UDTRegistration}
import org.apache.spark.unsafe.types.CalendarInterval

import protocatalyst.encoder.spark.ParityCanonical.{canonical, golden}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted
import protocatalyst.encoder.spark.tpch.Schemas.*

/** The `scala.quoted` derivation (`QuotedAgnosticDerivation`, REPORT §11c), against:
  *   1. the same Spark-generated goldens as the Mirror form — the original 14 plus the 7-type audit
  *      corpus (collection subtypes, Spark-only leaves, enums, value classes, nested collections);
  *   2. the Mirror form itself, node-for-node (`==`), wherever both derive;
  *   3. Spark's own run-time rejections, which it moves to compile time;
  *   4. Spark's real ser/deser (needs the `spark-reflection-patch` test classpath, like
  *      `ExecutionWallSpec`).
  */
class QuotedAgnosticDerivationSpec extends FunSuite:

  private def check(actual: AgnosticEncoder[?], name: String): Unit =
    assertEquals(canonical(actual), golden(name))

  private def roundTrip[T](agnostic: AgnosticEncoder[T], value: T): T =
    val enc = ExpressionEncoder(agnostic).resolveAndBind()
    enc.createDeserializer()(enc.createSerializer()(value))

  // === 1. Structural parity with Spark's reflective encoderFor ===

  test("parity: Person"):
    check(quoted[Person], "Person")
  test("parity: Primitives"):
    check(quoted[Primitives], "Primitives")
  test("parity: Boxed"):
    check(quoted[Boxed], "Boxed")
  test("parity: Scalars"):
    check(quoted[Scalars], "Scalars")
  test("parity: Temporal"):
    check(quoted[Temporal], "Temporal")
  test("parity: Opts"):
    check(quoted[Opts], "Opts")
  test("parity: Colls"):
    check(quoted[Colls], "Colls")
  test("parity: Maps"):
    check(quoted[Maps], "Maps")
  test("parity: Nested"):
    check(quoted[Nested], "Nested")
  test("parity: Wrapped"):
    check(quoted[Wrapped], "Wrapped")
  test("parity: Deep"):
    check(quoted[Deep], "Deep")
  test("parity: Tuple3"):
    check(quoted[(Int, String, Double)], "Tuple3")
  test("parity: HasTuple"):
    check(quoted[HasTuple], "HasTuple")
  test("parity: HasTupleCC"):
    check(quoted[HasTupleCC], "HasTupleCC")

  test("audit parity: MoreColls (IndexedSeq/ArrayBuffer/collection.Seq/ListSet/Array of ref)"):
    check(quoted[MoreColls], "MoreColls")
  test("audit parity: SparkLeaves (Spark Decimal, CalendarInterval)"):
    check(quoted[SparkLeaves], "SparkLeaves")
  test("audit parity: Box[Int] (generic case class)"):
    check(quoted[Box[Int]], "BoxInt")
  test("audit parity: JavaEnums"):
    check(quoted[JavaEnums], "JavaEnums")
  test("audit parity: ScalaEnum (scala.Enumeration#Value)"):
    check(quoted[ScalaEnum], "ScalaEnum")
  test("audit parity: ValueClass (value-class field → underlying type)"):
    check(quoted[ValueClass], "ValueClass")
  test("audit parity: NestedColls"):
    check(quoted[NestedColls], "NestedColls")
  test("audit parity: Timed (LocalTime)"):
    check(quoted[Timed], "Timed")

  // Leaf details the canonical dump abbreviates.
  test("Enumeration encoder carries the owning object's class, as Spark's does"):
    quoted[ScalaEnum].asInstanceOf[ProductEncoder[?]].fields.head.enc match
      case ScalaEnumEncoder(parent, tag) =>
        assertEquals(parent.getName, Level.getClass.getName)
        assertEquals(tag.runtimeClass, classOf[Enumeration#Value])
      case other => fail(s"expected ScalaEnumEncoder, got $other")
  test("Java enum encoder carries the enum class"):
    val fields = quoted[JavaEnums].asInstanceOf[ProductEncoder[?]].fields
    assertEquals(
      fields.map(_.enc).collect { case JavaEnumEncoder(t) => t.runtimeClass },
      Seq(classOf[DayOfWeek], classOf[TimeUnit])
    )
  test("collection runtime classes follow Spark's newBuilder rule (full names)"):
    val classes = quoted[MoreColls]
      .asInstanceOf[ProductEncoder[?]]
      .fields
      .map(_.enc)
      .collect { case i: IterableEncoder[?, ?] => i.clsTag.runtimeClass.getName }
    assertEquals(
      classes,
      Seq(
        "scala.collection.immutable.IndexedSeq",
        "scala.collection.mutable.ArrayBuffer",
        "scala.collection.Seq",
        "scala.collection.immutable.ListSet"
      )
    )

  // === 2. Identical to the Mirror form wherever both derive ===

  test("== AgnosticDerivation on all 8 TPC-H schemas (node-for-node)"):
    import protocatalyst.encoder.spark.AgnosticDerivation.given
    import protocatalyst.encoder.spark.AgnosticDerivation.deriveAgnosticEncoder as mirror
    assertEquals(quoted[Region], mirror[Region])
    assertEquals(quoted[Nation], mirror[Nation])
    assertEquals(quoted[Part], mirror[Part])
    assertEquals(quoted[Supplier], mirror[Supplier])
    assertEquals(quoted[PartSupp], mirror[PartSupp])
    assertEquals(quoted[Customer], mirror[Customer])
    assertEquals(quoted[Orders], mirror[Orders])
    assertEquals(quoted[Lineitem], mirror[Lineitem])
  test("== AgnosticDerivation on the nested corpus"):
    import protocatalyst.encoder.spark.AgnosticDerivation.given
    import protocatalyst.encoder.spark.AgnosticDerivation.deriveAgnosticEncoder as mirror
    assertEquals(quoted[Deep], mirror[Deep])
    assertEquals(quoted[HasTupleCC], mirror[HasTupleCC])
    assertEquals(quoted[NestedColls], mirror[NestedColls])
    assertEquals(quoted[Box[Int]], mirror[Box[Int]])

  // === 3. Spark's run-time rejections, at compile time (with Spark's error class + type path) ===

  private def errors(code: List[scala.compiletime.testing.Error]): String =
    code.map(_.message).mkString("\n")

  // The macro spells these names out, so a rename in Spark would otherwise go unnoticed.
  test("the error classes the macro names exist in this Spark version"):
    val conditions = scala.io.Source.fromResource("error/error-conditions.json").mkString
    List("CIRCULAR_CLASS_REFERENCE", "INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME", "ENCODER_NOT_FOUND")
      .foreach(name => assert(conditions.contains(s"\"$name\" : {"), name))
  test("circular reference → compile error naming Spark's error class and the path"):
    val msg = errors(typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[Tree]"))
    assert(msg.contains("CIRCULAR_CLASS_REFERENCE"), msg)
    assert(msg.contains("field (class: \"Seq[Tree]\", name: \"kids\")"), msg)
  test("Java-keyword field name → compile error (Spark: INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME)"):
    val msg = errors(typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[Kw]"))
    assert(msg.contains("INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME"), msg)
  test("digit-led field name (`1st`) → compile error (Spark: INVALID_JAVA_IDENTIFIER_…)"):
    val msg = errors(typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[DigitLed]"))
    assert(msg.contains("INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME"), msg)
  test("unsupported field type → compile error naming the type and the field path"):
    val msg = errors(
      typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[Box[java.util.List[Int]]]")
    )
    assert(msg.contains("ENCODER_NOT_FOUND"), msg)
    assert(msg.contains("field (class: \"List[Int]\", name: \"value\")"), msg)
  test("java.lang.Void field → compile error (Spark: ENCODER_NOT_FOUND)"):
    val msg = errors(typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[VoidField]"))
    assert(msg.contains("ENCODER_NOT_FOUND"), msg)
    assert(msg.contains("type Void"), msg)
  test("Scala Null field → NullEncoder (Spark's encoderFor, first case), == the Mirror form"):
    import protocatalyst.encoder.spark.AgnosticDerivation.given
    import protocatalyst.encoder.spark.AgnosticDerivation.deriveAgnosticEncoder as mirror
    assertEquals(quoted[NullField], mirror[NullField])
    // Decoding fails exactly as with Spark 4.3.0's own encoder (constructor takes `Null$`).
    val e = intercept[RuntimeException](
      roundTrip(quoted[NullField], NullField(1, null))
    )
    assert(e.getMessage.contains("EXPRESSION_DECODING_FAILED"), e.getMessage)
  test("data-carrying ADT → compile error"):
    val msg = errors(typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[Shape]"))
    assert(msg.contains("data-carrying ADT"), msg)
  test("abstract type parameter → compile error"):
    assert(typeCheckErrors("def f[A] = QuotedAgnosticDerivation.deriveAgnosticEncoder[A]").nonEmpty)

  // === 4. Through Spark's real serializer / deserializer ===

  test("round-trip: TPC-H Lineitem"):
    val l = Lineitem(
      1L,
      2L,
      3L,
      4,
      BigDecimal("17.00"),
      BigDecimal("21168.23"),
      BigDecimal("0.04"),
      BigDecimal("0.02"),
      "N",
      "O",
      LocalDate.of(1996, 3, 13),
      LocalDate.of(1996, 2, 12),
      LocalDate.of(1996, 3, 22),
      "DELIVER IN PERSON",
      "TRUCK",
      "egular courts"
    )
    assertEquals(roundTrip(quoted[Lineitem], l), l)
  test("round-trip: Scalars and Temporal (every Spark leaf in the original corpus)"):
    val s = Scalars(
      "s",
      Array[Byte](1, 2),
      BigDecimal("1.5"),
      new java.math.BigDecimal("2.5"),
      BigInt(7),
      java.math.BigInteger.valueOf(8)
    )
    val s2 = roundTrip(quoted[Scalars], s)
    // Spark's default Decimal(38,18) rescales java.math.BigDecimal; its equals is scale-sensitive.
    assertEquals(s2.copy(bin = null, jdec = null), s.copy(bin = null, jdec = null))
    assertEquals(s2.jdec.compareTo(s.jdec), 0)
    assertEquals(s2.bin.toSeq, s.bin.toSeq)
    val t = Temporal(
      LocalDate.of(2026, 1, 2),
      java.sql.Date.valueOf("2026-01-02"),
      Instant.parse("2026-01-02T03:04:05Z"),
      java.sql.Timestamp.valueOf("2026-01-02 03:04:05"),
      LocalDateTime.of(2026, 1, 2, 3, 4, 5),
      Duration.ofSeconds(90),
      Period.of(1, 2, 0)
    ) // Spark normalizes P14M → P1Y2M
    assertEquals(roundTrip(quoted[Temporal], t), t)
  test("round-trip: NestedColls and Deep"):
    val a = Address("Main", 1)
    val n = NestedColls(Seq(Seq(1, 2), Seq()), Some(None), Map("k" -> Seq(a)), Some(Seq(a)))
    assertEquals(roundTrip(quoted[NestedColls], n), n)
    val d = Deep(1, Seq(a), Map("x" -> a), Some(a))
    assertEquals(roundTrip(quoted[Deep], d), d)
  test("round-trip: MoreColls (collection subtypes rebuild as their own class)"):
    val m = MoreColls(
      IndexedSeq(1),
      ArrayBuffer("a"),
      scala.collection.Seq(2),
      ListSet(3),
      Array("x", null),
      Array(Address("s", 9))
    )
    val m2 = roundTrip(quoted[MoreColls], m)
    assertEquals(m2.copy(arrS = null, arrA = null), m.copy(arrS = null, arrA = null))
    assert(m2.buf.isInstanceOf[ArrayBuffer[?]] && m2.lset.isInstanceOf[ListSet[?]])
    assertEquals(m2.arrS.toSeq, m.arrS.toSeq)
    assertEquals(m2.arrA.toSeq, m.arrA.toSeq)
  test("round-trip: SparkLeaves"):
    val v = SparkLeaves(Decimal(BigDecimal("12.5")), new CalendarInterval(1, 2, 3L))
    assertEquals(roundTrip(quoted[SparkLeaves], v), v)
  test("round-trip: Java enums and scala.Enumeration"):
    val j = JavaEnums(DayOfWeek.FRIDAY, TimeUnit.SECONDS)
    assertEquals(roundTrip(quoted[JavaEnums], j), j)
    val e = ScalaEnum(Level.High)
    assertEquals(roundTrip(quoted[ScalaEnum], e), e)
  test("round-trip: value-class field"):
    val v = ValueClass(1, Meters(2.5))
    assertEquals(roundTrip(quoted[ValueClass], v), v)
  test("round-trip: @SQLUserDefinedType field → UDTEncoder"):
    assertEquals(
      canonical(quoted[Located]),
      "Product[Located](name:StringEncoder?,at:UDT[GeoPointUDT]?)"
    )
    val l = Located("home", GeoPoint(1.0, 2.0))
    assertEquals(roundTrip(quoted[Located], l), l)
  test("round-trip: Scala 3 enum field and sealed case-object family (generated name table)"):
    assertEquals(canonical(quoted[Color]), "Transforming[Color,StringEncoder]")
    val p = Painted(1, Color.Green)
    assertEquals(roundTrip(quoted[Painted], p), p)
    val c = Card(10, Spades)
    assertEquals(roundTrip(quoted[Card], c), c)
  test("round-trip: inner (member) class with a registered outer scope"):
    // As with Spark's encoderFor, the outer instance must be registered before derivation:
    // `OuterScopes.getOuterScope` resolves it when the encoder is built.
    val outer = new Outer
    OuterScopes.addOuterScope(outer)
    val enc = quoted[outer.Inner]
    assert(enc.asInstanceOf[ProductEncoder[?]].outerPointerGetter.isDefined)
    val v = outer.Inner(3)
    assertEquals(roundTrip(enc, v), v)

  // === 5. Gaps against Spark found by running the same definitions through both ===

  test("value class held as a type argument encodes as a product, only a declared field unwraps"):
    val enc = quoted[(Int, Meters)]
    assertEquals(
      canonical(enc),
      "Product[scala.Tuple2](_1:PrimitiveIntEncoder!," +
        "_2:Product[Meters](v:PrimitiveDoubleEncoder!)?)"
    )
    assertEquals(roundTrip(enc, (1, Meters(2.5))), (1, Meters(2.5)))
  test("every parameter list becomes fields"):
    val enc = quoted[Curried]
    assertEquals(
      canonical(enc),
      "Product[Curried](a:PrimitiveIntEncoder!,b:StringEncoder?)"
    )
    assertEquals(roundTrip(enc, Curried(1)("x")).b, "x")
  test("trait built by its companion's apply"):
    val enc = quoted[ViaCompanion]
    assertEquals(canonical(enc), "Product[ViaCompanion](x:PrimitiveIntEncoder!)")
    assertEquals(roundTrip(enc, ViaCompanion(3)).x, 3)
    val sealedEnc = quoted[SealedViaCompanion]
    assertEquals(canonical(sealedEnc), "Product[SealedViaCompanion](x:PrimitiveIntEncoder!)")
    assertEquals(roundTrip(sealedEnc, SealedViaCompanion(3)).x, 3)
  test("sealed Spark type known only to UDTRegistration (MLlib's Vector and Matrix)"):
    import org.apache.spark.sql.protocatalyst.{SealedVector, SealedVectorUDT}
    UDTRegistration.register(classOf[SealedVector].getName, classOf[SealedVectorUDT].getName)
    val enc = quoted[(Int, SealedVector)]
    assertEquals(
      canonical(enc),
      "Product[scala.Tuple2](_1:PrimitiveIntEncoder!,_2:UDT[SealedVectorUDT]?)"
    )
    val v = (1, SealedVector.of(2.0))
    assertEquals(roundTrip(enc, v), v)
  test("class in an object in a class gets its outer pointer"):
    val outer = new Outer
    OuterScopes.addOuterScope(outer.Nested)
    val enc = quoted[outer.Nested.InObject]
    assert(enc.asInstanceOf[ProductEncoder[?]].outerPointerGetter.isDefined)
    assertEquals(roundTrip(enc, outer.Nested.InObject(3)), outer.Nested.InObject(3))
  test("a type that occurs many times: one local method, so no exponential growth"):
    assert(canonical(quoted[Level8]).contains("Level0"))
  test("a class registered in UDTRegistration derives as its UDT, not as a struct"):
    UDTRegistration.register(classOf[Registered].getName, classOf[RegisteredUDT].getName)
    val enc = quoted[HasRegistered]
    assertEquals(canonical(enc), "Product[HasRegistered](r:UDT[RegisteredUDT]?)")
    val v = HasRegistered(Registered(1.0, 2.0))
    assertEquals(roundTrip(enc, v), v)
  test("Some and None are options, as Spark treats any Option subtype"):
    val enc = quoted[(Some[Int], None.type)]
    assertEquals(
      canonical(enc),
      "Product[scala.Tuple2](_1:Option[PrimitiveIntEncoder]?,_2:Option[NullEncoder]?)"
    )
    assertEquals(roundTrip(enc, (Some(1), None)), (Some(1), None))
  test("wide classes derive at the default -Xmax-inlines and under the JVM's method size limit"):
    def fields(e: AgnosticEncoder[?]) = e.asInstanceOf[ProductEncoder[?]].fields
    assertEquals(fields(quoted[Wide254]).map(_.name), List.tabulate(254)(i => s"f$i"))
    assertEquals(fields(quoted[Wide40]).map(_.name), List.tabulate(40)(i => s"f$i"))
    assertEquals(fields(quoted[WideNested]).map(_.name), List.tabulate(20)(i => s"n$i"))
    val v = Wide40(
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None,
      Some(1),
      None
    )
    assertEquals(roundTrip(quoted[Wide40], v), v)
  test("a registered class is found by Scala's full name, encoded as in the class file"):
    UDTRegistration.register(classOf[`A+B`].getName, classOf[SymbolicUDT].getName)
    UDTRegistration.register(
      classOf[ParityCanonical.type].getPackageName + ".Enclosing.Deeper.Member",
      classOf[MemberUDT].getName
    )
    assertEquals(canonical(quoted[`A+B`]), "UDT[SymbolicUDT]")
    assertEquals(canonical(quoted[Enclosing.Deeper.Member]), "UDT[MemberUDT]")
    UDTRegistration.register(
      classOf[ParityCanonical.type].getPackageName + ".RegisteredOuter.Nested.Member",
      classOf[InnerMemberUDT].getName
    )
    val outer = new RegisteredOuter
    assertEquals(canonical(quoted[outer.Nested.Member]), "UDT[InnerMemberUDT]")
  test("abstract class derives from its constructor, as in Spark's encoderFor"):
    assertEquals(
      canonical(quoted[AbstractProduct]),
      "Product[AbstractProduct](x:PrimitiveIntEncoder!)"
    )

end QuotedAgnosticDerivationSpec
