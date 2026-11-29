#!/usr/bin/env bash
# Compile-time cost of the three derivation paths (REPORT §11c).
#
#   scripts/compile-bench/run.sh <out_dir> [N ...]        (default N: 25 100)
#
# For each N: generate the corpus, precompile Types.scala once, then time compiling ONLY the call
# sites (Use_<variant>.scala) against it:
#   warm  — one JVM, 3 warm-up rounds + 5 measured, round-robin over variants (what sbt/zinc sees)
#   cold  — 3 fresh JVMs per variant, first compile only (what a clean CI build sees)
# "none" derives nothing, so <variant> − none = the derivation's own cost.
# Do not run while another sbt process or benchmark is running (CPU contention).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT=$(mkdir -p "$1" && cd "$1" && pwd); shift
NS=${*:-25 100}
JAVA_HOME=${JAVA_HOME_21:-/opt/homebrew/opt/openjdk@21}
J=$JAVA_HOME/bin
SCALA=3.9.0
VARIANTS="none mirror quoted bridge"
WORK=$(mktemp -d)

CC=$(cs fetch --classpath "org.scala-lang:scala3-compiler_3:$SCALA")
APPCP=$(cd "$ROOT" && sbt -batch 'export encoderSpark/Runtime/fullClasspath' 2>/dev/null | grep -v '^\[' | tail -1)
"$J/javac" -cp "$CC" -d "$WORK/driver" "$ROOT/scripts/compile-bench/CompileBench.java"
JOPTS="-Xss8m -Xmx4g"

{
  echo "# $(date -u +%FT%TZ) scala=$SCALA $(sysctl -n machdep.cpu.brand_string 2>/dev/null || uname -m)"
  echo "# git $(cd "$ROOT" && git rev-parse --short HEAD) $(cd "$ROOT" && git status --short | wc -l | tr -d ' ') dirty files"
} > "$OUT/compile-bench.txt"

for N in $NS; do
  D="$WORK/n$N"
  python3 "$ROOT/scripts/compile-bench/gen_corpus.py" "$D" "$N"
  mkdir -p "$D/types"
  "$J/java" $JOPTS -cp "$CC" dotty.tools.dotc.Main -classpath "$APPCP" -d "$D/types" "$D/Types.scala"
  CP="$APPCP:$D/types"
  echo "## N=$N warm (in-process, 3 warm-up + 5 measured)" | tee -a "$OUT/compile-bench.txt"
  "$J/java" $JOPTS -cp "$CC:$WORK/driver" CompileBench "$CP" "$D" 3 5 $VARIANTS | tee -a "$OUT/compile-bench.txt"
  echo "## N=$N cold (fresh JVM, first compile; 3 JVMs per variant)" | tee -a "$OUT/compile-bench.txt"
  for v in $VARIANTS; do
    for k in 1 2 3; do
      "$J/java" $JOPTS -cp "$CC:$WORK/driver" CompileBench "$CP" "$D" 0 1 "$v" | sed "s/^RESULT/COLD jvm=$k/"
    done
  done | tee -a "$OUT/compile-bench.txt"
done
echo "wrote $OUT/compile-bench.txt"
