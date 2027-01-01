# The derivations as Spark master would take them

Spark master has two encoder leaves that the 4.3.0 release does not: `UuidEncoder` and
`FileRefEncoder`. The two derivation files compile against 4.3.0, so they cannot name them.
`derivation.patch` holds the difference, for both files:

- the package line;
- `java.util.UUID` maps to `UuidEncoder` when `spark.sql.uuidType.enabled` is on and no UDT is
  registered for `UUID`. With the conf off it has no encoder, as in Spark. (On 4.3.0 the files store a
  `UUID` as a string.);
- `FileRef` maps to `FileRefEncoder()`;
- `OffsetDateTime` and `ZonedDateTime` have no encoder, as in Spark, unless a UDT is registered for
  them. (ProtoCatalyst stores them as strings.) The error comes at run time, because UDTs are
  registered at run time;
- a class with no encoder is looked up in `UDTRegistration` at run time, as in Spark, so a class
  that is not a case class works once a UDT is registered for it. If none is, the error comes at run
  time. (ProtoCatalyst rejects such a class at compile time.) `Any`, `AnyRef`, value types, union
  types and type parameters are still compile errors;
- "no encoder" errors at run time are Spark's own `ExecutionErrors.cannotFindEncoderForTypeError`,
  which is private to Spark.

## Running the tests in Spark's own build

```bash
git clone https://github.com/apache/spark && git -C spark checkout d80ba287
tools/spark-master/into-spark.sh spark
cd spark
build/sbt catalyst-scala3/test  # the derivations, on Scala 3
# Spark's own tests, on Scala 2.13. The derivation does not change them; the patch below does.
build/sbt 'catalyst/testOnly *ScalaReflectionSuite *EncoderSuite *EncoderErrorMessageSuite *EncoderResolutionSuite *ObjectExpressionsSuite *JavaTypeInferenceSuite'
```

`into-spark.sh` can run again after an edit here. It makes these changes to the checkout:

- `spark-build.patch` adds sbt project `catalyst-scala3` to `project/SparkBuild.scala`. Spark's build
  is Scala 2.13 only, so the project compiles with Scala 3.9.0 against catalyst's 2.13 classes. It
  uses Spark's test settings, ScalaTest version and `SparkTestSuite`.
- `sql/catalyst-scala3` gets the two derivations with `derivation.patch` applied, and
  `DerivedEncoderSuite` and `MasterTypesSuite` on `SparkFunSuite`.
- `SparkFunSuite.scala` is a Scala 3 version of Spark's. Spark's own cannot compile: it overrides
  ScalaTest's `test`, which is `inline` in Scala 3. A Scala 3 build of Spark has to solve this for
  every suite, for example with the time limit in `SparkTestSuite.withFixture`.
- `find-constructor.patch` makes `ScalaReflection.findConstructor` look up a companion `apply` with
  Java reflection, and tests it in `ScalaReflectionSuite`. It is separate from the derivation and can
  go to Spark on its own.

Before sending any of this to Spark: add the ASF license header to the two derivations, keep only the
form that is proposed, and put a JIRA id on the new `findConstructor` test.

## Keeping it up to date

When Spark releases these types, bump `sparkVersion`, apply the patch's UUID and FILE parts to the
files themselves, and move those tests into `encoder-spark`. If an edit to a derivation
breaks the patch, `MasterPatchSpec` fails: apply the patch by hand and write it again with `diff -u`.

Last run: 2027-01-01, Spark master `d80ba287`: 663 tests passed in `catalyst-scala3`. On 2026-12-31,
637 of Spark's own encoder, reflection and object-expression tests on Scala 2.13. Spark Connect also calls `findConstructor`; its 133
`ArrowEncoderSuite` tests passed too. Without
`find-constructor.patch`, SPARK-40385 fails on Scala 3 in interpreted mode.
