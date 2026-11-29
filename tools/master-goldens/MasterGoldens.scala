//> using scala 2.13.18
//> using repository https://repository.apache.org/content/repositories/snapshots
//> using dep org.apache.spark:spark-sql_2.13:5.0.0-SNAPSHOT
//> using dep org.apache.spark:spark-catalyst_2.13:5.0.0-SNAPSHOT
//> using dep org.scala-lang:scala-reflect:2.13.18
//> using file ../../benchmark-spark/src/main/scala/org/apache/spark/sql/protocatalyst/AgnosticParityFixtures.scala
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
//> using mainClass org.apache.spark.sql.protocatalyst.AgnosticParityFixtures

// Spark master's reflective `encoderFor` as the parity oracle. This compiles the release golden
// generator (`AgnosticParityFixtures.scala`, unchanged, from its real location) on Scala 2.13
// against the latest master snapshot and writes the master golden set. Run from the repository
// root:
//
//   scala-cli run tools/master-goldens -- encoder-spark/src/test/resources/agnostic-parity-master
//
// The snapshot floats; `SPARK_BUILD.txt` in the output records the master commit it came from.
// See README.md.
