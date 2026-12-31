package protocatalyst.encoder.spark

import scala.sys.process.*

import munit.FunSuite

/** `tools/spark-master/derivation.patch` turns both derivations into the version for Spark master.
  * An edit to either file can break it, and nothing else in this build would notice.
  */
class MasterPatchSpec extends FunSuite:

  test("tools/spark-master/derivation.patch applies to both derivations"):
    val output = new StringBuilder
    val log = ProcessLogger(line => output.append(line).append('\n'))
    val exit = Seq("git", "apply", "--check", "tools/spark-master/derivation.patch").!(log)
    assertEquals(exit, 0, output.toString)
