package protocatalyst.encoder.spark

import scala.compiletime.testing.{typeCheckErrors, typeChecks}

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, ExpressionEncoder}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders.ProductEncoder

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder, given}
import protocatalyst.encoder.spark.ParityCanonical.{canonical, golden}

/** Audit of the `Mirror`/`inline` drop-in (`AgnosticDerivation`) against Spark's `encoderFor` on
  * the audit corpus (REPORT §11c, `DERIVATION_COMPARISON.md` §1). Each test pins down *current*
  * behavior, so a change shows up as a deliberate test change. Where Spark and the Mirror form
  * still disagree, the test says how.
  *
  * Three classes of finding:
  *   - **parity**: matches the Spark-generated golden (and round-trips through Spark's ser/deser);
  *   - **compile-time rejection of a Spark-supported type** (safe, but an API regression) — the
  *     limits of the `Mirror`/implicit model, which `QuotedAgnosticDerivation` does not have;
  *   - **silent divergence**: compiles, but the encoder differs from Spark's.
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
  test("REJECTS a value-class field (Spark: encodes the underlying type; no Mirror for AnyVal)"):
    rejected(typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[ValueClass]"))
  test("recursive type: rejected (as Spark does), but with no type, field or cycle in the message"):
    val errs = typeCheckErrors("AgnosticDerivation.deriveAgnosticEncoder[Tree]")
    rejected(errs)
    assert(!errs.exists(_.message.contains("Tree")), "message unexpectedly names the type")

  // --- Silent divergences (limits of the Mirror model) ---
  test("DIVERGES: @SQLUserDefinedType class derives as a struct, not Spark's UDTEncoder"):
    assertEquals(
      canonical(deriveAgnosticEncoder[Located]),
      "Product[Located](name:StringEncoder?,at:Product[GeoPoint](lat:PrimitiveDoubleEncoder!," +
        "lon:PrimitiveDoubleEncoder!)?)"
    )
  test("DIVERGES: member class gets outerPointerGetter = None (Spark sets it)"):
    val outer = new Outer
    assert(
      deriveAgnosticEncoder[outer.Inner].asInstanceOf[ProductEncoder[?]].outerPointerGetter.isEmpty
    )
  test("DIVERGES: a digit-led field name (`1st`) compiles (Spark rejects it)"):
    assert(typeChecks("AgnosticDerivation.deriveAgnosticEncoder[DigitLed]"))
  test("DIVERGES: a java.lang.Void field compiles to NullEncoder (Spark: ENCODER_NOT_FOUND)"):
    assertEquals(
      canonical(deriveAgnosticEncoder[VoidField]),
      "Product[VoidField](id:PrimitiveIntEncoder!,v:NullEncoder?)"
    )

end MirrorDerivationAuditSpec
