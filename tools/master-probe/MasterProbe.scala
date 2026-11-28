//> using scala 3.8.1
//> using repository https://repository.apache.org/content/repositories/snapshots
//> using dep org.apache.spark:spark-sql_2.13:5.0.0-SNAPSHOT
//> using dep org.apache.spark:spark-catalyst_2.13:5.0.0-SNAPSHOT
//> using file ../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/AgnosticDerivation.scala
//> using file ../../encoder-spark/src/main/scala/protocatalyst/encoder/spark/QuotedAgnosticDerivation.scala
//> using file ../../encoder-spark/src/test/scala/protocatalyst/encoder/spark/ParityCorpus.scala
//> using file ../../encoder-spark/src/test/scala/protocatalyst/encoder/spark/ParitySamples.scala
//> using javaOpt --add-opens=java.base/java.lang=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.lang.reflect=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.io=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.net=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.nio=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.util=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.util.concurrent=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/sun.nio.cs=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/sun.security.action=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/sun.util.calendar=ALL-UNNAMED
//> using javaOpt --add-opens=java.base/sun.nio.fs=ALL-UNNAMED
//> using javaOpt -Djdk.reflect.useDirectMethodHandle=false

import org.apache.spark.sql.{Encoder, SparkSession}
import org.apache.spark.sql.catalyst.encoders.{AgnosticEncoder, AgnosticEncoders, ExpressionEncoder}

import protocatalyst.encoder.spark.*
import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder as mirror, given}
import protocatalyst.encoder.spark.QuotedAgnosticDerivation.deriveAgnosticEncoder as quoted

case class Row3(id: Int, name: String, amount: Long, price: BigDecimal, day: java.time.LocalDate)
case class Tag(name: String, label: String)
case class Clock(id: Int, at: java.time.LocalTime)

/** Does a Scala 3 driver work against Spark master (5.0.0-SNAPSHOT) with NO local patch, and do both
  * drop-in derivations still match Spark 4.1.2's reflective goldens there?
  *
  * Run from the repository root (the goldens are read by repo-relative path):
  * `scala-cli run tools/master-probe`. The derivation files and the parity corpus are compiled from
  * their real locations (`//> using file`), never copied.
  */
object MasterProbe:
  private var failures = List.empty[String]
  private def check(what: String)(ok: => Boolean): Unit =
    val passed: Boolean =
      try ok
      catch
        case t: Throwable =>
          println(s"PROBE   $what threw ${t.getClass.getName}: ${t.getMessage}")
          false
    if !passed then failures ::= what

  def main(args: Array[String]): Unit =
    println(s"PROBE spark-sql on classpath: ${classOf[SparkSession].getPackage}")

    // Step 1 — parity on master, no session: for every corpus sample and every drop-in form that
    // derives it, the structural dump, the UnsafeRow bytes, and a deserialize→reserialize round
    // trip must equal the goldens Spark 4.1.2's reflective encoderFor produced.
    var checks = 0
    for s <- ParitySamples.all; (form, enc) <- s.encoders do
      s.structuralGolden.foreach: g =>
        checks += 1
        check(s"$form ${s.name} structure")(
          ParityCanonical.canonical(enc) == ParityCanonical.golden(g)
        )
      checks += 2
      val golden = ParitySamples.rowGolden(s.name)
      check(s"$form ${s.name} bytes")(ParitySamples.rowHex(enc, s.value) == golden)
      check(s"$form ${s.name} round-trip")(ParitySamples.roundTripHex(enc, s.value) == golden)
    println(
      s"PROBE parity: ${ParitySamples.all.size} samples, $checks checks, " +
        s"${failures.size} failed${failures.reverse.mkString(" [", ", ", "]")}"
    )

    // Scala-3-only shapes (no Spark golden): enums and sealed case objects through both forms.
    def rt[T](enc: AgnosticEncoder[T], v: T): T =
      val e = ExpressionEncoder(enc).resolveAndBind()
      e.createDeserializer()(e.createSerializer()(v))
    for (form, enc) <- List("mirror" -> mirror[Painted], "quoted" -> quoted[Painted]) do
      check(s"$form Painted round-trip")(rt(enc, Painted(1, Color.Blue)) == Painted(1, Color.Blue))
    for (form, enc) <- List("mirror" -> mirror[Card], "quoted" -> quoted[Card]) do
      check(s"$form Card round-trip")(rt(enc, Card(10, Spades)) == Card(10, Spades))

    // LocalTime: both forms must emit master's own default leaf (`DEFAULT_LOCAL_TIME_ENCODER`, a
    // `LocalTimeEncoder(precision)` there; a case object on 4.1.2). Executed in step 3.
    val clocks = List("mirror" -> mirror[Clock], "quoted" -> quoted[Clock])
    for (form, enc) <- clocks do
      check(s"$form LocalTime leaf = DEFAULT_LOCAL_TIME_ENCODER")(
        enc.asInstanceOf[AgnosticEncoders.ProductEncoder[?]].fields(1).enc ==
          AgnosticEncoders.DEFAULT_LOCAL_TIME_ENCODER
      )

    // Step 2 — a session through the stock entry point.
    val spark =
      try
        val s = SparkSession
          .builder()
          .master("local[2]")
          .appName("master-probe")
          .config("spark.ui.enabled", "false")
          // TIME is gated (internal, default off outside Spark's own tests); on for the LocalTime check.
          .config("spark.sql.timeType.enabled", "true")
          .getOrCreate()
        println(s"PROBE SparkSession OK: ${s.version} (${s.getClass.getName})")
        s
      catch
        case t: Throwable =>
          println(s"PROBE SparkSession FAILED ${t.getClass.getName}: ${t.getMessage}")
          throw t

    // Step 3 — typed Dataset workloads, once per drop-in form: filter/map, groupByKey/mapGroups,
    // joinWith, a nested/collection type, an enum field, and a parquet write/read.
    try
      val rows = Seq(
        Row3(1, "a", 10L, BigDecimal("1.50"), java.time.LocalDate.of(2026, 1, 1)),
        Row3(2, "b", 20L, BigDecimal("2.50"), java.time.LocalDate.of(2026, 2, 2)),
        Row3(3, "a", 30L, BigDecimal("3.50"), java.time.LocalDate.of(2026, 3, 3))
      )
      val deep = ParitySamples.byName("Deep").value.asInstanceOf[Deep]
      val tmp = java.nio.file.Files.createTempDirectory("master-probe")

      def workload(form: String)(
          r3: AgnosticEncoder[Row3],
          sl: AgnosticEncoder[(String, Long)],
          tg: AgnosticEncoder[Tag],
          j: AgnosticEncoder[(Row3, Tag)],
          dp: AgnosticEncoder[Deep],
          pt: AgnosticEncoder[Painted]
      ): Unit =
        given Encoder[Row3] = ExpressionEncoder(r3)
        given Encoder[(String, Long)] = ExpressionEncoder(sl)
        given Encoder[Tag] = ExpressionEncoder(tg)
        given Encoder[(Row3, Tag)] = ExpressionEncoder(j)
        given Encoder[Deep] = ExpressionEncoder(dp)
        given Encoder[Painted] = ExpressionEncoder(pt)
        given Encoder[String] = ExpressionEncoder(AgnosticEncoders.StringEncoder)

        val ds = spark.createDataset(rows)
        check(s"$form count")(ds.count() == 3)
        val fm = ds.filter(_.amount >= 20L).map(r => (r.name, r.amount)).collect().sortBy(_._2)
        check(s"$form filter+map")(fm.toList == List(("b", 20L), ("a", 30L)))
        val grouped =
          ds.groupByKey(_.name).mapGroups((k, it) => (k, it.map(_.amount).sum)).collect().sorted
        check(s"$form groupByKey+mapGroups")(grouped.toList == List(("a", 40L), ("b", 20L)))
        val tags = spark.createDataset(Seq(Tag("a", "alpha"), Tag("b", "beta")))
        val joined = ds.joinWith(tags, ds("name") === tags("name")).collect().sortBy(_._1.id)
        check(s"$form joinWith")(joined.map(_._2.label).toList == List("alpha", "beta", "alpha"))
        check(s"$form nested Deep")(spark.createDataset(Seq(deep)).collect().toList == List(deep))
        val painted = Seq(Painted(1, Color.Red), Painted(2, Color.Blue))
        check(s"$form enum field")(spark.createDataset(painted).collect().toList == painted)
        val path = tmp.resolve(form).toString
        ds.write.parquet(path)
        val back = spark.read.parquet(path).as[Row3].collect().sortBy(_.id).toList
        check(s"$form parquet write/read")(back == rows.toList)

      val clock = Clock(1, java.time.LocalTime.of(12, 34, 56, 789000000))
      for (form, enc) <- clocks do
        check(s"$form LocalTime round-trip")(rt(enc, clock) == clock)
        given Encoder[Clock] = ExpressionEncoder(enc)
        check(s"$form LocalTime Dataset")(spark.createDataset(Seq(clock)).collect().toList == List(clock))

      workload("mirror")(
        mirror[Row3],
        mirror[(String, Long)],
        mirror[Tag],
        mirror[(Row3, Tag)],
        mirror[Deep],
        mirror[Painted]
      )
      workload("quoted")(
        quoted[Row3],
        quoted[(String, Long)],
        quoted[Tag],
        quoted[(Row3, Tag)],
        quoted[Deep],
        quoted[Painted]
      )
      println("PROBE typed workloads (filter/map, groupByKey, joinWith, nested, enum, parquet) done")
    finally spark.stop()

    if failures.isEmpty then println("PROBE RESULT: SCALA 3 DRIVER WORKS END-TO-END, NO PATCH")
    else
      println(s"PROBE RESULT: ${failures.size} FAILED: ${failures.reverse.mkString(", ")}")
      sys.exit(1)
