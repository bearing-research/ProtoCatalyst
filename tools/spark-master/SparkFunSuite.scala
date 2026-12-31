/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark

import org.scalatest.funsuite.AnyFunSuite

/** Spark's `SparkFunSuite` for Scala 3, on Spark's unchanged `SparkTestSuite`.
  *
  * Spark's own file does not compile with Scala 3. It overrides `test` to add a time limit and to skip
  * the tests in `excluded`, and ScalaTest's `test` is an `inline` method in Scala 3, which cannot be
  * overridden. This version has neither feature, and the suites here use neither.
  */
abstract class SparkFunSuite extends AnyFunSuite with SparkTestSuite
