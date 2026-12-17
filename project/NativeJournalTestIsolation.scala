/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import sbt._
import sbt.Keys._

/**
 * Runs the test classes that have "leveldb" in their fully qualified name in a forked JVM of their own,
 * and does the same for the test classes that have "rocksdb" in their name.
 *
 * The native LevelDB library (leveldbjni) and the RocksDB library that is used by the internal RocksDB test
 * journal both bundle snappy. When both libraries are loaded into the same JVM the native LevelDB journal can
 * crash the JVM. Tests that are not named after one of the two must not use both.
 */
object NativeJournalTestIsolation {

  private val isolated = Seq("leveldb", "rocksdb")

  lazy val settings: Seq[Setting[?]] = Seq(
    Test / testGrouping := Def.uncached {
      (Test / testGrouping).value.flatMap { group =>
        val byLibrary = group.tests.groupBy(test => isolated.find(test.name.toLowerCase.contains))
        if (byLibrary.size <= 1) Seq(group)
        else
          byLibrary.toSeq.sortBy(_._1).map {
            case (Some(library), tests) => group.withName(s"${group.name}-$library").withTests(tests)
            case (None, tests)          => group.withTests(tests)
          }
      }
    })
}
