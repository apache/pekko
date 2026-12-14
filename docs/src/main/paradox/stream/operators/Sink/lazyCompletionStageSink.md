<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.lazyCompletionStageSink

Defers creation and materialization of a `Sink` until there is a first element.

@ref[Sink operators](../index.md#sink-operators)


## Description

When the first element arrives, `lazyCompletionStageSink` calls the factory to get a `CompletionStage`
of a sink. If the nested sink is materialized, the outer `CompletionStage<M>` provides its materialized
value `M`. If `M` is itself a `CompletionStage`, the outer stage does not wait for it to complete.

![Sink.lazyCompletionStageSink marble diagram](../../../images/operators/Sink/lazyCompletionStageSink.svg)

If upstream ends before the first element, the factory is not called:

* If upstream completes normally, the outer stage completes exceptionally with `NeverMaterializedException`.
* If upstream fails, the outer stage completes exceptionally with the upstream error.

If the factory throws a non-fatal exception or the stage it returns completes exceptionally,
the outer stage reports the factory error unless it has already failed. An upstream failure
can still fail the outer stage before the factory result is processed. In that case, the nested
sink is not materialized.

The first element triggers the factory call. The factory takes no arguments.
On a normal run, the nested sink receives that element on its first pull.
If the first element determines which sink to use, inspect the prefix returned by
@ref:[`prefixAndTail(1)`](../Source-or-Flow/prefixAndTail.md) outside the factory.

If you need empty streams to complete normally, use
@ref:[eagerCompletionStageSink](eagerCompletionStageSink.md).

See also @ref:[lazySink](lazySink.md), @ref:[completionStageSink](completionStageSink.md).

## Reactive Streams semantics

@@@div { .callout }

**cancels** if the factory fails or the nested sink cancels

**backpressures** when initialized and when created sink backpressures

@@@


