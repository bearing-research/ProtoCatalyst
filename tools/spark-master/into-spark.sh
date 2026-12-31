#!/usr/bin/env bash
# Puts the derivations and their tests into a checkout of Spark master, as sbt project
# `catalyst-scala3` (sql/catalyst-scala3), and applies find-constructor.patch.
# Usage: tools/spark-master/into-spark.sh SPARK_CHECKOUT
# Then:  cd SPARK_CHECKOUT && build/sbt catalyst-scala3/test
set -euo pipefail
spark=$(cd "${1:?usage: into-spark.sh SPARK_CHECKOUT}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
main=encoder-spark/src/main/scala/protocatalyst/encoder/spark
suite=encoder-spark/src/test/scala/org/apache/spark/sql/catalyst/encoders
package=scala/org/apache/spark/sql/catalyst/encoders
out=$spark/sql/catalyst-scala3/src

# A patch that is already in the checkout is left alone, so the script can run again.
for p in find-constructor spark-build; do
  if ! git -C "$spark" apply --reverse --check "$here/$p.patch" 2>/dev/null; then
    git -C "$spark" apply "$here/$p.patch"
  fi
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/$main" "$out/main/$package" "$out/test/$package"
cp "$here/SparkFunSuite.scala" "$out/test/scala/org/apache/spark/"
cp "$root/$main/AgnosticDerivation.scala" "$root/$main/QuotedAgnosticDerivation.scala" "$work/$main/"
patch -s -d "$work" -p1 < "$here/derivation.patch"
cp "$work/$main/"*.scala "$out/main/$package/"

# The suites extend plain ScalaTest here and SparkFunSuite in Spark.
for f in "$root/$suite/DerivedEncoderSuite.scala" "$root/$suite/SparkEncoderFixtures.scala" \
  "$here/MasterTypesSuite.scala"; do
  sed -e 's/protocatalyst\.encoder\.spark\./org.apache.spark.sql.catalyst.encoders./' \
    -e 's/^import org\.scalatest\.funsuite\.AnyFunSuite$/import org.apache.spark.SparkFunSuite/' \
    -e 's/extends AnyFunSuite/extends SparkFunSuite/' \
    "$f" > "$out/test/$package/$(basename "$f")"
done
