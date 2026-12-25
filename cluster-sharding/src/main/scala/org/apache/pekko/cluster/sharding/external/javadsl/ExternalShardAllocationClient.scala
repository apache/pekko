/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.sharding.external.javadsl

import java.util.concurrent.CompletionStage

import org.apache.pekko
import pekko.Done
import pekko.actor.Address
import pekko.annotation.DoNotInherit
import pekko.cluster.sharding.ShardRegion.ShardId
import pekko.cluster.sharding.external.ShardLocations

/**
 * Not for user extension
 */
@DoNotInherit
trait ExternalShardAllocationClient {

  /**
   * Request that the given shard be allocated to the specified cluster node.
   * If the shard is already allocated, a rebalance can move it once the target
   * shard region is registered.
   *
   * @param shard    The shard identifier
   * @param location Location (Pekko node) to allocate the shard to
   * @return Confirmation of the local Distributed Data update. This does not wait for a majority
   *         of replicas or for the shards to move.
   */
  def setShardLocation(shard: ShardId, location: Address): CompletionStage[Done]

  /**
   * Request the specified shard locations. A rebalance can move already allocated
   * shards once their target shard regions are registered.
   *
   * @param locations to update
   * @return Confirmation of the local Distributed Data update. This does not wait for a majority
   *         of replicas or for the shards to move.
   */
  def setShardLocations(locations: java.util.Map[ShardId, Address]): CompletionStage[Done]

  /**
   * Read the requested shard locations with majority consistency. These are allocation targets,
   * not necessarily the nodes currently hosting the shards.
   */
  def getShardLocations(): CompletionStage[ShardLocations]
}
