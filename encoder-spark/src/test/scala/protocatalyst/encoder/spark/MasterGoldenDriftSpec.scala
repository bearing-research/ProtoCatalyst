package protocatalyst.encoder.spark

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import munit.FunSuite

/** The two golden sets side by side: Spark 4.1.2's reflective `encoderFor` (`agnostic-parity/`)
  * against Spark master's (`agnostic-parity-master/`, written by `tools/master-goldens`). Every
  * difference between them must be listed in `knownDrift` with its cause, so regenerating the
  * master set from a newer nightly turns any change in master's reflective derivation into a
  * failing test here rather than a silent golden update.
  *
  * This suite runs on 4.1.2 and compares files only. That the drop-ins match the master set *on
  * master* is checked by `tools/master-probe`.
  */
class MasterGoldenDriftSpec extends FunSuite:

  /** Golden file (relative to its set) → why master's differs from 4.1.2's. */
  private val knownDrift: Map[String, String] = Map(
    "Timed.agnostic" -> "master made LocalTimeEncoder a case class: LocalTimeEncoder(precision)"
  )

  private def goldenFiles(root: String): Set[String] =
    val dir = Paths.get(root)
    val stream = Files.walk(dir)
    try
      stream.iterator.asScala
        .filter(Files.isRegularFile(_))
        .map(p => dir.relativize(p).toString)
        .filterNot(_ == "SPARK_BUILD.txt")
        .toSet
    finally stream.close()

  private def bytes(root: String, f: String): Seq[Byte] =
    Files.readAllBytes(Path.of(root, f)).toSeq

  test("both golden sets cover the same corpus"):
    assertEquals(goldenFiles(ParityGoldens.master), goldenFiles(ParityGoldens.spark412))

  test("master's reflective encoderFor matches 4.1.2's, except the documented drift"):
    val differing = goldenFiles(ParityGoldens.spark412).filter: f =>
      bytes(ParityGoldens.spark412, f) != bytes(ParityGoldens.master, f)
    assertEquals(differing, knownDrift.keySet)

  test("each golden set records the Spark build it came from"):
    val (old, master) =
      (ParityGoldens.build(ParityGoldens.spark412), ParityGoldens.build(ParityGoldens.master))
    assertEquals(old.get("version"), Some("4.1.2"))
    assertEquals(master.get("branch"), Some("master"))
    for b <- List(old, master) do assert(b.get("revision").exists(_.matches("[0-9a-f]{40}")), b)

end MasterGoldenDriftSpec
