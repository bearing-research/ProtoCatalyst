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

import java.util.UUID

import org.apache.spark.sql.catalyst.encoders.AgnosticDerivation.{
  deriveAgnosticEncoder => mirror,
  given
}
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoders._
import org.apache.spark.sql.catalyst.encoders.QuotedAgnosticDerivation.{
  deriveAgnosticEncoder => quoted
}
import org.apache.spark.sql.catalyst.expressions.CodegenObjectFactoryMode
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types._
import org.apache.spark.unsafe.types.UTF8String
import org.scalatest.funsuite.AnyFunSuite

/** The types that Spark master has and 4.3.0 does not: UUID and FILE. It needs both derivations with
  * `derivation.patch` applied (see `README.md`).
  */
class MasterTypesSuite extends AnyFunSuite {

  private val uuidOn = SQLConf.UUID_TYPE_ENABLED.key -> "true"
  private val uuidOff = SQLConf.UUID_TYPE_ENABLED.key -> "false"
  private val fileOn = SQLConf.FILE_TYPE_ENABLED.key -> "true"

  private def withConf[A](entries: (String, String)*)(body: => A): A = {
    val conf = new SQLConf
    entries.foreach { case (k, v) => conf.setConfString(k, v) }
    SQLConf.withExistingConf(conf)(body)
  }

  private inline def forms[T]: Seq[() => AgnosticEncoder[T]] = Seq(() => quoted[T], () => mirror[T])

  private def roundTrip[T](forms: Seq[() => AgnosticEncoder[T]], value: T): Unit =
    for {
      form <- forms
      mode <- Seq(CodegenObjectFactoryMode.CODEGEN_ONLY, CodegenObjectFactoryMode.NO_CODEGEN)
    } withConf(uuidOn, fileOn, SQLConf.CODEGEN_FACTORY_MODE.key -> mode.toString) {
      val enc = ExpressionEncoder(form())
      val row = enc.createSerializer().apply(value)
      assert(enc.resolveAndBind().createDeserializer().apply(row) == value)
    }

  private val id = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
  private val full = new FileRef("s3://bucket/dir/doc.pdf", 10L, 2048L, "application/pdf", "MD5:abc")
  private val uriOnly = new FileRef("/data/b.txt", null, null, null, null)

  test("the encoders Spark uses") {
    withConf(uuidOn) {
      forms[UUID].foreach(f => assert(f() === UuidEncoder))
      forms[Option[UUID]].foreach(f => assert(f() === OptionEncoder(UuidEncoder)))
      forms[FileRef].foreach(f => assert(f() === FileRefEncoder()))
      forms[Seq[FileRef]].foreach { f =>
        assert(f().dataType === ArrayType(FileType(FileTypeMode.UNKNOWN), containsNull = true))
      }
    }
  }

  test("UUID round-trips") {
    roundTrip(forms[UUID], id)
    roundTrip(forms[UuidFields], UuidFields(id, Some(id), Seq(id, null), Map(id -> id)))
    roundTrip(forms[UuidFields], UuidFields(null, None, Nil, Map.empty))
  }

  test("FILE round-trips") {
    roundTrip(forms[FileRef], full)
    val fields = FileFields(full, Some(uriOnly), Seq(full, null), Map("a" -> uriOnly))
    roundTrip(forms[FileFields], fields)
    roundTrip(forms[FileFields], FileFields(null, None, Nil, Map.empty))
  }

  test("the UUID conf is read at each derivation, and without it UUID has no encoder") {
    def rejected(): Unit = withConf(uuidOff) {
      forms[UUID].foreach { f =>
        val e = intercept[UnsupportedOperationException](f())
        assert(e.getMessage.contains("[ENCODER_NOT_FOUND]"))
      }
    }
    rejected()
    withConf(uuidOn)(forms[UUID].foreach(f => assert(f() === UuidEncoder)))
    rejected()
  }

  test("a UDT registered for UUID wins, with the conf on or off") {
    val name = classOf[UUID].getName
    val udtMap = UDTRegistration.getClass.getDeclaredMethod("udtMap")
    udtMap.setAccessible(true)
    val registry =
      udtMap.invoke(UDTRegistration).asInstanceOf[scala.collection.mutable.Map[String, String]]
    UDTRegistration.register(name, classOf[UuidAsStringUDT].getName)
    try {
      Seq(uuidOn, uuidOff).foreach { conf =>
        withConf(conf)(forms[UUID].foreach(f => assert(f().isInstanceOf[UDTEncoder[?]])))
      }
    } finally registry -= name // The registry is global, and has no way to unregister.
  }
}

case class UuidFields(id: UUID, optional: Option[UUID], ids: Seq[UUID], map: Map[UUID, UUID])
case class FileFields(
    file: FileRef,
    optional: Option[FileRef],
    files: Seq[FileRef],
    map: Map[String, FileRef]
)

class UuidAsStringUDT extends UserDefinedType[UUID] {
  override def sqlType: DataType = StringType
  override def userClass: Class[UUID] = classOf[UUID]
  override def serialize(id: UUID): Any = UTF8String.fromString(id.toString)
  override def deserialize(datum: Any): UUID = UUID.fromString(datum.toString)
}
