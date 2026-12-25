/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.journal.leveldb

import org.apache.pekko
import pekko.persistence.journal.JournalSpec
import pekko.persistence.{ PersistenceSpec, PluginCleanup }

import org.scalatest.{ Args, Status, Suite }
import org.scalatest.wordspec.AnyWordSpec

class LeveldbJournalNativeSpec extends Suite {
  // Keep the outer suite identity and test names for ScalaTest's -t and -z selectors.
  private trait SelectedSuite extends Suite {
    override def suiteId: String = LeveldbJournalNativeSpec.this.suiteId
    override def suiteName: String = LeveldbJournalNativeSpec.this.suiteName
    override def rerunner: Option[String] = LeveldbJournalNativeSpec.this.rerunner
  }

  // PluginCleanup accesses the actor system during construction, before any test can run.
  private val arch = System.getProperty("os.arch", "")
  private val selected: Suite =
    if (scala.util.Properties.isMac && (arch == "aarch64" || arch == "arm64"))
      new AnyWordSpec with SelectedSuite {
        "The native LevelDB journal is unavailable on macOS ARM64 (leveldbjni-all 1.8)" ignore {
          pending
        }
      }
    else new NativeJournalSpec with SelectedSuite

  override def testNames: Set[String] = selected.testNames
  override def tags: Map[String, Set[String]] = selected.tags
  override def run(testName: Option[String], args: Args): Status = selected.run(testName, args)
}

private abstract class NativeJournalSpec
    extends JournalSpec(
      config = PersistenceSpec.config(
        "leveldb",
        "LeveldbJournalNativeSpec",
        extraConfig = Some("""
        pekko.persistence.journal.leveldb.native = on
        pekko.actor.allow-java-serialization = off
        pekko.actor.warn-about-java-serializer-usage = on
        """)))
    with PluginCleanup {

  override def supportsRejectingNonSerializableObjects = true

  override def supportsSerialization = true

  override def supportsReplayWindowSpanningDeletedPrefix = true

}
