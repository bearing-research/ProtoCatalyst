#!/usr/bin/env bash
# Writes the encoder sources as Spark master would take them:
#   OUT/main  both derivations, in Spark's package, with derivation.patch applied
#   OUT/test  DerivedEncoderSuite, its fixtures, and MasterTypesSuite
# Usage: tools/spark-master/prepare.sh OUT
set -euo pipefail
out=${1:?usage: prepare.sh OUT}
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
main=encoder-spark/src/main/scala/protocatalyst/encoder/spark
suite=encoder-spark/src/test/scala/org/apache/spark/sql/catalyst/encoders
mkdir -p "$out/main" "$out/test"
out=$(cd "$out" && pwd)

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/$main"
cp "$root/$main/AgnosticDerivation.scala" "$root/$main/QuotedAgnosticDerivation.scala" "$work/$main/"
patch -s -d "$work" -p1 < "$here/derivation.patch"
cp "$work/$main/"*.scala "$out/main/"

for f in DerivedEncoderSuite SparkEncoderFixtures; do
  sed 's/protocatalyst\.encoder\.spark\./org.apache.spark.sql.catalyst.encoders./' \
    "$root/$suite/$f.scala" > "$out/test/$f.scala"
done
cp "$here/MasterTypesSuite.scala" "$out/test/"
