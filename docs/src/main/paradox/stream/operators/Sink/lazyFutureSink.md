<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.lazyFutureSink

Defers creation and materialization of a `Sink` until there is a first element.

@ref[Sink operators](../index.md#sink-operators)

## Signature

@apidoc[Sink.lazyFutureSink](Sink$) { scala="#lazyFutureSink[T,M](create:()=&gt;scala.concurrent.Future[org.apache.pekko.stream.scaladsl.Sink[T,M]]):org.apache.pekko.stream.scaladsl.Sink[T,scala.concurrent.Future[M]]" }


## Description

When the first element arrives, `lazyFutureSink` calls the factory to get a `Future` of a sink.
If the nested sink is materialized, the outer `Future[M]` provides its materialized value `M`.
If `M` is itself a `Future`, the outer future does not wait for it to complete.

![Sink.lazyFutureSink marble diagram](../../../images/operators/Sink/lazyFutureSink.svg)

If upstream ends before the first element, the factory is not called:

* If upstream completes normally, the outer future fails with `NeverMaterializedException`.
* If upstream fails, the outer future fails with the upstream error.

If the factory throws a non-fatal exception or returns a failed future,
the outer future reports the factory error unless it has already failed. An upstream failure
can still fail the outer future before the factory result is processed. In that case, the nested
sink is not materialized.

The first element triggers the factory call. The factory takes no arguments.
On a normal run, the nested sink receives that element on its first pull.
If the first element determines which sink to use, inspect the prefix returned by
@ref:[`prefixAndTail(1)`](../Source-or-Flow/prefixAndTail.md) outside the factory.

If you need empty streams to complete normally, use @ref:[eagerFutureSink](eagerFutureSink.md).

See also @ref:[lazySink](lazySink.md), @ref:[futureSink](futureSink.md).

## Reactive Streams semantics

@@@div { .callout }

**cancels** if the factory fails or the nested sink cancels

**backpressures** when initialized and when created sink backpressures

@@@


