package protocatalyst.encoder.spark

import java.nio.file.{Files, Paths}

import scala.deriving.Mirror

import munit.FunSuite
import org.apache.spark.sql.catalyst.encoders.AgnosticEncoder

import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.ParitySamples.{byName, rowGolden, rowHex, roundTripHex}

/** Byte-level parity: the `UnsafeRow` that Spark's own serializer writes from each compile-time
  * derived `AgnosticEncoder` is **byte-identical** to the one it writes from Spark's reflective
  * `encoderFor` (golden `rows/<name>.row`, generated on Scala 2.13 by `AgnosticParityFixtures`).
  *
  * This is the behavioral counterpart of the structural goldens: the canonical dump compares the
  * encoder *description*; this compares what Spark's codegen actually emits from it. The values and
  * the drop-in encoders come from `ParitySamples` (shared with `tools/master-probe`); the repo's
  * two-layer bridge is checked on the original corpus here.
  */
class RowBytesParitySpec extends FunSuite:

  test("every golden row has a sample, and vice versa"):
    val dir = Paths.get("encoder-spark/src/test/resources/agnostic-parity/rows")
    val files = Files.list(dir).toArray.map(_.toString).toList
    val goldens = files.map(f => Paths.get(f).getFileName.toString.stripSuffix(".row")).toSet
    assertEquals(goldens, ParitySamples.all.map(_.name).toSet)

  test("bytes: drop-in derivations (Mirror and quoted) on the whole corpus"):
    for s <- ParitySamples.all; (label, enc) <- s.encoders do
      assertEquals(rowHex(enc, s.value), rowGolden(s.name), s"$label: ${s.name}")

  test("bytes: deserialize then reserialize gives the golden row again"):
    for s <- ParitySamples.all; (label, enc) <- s.encoders do
      assertEquals(roundTripHex(enc, s.value), rowGolden(s.name), s"$label: ${s.name}")

  private inline def bridge[T](using Mirror.Of[T]): AgnosticEncoder[T] =
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[T])

  test("bytes: the two-layer bridge on the original corpus"):
    val bridged: List[(String, AgnosticEncoder[?])] = List(
      "Person" -> bridge[Person],
      "Primitives" -> bridge[Primitives],
      "Boxed" -> bridge[Boxed],
      "BoxedNull" -> bridge[Boxed],
      "Scalars" -> bridge[Scalars],
      "Temporal" -> bridge[Temporal],
      "Opts" -> bridge[Opts],
      "OptsNone" -> bridge[Opts],
      "Colls" -> bridge[Colls],
      "Maps" -> bridge[Maps],
      "Nested" -> bridge[Nested],
      "Wrapped" -> bridge[Wrapped],
      "Deep" -> bridge[Deep],
      "Tuple3" -> bridge[(Int, String, Double)],
      "HasTuple" -> bridge[HasTuple],
      "HasTupleCC" -> bridge[HasTupleCC]
    )
    for (name, enc) <- bridged do
      assertEquals(rowHex(enc, byName(name).value), rowGolden(name), s"bridge: $name")

end RowBytesParitySpec
