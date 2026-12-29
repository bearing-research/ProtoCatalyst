package org.apache.spark.sql.protocatalyst

import org.apache.spark.sql.catalyst.util.{ArrayData, GenericArrayData}
import org.apache.spark.sql.types.{ArrayType, DataType, DoubleType, UserDefinedType}

/** The shape of MLlib's `Vector` and `Matrix`: a sealed trait under `org.apache.spark`, not
  * annotated, whose UDT is known only to `UDTRegistration`.
  */
sealed trait SealedVector
final case class DenseSealedVector(value: Double) extends SealedVector
object SealedVector:
  def of(value: Double): SealedVector = DenseSealedVector(value)

class SealedVectorUDT extends UserDefinedType[SealedVector]:
  def sqlType: DataType = ArrayType(DoubleType, containsNull = false)
  def serialize(v: SealedVector): Any = v match
    case DenseSealedVector(x) => new GenericArrayData(Array[Any](x))
  def deserialize(datum: Any): SealedVector =
    DenseSealedVector(datum.asInstanceOf[ArrayData].getDouble(0))
  def userClass: Class[SealedVector] = classOf[SealedVector]
