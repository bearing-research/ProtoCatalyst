#!/usr/bin/env bash
# Every benchmark the encoder docs cite, in one strictly sequential run on a quiet Linux box with
# dedicated cores (RunPod cpu5c, 16 vCPU; eclipse-temurin:21-jdk-jammy + sbt 1.12.1, coursier, python3,
# git, gcc, make). The pod type does not pin the CPU model (EPYC 4564P or 9575F so far); machine.txt
# records it.
#
#   scripts/encoder-bench-pod.sh [repo_dir] [out_dir]      (defaults: /root/pc /root/out)
#
#   1. scripts/derivation-bench-pod.sh: drop-ins + bridge + Spark baseline, allocation, scalac cost
#      (REPORT §9 drop-in table, §9c, §11c; DERIVATION_COMPARISON §3).
#   2. The original suites at publication fidelity (class defaults -f3 -wi5 -i10), 1/2/4/8 threads:
#      SparkEncoderDerivationBenchmarks vs EncoderDerivationBenchmarks (REPORT §9 bridge table, §9b).
#   3. Multi-tenant derivation through the public API, both sides (REPORT §9d).
#   4. ColdStartProbe in 5 fresh JVMs (REPORT §9 cold start).
#   5. TPC-H SF=1 data, then scripts/query-bench.sh 1 5 10 (REPORT §10b).
set -u
REPO=${1:-/root/pc}
OUT=${2:-/root/out}
export JAVA_HOME=${JAVA_HOME:-/opt/java/openjdk} JAVA_HOME_21=${JAVA_HOME_21:-${JAVA_HOME:-/opt/java/openjdk}}
"$REPO/scripts/derivation-bench-pod.sh" "$REPO" "$OUT"
cd "$REPO"
ld() { echo "$(date -u +%T) $1 host-loadavg=$(cut -d' ' -f1-3 /proc/loadavg)" >> $OUT/load.txt; }
J() { sbt -batch "$1" > $OUT/$2.log 2>&1; ld $2; }
for t in 1 2 4 8; do
  J "benchmarkSpark/Jmh/run -t $t -rf json -rff $OUT/orig-spark-t$t.json SparkEncoderDerivationBenchmarks.derive(Lineitem|Mixed)" sbt-orig-spark-t$t
  J "benchmarks/Jmh/run -t $t -rf json -rff $OUT/orig-bridge-t$t.json EncoderDerivationBenchmarks.derive(Lineitem|Mixed)" sbt-orig-bridge-t$t
done
J "benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.MultiTenantDerivation" multitenant-spark
J "benchmarks/runMain protocatalyst.bench.MultiTenantDerivation" multitenant-ours
for i in 1 2 3 4 5; do
  sbt -batch 'benchmarkSpark/runMain org.apache.spark.sql.protocatalyst.ColdStartProbe' >> $OUT/coldstart.log 2>&1
done
ld coldstart
scripts/gen-tpch.sh 1 > $OUT/gen-tpch.log 2>&1 &&
  sbt -batch 'benchmarkSpark/runMain protocatalyst.benchmark.tpch.TpchParquetConverter 1' > $OUT/parquet.log 2>&1
ld tpch-data
scripts/query-bench.sh 1 5 10 > $OUT/query-bench.log 2>&1
cp -r results/*-query-sf1 $OUT/ 2>/dev/null
ld query-bench
echo ALL_DONE >> $OUT/load.txt
