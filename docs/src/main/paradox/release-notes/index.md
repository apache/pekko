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

# Release Notes

@@toc { depth=1 }

## Unreleased

* Typed actors: An adapted message (`messageAdapter`, `ask`, `askWithStatus`, `pipeToSelf`) no longer
  resets the receive timeout when the resulting protocol command implements `NotInfluenceReceiveTimeout`.
  To restart the interval explicitly, call `setReceiveTimeout` again. Typed actors also ignore queued
  notifications from superseded deadlines. Classic actors are unchanged.
  ([PR4326](https://github.com/apache/pekko/pull/4326))
* Streams: Once a cancellation has closed a `GraphStage` inlet, a later `completeStage()` or `failStage(ex)` no
  longer replaces the cause sent upstream. For example, `cancel(in, cause)` followed by `completeStage()` now sends
  `cause` upstream. With the default `PropagateFailure` strategy, `cancel(in)` followed by `failStage(ex)` now causes
  normal cancellation upstream rather than propagating `ex` upstream. Open downstream outlets still receive the
  failure. ([PR3890](https://github.com/apache/pekko/pull/3890))
* Streams: Under `CancellationStrategy.AfterDelay`, a `GraphStage` inlet now schedules at most one delayed
  cancellation and ignores subsequent `cancel`, `completeStage`, or `failStage` calls on that inlet while the
  timer is pending, preserving the first accepted cancellation cause. ([PR3892](https://github.com/apache/pekko/pull/3892))
* Stream TestKit: In 2.0.0, the `java.time.Duration` overload of `expectNextWithTimeoutPF` passed the `OnNext`
  event to the matcher. It now passes the element. To keep matching `OnNext`, use `expectEventWithTimeoutPF`.
  For that event matcher, use `TestSubscriber.SubscriberEvent` instead of `Object` as the Java `PFBuilder` input type.
  ([PR4230](https://github.com/apache/pekko/pull/4230))
* Streams: The bounded `Source.iterate` no longer emits the first value rejected by its predicate.
  For example, `Source.iterate(0)(_ < 2, _ + 1)` now emits `0, 1` instead of `0, 1, 2`.
  If the seed is rejected, the source is empty. The unbounded Java DSL overload is unchanged.
  ([PR3918](https://github.com/apache/pekko/pull/3918))
* Cluster Sharding Typed: Dynamic `ShardedDaemonProcess` worker startup (`initWithContext`/rescaling)
  now confirms the scale state using the coordinator's Distributed Data read consistency
  (`ReadMajorityPlus`/`ReadAll` with `waiting-for-state-timeout`) instead of `ReadLocal`, and requires
  a completed state matching the revision and worker count. With the default `read-majority-plus = 5`,
  clusters of roughly ten nodes or fewer cannot start dynamic workers while any node is unreachable
  until downed; failed read attempts stop and are retried only on the next `keep-alive-interval`.
  ([PR4347](https://github.com/apache/pekko/pull/4347))
* Streams: @ref:[`Sink.eagerFutureSink`](../stream/operators/Sink/eagerFutureSink.md) and
  @ref:[`Sink.eagerCompletionStageSink`](../stream/operators/Sink/eagerCompletionStageSink.md) now accept
  an explicit prefetch of `0` to wait for demand from the selected sink. The one-argument methods still prefetch one element.
  A Scala method value without an expected type may now be ambiguous: for example, `Sink.eagerFutureSink[Int, Int]`
  in Scala 3 or `Sink.eagerFutureSink[Int, Int] _` in Scala 2.13. Give it a function type or use a one-argument lambda.
  ([PR3893](https://github.com/apache/pekko/pull/3893))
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
* Cluster Sharding: `pekko.cluster.sharding.snapshot-after` is now validated to be greater than `0` when
  creating classic or typed `ClusterShardingSettings.TuningParameters` (throwing `IllegalArgumentException`
  for `0` or negative values). Previously, `snapshot-after = 0` caused division-by-zero failures only when
  event-sourced persistence was used, while being ignored in `ddata`-only setups; configurations with
  `snapshot-after <= 0` will now fail fast at settings creation regardless of store mode.
  ([PR4458](https://github.com/apache/pekko/pull/4458))

@@@ index

* [2.0 Releases](releases-2.0.md)
* [1.7 Releases](releases-1.7.md)
* [1.6 Releases](releases-1.6.md)
* [1.5 Releases](releases-1.5.md)
* [1.4 Releases](releases-1.4.md)
* [1.3 Releases](releases-1.3.md)
* [1.2 Releases](releases-1.2.md)
* [1.1 Releases](releases-1.1.md)
* [1.0 Releases](releases-1.0.md)

@@@
