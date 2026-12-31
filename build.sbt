ThisBuild / organization := "io.protocatalyst"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / scalaVersion := "3.9.0"

// The Spark release everything here compiles, tests and benchmarks against: the latest release on
// Maven Central. Spark master is covered separately (tools/master-probe, tools/master-goldens).
val sparkVersion = "4.3.0"
// That release's own Scala 2.13 and Arrow (spark-parent's `scala.version` / `arrow.version`).
val scala213 = "2.13.18"
val arrowVersion = "19.0.0"
// semanticdb-scalac for that Scala 2.13 (sbt-scalafix's own default, 4.13.1.1, predates 2.13.18).
val semanticdb213 = "4.17.4"

// Common settings for all modules
lazy val commonSettings = Seq(
  scalacOptions ++= Seq(
    "-deprecation",
    "-feature",
    "-unchecked",
    "-Wunused:imports", // Required for Scalafix OrganizeImports rule
    "-Werror"
  ),
  // Enable SemanticDB for Scalafix
  semanticdbEnabled := true,
  semanticdbVersion := scalafixSemanticdb.revision,
  libraryDependencies += "org.scalameta" %% "munit" % "1.2.2" % Test,
  testFrameworks += new TestFramework("munit.Framework")
)

// Root project (aggregates all modules)
// Note: spark module excluded until Spark 4.0 Scala 3 artifacts are published
lazy val root = project
  .in(file("."))
  .aggregate(proto, core, encoder, arrow, executor, query, sqlParser, benchmarks, benchmarkSpark, sparkCatalyst, encoderSpark, dropInGuard, mlCore, mlQuery)
  .settings(
    name := "protocatalyst",
    publish / skip := true
  )

// Protobuf schema module (Java-only) — shared between Scala 3 and Scala 2.13 modules
lazy val proto = project
  .in(file("proto"))
  .settings(
    name := "protocatalyst-proto",
    crossPaths := false,
    autoScalaLibrary := false,
    libraryDependencies += "com.google.protobuf" % "protobuf-java" % "4.29.3",
    Compile / PB.targets := Seq(
      PB.gens.java -> (Compile / sourceManaged).value
    )
  )

// Core module: types, schema, IR
lazy val core = project
  .in(file("core"))
  .dependsOn(proto, mlCore)
  .settings(
    name := "protocatalyst-core",
    commonSettings,
    libraryDependencies ++= Seq(
      "com.lihaoyi" %% "upickle" % "4.1.0"
    )
  )

// Encoder module: compile-time encoder derivation
lazy val encoder = project
  .in(file("encoder"))
  .dependsOn(core)
  .settings(
    name := "protocatalyst-encoder",
    commonSettings,
    libraryDependencies ++= Seq(
      // Optional serialization backends for TransformingEncoder
      "com.esotericsoftware" % "kryo" % "5.6.0",
      "org.apache.fury" % "fury-core" % "0.10.1",
      "org.apache.fury" %% "fury-scala" % "0.10.1"
    ),
    // Fury needs access to internal JVM modules for code generation
    Test / javaOptions ++= Seq(
      "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED"
    ),
    Test / fork := true
  )

// Arrow integration module: compile-time Arrow columnar format support
lazy val arrow = project
  .in(file("arrow"))
  .dependsOn(core, encoder)
  .settings(
    name := "protocatalyst-arrow",
    commonSettings,
    libraryDependencies ++= Seq(
      "org.apache.arrow" % "arrow-memory-core" % arrowVersion,
      "org.apache.arrow" % "arrow-memory-unsafe" % arrowVersion,
      "org.apache.arrow" % "arrow-vector" % arrowVersion,
      // Parquet I/O (uses LocalInputFile/LocalOutputFile + PlainParquetConfiguration, no Hadoop in our code)
      "org.apache.parquet" % "parquet-hadoop" % "1.17.0",
      // Hadoop runtime deps required internally by parquet-hadoop's CodecFactory
      "org.apache.hadoop" % "hadoop-common" % "3.4.1" excludeAll (
        ExclusionRule(organization = "org.eclipse.jetty"),
        ExclusionRule(organization = "org.apache.curator"),
        ExclusionRule(organization = "org.apache.zookeeper"),
        ExclusionRule(organization = "com.sun.jersey"),
        ExclusionRule(organization = "javax.servlet"),
        ExclusionRule(organization = "io.netty")
      ),
      "org.apache.hadoop" % "hadoop-mapreduce-client-core" % "3.4.1" excludeAll (
        ExclusionRule(organization = "org.eclipse.jetty"),
        ExclusionRule(organization = "org.apache.curator"),
        ExclusionRule(organization = "io.netty")
      )
    ),
    // Arrow needs access to internal JVM modules for off-heap memory
    Test / javaOptions ++= Seq(
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    Test / fork := true
  )

// Executor module: standalone query execution engine (Arrow-based, no Spark dependency)
lazy val executor = project
  .in(file("executor"))
  .dependsOn(core, arrow, sqlParser % Test)
  .settings(
    name := "protocatalyst-executor",
    commonSettings,
    libraryDependencies ++= Seq(
      // ADBC Core API
      "org.apache.arrow.adbc" % "adbc-core" % "0.23.0",
      // ADBC Driver Manager
      "org.apache.arrow.adbc" % "adbc-driver-manager" % "0.23.0",
      // ADBC Flight SQL Driver (connects to DataFusion Flight SQL server)
      "org.apache.arrow.adbc" % "adbc-driver-flight-sql" % "0.23.0"
    ),
    Test / javaOptions ++= Seq(
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    Test / fork := true
  )

// SQL Parser module: compile-time SQL parsing
lazy val sqlParser = project
  .in(file("sql-parser"))
  .dependsOn(core, encoder)
  .settings(
    name := "protocatalyst-sql-parser",
    commonSettings,
    libraryDependencies ++= Seq(
      // JSQLParser for validation testing against a reference SQL parser
      "com.github.jsqlparser" % "jsqlparser" % "5.0" % Test
    )
  )

// Query module: compiled query artifacts
lazy val query = project
  .in(file("query"))
  .dependsOn(core, encoder, sqlParser)
  .settings(
    name := "protocatalyst-query",
    commonSettings
  )


// Benchmarks module (Scala 3) - JMH benchmarks for ProtoCatalyst encoders
lazy val benchmarks = project
  .in(file("benchmarks"))
  .dependsOn(core, encoder, arrow, encoderSpark)
  .enablePlugins(JmhPlugin)
  .settings(
    name := "protocatalyst-benchmarks",
    commonSettings,
    publish / skip := true,
    // Fury and Arrow need access to internal JVM modules
    Jmh / javaOptions ++= Seq(
      "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    Jmh / fork := true,
    // TPC-H benchmarks load data/tpch/<sf>/*.tbl from project root.
    Jmh / baseDirectory := (ThisBuild / baseDirectory).value
  )

// Benchmark Spark comparison module (Scala 2.13) - Compare with Spark's ExpressionEncoder
// Note: This module is standalone (no dependency on Scala 3 modules) to avoid version conflicts
lazy val benchmarkSpark = project
  .in(file("benchmark-spark"))
  .enablePlugins(JmhPlugin)
  .settings(
    name := "protocatalyst-benchmark-spark",
    scalaVersion := scala213,
    publish / skip := true,
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Wunused:imports" // Required for Scalafix OrganizeImports
      // Note: -Werror removed for Scala 2.13 compatibility with Spark
    ),
    // Enable SemanticDB for Scalafix
    semanticdbEnabled := true,
    semanticdbVersion := semanticdb213,
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-sql" % sparkVersion,
      "org.apache.spark" %% "spark-catalyst" % sparkVersion,
      "org.scala-lang" % "scala-reflect" % scala213,  // Required for TypeTag
      // Arrow dependencies for Arrow benchmarks (aligned with Spark's own Arrow)
      "org.apache.arrow" % "arrow-memory-core" % arrowVersion,
      "org.apache.arrow" % "arrow-memory-unsafe" % arrowVersion,
      "org.apache.arrow" % "arrow-memory-netty" % arrowVersion,
      "org.apache.arrow" % "arrow-vector" % arrowVersion,
      // Spark Connect's ArrowSerializer/ArrowDeserializer — reference impl for parity fixtures
      "org.apache.spark" %% "spark-connect-common" % sparkVersion
    ),
    Jmh / javaOptions ++= Seq(
      "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    Jmh / fork := true,
    // TPC-H benchmarks load data/tpch/<sf>/*.tbl from project root.
    Jmh / baseDirectory := (ThisBuild / baseDirectory).value,
    // Task to generate golden files for Spark parity testing
    // Run with: sbt "benchmarkSpark/runMain protocatalyst.benchmark.GoldenFileGenerator"
    // The fork cwd is the project root so relative paths to e.g. encoder-spark resolve.
    run / baseDirectory := (ThisBuild / baseDirectory).value,
    run / javaOptions ++= Seq(
      "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      // Spark catalyst's SparkDateTimeUtils reflects into sun.util.calendar.ZoneInfo on
      // JDK 17+; required for queries that touch date columns under whole-stage codegen.
      "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
      "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    run / fork := true
  )

// ML Core module: tensor IR, computation graph, optimizer
lazy val mlCore = project
  .in(file("ml-core"))
  .dependsOn(proto)
  .settings(
    name := "protocatalyst-ml-core",
    commonSettings,
    libraryDependencies += "com.jyuzawa" % "onnxruntime-cpu" % "1.23.2" % Test,
    Test / fork := true,
    Test / javaHome := Some(file("/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home")),
    Test / javaOptions += "--enable-native-access=ALL-UNNAMED"
  )

// ML Query module: typed tensor DSL and shape checking
lazy val mlQuery = project
  .in(file("ml-query"))
  .dependsOn(mlCore)
  .settings(
    name := "protocatalyst-ml-query",
    commonSettings
  )

// Encoder-Spark bridge module (Scala 3, uses Spark's Scala 2.13 jars via For3Use2_13).
// Provides UnsafeRowSerializer — compile-time Mirror-derived serializer that writes the same
// packed UnsafeRow byte layout Spark's whole-stage codegen produces. The apples-to-apples
// comparison target for the Phase A encoder benchmark. See docs/scala3-encoder/DESIGN.md §7.
lazy val encoderSpark = project
  .in(file("encoder-spark"))
  .dependsOn(core, encoder)
  .settings(
    name := "protocatalyst-encoder-spark",
    commonSettings,
    libraryDependencies ++= Seq(
      ("org.apache.spark" %% "spark-sql" % sparkVersion)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13"),
      ("org.apache.spark" %% "spark-catalyst" % sparkVersion)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13"),
      // Arrow path: macro emits Arrow Schema/Field/FieldVector usage directly, no Spark runtime dep
      "org.apache.arrow" % "arrow-memory-core" % arrowVersion,
      "org.apache.arrow" % "arrow-memory-netty" % arrowVersion,
      "org.apache.arrow" % "arrow-vector" % arrowVersion,
      // Spark's own test framework and version, for the suite written to move into Spark
      // (`DerivedEncoderSuite`)
      "org.scalatest" %% "scalatest" % "3.2.19" % Test
    ),
    Test / javaOptions ++= Seq(
      "--add-opens=java.base/sun.nio.fs=ALL-UNNAMED",
      "--add-opens=java.base/java.lang=ALL-UNNAMED",
      "--add-opens=java.base/java.util=ALL-UNNAMED",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
      // Spark's java.sql.Date/Timestamp conversions (SparkDateTimeUtils → sun.util.calendar.ZoneInfo);
      // Spark's launcher passes this too (JavaModuleOptions).
      "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED"
    ),
    Test / fork := true,
    // TpchDbgenIntegrationSpec reads data/tpch/<sf>/*.tbl with project-root-relative paths.
    Test / baseDirectory := (ThisBuild / baseDirectory).value,
    // Prepend the patched (Scala 2.13) ScalaReflection ahead of Spark's jars on the test classpath
    // so it shadows Spark's copy: FindConstructorFallbackSpec exercises its de-reflected
    // companion-`apply` fallback from this Scala 3 process. See spark-reflection-patch.
    Test / fullClasspath := {
      val patched = (sparkReflectionPatch / Compile / products).value.map(Attributed.blank)
      patched ++ (Test / fullClasspath).value
    }
  )

// Drop-in proof. `AgnosticDerivation.scala` is the file Spark would take verbatim (REPORT §11b,
// README "Migrating to Spark"), and `QuotedAgnosticDerivation.scala` is the alternative candidate
// (REPORT §11c). This module compiles a copy of each with ONLY its package line rewritten to Spark's
// own encoder package (a split package with the spark-catalyst jar), on a classpath that holds
// nothing but Spark and the Scala/JDK standard library — no ProtoCatalyst module. So any
// `protocatalyst.*` reference, qualified or not, breaks `sbt compile`: the "rename the package and it
// is encoderFor's replacement" claim is verified on every build, not asserted. Nothing depends on it.
lazy val dropInGuard = project
  .in(file("encoder-spark/drop-in-guard"))
  .settings(
    name := "protocatalyst-drop-in-guard",
    commonSettings,
    publish / skip := true,
    libraryDependencies ++= Seq(
      ("org.apache.spark" %% "spark-sql" % sparkVersion)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13"),
      ("org.apache.spark" %% "spark-catalyst" % sparkVersion)
        .cross(CrossVersion.for3Use2_13)
        .exclude("org.scala-lang.modules", "scala-xml_2.13")
    ),
    Compile / sourceGenerators += Def.task {
      val srcDir = (encoderSpark / baseDirectory).value / "src/main/scala/protocatalyst/encoder/spark"
      Seq("AgnosticDerivation.scala", "QuotedAgnosticDerivation.scala").map { file =>
        val out = (Compile / sourceManaged).value / "org/apache/spark/sql/catalyst/encoders" / file
        val original = IO.read(srcDir / file)
        val rewritten = original.replaceFirst(
          "(?m)^package protocatalyst\\.encoder\\.spark$",
          "package org.apache.spark.sql.catalyst.encoders"
        )
        require(rewritten != original, s"$file: expected `package protocatalyst.encoder.spark`")
        IO.write(out, rewritten)
        out
      }
    }.taskValue
  )


// Spark Catalyst integration module (Scala 2.13) - Convert ProtoLogicalPlan to Spark LogicalPlan
// Note: This module is standalone (no dependency on Scala 3 modules) to avoid version conflicts
// Depends on proto (Java-only) for protobuf deserialization
lazy val sparkCatalyst = project
  .in(file("spark-catalyst"))
  .dependsOn(proto)
  .settings(
    name := "protocatalyst-spark-catalyst",
    scalaVersion := scala213,
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Wunused:imports"
    ),
    semanticdbEnabled := true,
    semanticdbVersion := semanticdb213,
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-sql" % sparkVersion,
      "org.apache.spark" %% "spark-catalyst" % sparkVersion,
      "io.circe" %% "circe-core" % "0.14.6",
      "io.circe" %% "circe-parser" % "0.14.6",
      "org.scalameta" %% "munit" % "1.0.0" % Test
    ),
    testFrameworks += new TestFramework("munit.Framework"),
    Test / fork := true
  )

// Truffle execution backend (Java) — exploratory AOT-clean executor.
// See docs/compiler/TRUFFLE_EXPLORATION.md. Java-only on purpose: the Truffle DSL is a Java
// annotation processor (@Specialization → generated *NodeGen classes) and cannot be hosted from
// Scala (§2 of the plan). The ProtoPhysicalPlan→AST builder + harness integration will stay Scala
// and call into this module's generated Java nodes. Deliberately NOT in the root aggregate while it
// is a Phase-0 skeleton, so `sbt compile`/`sbt test` for the rest of the build are unaffected.
lazy val truffleExec = project
  .in(file("truffle-exec"))
  .enablePlugins(JmhPlugin)
  .settings(
    name := "protocatalyst-truffle-exec",
    crossPaths := false,
    autoScalaLibrary := false,
    libraryDependencies ++= Seq(
      "org.graalvm.truffle" % "truffle-api" % "25.0.2",
      // The DSL annotation processor — compile-time only; javac auto-discovers it on the classpath.
      "org.graalvm.truffle" % "truffle-dsl-processor" % "25.0.2" % Provided,
      // jargraal optimizing runtime as a library (Truffle "unchained"); on a non-GraalVM JDK this is
      // what could enable partial evaluation. Runtime-scope so it doesn't leak onto the compile path.
      "org.graalvm.truffle" % "truffle-runtime" % "25.0.2" % Runtime
    ),
    // This module runs on GraalVM (not the build's homebrew openjdk@21) so the optimizing Truffle
    // runtime + partial evaluation are available, and native-image is reachable later (Phase 4).
    // Isolated to this module; the rest of the build stays on openjdk@21 via .sbtopts.
    javaHome := Some(file("/Library/Java/JavaVirtualMachines/graalvm-21.jdk/Contents/Home")),
    run / fork := true,
    Jmh / fork := true
  )

// Truffle backend (Scala 3) — the ProtoPhysicalPlan → Truffle AST builder + harness integration.
// Bridges the Java fused-row node library (truffleExec) to the real IR: numeric Filter/Project plans
// run through Truffle and are parity-checked against the Scala interpreter (PhysicalPlanExecutor).
// Runs on GraalVM so partial evaluation is available. Out of the root aggregate (exploratory).
lazy val truffleBackend = project
  .in(file("truffle-backend"))
  .dependsOn(core, arrow, executor, truffleExec, sqlParser)
  .enablePlugins(JmhPlugin)
  .settings(
    name := "protocatalyst-truffle-backend",
    commonSettings,
    javaHome := Some(file("/Library/Java/JavaVirtualMachines/graalvm-21.jdk/Contents/Home")),
    Test / fork := true,
    Test / javaOptions ++= Seq(
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    Jmh / fork := true,
    Jmh / javaOptions ++= Seq(
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    ),
    run / fork := true,
    run / javaOptions ++= Seq(
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
    )
  )

// The one remaining ScalaReflection de-reflection (Scala 2.13): a verbatim copy of Spark
// 4.3.0's `org.apache.spark.sql.catalyst.ScalaReflection` (sql-api) with only `findConstructor`'s
// companion-`apply` fallback moved from scala-reflect to Java reflection. The two walls this
// module used to reproduce (eager `universe`, SPARK-57548; `SparkSession.lookupCompanion`,
// SPARK-58169) are fixed in 4.3.0 itself. Its output is prepended to encoderSpark's test
// classpath to shadow Spark's copy. NOT a Scala 3 module on purpose: the patch is the would-be
// upstream diff and must compile/run as 2.13 bytecode.
lazy val sparkReflectionPatch = project
  .in(file("spark-reflection-patch"))
  .settings(
    name := "protocatalyst-spark-reflection-patch",
    scalaVersion := scala213,
    publish / skip := true,
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-catalyst" % sparkVersion,
      "org.apache.spark" %% "spark-sql-api" % sparkVersion,
      "org.scala-lang" % "scala-reflect" % scala213
    )
  )
