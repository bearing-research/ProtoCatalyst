#!/usr/bin/env bash
# Reconstruct "Spark master with SPARK-58169 + SPARK-57548" on top of a published 5.0.0-SNAPSHOT
# nightly, for the case where the nightly predates those commits (as 20260823.002322-57 did).
#
# Once a nightly contains both fixes this script is unnecessary — check first:
#   javap -p -cp <spark-common-utils jar> 'org.apache.spark.util.SparkClassUtils$' | grep -i companion
#
# Output: a classes dir to PREPEND to the probe classpath.
set -euo pipefail

SNAP="${1:?usage: apply-upstream-fixes.sh <snapshot-build-id, e.g. 5.0.0-20260823.002322-57>}"
VER="${SNAP%%-*}-SNAPSHOT"
REPO=https://repository.apache.org/content/repositories/snapshots
WORK="$(mktemp -d)"; SRC="$WORK/src"; OUT="$WORK/out"; mkdir -p "$SRC" "$OUT"
: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@21}"; export JAVA_HOME

CACHE_ROOT="$HOME/Library/Caches/Coursier/v1/https/repository.apache.org/content/repositories/snapshots/org/apache/spark"
cs fetch --sources --repository "$REPO" \
  "org.apache.spark:spark-sql-api_2.13:${VER}" \
  "org.apache.spark:spark-common-utils_2.13:${VER}" > /dev/null

( cd "$SRC"
  unzip -o -q "$CACHE_ROOT/spark-sql-api_2.13/${VER}/spark-sql-api_2.13-${SNAP}-sources.jar" \
    'org/apache/spark/sql/SparkSession.scala' 'org/apache/spark/sql/catalyst/ScalaReflection.scala'
  unzip -o -q "$CACHE_ROOT/spark-common-utils_2.13/${VER}/spark-common-utils_2.13-${SNAP}-sources.jar" \
    'org/apache/spark/util/SparkClassUtils.scala' )

python3 - "$SRC" <<'PY'
import sys, os
src = sys.argv[1]

# SPARK-58169 (1/2): SparkClassUtils.getCompanionObject
p = os.path.join(src, 'org/apache/spark/util/SparkClassUtils.scala')
s = open(p).read()
anchor = "  def classIsLoadable(clazz: String): Boolean = {"
assert anchor in s
s = s.replace(anchor, """  def getCompanionObject(name: String): Any = {
    val companionCls = classForName(name + "$")
    val moduleField = companionCls.getField("MODULE$")
    moduleField.get(null)
  }

""" + anchor, 1)
open(p, 'w').write(s)

# SPARK-58169 (2/2): lookupCompanion uses it instead of a runtime mirror
p = os.path.join(src, 'org/apache/spark/sql/SparkSession.scala')
s = open(p).read()
old = """    val cls = SparkClassUtils.classForName(name)
    val mirror = scala.reflect.runtime.currentMirror
    val module = mirror.classSymbol(cls).companion.asModule
    mirror.reflectModule(module).instance.asInstanceOf[SparkSessionCompanion]"""
assert old in s, "lookupCompanion already fixed? check the snapshot"
s = s.replace(old, "    SparkClassUtils.getCompanionObject(name).asInstanceOf[SparkSessionCompanion]", 1)
open(p, 'w').write(s)

# SPARK-57548: lazy universe + NameTransformer
p = os.path.join(src, 'org/apache/spark/sql/catalyst/ScalaReflection.scala')
s = open(p).read()
old = "  val universe: scala.reflect.runtime.universe.type = scala.reflect.runtime.universe"
assert old in s, "ScalaReflection already fixed? check the snapshot"
s = s.replace(old, "  lazy" + old[2:], 1)
s = s.replace("    TermName(fieldName).encodedName.toString",
              "    scala.reflect.NameTransformer.encode(fieldName)", 1)
open(p, 'w').write(s)
print("applied SPARK-58169 + SPARK-57548", file=sys.stderr)
PY

CP="$(cs fetch --classpath --repository "$REPO" \
  "org.apache.spark:spark-sql_2.13:${VER}" \
  "org.apache.spark:spark-catalyst_2.13:${VER}" \
  org.scala-lang:scala-reflect:2.13.16)"

cs launch org.scala-lang:scala-compiler:2.13.16 -M scala.tools.nsc.Main -- \
  -classpath "$CP" -d "$OUT" $(find "$SRC" -name '*.scala')

echo "$OUT"
