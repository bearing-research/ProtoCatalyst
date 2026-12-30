import munit.FunSuite
import org.apache.spark.sql.types.{DataType, DoubleType, UDTRegistration, UserDefinedType}

import protocatalyst.encoder.spark.{AgnosticDerivation, QuotedAgnosticDerivation}
import protocatalyst.encoder.spark.ParityCanonical.canonical

/** A class in the empty package: its name in `UDTRegistration` has no package part. */
case class Unpackaged(a: Double)
class UnpackagedUDT extends UserDefinedType[Unpackaged]:
  def sqlType: DataType = DoubleType
  def serialize(v: Unpackaged): Any = v.a
  def deserialize(datum: Any): Unpackaged = Unpackaged(datum.asInstanceOf[Double])
  def userClass: Class[Unpackaged] = classOf[Unpackaged]

class EmptyPackageSpec extends FunSuite:
  test("a registered class in the empty package derives as its UDT, in both forms"):
    import AgnosticDerivation.given
    UDTRegistration.register(classOf[Unpackaged].getName, classOf[UnpackagedUDT].getName)
    assertEquals(
      canonical(QuotedAgnosticDerivation.deriveAgnosticEncoder[Unpackaged]),
      "UDT[UnpackagedUDT]"
    )
    assertEquals(
      canonical(AgnosticDerivation.deriveAgnosticEncoder[Unpackaged]),
      "UDT[UnpackagedUDT]"
    )
