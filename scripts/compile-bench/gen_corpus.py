#!/usr/bin/env python3
"""Generate the compile-time derivation corpus (REPORT §11c).

  gen_corpus.py <out_dir> <N>

Writes <out_dir>/Types.scala (N TPC-H-shaped case classes, 12 fields each incl. a nested case
class, Option, Seq, Map, BigDecimal and java.time leaves) and one call-site file per variant:
  Use_none.scala    -- references each type (classOf) but derives nothing: fixed-cost baseline
  Use_mirror.scala  -- AgnosticDerivation.deriveAgnosticEncoder[T]       (Mirror/inline)
  Use_quoted.scala  -- QuotedAgnosticDerivation.deriveAgnosticEncoder[T] (scala.quoted)
  Use_bridge.scala  -- AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[T]) (two-layer path)
One `def` per type, so no single method approaches the JVM's 64 KB limit.
"""
import os
import sys

out, n = sys.argv[1], int(sys.argv[2])
os.makedirs(out, exist_ok=True)
LEAVES = 10

types = ["package cbench", ""]
for j in range(LEAVES):
    types.append(f"case class Leaf{j}(a: Int, b: String, c: Option[Long])")
for i in range(n):
    types.append(
        f"case class C{i}(id: Long, n: Int, name: String, score: Double, price: BigDecimal, "
        f"day: java.time.LocalDate, tag: Option[String], xs: Seq[Int], kv: Map[String, Long], "
        f"flag: Boolean, ts: java.time.Instant, child: Leaf{i % LEAVES})"
    )
open(os.path.join(out, "Types.scala"), "w").write("\n".join(types) + "\n")

variants = {
    "none": ("", "classOf[C{i}]"),
    "mirror": (
        "import protocatalyst.encoder.spark.AgnosticDerivation\n"
        "import protocatalyst.encoder.spark.AgnosticDerivation.given\n",
        "AgnosticDerivation.deriveAgnosticEncoder[C{i}]",
    ),
    "quoted": (
        "import protocatalyst.encoder.spark.QuotedAgnosticDerivation\n",
        "QuotedAgnosticDerivation.deriveAgnosticEncoder[C{i}]",
    ),
    "bridge": (
        "import protocatalyst.encoder.ProtoEncoder\n"
        "import protocatalyst.encoder.spark.AgnosticEncoderBridge\n",
        "AgnosticEncoderBridge.toAgnostic(ProtoEncoder.derived[C{i}])",
    ),
}
for name, (imports, expr) in variants.items():
    lines = ["package cbench", "", imports, f"object Use_{name}:"]
    for i in range(n):
        lines.append(f"  def e{i}: AnyRef = " + expr.format(i=i))
    open(os.path.join(out, f"Use_{name}.scala"), "w").write("\n".join(lines) + "\n")
