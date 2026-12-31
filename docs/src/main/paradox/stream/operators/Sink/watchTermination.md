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

# Sink.watchTermination

Wraps a sink so that in addition to the original materialized value a @scala[`Future[Done]`] @java[`CompletionStage<Done>`] is materialized that only completes after the wrapped sink has fully terminated, including its `postStop` lifecycle hook.

@ref[Sink operators](../index.md#sink-operators)

## Signature

@apidoc[Sink.watchTermination](Sink) { scala="#watchTermination[Mat2](matF:(Mat,scala.concurrent.Future[org.apache.pekko.Done])=&gt;Mat2):org.apache.pekko.stream.scaladsl.Sink[In,Mat2]" java="#watchTermination(org.apache.pekko.japi.function.Function2)" }


## Description

Wraps a sink so that in addition to the original materialized value a @scala[`Future[Done]`] @java[`CompletionStage<Done>`] is materialized
that completes when the wrapped sink has fully terminated: it completes with success after the wrapped sink's `postStop`
lifecycle hook and internal cleanup run, or fails if a stage in the wrapped sink fails.

This differs from @ref[watchTermination](../Source-or-Flow/watchTermination.md), which is placed *before* the sink and
therefore only signals when the upstream of the sink has terminated. Because `Sink.watchTermination` wraps the sink
itself, the materialized @scala[`Future`] @java[`CompletionStage`] waits for synchronous cleanup such as
a final commit in `postStop`. It does not replace the sink's own materialized result. Use `Keep.both`
to retain that result, for example to check errors reported only in an `IOResult`.

Supports sinks built from GraphStages and `Sink.cancelled`, including `Sink.foreach`, `Sink.fold`,
`Sink.combine` and GraphDSL graphs of supported stages. An empty `Sink.combine` cancels its input like
`Sink.cancelled` and retains its empty materialized collection. A watched `Sink.cancelled` requests cancellation
on startup, subject to the stream's cancellation strategy. The future waits for every stage in the wrapped
graph to run its `postStop` and internal cleanup, including stages in separate async islands. It does not
wait for upstream stages outside that graph to observe cancellation.
Wrapping a sink containing other module types throws an `IllegalArgumentException`. Examples include
`Sink.fromSubscriber`, the sink returned by `preMaterialize`, and
@scala[`Sink.asPublisher(fanout = false)`] @java[`Sink.asPublisher(AsPublisher.WITHOUT_FANOUT)`].

The future fails if a stage fails, including an exception from `postStop`, or if the stream is abruptly
terminated. Cancellation with a non-failure cause completes it successfully; cancellation with
a failure cause fails it. If several stages fail,
one of the failures is reported after all stages have stopped. An upstream failure handled by the
wrapped sink does not fail the future.

Only stages already present in the wrapped graph are observed. Sinks created later by `Sink.lazySink`,
`Sink.fromMaterializer`, or operators that materialize substreams are not observed, even when they
run in the same interpreter actor. For those operators, the future only awaits the outer stage's cleanup.
To observe a dynamically created sink, apply `watchTermination` to that sink inside the factory.
Independently materialized streams and asynchronous work started by a lifecycle hook are not awaited
after that hook returns.

The interpreter still attempts internal cleanup if `postStop` throws a non-fatal exception, and
reports the failure after the cleanup attempt.

## Examples

This overload of `Sink.combine` discards the materialized values of both branches. Use
`watchTermination` to get a single signal after both have stopped.

Scala
:   @@snip [WatchTermination.scala](/docs/src/test/scala/docs/stream/operators/sink/WatchTermination.scala) { #watchTermination }

Java
:   @@snip [WatchTermination.java](/docs/src/test/java/jdocs/stream/operators/sink/WatchTermination.java) { #watchTermination }

## Reactive Streams semantics

@@@div { .callout }

**backpressures** when the wrapped sink backpressures

**cancels** when the wrapped sink cancels

@@@
