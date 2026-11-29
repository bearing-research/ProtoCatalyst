package protocatalyst.encoder.spark

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import munit.FunSuite

/** The two golden sets side by side: the Spark release the build uses (`agnostic-parity/`) against
  * Spark master (`agnostic-parity-master/`, written by `tools/master-goldens`), both from Spark's
  * own reflective `encoderFor`. Every difference between them must be listed in `knownDrift` with
  * its cause, so regenerating either set (a newer nightly, a release bump) turns any change in
  * Spark's reflective derivation into a failing test rather than a silent golden update.
  *
  * This suite compares files only. That the drop-ins match the release set is checked by the other
  * parity specs here; that they match the master set *on master*, by `tools/master-probe`.
  */
class MasterGoldenDriftSpec extends FunSuite:

  /** Golden file (relative to its set) → why master's differs from the release's. Empty: 4.3.0 and
    * master `d1286ba2` agree on the whole corpus. (4.1.2 → 4.3.0 changed one: `Timed.agnostic`,
    * `LocalTimeEncoder` became `LocalTimeEncoder(precision)`.)
    */
  private val knownDrift: Map[String, String] = Map.empty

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
    assertEquals(goldenFiles(ParityGoldens.master), goldenFiles(ParityGoldens.release))

  test("master's reflective encoderFor matches the release's, except the documented drift"):
    val differing = goldenFiles(ParityGoldens.release).filter: f =>
      bytes(ParityGoldens.release, f) != bytes(ParityGoldens.master, f)
    assertEquals(differing, knownDrift.keySet)

  test("the release set came from the Spark on this classpath; the master set from master"):
    val release = ParityGoldens.build(ParityGoldens.release)
    val master = ParityGoldens.build(ParityGoldens.master)
    assertEquals(release.get("version"), Some(org.apache.spark.SPARK_VERSION))
    assertEquals(master.get("branch"), Some("master"))
    for b <- List(release, master) do assert(b.get("revision").exists(_.matches("[0-9a-f]{40}")), b)

end MasterGoldenDriftSpec
