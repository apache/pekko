<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Release Notes (2.1.x)

Apache Pekko 2.1.x releases support Java 17 and above.

## 2.1.0

Apache Pekko 2.1.0 has many bug fixes, some behavior changes and a few additions. These notes list the changes
since the 2.0.0 release. Changes that only affect tests, documentation or the build are not listed. See the
[GitHub Milestone for 2.1.0](https://github.com/apache/pekko/milestone/36?closed=1) for a fuller list of changes.

### Behavior Changes

* Streams: `wireTap(f)` now calls `f` synchronously before forwarding each element while the tap is active.
  A slow callback can delay downstream delivery. Previously, the tap could skip intermediate elements
  when it had no demand. The `wireTap(Sink)` overload is unchanged.
  ([#4082](https://github.com/apache/pekko/issues/4082), [PR4516](https://github.com/apache/pekko/pull/4516))
* Classic TestKit now checks duplicate counts in `expectMsgAllOf` and `expectMsgAllClassOf`.
  Tests that previously passed with too few occurrences of one value or class and too many of another now fail.
  ([#4403](https://github.com/apache/pekko/issues/4403))
* Stream TestKit: In 2.0.0, the `java.time.Duration` overload of `expectNextWithTimeoutPF` passed the `OnNext`
  event to the matcher. It now passes the element. To keep matching `OnNext`, use `expectEventWithTimeoutPF`.
  For that event matcher, use `TestSubscriber.SubscriberEvent` instead of `Object` as the Java `PFBuilder` input type.
  ([PR4230](https://github.com/apache/pekko/pull/4230))
* `Serialization.deserialize` with serializer id 0 now fails for non-empty bytes or a non-empty manifest. In 2.0.0, a non-empty manifest gave `Success(null)` whatever the bytes contained, so a corrupt stored record could load as a `null` payload ([PR3751](https://github.com/apache/pekko/pull/3751))
* Artery with `outbound-lanes` greater than 1: idle ordinary outbound lanes are now stopped after `stop-idle-outbound-after`, and aborted after quarantine, the same as with a single lane. Before, they were never stopped ([PR3800](https://github.com/apache/pekko/pull/3800))
* The TCP listener now waits for `pekko.io.tcp.accept-error-retry-delay` (default `100ms`) before accepting again after an accept failure, such as file descriptor exhaustion, instead of retrying immediately ([#3692](https://github.com/apache/pekko/issues/3692), [PR3708](https://github.com/apache/pekko/pull/3708))
* Typed distributed pub-sub: a topic now keeps the messages published before it has seen its first receptionist listing and delivers them to the subscribers and topic instances that it discovers during the startup window. See the new `pekko.actor.typed.pubsub.startup-replay-window` (default `3s`) and `pekko.actor.typed.pubsub.startup-replay-buffer-size` (default `1000`) settings ([PR3762](https://github.com/apache/pekko/pull/3762))
* The materialized `IOResult` of `FileIO.fromPath` now completes only after the file channel has been closed ([PR3808](https://github.com/apache/pekko/pull/3808))
* `Source.cycle` no longer shares its iterator between materializations. Scala 2.13 code that was compiled against an earlier release needs to be recompiled to pick up the fix ([PR4112](https://github.com/apache/pekko/pull/4112))
* Streams: The bounded `Source.iterate` no longer emits the first value rejected by its predicate.
  For example, `Source.iterate(0)(_ < 2, _ + 1)` now emits `0, 1` instead of `0, 1, 2`.
  If the seed is rejected, the source is empty. The unbounded Java DSL overload is unchanged.
  ([PR3918](https://github.com/apache/pekko/pull/3918))
* Typed supervision: `restart` with a limit of one now allows one retry when the actor fails during startup. With `restartWithBackoff`, a `withMaxRestarts` value of zero or less now always means that retries are not capped. Use a stop strategy when no retries are wanted ([PR4329](https://github.com/apache/pekko/pull/4329))
* `mergeLatest` now backpressures each input until the list for its last update has been emitted. Before, a slow downstream could leave an unbounded number of lists queued in the stage ([PR4284](https://github.com/apache/pekko/pull/4284))
* A `recover` function that returns `null` now fails the stream with a descriptive `NullPointerException` instead of a `RuntimeException` without a message ([PR4036](https://github.com/apache/pekko/pull/4036))
* Classic supervision: a positive `withinTimeRange` of less than one millisecond is now treated as one millisecond by `OneForOneStrategy` and `AllForOneStrategy`. Before, it was rounded down to zero ([PR4280](https://github.com/apache/pekko/pull/4280))
* Cluster Sharding Typed: Dynamic `ShardedDaemonProcess` worker startup (`initWithContext`/rescaling)
  now confirms the scale state using the coordinator's Distributed Data read consistency
  (`ReadMajorityPlus`/`ReadAll` with `waiting-for-state-timeout`) instead of `ReadLocal`, and requires
  a completed state matching the revision and worker count. With the default `read-majority-plus = 5`,
  clusters of 12 nodes or fewer cannot start dynamic workers while any node is unreachable
  until downed; failed read attempts stop and are retried only on the next `keep-alive-interval`.
  ([PR4347](https://github.com/apache/pekko/pull/4347))
* Typed actors: An adapted message (`messageAdapter`, `ask`, `askWithStatus`, `pipeToSelf`) no longer
  resets the receive timeout when the resulting protocol command implements `NotInfluenceReceiveTimeout`.
  To restart the interval explicitly, call `setReceiveTimeout` again. Typed actors also ignore queued
  notifications from superseded deadlines. Classic actors are unchanged.
  ([PR4326](https://github.com/apache/pekko/pull/4326))
* Distributed Data: `ORSet.pruningCleanup` now drops an element when the removed node was its only remaining
  birth dot, instead of keeping it with an empty dot. `ORMap.pruningCleanup` (and so `ORMultiMap`, `LWWMap` and
  `PNCounterMap`) now also drops the values of the keys that are removed that way. The Replicator also applies
  this cleanup to incoming `ORSet` and `ORMap` deltas when a `PruningPerformed` marker exists for the removed node.
  ([#4383](https://github.com/apache/pekko/issues/4383), [PR4475](https://github.com/apache/pekko/pull/4475))
* Distributed Data: while a `PruningPerformed` marker for a removed node is active (`pruning-marker-time-to-live`,
  6 hours by default and 10 days for durable data), a replica sends the full state of an entry instead of its
  delta when the delta does not require causal delivery and the data type supports pruning. Of the built-in
  types this affects `GCounter` and `PNCounter`. It stops a peer that has not received the pruned state yet from
  losing the count of the removed node until the next full-state gossip. Custom delta-CRDTs that implement
  `RemovedNodePruning` without `RequiresCausalDeliveryOfDeltas` are also sent in full during that time.
  ([PR4535](https://github.com/apache/pekko/pull/4535))
* Streams: Once a cancellation has closed a `GraphStage` inlet, a later `completeStage()` or `failStage(ex)` no
  longer replaces the cause sent upstream. For example, `cancel(in, cause)` followed by `completeStage()` now sends
  `cause` upstream. With the default `PropagateFailure` strategy, `cancel(in)` followed by `failStage(ex)` now causes
  normal cancellation upstream rather than propagating `ex` upstream. Open downstream outlets still receive the
  failure. ([PR3890](https://github.com/apache/pekko/pull/3890))
* Streams: Under `CancellationStrategy.AfterDelay`, a `GraphStage` inlet now schedules at most one delayed
  cancellation and ignores subsequent `cancel`, `completeStage`, or `failStage` calls on that inlet while the
  timer is pending, preserving the first accepted cancellation cause. ([PR3892](https://github.com/apache/pekko/pull/3892))
* Typed Persistence: In 2.1, `snapshotWhen` (Scala) and `shouldSnapshot` (Java) see the state after each
  event in a batch, as they already did for single writes. In Pekko 2.0.x and earlier (1.x and 2.0.x),
  batches supplied the previous state. Review predicates that compensated for it: a different first match
  can cause retention cleanup of old snapshots or, if enabled, events to happen earlier or later.
  ([PR4342](https://github.com/apache/pekko/pull/4342))
* Stream TCP: With `halfClose = false`, cancelling the read side (`bytesOut`) during an in-flight write
  now cancels the upstream write side (`bytesIn`) immediately and drains only bytes already accepted by
  the TCP stage instead of continuing to pull from `bytesIn` until upstream completes.
  ([PR3928](https://github.com/apache/pekko/pull/3928))
* Streams: With the TLS graph-stage engine, an `SSLException` from the TLS provider while closing now fails the
  stream instead of being reported as normal completion (an inbound failure while waiting for the peer's close
  fails the plaintext output and completes the ciphertext output normally). Transport EOF is handled separately,
  and the legacy TLS engine is unchanged. The graph stage also bounds synchronous provider work to 1,024 delegated
  tasks per processing pass; exceeding that budget fails the stream. This does not time out individual provider
  callbacks. ([PR3871](https://github.com/apache/pekko/pull/3871))
* `BoundedControlAwareMailbox` now rejects a negative `mailbox-capacity` with an `IllegalArgumentException`, like the other bounded mailboxes. Before, a negative capacity silently made the mailbox unbounded ([#4404](https://github.com/apache/pekko/issues/4404), [PR4410](https://github.com/apache/pekko/pull/4410))
* Cluster: multi-DC clusters no longer gossip at three times the configured rate all the time. Gossip is now only sped up while a member of the local data center is `Down`, or while fewer than half of the members of the local data center have seen the latest gossip. Until the local data center has its first `Up` member, the members of all data centers are counted ([#4432](https://github.com/apache/pekko/issues/4432), [PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster: the `pekko.cluster.gossip-different-view-probability` setting (default `0.8`) is no longer ignored. Before, nodes with a different view of the gossip were always preferred. The probability is now also reduced for clusters with more nodes than `reduce-gossip-different-view-probability`, as documented ([#4433](https://github.com/apache/pekko/issues/4433), [PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster: a data center is now reported as unreachable, with `UnreachableDataCenter`, when one of its members has been quarantined ([#4434](https://github.com/apache/pekko/issues/4434), [PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster Sharding: `pekko.cluster.sharding.snapshot-after` is now validated to be greater than `0` when
  creating classic or typed `ClusterShardingSettings.TuningParameters` (throwing `IllegalArgumentException`
  for `0` or negative values). Previously, `snapshot-after = 0` caused division-by-zero failures only when
  event-sourced persistence was used, while being ignored in `ddata`-only setups; configurations with
  `snapshot-after <= 0` will now fail fast at settings creation regardless of store mode.
  ([PR4458](https://github.com/apache/pekko/pull/4458))
* Cluster Sharding: `pekko.cluster.sharding.buffer-size` must now be greater than `0`. Creating the classic or typed sharding settings with a value of zero or less fails with an `IllegalArgumentException`. Before, the value was accepted, but every message that needed buffering was dropped ([#4400](https://github.com/apache/pekko/issues/4400), [PR4419](https://github.com/apache/pekko/pull/4419))
* Classic remoting: `QuarantinedEvent` is now published when a known-UID quarantine is processed even while the outbound writer is still probing (UID unknown) or associated with a different UID; previously it was delayed until `GotUid` or omitted. Repeated quarantines of the same already-quarantined UID no longer re-publish `QuarantinedEvent`. In addition, when a pending passive read handoff completes while no writable endpoint exists and `use-passive-connections = on`, it now creates a writable endpoint (still emitting `AssociatedEvent`) instead of a read-only one, and superseded remote incarnations after a peer restart are fenced quietly with `Disassociate(Unknown)` instead of `Disassociate(Quarantined)` ([#4494](https://github.com/apache/pekko/issues/4494), [PR4495](https://github.com/apache/pekko/pull/4495))
* Cluster Sharding: `pekko.cluster.sharding.passivation.stop-timeout` must now be greater than zero, or `off` or `none`. A zero or negative value fails with an `IllegalArgumentException` when the sharding settings are created. Before, such a value stopped passivating entities forcefully right away ([PR4517](https://github.com/apache/pekko/pull/4517))
* Cluster Sharding: with `remember-entities` disabled, an entity started with `ShardRegion.StartEntity` is now tracked by the automatic passivation strategy, so it can be passivated when it is idle or when an active entity limit is exceeded ([PR4517](https://github.com/apache/pekko/pull/4517))
* Replicated Event Sourcing: a replica now also uses events that reach it via another replica, for example an event written at replica A that replica C reads from replica B. Published events from a replica that is not in `allReplicas` are now accepted instead of dropped. `ReplicaId.toString` now returns only the id, which changes log output and `ReplicationId.toString` ([PR4479](https://github.com/apache/pekko/pull/4479))
* Split Brain Resolver (`static-quorum`): when a partition coincides with a rolling replacement, `static-quorum` now downs all nodes if excluding reachable `Leaving` members drops the reachable side below `quorum-size` while an unreachable `Up` or `Leaving` member together with unreachable `Joining` or `WeaklyUp` members could reach `quorum-size` on the other side (such as during a multi-node surge upgrade). One-at-a-time rolling replacements are unaffected ([#4430](https://github.com/apache/pekko/issues/4430), [PR4448](https://github.com/apache/pekko/pull/4448))
* Split Brain Resolver: unreachable `Joining` and `WeaklyUp` members are no longer treated as already down or exiting, so SBR now downs them after `stable-after` and counts them toward `down-all-when-unstable` instability tracking. When no `Up` or `Leaving` member is unreachable in the data center, `keep-oldest` (with `down-if-alone = on`), `keep-majority`, and `static-quorum` down the unreachable `Joining` or `WeaklyUp` members without triggering an edge-case `DownAll` ([#4426](https://github.com/apache/pekko/issues/4426), [#4429](https://github.com/apache/pekko/issues/4429), [PR4448](https://github.com/apache/pekko/pull/4448))

### Bug Fixes

#### Actors

* Stop logger actors when the startup of the default loggers fails ([PR3766](https://github.com/apache/pekko/pull/3766))
* Do not leave a logger running if it finishes starting after `stopDefaultLoggers` has run ([PR3778](https://github.com/apache/pekko/pull/3778))
* TCP: honor `Close` while a `ConfirmedClose` is still draining pending writes ([PR3784](https://github.com/apache/pekko/pull/3784))
* DNS: fail lookups right away when their TCP request can't be answered, instead of at the resolve timeout ([PR3841](https://github.com/apache/pekko/pull/3841))
* DNS: when a truncated UDP response makes a lookup fall back to TCP, ignore a late UDP send failure, and TCP responses that are unsolicited or answer a different question ([PR3796](https://github.com/apache/pekko/pull/3796))
* DNS: queries that fall back to TCP are now written to the connection one at a time. Before, a write that was sent while an earlier one was still pending was rejected, which failed every lookup that was using the connection. A query that is larger than the 65535 bytes that DNS over TCP allows now fails right away, instead of being sent with a wrong length prefix ([PR4537](https://github.com/apache/pekko/pull/4537))
* Cancel the timers of a classic actor when its `preStart` fails ([PR4330](https://github.com/apache/pekko/pull/4330))
* Ask: report the temporary reply address as the recipient of a dead letter for a second reply that arrives before the ask actor has stopped ([PR4051](https://github.com/apache/pekko/pull/4051))
* DNS: do not turn a root marker in the `search-domains` setting into a search suffix ([PR3816](https://github.com/apache/pekko/pull/3816))
* TCP: name `Tcp.WritePath`, not the removed `WriteFile`, in the errors for an invalid position or count ([PR4057](https://github.com/apache/pekko/pull/4057))
* Classic supervision: the failed child is no longer left as the `sender()` of its supervisor after the failure has been handled or resumed ([#4026](https://github.com/apache/pekko/issues/4026), [PR4029](https://github.com/apache/pekko/pull/4029))
* Classic supervision: clear the failure state of an actor when a restart succeeds after an earlier failed restart, so that a later `Resume` or `Restart` is applied normally ([#4024](https://github.com/apache/pekko/issues/4024), [PR4028](https://github.com/apache/pekko/pull/4028))
* Include `pekko-serialization-jackson3` in the startup check that all Pekko modules have the same version ([PR4371](https://github.com/apache/pekko/pull/4371))
* Classic actors: when an `InterruptedException` interrupts the initial creation of an actor, in its `Props` creator or `preStart`, a supervisor strategy that chooses `Resume`, or `Restart` with another attempt allowed, now gets a fresh creation behind the same `ActorRef`, which calls `preStart` ([PR4022](https://github.com/apache/pekko/pull/4022))
* Retry the execution of a mailbox that the dispatcher's executor has rejected, with a backoff of up to 200 ms. Before, the messages in it were not processed until another message was sent to the same actor ([#3613](https://github.com/apache/pekko/issues/3613), [PR4395](https://github.com/apache/pekko/pull/4395))
* `retry`: treat a `null` returned by the attempt function as a failed attempt. Before, `retry` could return `null` instead of a `Future` ([#4406](https://github.com/apache/pekko/issues/4406), [PR4414](https://github.com/apache/pekko/pull/4414))
* Deployment configuration: match actor paths reliably against wildcards at the end of a section, such as `/foo*/bar`. Patterns with the same or overlapping prefixes could hide each other, and a configuration that only had such patterns at the top level was ignored. The longest matching prefix now wins. The same matching is used for the Artery `large-message-destinations` setting ([#4399](https://github.com/apache/pekko/issues/4399), [PR4461](https://github.com/apache/pekko/pull/4461))
* Typed pub-sub: a topic no longer delivers messages from a topic with the same name but a different message type to its subscribers ([PR4483](https://github.com/apache/pekko/pull/4483))
* Classic supervision: a failure in an actor that has already failed or is stopping, such as an exception thrown by `SupervisorStrategy.handleChildTerminated` during a restart or shutdown, is no longer reported to its supervisor again. Before, it could leave the mailbox suspended after a `Resume` or `Restart`, count twice toward `maxNrOfRetries`, or restart or stop sibling actors ([PR4515](https://github.com/apache/pekko/pull/4515))
* Typed supervision: a `PoisonPill` that arrives while a restart supervisor is backing off or restarting the behavior now stops the actor. Before, it could be dropped or delivered to the restarted behavior as an ordinary signal, and the actor kept running ([PR4517](https://github.com/apache/pekko/pull/4517))

#### Remoting

* Artery: restart all outbound lanes when the ordinary message stream stops. With `outbound-lanes` greater than 1, messages for the other lanes were silently lost ([PR3800](https://github.com/apache/pekko/pull/3800))
* Artery: account for messages held by the outbound handshake when a stream stops ([#3690](https://github.com/apache/pekko/issues/3690), [PR3702](https://github.com/apache/pekko/pull/3702))
* Artery: bracket IPv6 addresses that `<getHostAddress>` resolves to ([PR3809](https://github.com/apache/pekko/pull/3809))
* Classic remoting: stop and clean up failed throttled associations ([#3688](https://github.com/apache/pekko/issues/3688), [PR3706](https://github.com/apache/pekko/pull/3706))
* Artery: pass the exception to the logger in the decoder warnings, so that logging backends can show its stack trace ([PR4060](https://github.com/apache/pekko/pull/4060))
* Artery: do not stop an outbound stream as idle right after a message has restarted it, which lost that message ([PR4375](https://github.com/apache/pekko/pull/4375))
* Artery TCP and TLS: keep retrying the connection during the initial handshake, up to the `handshake-timeout`. Before, the ordinary and large message streams gave up after 3 restarts, and messages that were buffered while the remote system was starting went to dead letters ([#4408](https://github.com/apache/pekko/issues/4408), [PR4423](https://github.com/apache/pekko/pull/4423))
* Artery: send a handshake retry that was due during backpressure as soon as there is demand, and do not fail the completion of a handshake when an outbound stream is stopping at the same time ([PR4423](https://github.com/apache/pekko/pull/4423))
* Classic remoting: do not leave priority messages, such as cluster heartbeats, stuck in the buffer after a handshake or handoff ([#4424](https://github.com/apache/pekko/issues/4424), [PR4425](https://github.com/apache/pekko/pull/4425))
* Classic remoting: do not leak association handles when an outbound association is retried, times out or completes after its actor has stopped, and retry the `Associate` reply to an inbound association when the transport can't accept it yet ([#4424](https://github.com/apache/pekko/issues/4424), [PR4425](https://github.com/apache/pekko/pull/4425))
* Classic remoting: prevent quarantined and superseded remote incarnations from reviving via read-only `TakeOver` or coexisting across read-only and writable endpoints, preserve `EndpointRegistry` bijections, and avoid wedging outbound readers across `GotUid` and read-only failure races ([#4494](https://github.com/apache/pekko/issues/4494), [PR4495](https://github.com/apache/pekko/pull/4495))
* Classic remoting: when an inbound connection takes over a read-only endpoint, confirm the takeover only after the old reader has stopped, and stop the old reader after 2 seconds if its connection never closes. Before, a failure of the old reader during the takeover closed the new connection too ([#4494](https://github.com/apache/pekko/issues/4494), [PR4501](https://github.com/apache/pekko/pull/4501))
* Classic remoting: keep the requests to stop and to resume reading in order while an endpoint writer is connecting, backpressured or handing off, and recreate the writer when reading is resumed while the endpoint is gated. Before, the reader of an outbound connection could stay stopped after a failed passive handoff ([#4491](https://github.com/apache/pekko/issues/4491), [PR4502](https://github.com/apache/pekko/pull/4502))

#### Cluster

* Distributed Data: recognize replication senders that are first seen in a state other than `Up`, so that their replication traffic is not dropped ([PR3704](https://github.com/apache/pekko/pull/3704))
* Cluster Sharding: a coordinator lease loss no longer stops the local shard region and its entities ([#3697](https://github.com/apache/pekko/issues/3697), [PR3709](https://github.com/apache/pekko/pull/3709))
* Cluster Sharding: remember the termination of a shard owner while handoff acknowledgements are being collected ([PR3782](https://github.com/apache/pekko/pull/3782))
* Cluster Sharding: complete the handoff of a shard that is still waiting for its lease or its remembered entities ([PR3701](https://github.com/apache/pekko/pull/3701))
* Cluster Sharding: do not let late messages from an earlier incarnation of a `ShardingProducerController` child affect its replacement ([PR3783](https://github.com/apache/pekko/pull/3783))
* Cluster Singleton: release the lease, and report release failures, when the manager terminates ([#3685](https://github.com/apache/pekko/issues/3685), [PR3699](https://github.com/apache/pekko/pull/3699))
* Cluster Singleton: release a lease that is acquired after the manager has stopped, and do not acquire the lease while a release is pending ([PR3790](https://github.com/apache/pekko/pull/3790))
* Cluster Singleton: a manager that is acquiring the lease now observes that it is no longer the oldest, so it does not delay the coordinated shutdown ([PR3838](https://github.com/apache/pekko/pull/3838))
* Cluster Sharding: cancel the restart timer of a remembered entity that has already been restarted by a message ([PR4345](https://github.com/apache/pekko/pull/4345))
* Cluster Sharding: fix races between shard handoff, `HostShard` resends, graceful shutdown and lease loss. A resent `HostShard` could restart a shard on its old owner during a rebalance, messages could be delivered to a shard that was stopping, and a region that was shutting down could be allocated shards again after a handoff timeout ([#4363](https://github.com/apache/pekko/issues/4363), [PR4364](https://github.com/apache/pekko/pull/4364))
* Cluster Sharding: the Distributed Data coordinator no longer loses or duplicates remembered shards that are reported while it is starting ([#4365](https://github.com/apache/pekko/issues/4365), [PR4366](https://github.com/apache/pekko/pull/4366))
* Cluster Sharding: the event sourced remember entities store now limits each journal write to `max-updates-per-write` entity starts and stops combined, and acknowledges an empty update ([#4332](https://github.com/apache/pekko/issues/4332), [PR4333](https://github.com/apache/pekko/pull/4333))
* Cluster: a graceful leave now publishes the `Exiting` status of the local member before the shutdown stops the cluster event publisher, so that `MemberRemoved` no longer reports the stale `Leaving` status ([PR4032](https://github.com/apache/pekko/pull/4032))
* Cluster: stop monitoring a member of another data center when an older member replaces it as a heartbeat receiver. Before, the healthy member could be marked as unreachable ([#4431](https://github.com/apache/pekko/issues/4431), [PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster: publish `ReachableMember` when the node that had quarantined a member is removed and no other node sees that member as unreachable ([#4434](https://github.com/apache/pekko/issues/4434), [PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster: speed up gossip in clusters and data centers with an odd number of nodes, such as 3, when fewer than half of the nodes have seen a change ([PR4452](https://github.com/apache/pekko/pull/4452))
* Cluster: a join request with a malformed or incomplete configuration, or a configuration compatibility checker that throws, no longer crashes the cluster on the seed node. The joining node is refused as incompatible instead ([PR4443](https://github.com/apache/pekko/pull/4443))
* Cluster: the configuration that nodes exchange when joining no longer includes sensitive settings that are nested under a requested path ([PR4443](https://github.com/apache/pekko/pull/4443))
* Cluster Sharding: a `buffer-size` from 1 to 9 no longer crashes the `ShardRegion` when it buffers a message ([#4400](https://github.com/apache/pekko/issues/4400), [PR4419](https://github.com/apache/pekko/pull/4419))
* Distributed Data: ignore a gossip status message with invalid chunk numbers, instead of crashing the `Replicator` ([#4401](https://github.com/apache/pekko/issues/4401), [PR4413](https://github.com/apache/pekko/pull/4413))
* Cluster: when the configuration of a joining node is converted between Pekko and Akka names, only replace the leading prefix of setting names and of class and package names. Before, later parts of a setting name and plain values such as `akka` could be changed as well ([#4396](https://github.com/apache/pekko/issues/4396), [PR4474](https://github.com/apache/pekko/pull/4474))
* Cluster: do not run a `registerOnMemberRemoved` callback twice when the member is removed ([#4437](https://github.com/apache/pekko/issues/4437))
* Cluster Sharding: during a graceful leave of the node that hosts the `ShardCoordinator`, shard regions and proxies now look for the successor coordinator while the old one is leaving. They no longer stop registering when the departing coordinator acknowledges them, ignore a late acknowledgement from it once the successor has confirmed, and keep the successor when the old node is removed ([PR4473](https://github.com/apache/pekko/pull/4473))
* Cluster Sharding: a typed entity that is passivated with the default stop message during a supervision restart, recovery or a persist now stops. Before, the stop message could be lost, and messages for the entity were buffered until `passivation.stop-timeout` stopped it ([PR4517](https://github.com/apache/pekko/pull/4517))
* Cluster Sharding: an entity that is passivated explicitly is removed from the automatic passivation strategy right away, so that a strategy with an active entity limit no longer counts it as active. The passivation stop timers are cancelled when the shard is handed off ([PR4517](https://github.com/apache/pekko/pull/4517))
* Cluster: the `cluster-leave` phase of Coordinated Shutdown now completes when the node is downed instead of leaving, when the node is not a member of the cluster, and when the cluster is shut down before the node is removed. Before, the phase waited for its timeout in these cases. A `Leave` that was dropped because the node had not joined yet is now sent again ([#4492](https://github.com/apache/pekko/issues/4492), [PR4533](https://github.com/apache/pekko/pull/4533))
* Cluster: a node that joins the cluster just before the `cluster-exiting` phase of Coordinated Shutdown now waits for its `Exiting` status. Before, the node could be shut down while `Up` or `Leaving`, and `MemberRemoved` reported that previous status ([#4492](https://github.com/apache/pekko/issues/4492), [PR4534](https://github.com/apache/pekko/pull/4534))
* Cluster: ignore the reachability observations of `Down` members when electing the leader, as is already done when checking for convergence. Before, two nodes could both act as leader until the `Down` member was removed ([#4438](https://github.com/apache/pekko/issues/4438))
* Split Brain Resolver: include unreachable `Joining`, `WeaklyUp`, and `Leaving` members in `keep-majority` and `keep-oldest` membership-change edge-case checks and tie-breakers so both sides of a partition cannot survive ([#4426](https://github.com/apache/pekko/issues/4426), [PR4448](https://github.com/apache/pekko/pull/4448))
* Split Brain Resolver (`lease-majority`): refresh the lease release condition when acting via `checkLease()`, wait for an active lease release (up to twice `operation-timeout`) before taking a new lease decision, re-acquire explicitly after a timed-out or failed release without overlapping `release()` calls or infinite retry loops, and retain and release inherited or in-flight-acquired leases across SBR actor restarts with a fresh strategy instance ([#4427](https://github.com/apache/pekko/issues/4427), [#4430](https://github.com/apache/pekko/issues/4430), [PR4448](https://github.com/apache/pekko/pull/4448))
* Split Brain Resolver: use strongly connected components instead of flat observer/subject set intersection when filtering indirectly connected nodes so cross-partition unreachability edges are preserved in clusters with 11 or more nodes and unseen remote nodes are never reclassified as reachable under partial `seenBy` states ([#4428](https://github.com/apache/pekko/issues/4428), [PR4448](https://github.com/apache/pekko/pull/4448))
* Split Brain Resolver: do not mark reachable `MemberDowned` nodes as unreachable, reset `stable-after` when `ReachabilityChanged` or `MemberRemoved` changes observations of `self`, and strip `Down` observers from active reachability while preserving peer unreachability until `ReachableMember` or `MemberRemoved` ([#4429](https://github.com/apache/pekko/issues/4429), [PR4448](https://github.com/apache/pekko/pull/4448))

#### Persistence

* Report the `AtomicWrite` count in the error for a wrong number of `asyncWriteMessages` results ([PR3788](https://github.com/apache/pekko/pull/3788))
* Persistence TestKit: propagate failures of criteria-based snapshot deletion ([PR3845](https://github.com/apache/pekko/pull/3845))
* Persistence TestKit: return stored `FilteredPayload` events with `filtered = true` and no event from the typed queries ([PR3869](https://github.com/apache/pekko/pull/3869))
* Persistence TestKit: complete the current durable state queries that filter by tag or entity type ([PR4035](https://github.com/apache/pekko/pull/4035))
* Persistence TestKit: `PersistenceProbe` now tags each event of a batch with the state for that event and takes at most one snapshot for a batch ([PR4039](https://github.com/apache/pekko/pull/4039))
* Typed persistence: `EventSourcedBehavior.lastSequenceNumber` now gives the sequence number of each new event in the event handler for commands that were stashed during recovery ([PR4338](https://github.com/apache/pekko/pull/4338))
* Typed persistence: `EventSourcedBehavior.lastSequenceNumber` now gives the recovered sequence number, instead of 0, in the `SnapshotCompleted` handler for a snapshot saved right after recovery ([PR4341](https://github.com/apache/pekko/pull/4341))
* A failed attempt to save a snapshot no longer deletes an earlier snapshot with the same sequence number from the local snapshot store. `SaveSnapshotFailure` now contains the timestamp of the failed attempt, like `SaveSnapshotSuccess`, instead of 0 ([#4390](https://github.com/apache/pekko/issues/4390), [PR4457](https://github.com/apache/pekko/pull/4457))
* Replicated Event Sourcing: start the version of a replica at 1 when it is first added to a version vector that has one other replica, such as on the first local addition to an `ORSet` ([#4391](https://github.com/apache/pekko/issues/4391), [PR4459](https://github.com/apache/pekko/pull/4459))
* Persistence Query: the events by slice firehose no longer emits an event again when it was delivered by the catch-up query before the switch to both sources, or when it is the last event of the catch-up query and the firehose has already delivered it ([#4407](https://github.com/apache/pekko/issues/4407), [PR4466](https://github.com/apache/pekko/pull/4466))
* Typed persistence: the startup error for retention criteria with delete events, and the warning when deleting events, now name `snapshot-is-optional=true`, the setting value that causes them. Before, they said `false` ([PR4484](https://github.com/apache/pekko/pull/4484))
* Durable State: `lastSequenceNumber` no longer stays one too high when a snapshot adapter throws while the new state is being persisted and the actor is resumed ([PR4500](https://github.com/apache/pekko/pull/4500))
* `EventSourcedBehavior` and `DurableStateBehavior`: a `PoisonPill` received during recovery or while persisting is no longer forgotten when a failure restarts the behavior, or when internal messages are unstashed afterwards ([PR4517](https://github.com/apache/pekko/pull/4517))

#### Streams

* TLS: a blank `pekko.stream.materializer.tls.engine` system property no longer overrides the configured engine ([PR3781](https://github.com/apache/pekko/pull/3781))
* `FileIO.fromPath` no longer treats a short read as the end of the file ([PR3815](https://github.com/apache/pekko/pull/3815))
* `FileIO.toPath` no longer loses the remainder of an element after a partial write ([PR3810](https://github.com/apache/pekko/pull/3810))
* Run the internal stage cleanup when the `postStop` of a `GraphStage` throws ([PR3814](https://github.com/apache/pekko/pull/3814))
* Some of the Scala and Java `concatLazy` and `prependLazy` variants pulled from the inactive input before it was needed. They no longer do ([PR3880](https://github.com/apache/pekko/pull/3880))
* `concatLazy` with a directly appended `Source.fromJavaStream`: do not read from the Java stream before there is demand ([PR3953](https://github.com/apache/pekko/pull/3953))
* `flatMapConcat` and `flatMapMerge`: do not read ahead in a Java stream of known size, and close the Java stream when setting it up fails ([PR4016](https://github.com/apache/pekko/pull/4016))
* `Sink.eagerFutureSink` and `Sink.eagerCompletionStageSink`: respect the demand of the inner sink at handoff and keep its cancellation cause ([PR3823](https://github.com/apache/pekko/pull/3823))
* `mapAsync` and `mapAsyncPartitioned`: safely publish the results of completed futures to the stage ([PR3920](https://github.com/apache/pekko/pull/3920))
* `mapAsyncUnordered`: do not leave a parallelism slot reserved when the function returns `null` or an already failed future ([PR3921](https://github.com/apache/pekko/pull/3921))
* `mapAsyncPartitioned` and `mapAsyncPartitionedUnordered`: apply the supervision strategy when the function throws ([PR3922](https://github.com/apache/pekko/pull/3922))
* `foldAsync`: only emit the result when there is demand and do not process a completed future twice ([PR3919](https://github.com/apache/pekko/pull/3919))
* `mapConcat`: keep emitting and complete normally after a supervised iterator failure ([PR3923](https://github.com/apache/pekko/pull/3923))
* `statefulMap`: do not run the `onComplete` function twice on cancellation ([PR3924](https://github.com/apache/pekko/pull/3924))
* `Source.queue`: complete or fail the pending offers when the stream terminates ([PR3925](https://github.com/apache/pekko/pull/3925))
* Taking a `MaterializerState` snapshot no longer fails for a connection that is closed on one side only ([PR3916](https://github.com/apache/pekko/pull/3916))
* `flatMapConcat` with parallelism: close the Java streams that are already open in later slots on cancellation or failure, and complete without waiting for more demand when the remaining substreams are empty ([PR4092](https://github.com/apache/pekko/pull/4092), [PR4094](https://github.com/apache/pekko/pull/4094), [PR4310](https://github.com/apache/pekko/pull/4310))
* `flatMapConcat` and `flatMapMerge`: safely publish the results of pending inner futures to the stage ([PR3949](https://github.com/apache/pekko/pull/3949))
* `splitAfter`: apply `Resume` to a predicate failure that happens before a substream is opened, and only start a substream when there is an element for it ([PR3952](https://github.com/apache/pekko/pull/3952), [PR3972](https://github.com/apache/pekko/pull/3972))
* Preserve the command and cancellation cause when a substream sink retries its dispatch ([PR4089](https://github.com/apache/pekko/pull/4089))
* `groupedWithin` and `groupedWeightedWithin`: emit a group that is already full when a pending element starts it, without waiting for the timer ([PR3954](https://github.com/apache/pekko/pull/3954))
* `groupedWeightedWithin` and `groupedAdjacentByWeighted`: do not let the weight of a group overflow when checking whether the next element fits. Before, a group could exceed `maxWeight` when the total weight was greater than `Long.MaxValue` ([#4547](https://github.com/apache/pekko/issues/4547), [PR4548](https://github.com/apache/pekko/pull/4548))
* `delay` and `delayWith`: reschedule the timer when a buffer overflow drops the element at the head of the buffer ([PR4282](https://github.com/apache/pekko/pull/4282))
* `scan`: keep the last accepted accumulator when resuming after the function returns `null` ([PR3938](https://github.com/apache/pekko/pull/3938))
* `recoverWith` and `recoverWithRetries`: close a Java stream source that was selected for the recovery ([PR3994](https://github.com/apache/pekko/pull/3994))
* `monitor`: record a downstream cancellation with a failure as `Failed` with that cause, not as `Finished` ([PR3951](https://github.com/apache/pekko/pull/3951))
* `Partition`: complete the remaining outlets normally when an outlet cancels with a failure after the upstream has completed ([PR3970](https://github.com/apache/pekko/pull/3970))
* `RetryFlow`: wait for demand from the wrapped flow before sending a retry, and do not lose the last response when the input closes ([PR3926](https://github.com/apache/pekko/pull/3926))
* `RestartFlow`: do not restart after one of the outer ports has terminated ([PR3927](https://github.com/apache/pekko/pull/3927))
* `DelayStrategy.linearIncreasingDelay`: the Scala DSL now accepts an initial delay that is equal to the maximum delay, and a large step no longer overflows ([PR3936](https://github.com/apache/pekko/pull/3936))
* `PartitionHub`: complete a consumer that registers after the upstream has completed while other consumers are still draining ([PR4308](https://github.com/apache/pekko/pull/4308))
* `MergeHub`, `BroadcastHub` and `PartitionHub`: release the references to producers and consumers when the hub shuts down ([PR4003](https://github.com/apache/pekko/pull/4003), [PR4353](https://github.com/apache/pekko/pull/4353), [PR4357](https://github.com/apache/pekko/pull/4357))
* `Sink.last`, `Sink.lastOption` and `Sink.takeLast`: fail the materialized result with `AbruptStageTerminationException` when the stage stops without a signal from upstream ([PR4093](https://github.com/apache/pekko/pull/4093))
* `Sink.onComplete`: do not call the callback a second time if it throws ([PR4336](https://github.com/apache/pekko/pull/4336))
* `Sink.actorRefWithBackpressure` and `ActorSink.actorRefWithBackpressure`: wait for the outstanding acknowledgement before completing, and do not create the failure message on normal cancellation ([PR3929](https://github.com/apache/pekko/pull/3929))
* `Sink.ignore`, `Sink.count` and the other discarding sinks: do not keep a reference to the last element until the next one arrives ([PR3979](https://github.com/apache/pekko/pull/3979))
* Typed `ActorFlow.ask`: do not relabel a `WatchedActorTerminatedException` that comes from an upstream `watch` ([PR3983](https://github.com/apache/pekko/pull/3983))
* `StreamConverters.asInputStream`: report an interruption during the first read as an `IOException`, follow the `InputStream` contract for empty reads and invalid ranges, and return EOF after a read has reported an upstream failure ([PR3939](https://github.com/apache/pekko/pull/3939), [PR3937](https://github.com/apache/pekko/pull/3937), [PR3984](https://github.com/apache/pekko/pull/3984))
* `StreamConverters.asOutputStream`: reject invalid ranges in `write(byte[], int, int)` and make a second `close` harmless ([PR3967](https://github.com/apache/pekko/pull/3967), [PR3975](https://github.com/apache/pekko/pull/3975))
* `Compression.gzip` and `Compression.deflate`: write all of the bytes of a sync flush, so that each element can be decoded before the next one arrives ([PR3974](https://github.com/apache/pekko/pull/3974))
* `JavaFlowSupport`: call the processor factory once for each materialization, not once when the graph is built ([PR3935](https://github.com/apache/pekko/pull/3935))
* Java DSL `RunnableGraph.named` no longer replaces the existing attributes of the graph ([PR3931](https://github.com/apache/pekko/pull/3931))
* Apply the attributes of a runnable graph, and of a linear graph that is assigned or wired in a `GraphDSL`, only once ([PR3966](https://github.com/apache/pekko/pull/3966), [PR3969](https://github.com/apache/pekko/pull/3969))
* Do not create a redundant async island when attributes are applied again to an asynchronous stage ([PR3971](https://github.com/apache/pekko/pull/3971))
* Pass the materialized values to the combiner in the right order when an identity flow is appended to a composite graph with `viaMat` ([PR4010](https://github.com/apache/pekko/pull/4010))
* Keep the stream interpreter running when the initial graph completes after registering a substream ([PR3917](https://github.com/apache/pekko/pull/3917))
* Send the rejection of an additional subscriber to that subscriber, not to the one already accepted ([PR3977](https://github.com/apache/pekko/pull/3977))
* Throw `NullPointerException` for `null` elements and failures in the subscriber used for cancelled subscriptions, as required by Reactive Streams ([PR3968](https://github.com/apache/pekko/pull/3968))
* `GraphDSL`: the error for wiring a port that is not available no longer always says that the port is already connected ([PR4103](https://github.com/apache/pekko/pull/4103))
* `MaterializerState.streamSnapshots` now accepts the sub-fusing materializer of a stage ([PR4012](https://github.com/apache/pekko/pull/4012))
* Show the user function, not an internal adapter, as the source location of `mapWithResource` in stream snapshots ([PR3860](https://github.com/apache/pekko/pull/3860))
* TLS graph-stage engine: fix startup cancellation, the ordering of `close_notify`, the detection of truncated sessions, and the delivery of pending ciphertext when the engine fails, for TLS 1.2 and TLS 1.3. A handshake failure that the TLS provider only reports when it next writes, as Bouncy Castle JSSE does for a rejected certificate, still fails the plaintext output with the `SSLException` ([#3870](https://github.com/apache/pekko/issues/3870), [PR3871](https://github.com/apache/pekko/pull/3871), [#4545](https://github.com/apache/pekko/issues/4545), [PR4546](https://github.com/apache/pekko/pull/4546))
* Do not call `onPull` or `onPush` on a closed port, or lose the terminal signal, when a completion, failure or cancellation interrupts a push or pull that the interpreter is processing ([#3895](https://github.com/apache/pekko/issues/3895), [PR3915](https://github.com/apache/pekko/pull/3915))
* `groupBy`: keep the active substreams running after the stream of substreams has been cancelled, and do not drop elements that are still buffered for other substreams ([#3910](https://github.com/apache/pekko/issues/3910), [PR3930](https://github.com/apache/pekko/pull/3930))
* Fan-out publishers: reject a duplicate subscription and end the existing subscription of that subscriber, for both Reactive Streams and Java Flow subscribers, without stalling the other subscribers ([PR3973](https://github.com/apache/pekko/pull/3973))
* Fan-out publishers: a subscriber that throws from a callback no longer affects the other subscribers, and a publisher that is still referenced after the stream has stopped no longer retains the stage and its buffered elements ([#4074](https://github.com/apache/pekko/issues/4074), [PR4076](https://github.com/apache/pekko/pull/4076))
* `RetryFlow`: do not let the retry counter overflow when a negative `maxRetries` is used for unlimited retries ([PR3946](https://github.com/apache/pekko/pull/3946))
* Java DSL `Source.maybe`: complete the materialized `CompletableFuture` when the downstream cancels, and fail it with `AbruptStageTerminationException` when the stream is stopped abruptly ([#4143](https://github.com/apache/pekko/issues/4143), [PR4418](https://github.com/apache/pekko/pull/4418))
* `Sink.count`: use the right inlet name, `countSink.in`, in debug output ([PR4455](https://github.com/apache/pekko/pull/4455))
* Do not lose the demand of a subscriber that requests an unbounded number of elements more than once while its subscription is being established. Before, the stream could stall ([#4393](https://github.com/apache/pekko/issues/4393), [PR4460](https://github.com/apache/pekko/pull/4460))
* `StreamRefs`: reject demand, completion and failure messages from an actor that is not the established partner of the sending side. Before, a second subscriber could cause more elements to be sent than the partner had requested, or end the stream ([#4380](https://github.com/apache/pekko/issues/4380), [PR4464](https://github.com/apache/pekko/pull/4464))

#### TestKit

* Java `TestKit.expectMsg(Duration, T, String)` no longer fails with a `StackOverflowError` ([PR4267](https://github.com/apache/pekko/pull/4267))
* Stream TestKit: keep the upstream failure in the `StageFailure` that `TestSinkStage` reports when the `onUpstreamFailure` callback throws ([PR4231](https://github.com/apache/pekko/pull/4231))
* Multi-node TestKit: `TestConductor.throttle` with a positive rate now gives a failed `Future` for Artery, which does not support it, instead of disconnecting the player ([PR4050](https://github.com/apache/pekko/pull/4050))
* Stream TestKit: `TestSubscriber.Probe` now reuses a subscription that was already observed with `expectSubscription` in `request` and `cancel` ([PR4279](https://github.com/apache/pekko/pull/4279))
* Stream TestKit: keep the brackets of lists and connections in the `snapshotString` output ([PR4351](https://github.com/apache/pekko/pull/4351))
* `TestActorRef` and the `CallingThreadDispatcher` now process messages that an actor unstashes on another thread, without waiting for the next message from the test thread ([#1825](https://github.com/apache/pekko/issues/1825), [PR4106](https://github.com/apache/pekko/pull/4106))

### Additions

* Named `CircuitBreaker` lookup (`CircuitBreaker.apply(id)` and `CircuitBreaker.lookup(id, system)`) now accepts any
  `ClassicActorSystemProvider` (including classic and typed `ActorSystem` instances) instead of requiring
  `ExtendedActorSystem`. Binary compatibility is preserved via deprecated `ExtendedActorSystem` overloads
  (`lookup(String, ExtendedActorSystem)` and the uncurried bridge `apply(String, ExtendedActorSystem)`). Callers
  passing a statically typed `ExtendedActorSystem` to `CircuitBreaker.lookup` will see a deprecation warning and can
  drop the cast or pass `ActorSystem`/`ClassicActorSystemProvider`. Scala code that has both an implicit classic
  `ActorSystem` (or `ExtendedActorSystem`) and an implicit typed `ActorSystem` in scope will now find
  `CircuitBreaker(id)` ambiguous; pass the system explicitly with `CircuitBreaker(id)(system)`
  ([PR4514](https://github.com/apache/pekko/pull/4514))
* Add a `named-groups` setting to the TLS settings of Artery and classic remoting, to choose the named groups of the TLS key exchange. This makes it possible to prefer or require a hybrid ML-KEM key exchange such as `X25519MLKEM768`. See @ref:[Remote Security](../remote-security.md) ([PR3843](https://github.com/apache/pekko/pull/3843))
* Add `ZstdDictionaryContentType` and `ZstdDictionary.withContentType`, to support dictionaries that must always be used as raw content ([PR3774](https://github.com/apache/pekko/pull/3774))
* Streams: @ref:[`Sink.eagerFutureSink`](../stream/operators/Sink/eagerFutureSink.md) and
  @ref:[`Sink.eagerCompletionStageSink`](../stream/operators/Sink/eagerCompletionStageSink.md) now accept
  an explicit prefetch of `0` to wait for demand from the selected sink. The one-argument methods still prefetch one element.
  A Scala method value without an expected type may now be ambiguous: for example, `Sink.eagerFutureSink[Int, Int]`
  in Scala 3 or `Sink.eagerFutureSink[Int, Int] _` in Scala 2.13. Give it a function type or use a one-argument lambda.
  ([PR3893](https://github.com/apache/pekko/pull/3893))
* Streams: @ref:[`RestartSourceWithContext.withBackoff`](../stream/operators/RestartSourceWithContext/withBackoff.md) and
  @ref:[`RestartSourceWithContext.onFailuresWithBackoff`](../stream/operators/RestartSourceWithContext/onFailuresWithBackoff.md)
  restart a `SourceWithContext` with a backoff and keep the context of each element ([PR4480](https://github.com/apache/pekko/pull/4480))
* Discovery: `Lookup.withDiscardCache` asks the discovery method to drop any cached result and resolve again.
  @ref:[DNS discovery](../discovery/index.md#discovery-method-dns) supports it, for both SRV and A/AAAA lookups ([PR4482](https://github.com/apache/pekko/pull/4482))
* Persistence: `EventWriter.Write` can ask for sequence number gaps to be filled for each write, so that one
  `EventWriter` can serve producers that expect gaps and producers that don't. The
  `pekko.persistence.typed.event-writer.fill-sequence-number-gaps` setting still enables it for all writes ([PR4477](https://github.com/apache/pekko/pull/4477))
* Durable State: a `DurableStateBehavior` can store a @ref:[change event](../typed/durable-state/persistence.md#change-events)
  with each update and delete, using a `ChangeEventHandler`. The change events can be read with the events by slice
  queries. The durable state store plugin must implement `DurableStateUpdateWithChangeEventStore`. This API may change
  ([PR4478](https://github.com/apache/pekko/pull/4478), [PR4500](https://github.com/apache/pekko/pull/4500))
* `ByteString.containsSlice(Array[Byte])`, so that a byte array does not have to be wrapped in a `Seq` ([PR4518](https://github.com/apache/pekko/pull/4518))

### Performance

* Avoid copying the chunks of chunked reliable delivery messages when serializing them ([PR3833](https://github.com/apache/pekko/pull/3833))
* Streams: run `Sink.foreach` as a single stage, instead of a `map` followed by an ignoring sink ([PR4468](https://github.com/apache/pekko/pull/4468))
* Streams: `Framing.delimiter` no longer searches the same bytes again after a partial match of the delimiter, and compares delimiters without allocating. This matters most for large frames that contain the first byte of a multi-byte delimiter ([PR4504](https://github.com/apache/pekko/pull/4504), [PR4506](https://github.com/apache/pekko/pull/4506))
* `ByteString`: speed up `indexOf` with a start index on strings made of many fragments, and the comparison of short byte sequences ([PR4507](https://github.com/apache/pekko/pull/4507))
* `ByteString`: `indexOfSlice` and `lastIndexOfSlice` compare candidate matches up to 8 bytes at a time and avoid boxing when the slice is a `ByteString`. This matters most for longer slices and for strings made of many fragments ([PR4510](https://github.com/apache/pekko/pull/4510), [PR4518](https://github.com/apache/pekko/pull/4518))

### Removed

* The deprecated `pekko-cluster` JMX client script has been removed. The JMX MBeans are unchanged ([PR3779](https://github.com/apache/pekko/pull/3779))

### Dependency Changes

* netty 4.2.22.Final
* jackson 2.23.1 (pekko-serialization-jackson) and jackson 3.3.1 (pekko-serialization-jackson3)
* aeron 1.54.4 and agrona 2.7.2
* protobuf-java 4.37.1
* lightbend/config 1.4.10
* lz4-java 1.16.0
* zstd-jni 1.6.0-2
* lmdbjava 0.10.0
* asn-one 0.8.0
