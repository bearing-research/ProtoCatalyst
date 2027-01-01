/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.catalyst.encoders

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import java.math.BigInteger
import java.sql.{Date, Timestamp}
import java.time.LocalTime
import java.util.Arrays

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.compiletime.testing.{Error, typeCheckErrors}
import scala.reflect.ClassTag

import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.analysis.SimpleAnalyzer
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders._
import org.apache.spark.sql.catalyst.expressions.objects.{AssertNotNull, MapObjects, NewInstance}
import org.apache.spark.sql.catalyst.expressions.{
  AttributeReference,
  CodegenObjectFactoryMode,
  CreateNamedStruct,
  Expression,
  If
}
import org.apache.spark.sql.catalyst.plans.logical.{CatalystSerde, LocalRelation}
import org.apache.spark.sql.catalyst.{
  CatalystTypeConverters,
  DeserializerBuildHelper,
  InternalRow,
  SerializerBuildHelper
}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types._
import org.apache.spark.unsafe.types.CalendarInterval
import org.apache.spark.{SparkArithmeticException, SparkRuntimeException}
import org.scalatest.funsuite.AnyFunSuite

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder => mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.{deriveAgnosticEncoder => quoted}

/** Spark's own encoder tests, run on Scala 3 against the compile-time derivations. Everything here
  * that calls `ScalaReflection.encoderFor[T]` in Spark calls the derivation instead.
  *
  * The cases come from `ExpressionEncoderSuite`, `ScalaReflectionSuite` and
  * `EncoderErrorMessageSuite`, with their names, values and expected schemas unchanged, so a
  * difference from Spark is a failure here. Cases that build an encoder without deriving it (Kryo,
  * `Encoders.tuple`, `TransformingEncoder`, a `Row` schema) are left out, and so are Spark's checks
  * that Scala 2 reflection does not leak. As in Spark, each value is encoded and decoded with
  * generated code and again with the interpreter, except the cases Spark itself marks
  * `useFallback`.
  *
  * A `test` runs for both forms. A `quotedOnly` test covers a type that the `Mirror` form cannot
  * derive (`DERIVATION_COMPARISON.md` §1c).
  *
  * The `ScroogeLikeExample` case (SPARK-40385) needs `spark-reflection-patch` in interpreted mode:
  * Spark's `findConstructor` still looks up a companion `apply` with Scala 2 reflection.
  *
  * To take this file into Spark: extend `SparkFunSuite`, drop the `protocatalyst` imports, and keep
  * the form that was proposed. The test classes are already in Spark's tree.
  */
class DerivedEncoderSuite extends AnyFunSuite {
  OuterScopes.addOuterScope(this)

  private case class Schema(dataType: DataType, nullable: Boolean)

  private def withConf(entries: (String, String)*)(body: => Unit): Unit = {
    val conf = new SQLConf
    entries.foreach { case (k, v) => conf.setConfString(k, v) }
    SQLConf.withExistingConf(conf)(body)
  }

  private def checkRoundTrip[T](
      testName: String,
      encoder: () => AgnosticEncoder[T],
      input: T,
      useFallback: Boolean,
      serializable: Boolean
  ): Unit = {
    val modes =
      if (useFallback) Seq(CodegenObjectFactoryMode.FALLBACK)
      else Seq(CodegenObjectFactoryMode.CODEGEN_ONLY, CodegenObjectFactoryMode.NO_CODEGEN)
    modes.foreach { mode =>
      test(s"encode/decode for $testName ($mode)") {
        withConf(
          SQLConf.CODEGEN_FACTORY_MODE.key -> mode.toString,
          // TIME is on in Spark's own tests and off elsewhere.
          SQLConf.TIME_TYPE_ENABLED.key -> "true"
        ) {
          val enc = ExpressionEncoder(encoder())
          if (serializable) checkSerializable(enc)
          checkAnalysis(enc)
          val row = enc.createSerializer().apply(input)
          val back = enc.resolveAndBind().createDeserializer().apply(row)
          val same = (input, back) match {
            case (b1: Array[Byte], b2: Array[Byte]) => Arrays.equals(b1, b2)
            case (b1: Array[Int], b2: Array[Int])   => Arrays.equals(b1, b2)
            case (b1: Array[?], b2: Array[?])       =>
              Arrays.deepEquals(b1.asInstanceOf[Array[AnyRef]], b2.asInstanceOf[Array[AnyRef]])
            case (left: Comparable[?], right: Comparable[?]) =>
              left.asInstanceOf[Comparable[Any]].compareTo(right) == 0
            case _ => input == back
          }
          assert(same, s"in: $input, out: $back")
        }
      }
    }
  }

  /** Encoders are sent to executors. Spark's suite cleans a closure over the encoder, which does
    * not serialize it when no `SparkEnv` is running, so this is stricter.
    */
  private def checkSerializable(enc: ExpressionEncoder[?]): Unit = {
    val bytes = new ByteArrayOutputStream
    new ObjectOutputStream(bytes).writeObject(enc)
    val in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)) {
      override def resolveClass(desc: java.io.ObjectStreamClass): Class[?] =
        try Class.forName(desc.getName, false, classOf[DerivedEncoderSuite].getClassLoader)
        catch { case _: ClassNotFoundException => super.resolveClass(desc) }
    }
    assert(in.readObject().asInstanceOf[ExpressionEncoder[?]].schema === enc.schema)
  }

  /** Spark's check that a serialize and deserialize plan resolves (`assertAnalysisSuccess`). */
  private def checkAnalysis[T](enc: ExpressionEncoder[T]): Unit = {
    given ExpressionEncoder[T] = enc
    val attr = AttributeReference("obj", enc.deserializer.dataType)()
    val plan = CatalystSerde.deserialize[T](CatalystSerde.serialize[T](LocalRelation(attr)))
    SimpleAnalyzer.checkAnalysis(SimpleAnalyzer.execute(plan))
  }

  private inline def encodeDecodeTest[T](
      input: T,
      testName: String,
      useFallback: Boolean = false,
      serializable: Boolean = true
  ): Unit = {
    checkRoundTrip(s"$testName, quoted", () => quoted[T], input, useFallback, serializable)
    checkRoundTrip(s"$testName, mirror", () => mirror[T], input, useFallback, serializable)
  }

  private inline def quotedOnlyTest[T](
      input: T,
      testName: String,
      useFallback: Boolean = false,
      serializable: Boolean = true
  ): Unit =
    checkRoundTrip(s"$testName, quoted", () => quoted[T], input, useFallback, serializable)

  private var products = 0
  private inline def productTest[T <: Product](
      input: T,
      useFallback: Boolean = false,
      serializable: Boolean = true
  ): Unit = {
    products += 1
    encodeDecodeTest(
      input,
      s"product $products ${input.getClass.getSimpleName}",
      useFallback,
      serializable
    )
  }

  private def checkSchema(enc: AgnosticEncoder[?], expected: Schema): Unit =
    assert(Schema(enc.dataType, enc.nullable) === expected)

  private inline def schemaTest[T](name: String)(expected: => Schema): Unit = {
    test(s"schema: $name, quoted")(checkSchema(quoted[T], expected))
    test(s"schema: $name, mirror")(checkSchema(mirror[T], expected))
  }

  private inline def quotedOnlySchema[T](name: String)(expected: => Schema): Unit =
    test(s"schema: $name, quoted")(checkSchema(quoted[T], expected))

  private inline def forms[T]: Seq[AgnosticEncoder[T]] = Seq(quoted[T], mirror[T])

  // === Values, from ExpressionEncoderSuite ===

  // test flat encoders
  encodeDecodeTest(false, "primitive boolean")
  encodeDecodeTest((-3).toByte, "primitive byte")
  encodeDecodeTest((-3).toShort, "primitive short")
  encodeDecodeTest(-3, "primitive int")
  encodeDecodeTest(-3L, "primitive long")
  encodeDecodeTest(-3.7f, "primitive float")
  encodeDecodeTest(-3.7, "primitive double")

  encodeDecodeTest(java.lang.Boolean.FALSE, "boxed boolean")
  encodeDecodeTest(java.lang.Byte.valueOf(-3: Byte), "boxed byte")
  encodeDecodeTest(java.lang.Short.valueOf(-3: Short), "boxed short")
  encodeDecodeTest(java.lang.Integer.valueOf(-3), "boxed int")
  encodeDecodeTest(java.lang.Long.valueOf(-3L), "boxed long")
  encodeDecodeTest(java.lang.Float.valueOf(-3.7f), "boxed float")
  encodeDecodeTest(java.lang.Double.valueOf(-3.7), "boxed double")

  encodeDecodeTest(BigDecimal("32131413.211321313"), "scala decimal")
  encodeDecodeTest(new java.math.BigDecimal("231341.23123"), "java decimal")
  encodeDecodeTest(BigInt("23134123123"), "scala biginteger")
  encodeDecodeTest(new BigInteger("23134123123"), "java BigInteger")
  encodeDecodeTest(Decimal("32131413.211321313"), "catalyst decimal")

  encodeDecodeTest("hello", "string")
  encodeDecodeTest(Date.valueOf("2012-12-23"), "date")
  encodeDecodeTest(Timestamp.valueOf("2016-01-29 10:00:00"), "timestamp")
  encodeDecodeTest(Array(Timestamp.valueOf("2016-01-29 10:00:00")), "array of timestamp")
  encodeDecodeTest(LocalTime.of(12, 34, 56), "SPARK-57564: time")
  encodeDecodeTest(LocalTime.MIDNIGHT, "SPARK-57564: midnight time")
  encodeDecodeTest(LocalTime.of(23, 59, 59, 999999000), "SPARK-57564: max micros time")
  encodeDecodeTest(Array(LocalTime.of(12, 34, 56)), "SPARK-57564: array of time")
  encodeDecodeTest(Array[Byte](13, 21, -23), "binary")

  encodeDecodeTest(Seq(31, -123, 4), "seq of int")
  encodeDecodeTest(Seq("abc", "xyz"), "seq of string")
  encodeDecodeTest(Seq("abc", null, "xyz"), "seq of string with null")
  encodeDecodeTest(Seq.empty[Int], "empty seq of int")
  encodeDecodeTest(Seq.empty[String], "empty seq of string")

  encodeDecodeTest(Seq(Seq(31, -123), null, Seq(4, 67)), "seq of seq of int")
  encodeDecodeTest(
    Seq(Seq("abc", "xyz"), Seq[String](null), null, Seq("1", null, "2")),
    "seq of seq of string"
  )

  encodeDecodeTest(Array(31, -123, 4), "array of int")
  encodeDecodeTest(Array("abc", "xyz"), "array of string")
  encodeDecodeTest(Array("a", null, "x"), "array of string with null")
  encodeDecodeTest(Array.empty[Int], "empty array of int")
  encodeDecodeTest(Array.empty[String], "empty array of string")

  encodeDecodeTest(Array(Array(31, -123), null, Array(4, 67)), "array of array of int")
  encodeDecodeTest(
    Array(Array("abc", "xyz"), Array[String](null), null, Array("1", null, "2")),
    "array of array of string"
  )

  encodeDecodeTest(Map(1 -> "a", 2 -> "b"), "map")
  encodeDecodeTest(Map(1 -> "a", 2 -> null), "map with null")
  encodeDecodeTest(Map(1 -> Map("a" -> 1), 2 -> Map("b" -> 2)), "map of map")
  encodeDecodeTest(Map(1 -> IntAndString(1, "a")), "map with case class as value")
  encodeDecodeTest(Map(IntAndString(1, "a") -> 1), "map with case class as key")
  encodeDecodeTest(
    Map(IntAndString(1, "a") -> IntAndString(2, "b")),
    "map with case class as key and value"
  )

  encodeDecodeTest(Tuple1[Seq[Int]](null), "null seq in tuple")
  encodeDecodeTest(Tuple1[Map[String, String]](null), "null map in tuple")

  encodeDecodeTest(List(1, 2), "list of int")
  encodeDecodeTest(List("a", null), "list with String and null")

  quotedOnlyTest(UDTCaseClass(new java.net.URI("http://spark.apache.org/")), "udt with case class")

  // test product encoders
  case class InnerClass(i: Int)
  // The encoder holds its outer object, this suite, which is not serializable.
  productTest(InnerClass(1), serializable = false)
  encodeDecodeTest(Array(InnerClass(1)), "array of inner class", serializable = false)

  encodeDecodeTest(
    Array(Option(InnerClass(1))),
    "array of optional inner class",
    serializable = false
  )

  // holder class to trigger Class.getSimpleName issue
  object MalformedClassObject extends Serializable {
    case class MalformedNameExample(x: Int)
  }

  {
    OuterScopes.addOuterScope(MalformedClassObject)
    encodeDecodeTest(
      MalformedClassObject.MalformedNameExample(42),
      "nested Scala class should work",
      useFallback = true
    )
  }

  productTest(PrimitiveData(1, 1, 1, 1, 1, 1, true))

  productTest(
    OptionalData(
      Some(2),
      Some(2),
      Some(2),
      Some(2),
      Some(2),
      Some(2),
      Some(true),
      Some(PrimitiveData(1, 1, 1, 1, 1, 1, true)),
      Some(new CalendarInterval(1, 2, 3))
    )
  )

  productTest(OptionalData(None, None, None, None, None, None, None, None, None))

  encodeDecodeTest(Seq(Some(1), None), "Option in array")
  encodeDecodeTest(
    Map(1 -> Some(10L), 2 -> Some(20L), 3 -> None),
    "Option in map",
    useFallback = true
  )

  productTest(BoxedData(1, 1L, 1.0, 1.0f, 1.toShort, 1.toByte, true))

  productTest(BoxedData(null, null, null, null, null, null, null))

  productTest(RepeatedStruct(PrimitiveData(1, 1, 1, 1, 1, 1, true) :: Nil))

  productTest((1, "test", PrimitiveData(1, 1, 1, 1, 1, 1, true)))

  productTest(
    RepeatedData(
      Seq(1, 2),
      Seq(Integer.valueOf(1), null, Integer.valueOf(2)),
      Map(1 -> 2L),
      Map(1 -> null),
      PrimitiveData(1, 1, 1, 1, 1, 1, true)
    )
  )

  productTest(NestedArray(Array(Array(1, -2, 3), null, Array(4, 5, -6))), useFallback = true)

  productTest(("Seq[(String, String)]", Seq(("a", "b"))))
  productTest(("Seq[(Int, Int)]", Seq((1, 2))))
  productTest(("Seq[(Long, Long)]", Seq((1L, 2L))))
  productTest(("Seq[(Float, Float)]", Seq((1.toFloat, 2.toFloat))))
  productTest(("Seq[(Double, Double)]", Seq((1.toDouble, 2.toDouble))))
  productTest(("Seq[(Short, Short)]", Seq((1.toShort, 2.toShort))))
  productTest(("Seq[(Byte, Byte)]", Seq((1.toByte, 2.toByte))))
  productTest(("Seq[(Boolean, Boolean)]", Seq((true, false))))

  productTest(("ArrayBuffer[(String, String)]", ArrayBuffer(("a", "b"))))
  productTest(("ArrayBuffer[(Int, Int)]", ArrayBuffer((1, 2))))
  productTest(("ArrayBuffer[(Long, Long)]", ArrayBuffer((1L, 2L))))
  productTest(("ArrayBuffer[(Float, Float)]", ArrayBuffer((1.toFloat, 2.toFloat))))
  productTest(("ArrayBuffer[(Double, Double)]", ArrayBuffer((1.toDouble, 2.toDouble))))
  productTest(("ArrayBuffer[(Short, Short)]", ArrayBuffer((1.toShort, 2.toShort))))
  productTest(("ArrayBuffer[(Byte, Byte)]", ArrayBuffer((1.toByte, 2.toByte))))
  productTest(("ArrayBuffer[(Boolean, Boolean)]", ArrayBuffer((true, false))))

  productTest(("Seq[Seq[(Int, Int)]]", Seq(Seq((1, 2)))))

  // test for value classes
  quotedOnlyTest(PrimitiveValueClass(42), "primitive value class")

  quotedOnlyTest(ReferenceValueClass(ReferenceValueClass.Container(1)), "reference value class")

  quotedOnlyTest(StringWrapper("a"), "string value class")
  quotedOnlyTest(ValueContainer(1, StringWrapper("b")), "nested value class")
  quotedOnlyTest(ValueContainer(1, StringWrapper(null)), "nested value class with null")
  quotedOnlyTest(
    ComplexValueClassContainer(1, ValueContainer(2, StringWrapper("b")), IntWrapper(3)),
    "complex value class"
  )
  quotedOnlyTest(Array(IntWrapper(1), IntWrapper(2), IntWrapper(3)), "array of value class")
  quotedOnlyTest(Array.empty[IntWrapper], "empty array of value class")
  quotedOnlyTest(Seq(IntWrapper(1), IntWrapper(2), IntWrapper(3)), "seq of value class")
  quotedOnlyTest(Seq.empty[IntWrapper], "empty seq of value class")
  quotedOnlyTest(
    Map(IntWrapper(1) -> StringWrapper("a"), IntWrapper(2) -> StringWrapper("b")),
    "map with value class"
  )

  // test for nested value class collections
  quotedOnlyTest(
    MapOfValueClassKey(Map(IntWrapper(1) -> "a")),
    "case class with map of value class key"
  )
  quotedOnlyTest(
    MapOfValueClassValue(Map("a" -> StringWrapper("b"))),
    "case class with map of value class value"
  )
  quotedOnlyTest(SeqOfValueClass(Seq(StringWrapper("a"))), "case class with seq of class value")
  quotedOnlyTest(
    OptionOfValueClassValue(Some(StringWrapper("a"))),
    "case class with option of class value"
  )
  quotedOnlyTest((StringWrapper("a_1"), StringWrapper("a_2")), "tuple2 of class value")
  quotedOnlyTest(
    (StringWrapper("a_1"), StringWrapper("a_2"), StringWrapper("a_3")),
    "tuple3 of class value"
  )
  quotedOnlyTest(
    ((StringWrapper("a_1"), StringWrapper("a_2")), StringWrapper("b_2")),
    "nested tuple._1 of class value"
  )
  quotedOnlyTest(
    (StringWrapper("a_1"), (StringWrapper("b_1"), StringWrapper("b_2"))),
    "nested tuple._2 of class value"
  )
  quotedOnlyTest(
    CaseClassWithGeneric(IntWrapper(1), IntWrapper(2)),
    "case class with value class in generic parameter"
  )
  quotedOnlyTest(
    NestedGeneric(CaseClassWithGeneric(IntWrapper(1), IntWrapper(2))),
    "case class with nested generic parameter"
  )
  encodeDecodeTest(SeqNestedGeneric(List(2)), "case class with nested generic parameter seq")
  quotedOnlyTest(
    SeqNestedGeneric(List(IntWrapper(2))),
    "case class with value class and nested generic parameter seq"
  )
  encodeDecodeTest(OptionNestedGeneric(Some(2)), "case class with nested generic option")
  encodeDecodeTest(MapNestedGenericKey(Map(1 -> 2)), "case class with nested generic map key ")
  encodeDecodeTest(MapNestedGenericValue(Map(1 -> 2)), "case class with nested generic map value")

  encodeDecodeTest(Option(31), "option of int")
  encodeDecodeTest(Option.empty[Int], "empty option of int")
  encodeDecodeTest(Option("abc"), "option of string")
  encodeDecodeTest(Option.empty[String], "empty option of string")
  encodeDecodeTest(Seq(Some(Seq(0))), "SPARK-45896: seq of option of seq")
  encodeDecodeTest(Map(0 -> Some(Seq(0))), "SPARK-45896: map of option of seq")
  encodeDecodeTest(
    Seq(Some(Timestamp.valueOf("2023-01-01 00:00:00"))),
    "SPARK-45896: seq of option of timestamp"
  )
  encodeDecodeTest(
    Map(0 -> Some(Timestamp.valueOf("2023-01-01 00:00:00"))),
    "SPARK-45896: map of option of timestamp"
  )
  encodeDecodeTest(Seq(Some(Date.valueOf("2023-01-01"))), "SPARK-45896: seq of option of date")
  encodeDecodeTest(Map(0 -> Some(Date.valueOf("2023-01-01"))), "SPARK-45896: map of option of date")
  encodeDecodeTest(Seq(Some(LocalTime.of(12, 34, 56))), "SPARK-57564: seq of option of time")
  encodeDecodeTest(Map(0 -> Some(LocalTime.of(12, 34, 56))), "SPARK-57564: map of option of time")
  encodeDecodeTest(Seq(Some(BigDecimal(200))), "SPARK-45896: seq of option of bigdecimal")
  encodeDecodeTest(Map(0 -> Some(BigDecimal(200))), "SPARK-45896: map of option of bigdecimal")

  quotedOnlyTest(
    ScroogeLikeExample(1),
    "SPARK-40385 class with only a companion object constructor"
  )

  encodeDecodeTest(Array(Set(1, 2), Set(2, 3)), "array of sets")

  encodeDecodeTest(Array(mutable.Set(1, 2)), "SPARK-51070: array of mutable set")
  encodeDecodeTest(Seq(mutable.Set(1, 2)), "SPARK-51070: seq of mutable set")
  encodeDecodeTest(Map(0 -> mutable.Set(1, 2)), "SPARK-51070: map of mutable set")

  quotedOnlyTest(("UDT", new ExamplePoint(0.1, 0.2)), "udt in a tuple")

  quotedOnlyTest((1, FooEnum.E1), "Tuple with Int and scala Enum")
  quotedOnlyTest((null, FooEnum.E1, FooEnum.E2), "Tuple with Null and scala Enum")
  quotedOnlyTest(Seq(FooEnum.E1, null), "Seq with scala Enum")
  quotedOnlyTest(Map("key" -> FooEnum.E1), "Map with String key and scala Enum", useFallback = true)
  quotedOnlyTest(
    Map(FooEnum.E1 -> "value"),
    "Map with scala Enum key and String value",
    useFallback = true
  )
  quotedOnlyTest(FooClassWithEnum(1, FooEnum.E1), "case class with Int and scala Enum")
  quotedOnlyTest(FooEnum.E1, "scala Enum")

  encodeDecodeTest(mutable.LinkedHashMap(1L -> "a"), "mutable LinkedHashMap")
  encodeDecodeTest(mutable.Map(1 -> "a"), "mutable map")
  encodeDecodeTest(scala.collection.Map(1 -> IntAndString(1, "a")), "scala.collection.Map")

  // Scala / Java big decimals

  private val limit = "9".repeat(20) + "." + "9".repeat(18)
  encodeDecodeTest(BigDecimal(limit), "scala decimal within precision/scale limit")
  encodeDecodeTest(new java.math.BigDecimal(limit), "java decimal within precision/scale limit")
  encodeDecodeTest(-BigDecimal(limit), "negative scala decimal within precision/scale limit")
  encodeDecodeTest(
    new java.math.BigDecimal(limit).negate,
    "negative java decimal within precision/scale limit"
  )

  private val over = "1".repeat(21)
  overflowTest(BigDecimal(over), "scala big decimal")
  overflowTest(new java.math.BigDecimal(over), "java big decimal")
  overflowTest(-BigDecimal(over), "negative scala big decimal")
  overflowTest(new java.math.BigDecimal(over).negate, "negative java big decimal")
  overflowTest(BigDecimal(over + ".123"), "scala big decimal with fractional part")
  overflowTest(new java.math.BigDecimal(over + ".123"), "java big decimal with fractional part")
  overflowTest(
    BigDecimal(over + "." + "9999".repeat(100)),
    "scala big decimal with long fractional part"
  )
  overflowTest(
    new java.math.BigDecimal(over + "." + "9999".repeat(100)),
    "java big decimal with long fractional part"
  )

  // Scala / Java big integers

  encodeDecodeTest(BigInt("9".repeat(38)), "scala big integer within precision limit")
  encodeDecodeTest(new BigInteger("9".repeat(38)), "java big integer within precision limit")
  encodeDecodeTest(-BigInt("9".repeat(38)), "negative scala big integer within precision limit")
  encodeDecodeTest(
    new BigInteger("9".repeat(38)).negate(),
    "negative java big integer within precision limit"
  )

  overflowTest(BigInt("1".repeat(39)), "scala big int")
  overflowTest(new BigInteger("1".repeat(39)), "java big integer")
  overflowTest(-BigInt("1".repeat(39)), "negative scala big int")
  overflowTest(new BigInteger("1".repeat(39)).negate, "negative java big integer")
  overflowTest(BigInt("9".repeat(100)), "scala very large big int")
  overflowTest(new BigInteger("9".repeat(100)), "java very big int")

  private inline def overflowTest[T](value: T, testName: String): Unit = {
    checkOverflow(s"$testName, quoted", () => quoted[T], value)
    checkOverflow(s"$testName, mirror", () => mirror[T], value)
  }

  private def checkOverflow[T](name: String, encoder: () => AgnosticEncoder[T], value: T): Unit =
    Seq(true, false).foreach { ansiEnabled =>
      test(s"overflowing $name, ansiEnabled=$ansiEnabled") {
        withConf(SQLConf.ANSI_ENABLED.key -> ansiEnabled.toString) {
          val enc = ExpressionEncoder(encoder())
          val toRow = enc.createSerializer()
          if (ansiEnabled) {
            val e = intercept[RuntimeException](toRow(value))
            assert(e.getMessage.contains("Failed to encode a value of the expressions:"))
            assert(e.getCause.getClass === classOf[SparkArithmeticException])
          } else {
            val back = enc.resolveAndBind().createDeserializer().apply(toRow(value))
            assert(back === null)
          }
        }
      }
    }

  test("null check for map key: String") {
    forms[Map[String, Int]].foreach(enc => checkNullKey(enc, Map(("a", 1), (null, 2))))
  }

  test("null check for map key: Integer") {
    forms[Map[Integer, String]].foreach { enc =>
      checkNullKey(enc, Map((Integer.valueOf(1), "a"), (null, "b")))
    }
  }

  private def checkNullKey[T](enc: AgnosticEncoder[T], value: T): Unit = {
    val toRow = ExpressionEncoder(enc).createSerializer()
    val e = intercept[SparkRuntimeException](toRow(value))
    assert(e.getCause.asInstanceOf[SparkRuntimeException].getCondition === "NULL_MAP_KEY")
  }

  test("nullable of encoder schema") {
    def checkNullable(encoders: Seq[AgnosticEncoder[?]])(nullable: Boolean*): Unit =
      encoders.foreach { enc =>
        assert(ExpressionEncoder(enc).schema.map(_.nullable) === nullable.toSeq)
      }

    checkNullable(forms[Int])(false)
    checkNullable(forms[Option[Int]])(true)
    checkNullable(forms[java.lang.Integer])(true)
    checkNullable(forms[String])(true)

    checkNullable(forms[(String, Int)])(true, false)
    checkNullable(forms[(Int, java.lang.Long)])(false, true)

    checkNullable(forms[(Int, (String, Int))])(false, true)
    forms[(Int, (String, Int))].foreach { enc =>
      val nested = ExpressionEncoder(enc).schema(1).dataType.asInstanceOf[StructType]
      assert(nested.map(_.nullable) === Seq(true, false))
    }
  }

  test("nullable of encoder serializer") {
    def checkNullable(encoders: Seq[AgnosticEncoder[?]])(nullable: Boolean): Unit =
      encoders.foreach(enc => assert(ExpressionEncoder(enc).objSerializer.nullable === nullable))

    checkNullable(forms[Int])(false)
    checkNullable(forms[Option[Int]])(true)
    checkNullable(forms[java.lang.Integer])(true)
    checkNullable(forms[String])(true)
  }

  // === Schemas, from ScalaReflectionSuite ===

  quotedOnlySchema[TestingUDT.NestedStruct]("SQLUserDefinedType annotation on Scala structure")(
    Schema(
      new TestingUDT.NestedStructUDT,
      nullable = true
    )
  )

  schemaTest[PrimitiveData]("primitive data")(
    Schema(
      StructType(
        Seq(
          StructField("intField", IntegerType, nullable = false),
          StructField("longField", LongType, nullable = false),
          StructField("doubleField", DoubleType, nullable = false),
          StructField("floatField", FloatType, nullable = false),
          StructField("shortField", ShortType, nullable = false),
          StructField("byteField", ByteType, nullable = false),
          StructField("booleanField", BooleanType, nullable = false)
        )
      ),
      nullable = true
    )
  )

  schemaTest[NullableData]("nullable data")(
    Schema(
      StructType(
        Seq(
          StructField("intField", IntegerType, nullable = true),
          StructField("longField", LongType, nullable = true),
          StructField("doubleField", DoubleType, nullable = true),
          StructField("floatField", FloatType, nullable = true),
          StructField("shortField", ShortType, nullable = true),
          StructField("byteField", ByteType, nullable = true),
          StructField("booleanField", BooleanType, nullable = true),
          StructField("stringField", StringType, nullable = true),
          StructField("decimalField", DecimalType.SYSTEM_DEFAULT, nullable = true),
          StructField("dateField", DateType, nullable = true),
          StructField("timestampField", TimestampType, nullable = true),
          StructField("binaryField", BinaryType, nullable = true),
          StructField("intervalField", CalendarIntervalType, nullable = true)
        )
      ),
      nullable = true
    )
  )

  schemaTest[OptionalData]("optional data")(
    Schema(
      StructType(
        Seq(
          StructField("intField", IntegerType, nullable = true),
          StructField("longField", LongType, nullable = true),
          StructField("doubleField", DoubleType, nullable = true),
          StructField("floatField", FloatType, nullable = true),
          StructField("shortField", ShortType, nullable = true),
          StructField("byteField", ByteType, nullable = true),
          StructField("booleanField", BooleanType, nullable = true),
          StructField("structField", quoted[PrimitiveData].dataType, nullable = true),
          StructField("intervalField", CalendarIntervalType, nullable = true)
        )
      ),
      nullable = true
    )
  )

  schemaTest[ComplexData]("complex data")(
    Schema(
      StructType(
        Seq(
          StructField("arrayField", ArrayType(IntegerType, containsNull = false), nullable = true),
          StructField("arrayField1", ArrayType(IntegerType, containsNull = false), nullable = true),
          StructField("arrayField2", ArrayType(IntegerType, containsNull = false), nullable = true),
          StructField(
            "arrayFieldContainsNull",
            ArrayType(IntegerType, containsNull = true),
            nullable = true
          ),
          StructField(
            "mapField",
            MapType(IntegerType, LongType, valueContainsNull = false),
            nullable = true
          ),
          StructField(
            "mapFieldValueContainsNull",
            MapType(IntegerType, LongType, valueContainsNull = true),
            nullable = true
          ),
          StructField(
            "structField",
            StructType(
              Seq(
                StructField("intField", IntegerType, nullable = false),
                StructField("longField", LongType, nullable = false),
                StructField("doubleField", DoubleType, nullable = false),
                StructField("floatField", FloatType, nullable = false),
                StructField("shortField", ShortType, nullable = false),
                StructField("byteField", ByteType, nullable = false),
                StructField("booleanField", BooleanType, nullable = false)
              )
            ),
            nullable = true
          ),
          StructField(
            "nestedArrayField",
            ArrayType(ArrayType(IntegerType, containsNull = false), containsNull = true)
          )
        )
      ),
      nullable = true
    )
  )

  schemaTest[GenericData[Int]]("generic data")(
    Schema(
      StructType(Seq(StructField("genericField", IntegerType, nullable = false))),
      nullable = true
    )
  )

  schemaTest[NestedGenericData[Int]]("SPARK-38681: Nested generic data")(
    Schema(
      StructType(
        Seq(
          StructField(
            "generic",
            StructType(Seq(StructField("genericField", IntegerType, nullable = false))),
            nullable = true
          )
        )
      ),
      nullable = true
    )
  )

  schemaTest[SeqNestedGeneric[Int]]("SPARK-38681: List nested generic")(
    Schema(
      StructType(Seq(StructField("list", ArrayType(IntegerType, false), nullable = true))),
      nullable = true
    )
  )

  quotedOnlySchema[SeqNestedGeneric[TestingValueClass.IntWrapper]](
    "SPARK-38681: List nested generic with value class"
  )(
    Schema(
      StructType(
        Seq(
          StructField(
            "list",
            ArrayType(StructType(Seq(StructField("i", IntegerType, false))), true),
            nullable = true
          )
        )
      ),
      nullable = true
    )
  )

  schemaTest[(Int, String)]("tuple data")(
    Schema(
      StructType(
        Seq(
          StructField("_1", IntegerType, nullable = false),
          StructField("_2", StringType, nullable = true)
        )
      ),
      nullable = true
    )
  )

  schemaTest[(Int, Null)]("SPARK-23025: schemaFor should support Null type")(
    Schema(
      StructType(
        Seq(
          StructField("_1", IntegerType, nullable = false),
          StructField("_2", NullType, nullable = true)
        )
      ),
      nullable = true
    )
  )

  quotedOnlySchema[ScroogeLikeExample](
    "SPARK-8288: schemaFor works for a class with only a companion object constructor"
  )(Schema(StructType(Seq(StructField("x", IntegerType, nullable = false))), nullable = true))

  quotedOnlySchema[TestingValueClass.IntWrapper]("schema for case class that is a value class")(
    Schema(StructType(Seq(StructField("i", IntegerType, false))), nullable = true)
  )

  quotedOnlySchema[TestingValueClass.ValueClassData](
    "SPARK-20384: schema for case class that contains value class fields"
  )(
    Schema(
      StructType(
        Seq(
          StructField("intField", IntegerType, nullable = false),
          StructField("wrappedInt", IntegerType, nullable = false),
          StructField("strField", StringType),
          StructField("wrappedStr", StringType)
        )
      ),
      nullable = true
    )
  )

  quotedOnlySchema[Array[TestingValueClass.IntWrapper]](
    "SPARK-20384: schema for array of value class"
  )(
    Schema(
      ArrayType(StructType(Seq(StructField("i", IntegerType, false))), containsNull = true),
      nullable = true
    )
  )

  quotedOnlySchema[Map[TestingValueClass.IntWrapper, TestingValueClass.StrWrapper]](
    "SPARK-20384: schema for map of value class"
  )(
    Schema(
      MapType(
        StructType(Seq(StructField("i", IntegerType, false))),
        StructType(Seq(StructField("s", StringType))),
        valueContainsNull = true
      ),
      nullable = true
    )
  )

  quotedOnlySchema[(TestingValueClass.IntWrapper, TestingValueClass.StrWrapper)](
    "SPARK-20384: schema for tuple_2 of value class"
  )(
    Schema(
      StructType(
        Seq(
          StructField("_1", StructType(Seq(StructField("i", IntegerType, false)))),
          StructField("_2", StructType(Seq(StructField("s", StringType))))
        )
      ),
      nullable = true
    )
  )

  quotedOnlySchema[
    (TestingValueClass.IntWrapper, TestingValueClass.StrWrapper, TestingValueClass.StrWrapper)
  ]("SPARK-20384: schema for tuple_3 of value class")(
    Schema(
      StructType(
        Seq(
          StructField("_1", StructType(Seq(StructField("i", IntegerType, false)))),
          StructField("_2", StructType(Seq(StructField("s", StringType)))),
          StructField("_3", StructType(Seq(StructField("s", StringType))))
        )
      ),
      nullable = true
    )
  )

  quotedOnlySchema[
    (TestingValueClass.IntWrapper, (TestingValueClass.StrWrapper, TestingValueClass.StrWrapper))
  ]("SPARK-20384: schema for nested tuple of value class")(
    Schema(
      StructType(
        Seq(
          StructField("_1", StructType(Seq(StructField("i", IntegerType, false)))),
          StructField(
            "_2",
            StructType(
              Seq(
                StructField("_1", StructType(Seq(StructField("s", StringType)))),
                StructField("_2", StructType(Seq(StructField("s", StringType))))
              )
            )
          )
        )
      ),
      nullable = true
    )
  )

  // === Serializers and deserializers, from ScalaReflectionSuite ===

  private def deserializerFor(enc: AgnosticEncoder[?]): Expression =
    DeserializerBuildHelper.createDeserializer(enc)
  private def serializerFor(enc: AgnosticEncoder[?]): Expression =
    SerializerBuildHelper.createSerializer(enc)

  private def checkTypes(
      encoders: Seq[AgnosticEncoder[?]],
      serialized: DataType,
      cls: Class[?]
  ): Unit =
    encoders.foreach { enc =>
      assert(serializerFor(enc).dataType == serialized)
      assert(deserializerFor(enc).dataType == ObjectType(cls))
    }

  private def checkConverted[T](
      encoders: Seq[AgnosticEncoder[T]],
      data: T,
      row: InternalRow
  ): Unit =
    encoders.foreach { enc =>
      assert(CatalystTypeConverters.createToCatalystConverter(enc.dataType)(data) === row)
    }

  test("convert PrimitiveData to catalyst") {
    checkConverted(
      forms[PrimitiveData],
      PrimitiveData(1, 1, 1, 1, 1, 1, true),
      InternalRow(1, 1.toLong, 1.toDouble, 1.toFloat, 1.toShort, 1.toByte, true)
    )
  }

  test("convert Option[Product] to catalyst") {
    checkConverted(
      forms[OptionalData],
      OptionalData(
        Some(2),
        Some(2),
        Some(2),
        Some(2),
        Some(2),
        Some(2),
        Some(true),
        Some(PrimitiveData(1, 1, 1, 1, 1, 1, true)),
        Some(new CalendarInterval(1, 2, 3))
      ),
      InternalRow(
        2,
        2.toLong,
        2.toDouble,
        2.toFloat,
        2.toShort,
        2.toByte,
        true,
        InternalRow(1, 1, 1, 1, 1, 1, true),
        new CalendarInterval(1, 2, 3)
      )
    )
  }

  test("convert None to catalyst") {
    checkConverted(
      forms[OptionalData],
      OptionalData(None, None, None, None, None, None, None, None, None),
      InternalRow(null, null, null, null, null, null, null, null, null)
    )
  }

  test("infer schema from case class with multiple constructors") {
    forms[MultipleConstructorsData].foreach { enc =>
      assert(enc.schema.fieldNames.toSeq === Seq("a", "b", "c"))
      assert(enc.schema.map(_.dataType) === Seq(IntegerType, StringType, DoubleType))
    }
  }

  test("SPARK-15062: Get correct serializer for List[_]") {
    forms[List[Int]].foreach { enc =>
      assert(serializerFor(enc).asInstanceOf[MapObjects].customCollectionCls.isEmpty)
    }
  }

  test("SPARK-27625: annotated data types") {
    checkTypes(
      forms[FooWithAnnotation],
      StructType(Seq(StructField("f1", StringType), StructField("f2", StringType))),
      classOf[FooWithAnnotation]
    )
  }

  test("SPARK-32585: Support scala enumeration in ScalaReflection") {
    checkTypes(
      Seq(quoted[FooClassWithEnum]),
      StructType(
        Seq(StructField("i", IntegerType, false), StructField("e", StringType, true))
      ),
      classOf[FooClassWithEnum]
    )
  }

  test("serialize and deserialize arbitrary sequence types") {
    val ints = ArrayType(IntegerType, containsNull = false)
    checkTypes(forms[List[Int]], ints, classOf[List[?]])
    checkTypes(
      forms[scala.collection.immutable.Queue[Int]],
      ints,
      classOf[scala.collection.immutable.Queue[?]]
    )
    checkTypes(forms[ArrayBuffer[Int]], ints, classOf[ArrayBuffer[?]])
  }

  test("serialize and deserialize arbitrary map types") {
    val ints = MapType(IntegerType, IntegerType, valueContainsNull = false)
    checkTypes(forms[Map[Int, Int]], ints, classOf[Map[?, ?]])
    checkTypes(
      forms[scala.collection.immutable.HashMap[Int, Int]],
      ints,
      classOf[scala.collection.immutable.HashMap[?, ?]]
    )
    checkTypes(
      forms[mutable.LinkedHashMap[Long, String]],
      MapType(LongType, StringType, valueContainsNull = true),
      classOf[mutable.LinkedHashMap[?, ?]]
    )
  }

  test("SPARK-22442: Generate correct field names for special characters") {
    forms[SpecialCharAsFieldData].foreach { enc =>
      val struct = serializerFor(enc).collect { case If(_, _, s: CreateNamedStruct) => s }.head
      assert(struct.dataType.fieldNames.toSeq === Seq("field.1", "field 2"))
    }
  }

  test("SPARK-22472: add null check for top-level primitive values") {
    forms[Int].foreach(enc => assert(deserializerFor(enc).isInstanceOf[AssertNotNull]))
    forms[String].foreach(enc => assert(!deserializerFor(enc).isInstanceOf[AssertNotNull]))
  }

  test("SPARK-23835: add null check to non-nullable types in Tuples") {
    def checked(enc: AgnosticEncoder[?]): Int =
      deserializerFor(enc)
        .collect { case n: NewInstance => n }
        .head
        .arguments
        .count(_.isInstanceOf[AssertNotNull])
    forms[(Double, Double)].foreach(enc => assert(checked(enc) == 2))
    forms[(java.lang.Double, Int)].foreach(enc => assert(checked(enc) == 1))
    forms[(Integer, Integer)].foreach(enc => assert(checked(enc) == 0))
  }

  test("encoder for row") {
    forms[Row].foreach(enc => assert(enc === UnboundRowEncoder))
    forms[Option[Row]].foreach(enc => assert(enc === OptionEncoder(UnboundRowEncoder)))
    forms[Array[Row]].foreach(enc => assert(enc === ArrayEncoder(UnboundRowEncoder, true)))
    forms[Map[Row, Row]].foreach { enc =>
      assert(
        enc === MapEncoder(ClassTag(classOf[Map[?, ?]]), UnboundRowEncoder, UnboundRowEncoder, true)
      )
    }
  }

  // === Rejections: Spark's run-time errors, at compile time ===

  // The Mirror form rejects these too, but does not name Spark's error class or the type.
  private def rejected(errors: List[Error], condition: String, typeName: String): Unit = {
    val message = errors.map(_.message).mkString("\n")
    assert(message.contains(condition) && message.contains(typeName), message)
  }

  // The quoted form looks up any type in Spark's own packages in `UDTRegistration` (MLlib's vectors
  // are known only there), so for the classes here "no encoder" is a run-time error, as in Spark. A
  // user's type fails to compile (`QuotedAgnosticDerivationSpec`). In Spark's tree the exception is
  // `ExecutionErrors.cannotFindEncoderForTypeError`, and this can be Spark's `checkError`.
  private def notFound(typeName: String)(encoder: => AgnosticEncoder[?]): Unit = {
    val e = intercept[UnsupportedOperationException](encoder)
    assert(e.getMessage.contains("[ENCODER_NOT_FOUND]"))
    assert(e.getMessage.contains(s"org.apache.spark.sql.catalyst.encoders.$typeName "))
  }

  test("nice error message for missing encoder") {
    notFound("NonEncodable")(quoted[ComplexNonEncodable1])
    notFound("NonEncodable")(quoted[ComplexNonEncodable2])
    notFound("NonEncodable")(quoted[ComplexNonEncodable3])
    notFound("NonEncodable")(quoted[ComplexNonEncodable4])
    notFound("NonEncodable")(quoted[ComplexNonEncodable5])
  }

  test("AnyVal class with Any fields") {
    rejected(typeCheckErrors("quoted[Foo]"), "[ENCODER_NOT_FOUND]", "type Any")
    assert(typeCheckErrors("mirror[Foo]").nonEmpty)
  }

  test("SPARK-29026: trait without a usable companion constructor") {
    val noConstructor = "Cannot find a constructor for"
    rejected(
      typeCheckErrors("quoted[TraitProductWithoutCompanion]"),
      noConstructor,
      "TraitProductWithoutCompanion"
    )
    rejected(
      typeCheckErrors("quoted[TraitProductWithNoConstructorCompanion]"),
      noConstructor,
      "TraitProductWithNoConstructorCompanion"
    )
    assert(typeCheckErrors("mirror[TraitProductWithoutCompanion]").nonEmpty)
    assert(typeCheckErrors("mirror[TraitProductWithNoConstructorCompanion]").nonEmpty)
  }

  // === Scala 3 only: no counterpart in Spark's suites ===

  encodeDecodeTest(Direction.North: Direction, "Scala 3 enum")
  encodeDecodeTest(Seq(Some(Direction.South), None), "Scala 3 enum in a collection")
  encodeDecodeTest((1, Off: Switch), "sealed family of case objects")
  encodeDecodeTest((1, JavaStyle.B), "Scala 3 enum that extends java.lang.Enum")

  encodeDecodeTest[Int *: String *: EmptyTuple]((1, "a"), "tuple written with *:")

  test("tuples that Spark has no class for") {
    rejected(typeCheckErrors("quoted[Tuple23]"), "up to 22 elements", "")
    rejected(typeCheckErrors("mirror[Tuple23]"), "up to 22 elements", "")
    rejected(typeCheckErrors("quoted[(Int, Tuple23)]"), "up to 22 elements", "")
    rejected(typeCheckErrors("mirror[(Int, Tuple23)]"), "up to 22 elements", "")
    assert(typeCheckErrors("quoted[NamedPair]").nonEmpty)
    assert(typeCheckErrors("mirror[NamedPair]").nonEmpty)
    assert(typeCheckErrors("mirror[Seq[NamedPair]]").nonEmpty)
  }

  test("an enum with data has no Spark encoding") {
    notFound("Figure")(quoted[Figure])
    rejected(typeCheckErrors("mirror[Figure]"), "data-carrying", "")
  }

  test("circular reference") {
    rejected(typeCheckErrors("quoted[Loop]"), "[CIRCULAR_CLASS_REFERENCE]", "Loop")
    assert(typeCheckErrors("mirror[Loop]").nonEmpty)
  }

  test("field names that Java does not allow") {
    val condition = "[INVALID_JAVA_IDENTIFIER_AS_FIELD_NAME]"
    rejected(typeCheckErrors("quoted[KeywordField]"), condition, "class")
    rejected(typeCheckErrors("mirror[KeywordField]"), condition, "class")
    rejected(typeCheckErrors("quoted[DigitField]"), condition, "1st")
    rejected(typeCheckErrors("mirror[DigitField]"), condition, "1st")
  }

  test("a class with 254 fields, the most a JVM constructor takes") {
    val names = List.tabulate(254)(i => s"f$i")
    forms[Fields254].foreach { enc =>
      assert(enc.dataType.asInstanceOf[StructType].fieldNames.toList === names)
    }
  }
}

enum Direction { case North, South }
enum JavaStyle extends java.lang.Enum[JavaStyle] { case A, B }
sealed trait Switch
case object On extends Switch
case object Off extends Switch
enum Figure {
  case Circle(r: Double)
  case Square(s: Double)
}
case class Loop(v: Int, next: Seq[Loop])
// format: off
type Tuple23 = (Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int,
  Int, Int, Int, Int, Int, Int)
// format: on
type NamedPair = (name: String, age: Int)
case class KeywordField(`class`: Int)
case class DigitField(`1st`: Int)
// format: off
case class Fields254(
  f0: Int, f1: Int, f2: Int, f3: Int, f4: Int, f5: Int, f6: Int, f7: Int,
  f8: Int, f9: Int, f10: Int, f11: Int, f12: Int, f13: Int, f14: Int, f15: Int,
  f16: Int, f17: Int, f18: Int, f19: Int, f20: Int, f21: Int, f22: Int, f23: Int,
  f24: Int, f25: Int, f26: Int, f27: Int, f28: Int, f29: Int, f30: Int, f31: Int,
  f32: Int, f33: Int, f34: Int, f35: Int, f36: Int, f37: Int, f38: Int, f39: Int,
  f40: Int, f41: Int, f42: Int, f43: Int, f44: Int, f45: Int, f46: Int, f47: Int,
  f48: Int, f49: Int, f50: Int, f51: Int, f52: Int, f53: Int, f54: Int, f55: Int,
  f56: Int, f57: Int, f58: Int, f59: Int, f60: Int, f61: Int, f62: Int, f63: Int,
  f64: Int, f65: Int, f66: Int, f67: Int, f68: Int, f69: Int, f70: Int, f71: Int,
  f72: Int, f73: Int, f74: Int, f75: Int, f76: Int, f77: Int, f78: Int, f79: Int,
  f80: Int, f81: Int, f82: Int, f83: Int, f84: Int, f85: Int, f86: Int, f87: Int,
  f88: Int, f89: Int, f90: Int, f91: Int, f92: Int, f93: Int, f94: Int, f95: Int,
  f96: Int, f97: Int, f98: Int, f99: Int, f100: Int, f101: Int, f102: Int, f103: Int,
  f104: Int, f105: Int, f106: Int, f107: Int, f108: Int, f109: Int, f110: Int, f111: Int,
  f112: Int, f113: Int, f114: Int, f115: Int, f116: Int, f117: Int, f118: Int, f119: Int,
  f120: Int, f121: Int, f122: Int, f123: Int, f124: Int, f125: Int, f126: Int, f127: Int,
  f128: Int, f129: Int, f130: Int, f131: Int, f132: Int, f133: Int, f134: Int, f135: Int,
  f136: Int, f137: Int, f138: Int, f139: Int, f140: Int, f141: Int, f142: Int, f143: Int,
  f144: Int, f145: Int, f146: Int, f147: Int, f148: Int, f149: Int, f150: Int, f151: Int,
  f152: Int, f153: Int, f154: Int, f155: Int, f156: Int, f157: Int, f158: Int, f159: Int,
  f160: Int, f161: Int, f162: Int, f163: Int, f164: Int, f165: Int, f166: Int, f167: Int,
  f168: Int, f169: Int, f170: Int, f171: Int, f172: Int, f173: Int, f174: Int, f175: Int,
  f176: Int, f177: Int, f178: Int, f179: Int, f180: Int, f181: Int, f182: Int, f183: Int,
  f184: Int, f185: Int, f186: Int, f187: Int, f188: Int, f189: Int, f190: Int, f191: Int,
  f192: Int, f193: Int, f194: Int, f195: Int, f196: Int, f197: Int, f198: Int, f199: Int,
  f200: Int, f201: Int, f202: Int, f203: Int, f204: Int, f205: Int, f206: Int, f207: Int,
  f208: Int, f209: Int, f210: Int, f211: Int, f212: Int, f213: Int, f214: Int, f215: Int,
  f216: Int, f217: Int, f218: Int, f219: Int, f220: Int, f221: Int, f222: Int, f223: Int,
  f224: Int, f225: Int, f226: Int, f227: Int, f228: Int, f229: Int, f230: Int, f231: Int,
  f232: Int, f233: Int, f234: Int, f235: Int, f236: Int, f237: Int, f238: Int, f239: Int,
  f240: Int, f241: Int, f242: Int, f243: Int, f244: Int, f245: Int, f246: Int, f247: Int,
  f248: Int, f249: Int, f250: Int, f251: Int, f252: Int, f253: Int)
// format: on
