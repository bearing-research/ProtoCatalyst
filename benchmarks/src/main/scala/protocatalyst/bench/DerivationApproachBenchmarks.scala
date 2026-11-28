package protocatalyst.bench

import java.util.concurrent.TimeUnit

import org.openjdk.jmh.annotations.*

import protocatalyst.encoder.ProtoEncoder
import protocatalyst.encoder.spark.{AgnosticEncoderBridge, QuotedAgnosticDerivation}
import protocatalyst.encoder.spark.AgnosticDerivation
import protocatalyst.encoder.spark.AgnosticDerivation.given
import protocatalyst.encoder.spark.tpch.Schemas.*

/** Run-time cost of the three compile-time derivation paths, side by side (REPORT §11c):
  *
  *   - `mirror*` — `AgnosticDerivation.deriveAgnosticEncoder` (Mirror/inline; upstream candidate A)
  *   - `quoted*` — `QuotedAgnosticDerivation.deriveAgnosticEncoder` (scala.quoted; candidate B)
  *   - `bridge*` — `AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived)` (the repo's two-layer
  *     path; what `EncoderDerivationBenchmarks` measures, and does not go upstream)
  *
  * All three return a structurally identical `AgnosticEncoder` (`QuotedAgnosticDerivationSpec`
  * asserts `==` for every schema here). Spark's reflective baseline is
  * `benchmarkSpark/SparkEncoderDerivationBenchmarks` (same op shapes: Lineitem, 8-type Mixed).
  *
  * {{{
  * sbt 'benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 1 DerivationApproachBenchmarks'
  * sbt 'benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 8 DerivationApproachBenchmarks'
  * }}}
  */
@State(Scope.Benchmark)
@BenchmarkMode(Array(Mode.Throughput))
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
class DerivationApproachBenchmarks:

  @Benchmark def mirrorLineitem: AnyRef = AgnosticDerivation.deriveAgnosticEncoder[Lineitem]
  @Benchmark def quotedLineitem: AnyRef = QuotedAgnosticDerivation.deriveAgnosticEncoder[Lineitem]
  @Benchmark def bridgeLineitem: AnyRef =
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Lineitem])

  @Benchmark def mirrorMixed: Array[AnyRef] = Array[AnyRef](
    AgnosticDerivation.deriveAgnosticEncoder[Region],
    AgnosticDerivation.deriveAgnosticEncoder[Nation],
    AgnosticDerivation.deriveAgnosticEncoder[Part],
    AgnosticDerivation.deriveAgnosticEncoder[Supplier],
    AgnosticDerivation.deriveAgnosticEncoder[PartSupp],
    AgnosticDerivation.deriveAgnosticEncoder[Customer],
    AgnosticDerivation.deriveAgnosticEncoder[Orders],
    AgnosticDerivation.deriveAgnosticEncoder[Lineitem]
  )

  @Benchmark def quotedMixed: Array[AnyRef] = Array[AnyRef](
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Region],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Nation],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Part],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Supplier],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[PartSupp],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Customer],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Orders],
    QuotedAgnosticDerivation.deriveAgnosticEncoder[Lineitem]
  )

  @Benchmark def bridgeMixed: Array[AnyRef] = Array[AnyRef](
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Region]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Nation]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Part]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Supplier]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[PartSupp]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Customer]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Orders]),
    AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[Lineitem])
  )
