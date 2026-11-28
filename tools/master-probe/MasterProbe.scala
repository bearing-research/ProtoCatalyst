//> using scala 3.8.1
//> using repository https://repository.apache.org/content/repositories/snapshots
//> using dep org.apache.spark:spark-sql_2.13:5.0.0-SNAPSHOT
//> using dep org.apache.spark:spark-catalyst_2.13:5.0.0-SNAPSHOT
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
import org.apache.spark.sql.catalyst.encoders.ExpressionEncoder

import protocatalyst.encoder.spark.AgnosticDerivation.{deriveAgnosticEncoder, given}

case class Row3(id: Int, name: String, amount: Long, price: BigDecimal, day: java.time.LocalDate)

/** Does a Scala 3 driver work against Spark master (5.0.0-SNAPSHOT) with NO local patch? */
object MasterProbe:
  def main(args: Array[String]): Unit =
    println(s"PROBE spark-sql on classpath: ${classOf[SparkSession].getPackage}")

    // Step 1: does the drop-in still derive against 5.0.0's encoder API? (compile-time question,
    // answered by this file compiling at all; this forces the runtime construction too)
    val enc: Encoder[Row3] = ExpressionEncoder(deriveAgnosticEncoder[Row3])
    println(s"PROBE derived encoder OK: ${enc.schema.catalogString}")

    // Step 2: can we get a session through the stock entry point?
    val spark =
      try
        val s = SparkSession.builder()
          .master("local[2]").appName("master-probe")
          .config("spark.ui.enabled", "false")
          .getOrCreate()
        println(s"PROBE SparkSession OK: ${s.version} (${s.getClass.getName})")
        s
      catch
        case t: Throwable =>
          println(s"PROBE SparkSession FAILED ${t.getClass.getName}: ${t.getMessage}")
          throw t

    try
      given Encoder[Row3] = enc
      given Encoder[(String, Long)] = ExpressionEncoder(deriveAgnosticEncoder[(String, Long)])

      val rows = Seq(
        Row3(1, "a", 10L, BigDecimal("1.50"), java.time.LocalDate.of(2026, 1, 1)),
        Row3(2, "b", 20L, BigDecimal("2.50"), java.time.LocalDate.of(2026, 2, 2)),
        Row3(3, "a", 30L, BigDecimal("3.50"), java.time.LocalDate.of(2026, 3, 3))
      )
      val ds = spark.createDataset(rows)
      println(s"PROBE count = ${ds.count()}")

      val out = ds.filter(_.amount >= 20L).map(r => (r.name, r.amount)).collect().sortBy(_._2)
      println(s"PROBE typed filter+map+collect = ${out.toList}")

      val back = ds.collect().toList
      println(s"PROBE full round-trip = ${back.head}")
      println("PROBE RESULT: SCALA 3 DRIVER WORKS END-TO-END, NO PATCH")
    finally spark.stop()
