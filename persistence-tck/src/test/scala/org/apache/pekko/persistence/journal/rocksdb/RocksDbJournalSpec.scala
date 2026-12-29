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

package org.apache.pekko.persistence.journal.rocksdb

import java.io.File

import org.apache.commons.io.FileUtils

import org.apache.pekko
import pekko.persistence.CapabilityFlag
import pekko.persistence.PersistenceSpec
import pekko.persistence.journal.JournalSpec

/**
 * Runs the journal TCK against the RocksDB journal that Pekko uses in its own tests.
 * That journal is not a supported Pekko feature.
 */
class RocksDbJournalSpec
    extends JournalSpec(
      config = PersistenceSpec.config(
        "rocksdb-test",
        "RocksDbJournalSpec",
        extraConfig = Some("""
        pekko.persistence.journal.rocksdb-test.dir = "target/journal-RocksDbJournalSpec"
        pekko.actor.allow-java-serialization = off
        pekko.actor.warn-about-java-serializer-usage = on
        """))) {

  private val storageLocations =
    List("pekko.persistence.journal.rocksdb-test.dir", "pekko.persistence.snapshot-store.local.dir").map(s =>
      new File(system.settings.config.getString(s)))

  override def beforeAll(): Unit = {
    storageLocations.foreach(FileUtils.deleteDirectory)
    super.beforeAll()
  }

  override def afterAll(): Unit = {
    super.afterAll()
    storageLocations.foreach(FileUtils.deleteDirectory)
  }

  override protected def supportsRejectingNonSerializableObjects: CapabilityFlag = CapabilityFlag.on()

  override protected def supportsSerialization: CapabilityFlag = CapabilityFlag.on()

  override protected def supportsReplayWindowSpanningDeletedPrefix: CapabilityFlag = CapabilityFlag.on()
}
