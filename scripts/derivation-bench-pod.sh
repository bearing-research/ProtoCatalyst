#!/usr/bin/env bash
# The derivation benchmark sequence behind DERIVATION_COMPARISON.md §3 (REPORT §11c): run on a clean
# Linux box with dedicated cores (RunPod cpu5c, 16 vCPU, image eclipse-temurin:21-jdk-jammy + sbt 1.12.1,
# coursier, python3, git). cpu5c does not pin the CPU model: the cited run got an EPYC 4564P, earlier
# runs an EPYC 9575F. machine.txt records which; compare multi-threaded figures only within one CPU.
#
#   scripts/derivation-bench-pod.sh [repo_dir] [out_dir]      (defaults: /root/pc /root/out)
#
# Steps, strictly sequential (never overlap sbt with a run): warm-up compile; drop-ins + bridge at
# 1 and 8 threads; their allocation (-prof gc); Spark's reflective baseline at 1 and 8 threads and its
# allocation; then scripts/compile-bench/run.sh 25 100.
set -u
export JAVA_HOME=${JAVA_HOME:-/opt/java/openjdk} JAVA_HOME_21=${JAVA_HOME_21:-${JAVA_HOME:-/opt/java/openjdk}}
cd "${1:-/root/pc}"
# .sbtopts pins the macOS Homebrew JDK. Where that path does not exist, point sbt at $JAVA_HOME.
jh=$(awk 'p{print;exit} /^-java-home/{p=1}' .sbtopts 2>/dev/null)
if [ -n "$jh" ] && [ ! -x "$jh/bin/java" ]; then sed -i "s|^$jh\$|$JAVA_HOME|" .sbtopts; fi
OUT=${2:-/root/out}
mkdir -p $OUT
ld() { echo "$(date -u +%T) $1 host-loadavg=$(cut -d' ' -f1-3 /proc/loadavg)" >> $OUT/load.txt; }
{ echo "source: $(git rev-parse --short HEAD 2>/dev/null || echo 'tarball, no .git')"; lscpu; echo; nproc; cat /sys/fs/cgroup/cpu.max 2>/dev/null; cat /sys/fs/cgroup/cpuset.cpus.effective 2>/dev/null; java -version 2>&1; } > $OUT/machine.txt
ld start
sbt -batch benchmarks/Jmh/compile benchmarkSpark/Jmh/compile 'export encoderSpark/Runtime/fullClasspath' > $OUT/sbt-warmup.log 2>&1; ld warmup
J() { sbt -batch "$1" > $OUT/$2.log 2>&1; ld $2; }
J "benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 1 -rf json -rff $OUT/dropins-t1.json DerivationApproachBenchmarks" sbt-dropins-t1
J "benchmarks/Jmh/run -f 3 -wi 5 -i 5 -t 8 -rf json -rff $OUT/dropins-t8.json DerivationApproachBenchmarks" sbt-dropins-t8
J "benchmarks/Jmh/run -f 1 -wi 3 -i 3 -t 1 -prof gc -rf json -rff $OUT/alloc-t1.json DerivationApproachBenchmarks" sbt-alloc
J "benchmarkSpark/Jmh/run -f 3 -wi 5 -i 5 -t 1 -rf json -rff $OUT/spark-t1.json SparkEncoderDerivationBenchmarks.derive(Lineitem|Mixed)" sbt-spark-t1
J "benchmarkSpark/Jmh/run -f 3 -wi 5 -i 5 -t 8 -rf json -rff $OUT/spark-t8.json SparkEncoderDerivationBenchmarks.derive(Lineitem|Mixed)" sbt-spark-t8
J "benchmarkSpark/Jmh/run -f 1 -wi 3 -i 3 -t 1 -prof gc -rf json -rff $OUT/alloc-spark-t1.json SparkEncoderDerivationBenchmarks.derive(Lineitem|Mixed)" sbt-alloc-spark
scripts/compile-bench/run.sh $OUT 25 100 > $OUT/compile-bench.log 2>&1; ld compile
echo BENCH_DONE >> $OUT/load.txt
