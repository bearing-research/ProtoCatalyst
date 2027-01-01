package protocatalyst.encoder.spark

import scala.compiletime.testing.typeCheckErrors

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder, OuterScopes}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.{
  JavaEnumEncoder,
  PrimitiveIntEncoder,
  ProductEncoder,
  StringEncoder
}
import org.apache.spark.sql.types.UDTRegistration

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder, given}
import protocatalyst.encoder.spark.ParityCanonical.{canonical, golden}

/** Audit of the `Mirror`/`inline` drop-in (`AgnosticDerivation`) against Spark's `encoderFor` on
  * the audit corpus (REPORT §11c, `DERIVATION_COMPARISON.md` §1). Each test pins down *current*
  * behavior, so a change shows up as a deliberate test change. Where Spark and the Mirror form
  * still disagree, the test says how.
  *
  * Two classes of finding:
  *   - **parity**: matches the Spark-generated golden (and round-trips through Spark's ser/deser);
  *   - **compile-time rejection of a Spark-supported type** (safe, but an API regression) — the
  *     limits of the `Mirror`/implicit model, which `QuotedAgnosticDerivation` does not have.
  */
class MirrorDerivationAuditSpec extends FunSuite:

  private def roundTrip[T](agnostic: AgnosticEncoder[T], value: T): T =
    val enc = ExpressionEncoder(agnostic).resolveAndBind()
    enc.createDeserializer()(enc.createSerializer()(value))

  // --- Parity ---
  test("parity: Box[Int] (generic case class)"):
    assertEquals(canonical(deriveAgnosticEncoder[Box[Int]]), golden("BoxInt"))
  test("parity: NestedColls (Seq[Seq], Option[Option], Map of Seq of case class)"):
    assertEquals(canonical(deriveAgnosticEncoder[NestedColls]), golden("NestedColls"))
  test("parity: collection subtypes (IndexedSeq, ArrayBuffer, collection.Seq, ListSet, Arrays)"):
    assertEquals(canonical(deriveAgnosticEncoder[MoreColls]), golden("MoreColls"))
  test("parity: Spark leaves Decimal / CalendarInterval"):
    assertEquals(canonical(deriveAgnosticEncoder[SparkLeaves]), golden("SparkLeaves"))
  test("parity: Java enums (JavaEnumEncoder)"):
    assertEquals(canonical(deriveAgnosticEncoder[JavaEnums]), golden("JavaEnums"))
  test("parity: Timed (LocalTime)"):
    assertEquals(canonical(deriveAgnosticEncoder[Timed]), golden("Timed"))

  test("round-trip: collection subtypes rebuild as their own classes"):
    val v = MoreColls(
      IndexedSeq(1, 2),
      scala.collection.mutable.ArrayBuffer("a"),
      scala.collection.Seq(3),
      scala.collection.immutable.ListSet(4, 5),
      Array("x", "y"),
      Array(Address("s", 1))
    )
    val back = roundTrip(deriveAgnosticEncoder[MoreColls], v)
    assertEquals(back.iseq, v.iseq)
    assertEquals(back.buf, v.buf)
    assertEquals(back.buf.getClass.getName, "scala.collection.mutable.ArrayBuffer")
    assertEquals(back.cseq, v.cseq)
    assertEquals(back.lset, v.lset)
    assert(back.lset.isInstanceOf[scala.collection.immutable.ListSet[?]], back.lset.getClass)
    assertEquals(back.arrS.toSeq, v.arrS.toSeq)
    assertEquals(back.arrA.toSeq, v.arrA.toSeq)
  test("round-trip: Spark Decimal, CalendarInterval, Java enums"):
    val s = SparkLeaves(
      org.apache.spark.sql.types.Decimal(BigDecimal("12.5")),
      new org.apache.spark.unsafe.types.CalendarInterval(1, 2, 3L)
    )
    val back = roundTrip(deriveAgnosticEncoder[SparkLeaves], s)
    assertEquals(back.dec.toBigDecimal, s.dec.toBigDecimal)
    assertEquals(back.ci, s.ci)
    val j = JavaEnums(java.time.DayOfWeek.FRIDAY, java.util.concurrent.TimeUnit.SECONDS)
    assertEquals(roundTrip(deriveAgnosticEncoder[JavaEnums], j), j)
  test("round-trip: sealed family of case objects (generated value table, no reflection)"):
    assertEquals(roundTrip(deriveAgnosticEncoder[Card], Card(10, Spades)), Card(10, Spades))
    assertEquals(roundTrip(deriveAgnosticEncoder[Card], Card(2, Hearts)), Card(2, Hearts))
  test("round-trip: Scala 3 enum field"):
    assertEquals(
      roundTrip(deriveAgnosticEncoder[Painted], Painted(1, Color.Blue)),
      Painted(1, Color.Blue)
    )

  test("parity: a Scala Null field is NullEncoder, as in Spark's encoderFor"):
    assertEquals(
      canonical(deriveAgnosticEncoder[NullField]),
      "Product[NullField](id:PrimitiveIntEncoder!,n:NullEncoder?)"
    )
    // Spark 4.3.0's own `ExpressionEncoder[NullField]` fails the same way: the constructor takes
    // `scala.runtime.Null$`, and the deserializer passes `Object`.
    val e = intercept[RuntimeException](
      roundTrip(deriveAgnosticEncoder[NullField], NullField(1, null))
    )
    assert(e.getMessage.contains("EXPRESSION_DECODING_FAILED"), e.getMessage)

  // --- Spark's run-time rejections, at compile time ---
  test("Java-keyword field name: compile error with Spark's error class and the field name"):
    val errs = typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[Kw]")
    assert(
      errs.exists(e =>
        e.message.contains("[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME]") && e.message.contains("class")
      ),
      errs.map(_.message).mkString("\n")
    )

  // --- Limits of the Mirror model: Spark-supported, but rejected at compile time ---
  private val cannotDerive = "Cannot find or derive an AgnosticEncoder for this type"
  private def rejected(errs: List[scala.compiletime.testing.Error]): Unit =
    assert(errs.exists(_.message.contains(cannotDerive)), errs.map(_.message).mkString("\n"))

  test("REJECTS scala.Enumeration#Value (Spark: ScalaEnumEncoder; the owner is not reachable)"):
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[ScalaEnum]"))
  // Spark looks such a class up in `UDTRegistration` at run time. The version for Spark master does
  // the same (tools/spark-master, `MasterTypesSuite`); here it stays a compile error.
  test("REJECTS a class that is not a case class, in both forms, at the root and as a field"):
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[NotACaseClass]"))
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[HoldsNotACaseClass]"))
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[Seq[NotACaseClass]]"))
    assert(
      typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[NotACaseClass]").nonEmpty
    )
    assert(
      typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[HoldsNotACaseClass]").nonEmpty
    )
    assert(
      typeCheckErrors("QuotedAgnosticDerivation.deriveAgnosticEncoder[Seq[NotACaseClass]]").nonEmpty
    )
  test("REJECTS a value-class field (Spark: encodes the underlying type; no Mirror for AnyVal)"):
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[ValueClass]"))
  test("recursive type: rejected (as Spark does), but with no type, field or cycle in the message"):
    val errs = typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[Tree]")
    rejected(errs)
    assert(!errs.exists(_.message.contains("Tree")), "message unexpectedly names the type")

  // --- Read from the runtime class, since a Mirror does not carry them ---
  test("@SQLUserDefinedType class derives as its UDT"):
    val enc = deriveAgnosticEncoder[Located]
    assertEquals(canonical(enc), "Product[Located](name:StringEncoder?,at:UDT[GeoPointUDT]?)")
    val l = Located("home", GeoPoint(1.0, 2.0))
    assertEquals(roundTrip(enc, l), l)
  test("member class gets its outer pointer, directly or through an object"):
    // Not `Outer`: Spark keeps the first (weakly held) instance registered per class, and
    // `QuotedAgnosticDerivationSpec` registers one in this JVM.
    val outer = new MirrorOuter
    OuterScopes.addOuterScope(outer)
    OuterScopes.addOuterScope(outer.Nested)
    assertEquals(roundTrip(deriveAgnosticEncoder[outer.Inner], outer.Inner(3)), outer.Inner(3))
    val v = outer.Nested.InObject(3)
    assertEquals(roundTrip(deriveAgnosticEncoder[outer.Nested.InObject], v), v)
  test("ten nested case classes derive at the default -Xmax-inlines"):
    assert(canonical(deriveAgnosticEncoder[Level9]).contains("Level0"))
  test("a class registered in UDTRegistration derives as its UDT, not as a struct"):
    UDTRegistration.register(classOf[Registered].getName, classOf[RegisteredUDT].getName)
    val enc = deriveAgnosticEncoder[HasRegistered]
    assertEquals(canonical(enc), "Product[HasRegistered](r:UDT[RegisteredUDT]?)")
    val v = HasRegistered(Registered(1.0, 2.0))
    assertEquals(roundTrip(enc, v), v)
  test("Some and None are options, as Spark treats any Option subtype"):
    val enc = deriveAgnosticEncoder[(Some[Int], None.type)]
    assertEquals(
      canonical(enc),
      "Product[scala.Tuple2](_1:Option[PrimitiveIntEncoder]?,_2:Option[NullEncoder]?)"
    )
    assertEquals(roundTrip(enc, (Some(1), None)), (Some(1), None))
  test("Option, Some, collections, leaves and Java enums derive at the root as in a field"):
    assertEquals(canonical(deriveAgnosticEncoder[Some[Int]]), "Option[PrimitiveIntEncoder]")
    assertEquals(canonical(deriveAgnosticEncoder[Option[Int]]), "Option[PrimitiveIntEncoder]")
    assertEquals(deriveAgnosticEncoder[Int], PrimitiveIntEncoder)
    assertEquals(deriveAgnosticEncoder[String], StringEncoder)
    assertEquals(
      deriveAgnosticEncoder[List[Int]],
      QuotedAgnosticDerivation.deriveAgnosticEncoder[List[Int]]
    )
    assertEquals(
      deriveAgnosticEncoder[java.util.concurrent.TimeUnit],
      JavaEnumEncoder(scala.reflect.classTag[java.util.concurrent.TimeUnit])
    )
    assertEquals(
      deriveAgnosticEncoder[JavaBased],
      JavaEnumEncoder(scala.reflect.classTag[JavaBased])
    )
    assertEquals(roundTrip(deriveAgnosticEncoder[Option[Int]], Some(1)), Some(1))
  test("a given defined by deriving its own type does not resolve to itself"):
    given own: AgnosticEncoder[Level0] = deriveAgnosticEncoder[Level0]
    assertEquals(canonical(own), canonical(QuotedAgnosticDerivation.deriveAgnosticEncoder[Level0]))
  test("a missing type argument (Nothing at the root) is a compile error"):
    assert(typeCheckErrors("deriveAgnosticEncoder[Nothing]").head.message.contains("Nothing"))
  test("Option[Nothing] and Seq[Nothing] fields are NullEncoder elements, as in Spark"):
    assertEquals(
      canonical(deriveAgnosticEncoder[(Option[Nothing], Seq[Nothing])]),
      canonical(QuotedAgnosticDerivation.deriveAgnosticEncoder[(Option[Nothing], Seq[Nothing])])
    )
    assertEquals(
      canonical(deriveAgnosticEncoder[(Option[Nothing], Seq[Nothing])]),
      "Product[scala.Tuple2](_1:Option[NullEncoder]?," +
        "_2:Iterable[scala.collection.immutable.Seq,NullEncoder,cn=true,len=false]?)"
    )
  test("wide classes derive at the default -Xmax-inlines and under the JVM's method size limit"):
    def fields(e: AgnosticEncoder[?]) = e.asInstanceOf[ProductEncoder[?]].fields
    assertEquals(
      fields(deriveAgnosticEncoder[Wide254]).map(_.name),
      List.tabulate(254)(i => s"f$i")
    )
    assertEquals(fields(deriveAgnosticEncoder[Wide40]).map(_.name), List.tabulate(40)(i => s"f$i"))
    assertEquals(
      fields(deriveAgnosticEncoder[WideNested]).map(_.name),
      List.tabulate(20)(i => s"n$i")
    )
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
    assertEquals(roundTrip(deriveAgnosticEncoder[Wide40], v), v)

  test("a registered class is found by Scala's full name, encoded as in the class file"):
    UDTRegistration.register(classOf[`A+B`].getName, classOf[SymbolicUDT].getName)
    UDTRegistration.register(
      classOf[ParityCanonical.type].getPackageName + ".Enclosing.Deeper.Member",
      classOf[MemberUDT].getName
    )
    assertEquals(canonical(deriveAgnosticEncoder[`A+B`]), "UDT[SymbolicUDT]")
    assertEquals(canonical(deriveAgnosticEncoder[Enclosing.Deeper.Member]), "UDT[MemberUDT]")
    UDTRegistration.register(
      classOf[ParityCanonical.type].getPackageName + ".RegisteredOuter.Nested.Member",
      classOf[InnerMemberUDT].getName
    )
    val outer = new RegisteredOuter
    assertEquals(canonical(deriveAgnosticEncoder[outer.Nested.Member]), "UDT[InnerMemberUDT]")

  // --- More of Spark's run-time rejections, at compile time ---
  test("digit-led field name (`1st`): compile error with Spark's error class"):
    val errs = typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[DigitLed]")
    assert(errs.exists(_.message.contains("[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME]")), errs)
  test("java.lang.Void field: rejected (Spark: ENCODER_NOT_FOUND)"):
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[VoidField]"))

end MirrorDerivationAuditSpec

class NotACaseClass(val v: Int)
case class HoldsNotACaseClass(i: Int, c: NotACaseClass)
