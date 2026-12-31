# The derivations as Spark master would take them

Spark master has two encoder leaves that the 4.3.0 release does not: `UuidEncoder` and
`FileRefEncoder`. The two derivation files compile against 4.3.0, so they cannot name them.
`derivation.patch` holds the difference, for both files:

- the package line;
- `java.util.UUID` maps to `UuidEncoder` when `spark.sql.uuidType.enabled` is on and no UDT is
  registered for `UUID`. With the conf off it has no encoder, as in Spark. (On 4.3.0 the files store a
  `UUID` as a string.);
- `FileRef` maps to `FileRefEncoder()`;
- the quoted form's "no encoder" error is Spark's own `ExecutionErrors.cannotFindEncoderForTypeError`,
  which is private to Spark.

`OffsetDateTime` and `ZonedDateTime` are still accepted, as strings. Spark rejects them, so whether to
keep them is a choice to make upstream.

`prepare.sh OUT` writes the patched files to `OUT/main` and the tests to `OUT/test`. Compile both with
Scala 3.9.0 and ScalaTest 3.2.19 against a build of Spark master (`build/sbt catalyst/package`, then
`export catalyst/Runtime/fullClasspath`). `MasterTypesSuite` covers UUID and FILE.

When Spark releases these types, bump `sparkVersion`, apply the patch's UUID and FILE parts to the
files themselves, and move `MasterTypesSuite` into `encoder-spark`. If an edit to a derivation
breaks the patch, `MasterPatchSpec` fails: apply the patch by hand and write it again with `diff -u`.

Last run: 2026-12-31, Spark master `d80ba287`. Every test passed but one, SPARK-40385 in interpreted
mode, which needs Spark's `findConstructor` to stop using Scala 2 reflection.
