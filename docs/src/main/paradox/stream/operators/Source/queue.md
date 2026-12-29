<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.queue

Materialize a `BoundedSourceQueue` or `SourceQueue` onto which elements can be pushed for emitting from the source.

@ref[Source operators](../index.md#source-operators)

@@@ warning { title="Deprecation notice (since 2.0.0)" }

The `Source.queue` overloads that accept an @apidoc[OverflowStrategy] and materialize a `SourceQueueWithComplete` are **deprecated**. Their asynchronous `offer` @scala[`Future`]@java[`CompletionStage`] can hang indefinitely under `OverflowStrategy.backpressure` when downstream stalls, which has caused real-world deadlocks.

Prefer `Source.queue[T](bufferSize)` (this page), which materializes a @apidoc[BoundedSourceQueue] with synchronous feedback and drop-newest overflow. For backpressure towards the producer, use @ref:[`Source.actorRefWithBackpressure`](actorRefWithBackpressure.md) (single imperative producer) or `MergeHub.source` (multiple producers). See the [migration table](#migrating-from-the-deprecated-overflowstrategy-overloads) below for a per-strategy replacement.

@@@

## Signature (`BoundedSourceQueue`)

@apidoc[Source.queue](Source$) { scala="#queue[T](bufferSize:Int):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.stream.scaladsl.BoundedSourceQueue[T]]" java="#queue(int)" }

## Description (`BoundedSourceQueue`)

The `BoundedSourceQueue` is an optimized variant of the `SourceQueue` which will drop the newest elements when back pressuring and buffer is full. 
The `BoundedSourceQueue` will give immediate, synchronous feedback whether an element was accepted or not and is therefore recommended for situations where overload and dropping elements is expected and needs to be handled quickly.

![Source.queue marble diagram](../../../images/operators/Source/queue.svg)

In contrast, the `SourceQueue` offers more variety of `OverflowStrategies` but feedback is only asynchronously provided through a @scala[`Future`]@java[`CompletionStage`] value. 
In cases where elements need to be discarded quickly at times of overload to avoid out-of-memory situations, delivering feedback asynchronously can itself become a problem. 
This happens if elements come in faster than the feedback can be delivered in which case the feedback mechanism itself is part of the reason that an out-of-memory situation arises.

In summary, prefer `BoundedSourceQueue` over `SourceQueue` especially in high-load scenarios. 
Use `SourceQueue` if you need one of the other `OverflowStrategies`.

The `BoundedSourceQueue` contains a buffer that can be used by many producers on different threads.
When the buffer is full, the `BoundedSourceQueue` will not accept more elements.
The return value of `BoundedSourceQueue.offer()` immediately returns a `QueueOfferResult` (as opposed to an asynchronous value returned by `SourceQueue`).
A synchronous result is important in order to avoid situations where offer acknowledgements are handled slower than the rate of which elements are offered, which will eventually lead to an Out Of Memory error.

## Example (`BoundedSourceQueue`)

Scala
:   @@snip [IntegrationDocSpec.scala](/docs/src/test/scala/docs/stream/IntegrationDocSpec.scala) { #source-queue-synchronous }

Java
:   @@snip [IntegrationDocTest.java](/docs/src/test/java/jdocs/stream/IntegrationDocTest.java) { #source-queue-synchronous }

## Signature (`SourceQueue`)

@@@ warning

These two overloads are deprecated since 2.0.0. See the [migration table](#migrating-from-the-deprecated-overflowstrategy-overloads) below.

@@@

@apidoc[Source.queue](Source$) { scala="#queue[T](bufferSize:Int,overflowStrategy:org.apache.pekko.stream.OverflowStrategy):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.stream.scaladsl.SourceQueueWithComplete[T]]" java="#queue(int,org.apache.pekko.stream.OverflowStrategy)" }
@apidoc[Source.queue](Source$) { scala="#queue[T](bufferSize:Int,overflowStrategy:org.apache.pekko.stream.OverflowStrategy,maxConcurrentOffers:Int):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.stream.scaladsl.SourceQueueWithComplete[T]]" java="#queue(int,org.apache.pekko.stream.OverflowStrategy,int)" }

## Description (`SourceQueue`)

Materialize a `SourceQueue` onto which elements can be pushed for emitting from the source. The queue contains
a buffer, if elements are pushed onto the queue faster than the source is consumed the overflow will be handled with
a strategy specified by the user. `SourceQueue.offer` reports whether an element was accepted. `Enqueued` acknowledges
acceptance into the buffer or emission when demand is already available; it does not confirm downstream processing.

`complete()` drains buffered elements and accepted pending offers in order as downstream demand allows. If downstream
cancels instead, pending offers are resolved with `QueueOfferResult.QueueClosed`. If the queue is failed explicitly or
by the overflow strategy, they resolve with `QueueOfferResult.Failure` carrying the failure cause. Abrupt materializer
shutdown fails their @scala[`Future`]@java[`CompletionStage`] with `StreamDetachedException`. Elements already acknowledged
as `Enqueued` can still be discarded on cancellation or failure.

In combination with the queue, the @ref[`throttle`](./../Source-or-Flow/throttle.md) operator can be used to control the processing to a given limit, e.g. `5 elements` per `3 seconds`.

## Example (`SourceQueue`)

Scala
:   @@snip [IntegrationDocSpec.scala](/docs/src/test/scala/docs/stream/IntegrationDocSpec.scala) { #source-queue }

Java
:   @@snip [IntegrationDocTest.java](/docs/src/test/java/jdocs/stream/IntegrationDocTest.java) { #source-queue }

## Reactive Streams semantics

@@@div { .callout }

**emits** when there is demand and the queue contains elements

**completes** after `complete()` on the materialized queue once buffered elements and accepted pending offers have been emitted

@@@

## Migrating from the deprecated OverflowStrategy overloads

| Old call | Replacement |
|----------|-------------|
| `Source.queue(n, OverflowStrategy.dropNew)` (`dropNew` was removed in 2.0.0) | `Source.queue[T](n)`, which has the same semantics: the offered element is dropped when the buffer is full. |
| `Source.queue(n, OverflowStrategy.dropHead)` | `Source.queue[T](n)` if dropping the offered element instead of the oldest buffered one is acceptable. Otherwise build a custom @apidoc[GraphStage] with a FIFO buffer that drops the head. |
| `Source.queue(n, OverflowStrategy.dropTail)` | `Source.queue[T](n)` if dropping the offered element instead of the youngest buffered one is acceptable. `BoundedSourceQueue` leaves the buffer unchanged and reports `QueueOfferResult.Dropped` for the offered element. |
| `Source.queue(n, OverflowStrategy.dropBuffer)` | `Source.queue[T](n)` combined with a @apidoc[GraphStage] that clears the buffer on overflow, or rework the producer to tolerate drops. |
| `Source.queue(n, OverflowStrategy.fail)` | `Source.queue[T](n)` and, on `QueueOfferResult.Dropped`, call `BoundedSourceQueue.fail` with a `BufferOverflowException`. |
| `Source.queue(n, OverflowStrategy.backpressure)` | @ref:[`Source.actorRefWithBackpressure`](actorRefWithBackpressure.md) (single imperative producer) or `MergeHub.source` (multiple producers). |

`SourceQueueWithComplete.offer` returned a @scala[`Future[QueueOfferResult]`]@java[`CompletionStage<QueueOfferResult>`]; `BoundedSourceQueue.offer` returns `QueueOfferResult` synchronously. Call sites that previously chained `.map`/`.flatMap` on the offer future can usually be rewritten as a direct `match`/`switch` on the result.

### Dropping elements (`dropHead`, `dropTail`, `dropBuffer`)

`BoundedSourceQueue` drops the element being offered when the buffer is full and tells the caller synchronously, instead of completing a @scala[`Future`]@java[`CompletionStage`].

Before:

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #drop-before }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #drop-before }

After:

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #drop-after }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #drop-after }

### Failing the stream on overflow (`fail`)

`BoundedSourceQueue` reports `QueueOfferResult.Dropped` instead of failing the stream. To keep the old behavior, fail the queue yourself:

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #fail-after }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #fail-after }

### Backpressuring the producer (`backpressure`)

A typical use of `OverflowStrategy.backpressure` offers the next element only after the previous offer completed:

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #backpressure-before }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #backpressure-before }

For a single producer using classic actors, combine @ref:[`Source.actorRefWithBackpressure`](actorRefWithBackpressure.md) with `ask`. After emitting an element, the source acknowledges the sender of that message, completing the corresponding `ask` @scala[`Future`]@java[`CompletionStage`]. Wait for that acknowledgement before sending the next element. If a second element arrives while the first is still pending, the stream fails.

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #backpressure-single-producer }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #backpressure-single-producer }

With typed actors, pass the producer's `ActorRef` as `ackTo` when calling @ref:[`ActorSource.actorRefWithBackpressure`](../ActorSource/actorRefWithBackpressure.md). Send one element to the materialized `ActorRef`, then wait for `ackMessage` before sending the next. The source sends each acknowledgement to the configured `ackTo`, not to a per-message `replyTo` supplied by `ask`.

In both APIs, the acknowledgement means the source emitted the element, not that downstream processing has finished.

For multiple producers, or when `maxConcurrentOffers` was greater than 1, use @ref:[`MergeHub.source`](../../stream-dynamic.md#using-the-mergehub). Each producer becomes a stream connected to the materialized `Sink` and is back-pressured on its own. If the elements already come from a stream (an iterator, a `Future`, another `Source`), connecting that stream directly is usually simpler than offering elements one at a time.

Scala
:   @@snip [QueueMigrationDocSpec.scala](/docs/src/test/scala/docs/stream/operators/source/QueueMigrationDocSpec.scala) { #backpressure-multiple-producers }

Java
:   @@snip [QueueMigrationDocTest.java](/docs/src/test/java/jdocs/stream/operators/source/QueueMigrationDocTest.java) { #backpressure-multiple-producers }
