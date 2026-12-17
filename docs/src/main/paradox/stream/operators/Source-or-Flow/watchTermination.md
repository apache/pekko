<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# watchTermination

At materialization, the combiner receives a @scala[`Future[Done]`]@java[`CompletionStage<Done>`] that reports completion, failure or downstream cancellation at this point in the stream.

@ref[Watching status operators](../index.md#watching-status-operators)

## Signature

@apidoc[Source.watchTermination](Source) { scala="#watchTermination[Mat2](matF:(Mat,scala.concurrent.Future[org.apache.pekko.Done])=&gt;Mat2):FlowOpsMat.this.ReprMat[Out,Mat2]" java="#watchTermination(org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.watchTermination](Flow) { scala="#watchTermination[Mat2](matF:(Mat,scala.concurrent.Future[org.apache.pekko.Done])=&gt;Mat2):FlowOpsMat.this.ReprMat[Out,Mat2]" java="#watchTermination(org.apache.pekko.japi.function.Function2)" }


## Description

The combiner runs when the stream is materialized, not when it terminates.
It takes the previous materialized value and the watch and returns the new materialized value.

- Normal upstream completion or ordinary downstream cancellation completes the watch successfully with `Done`.
- An upstream failure fails the watch with the same error.
- If a downstream cancellation carrying a failure reaches the still-open watch, it fails with that cause.
  Not every downstream error reaches this point.
- If the stage stops without observing completion, failure or cancellation, the watch fails with
  `AbruptStageTerminationException`.

A successful watch does not mean that all input was consumed, the entire graph finished or the sink completed its cleanup.
The operator otherwise passes through elements unchanged.

To wait for the sink's own synchronous cleanup, including `postStop`, use
@ref[Sink.watchTermination](../Sink/watchTermination.md).

## Examples

@scala[`Keep.right`]@java[`Keep.right()`] keeps the watch. When attaching the sink,
@scala[`Keep.both`]@java[`Keep.both()`] retains both the watch and the sink's result.
Here `take(3)` ends the stream early: the watch succeeds, but the sink collects only 1, 2 and 3.
The callbacks can run in either order.

Scala
:   @@snip [WatchTermination.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/WatchTermination.scala) { #watchTermination }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #watchTermination }

## Reactive Streams semantics

@@@div { .callout }

**emits** when input has an element available

**backpressures** when output backpressures

**completes** when upstream completes

**cancels** when downstream cancels

@@@

