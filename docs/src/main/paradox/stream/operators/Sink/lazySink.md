<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.lazySink

Defers creation and materialization of a `Sink` until there is a first element.

@ref[Sink operators](../index.md#sink-operators)

## Signature

@apidoc[Sink.lazySink](Sink$) { scala="#lazySink[T,M](create:()=&gt;org.apache.pekko.stream.scaladsl.Sink[T,M]):org.apache.pekko.stream.scaladsl.Sink[T,scala.concurrent.Future[M]]" java="#lazySink(org.apache.pekko.japi.function.Creator)" }


## Description

When the first element arrives, `lazySink` calls the factory. If the nested sink is materialized,
the outer @scala[`Future[M]`]@java[`CompletionStage<M>`] provides its materialized value `M`.
For example, with @ref[Sink.head](head.md), `M` is itself a @scala[`Future`]@java[`CompletionStage`]
for the first element. The outer result does not wait for that inner result to complete.

If upstream ends before the first element, the factory is not called:

* If upstream completes normally, the outer result fails with `NeverMaterializedException`.
* If upstream fails, the outer result fails with the upstream error.

If the factory throws a non-fatal exception, the outer result fails with that exception.
Even after the factory returns a sink, an upstream failure can prevent it from being materialized.
In that case, the outer result fails with the upstream error.

Can be combined with @ref[prefixAndTail](../Source-or-Flow/prefixAndTail.md) to base the sink on the first element.

See also: 

 * @ref:[Sink.lazyFutureSink](lazyFutureSink.md) and @ref:[lazyCompletionStageSink](lazyCompletionStageSink.md).
 * @ref:[Source.lazySource](../Source/lazySource.md)
 * @ref:[Flow.lazyFlow](../Flow/lazyFlow.md)

## Examples

In this example we side effect from `Flow.map`, the sink factory and `Sink.foreach` so that the order becomes visible,
the nested sink is only created once the element has passed `map`: 

Scala
:   @@snip [Lazy.scala](/docs/src/test/scala/docs/stream/operators/sink/Lazy.scala) { #simple-example }

Java
:   @@snip [Lazy.java](/docs/src/test/java/jdocs/stream/operators/sink/Lazy.java) { #simple-example }



## Reactive Streams semantics

@@@div { .callout }

**cancels** if the factory fails or the nested sink cancels

**backpressures** when initialized and when created sink backpressures

@@@


