<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# zipLatestWith

Combines elements from multiple sources through a `combine` function and passes the returned value downstream, picking always the latest element of each.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.zipLatestWith](Source) { scala="#zipLatestWith[Out2,Out3](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[Out2],_])(combine:(Out,Out2)=&gt;Out3):FlowOps.this.Repr[Out3]" java="#zipLatestWith(org.apache.pekko.stream.Graph,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.zipLatestWith](Flow) { scala="#zipLatestWith[Out2,Out3](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[Out2],_])(combine:(Out,Out2)=&gt;Out3):FlowOps.this.Repr[Out3]" java="#zipLatestWith(org.apache.pekko.stream.Graph,org.apache.pekko.japi.function.Function2)" }
@apidoc[Source.zipLatestWith](Source) { scala="#zipLatestWith[Out2,Out3](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[Out2],_],eagerComplete:Boolean)(combine:(Out,Out2)=&gt;Out3):FlowOps.this.Repr[Out3]" java="#zipLatestWith(org.apache.pekko.stream.Graph,boolean,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.zipLatestWith](Flow) { scala="#zipLatestWith[Out2,Out3](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[Out2],_],eagerComplete:Boolean)(combine:(Out,Out2)=&gt;Out3):FlowOps.this.Repr[Out3]" java="#zipLatestWith(org.apache.pekko.stream.Graph,boolean,org.apache.pekko.japi.function.Function2)" }


## Description

Combines elements from each of multiple sources through a `combine` function and passes the returned value downstream, picking always the latest element of each.

![zipLatestWith marble diagram](../../../images/operators/zipLatestWith.svg)

No element is emitted until every input has supplied at least one value. For each output, the `combine` function
receives the latest value from each input.

For example, when combining readings with settings, the stage may receive a reading and wait for the first
setting before requesting another reading, even if downstream is ready. The stage uses the latest values
it has received. It does not guarantee continuous consumption of readings while it waits.

With `eagerComplete = true` (the default), the stream completes when the first upstream finishes,
unless new input values are waiting to be combined. In that case, the stage waits for every input to have a value
and for downstream demand, emits one final combination, then completes.

With `eagerComplete = false`, the stage keeps the last value from a completed input and continues combining
updates from the other inputs. It completes after all inputs finish and any final combination is emitted.

In either mode, an upstream that completes without ever emitting an element ends the stream immediately.

## Reactive Streams semantics

@@@div { .callout }

**emits** when downstream has demand, every input has supplied a value, and there is a new element to combine

**backpressures** when downstream backpressures. An input that has supplied a value may also be backpressured
                  while the stage waits for the first value from the other input, even with downstream demand.

**completes** immediately if an upstream completes without ever emitting an element. Otherwise, the first
              upstream completion (default), or the last if `eagerComplete = false`, ends the stream.
              If a combination is pending, it is emitted before completion.

**cancels** when downstream cancels

@@@

