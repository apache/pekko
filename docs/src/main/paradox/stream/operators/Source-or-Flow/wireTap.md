<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# wireTap

Observe elements with a function or a side `Sink` while forwarding them downstream.

@ref[Fan-out operators](../index.md#fan-out-operators)

## Signature

@apidoc[Source.wireTap](Source) { scala="#wireTap(f:Out=&gt;Unit):FlowOps.this.Repr[Out]" java="#wireTap(org.apache.pekko.japi.function.Procedure)" }
@apidoc[Flow.wireTap](Flow) { scala="#wireTap(f:Out=&gt;Unit):FlowOps.this.Repr[Out]" java="#wireTap(org.apache.pekko.japi.function.Procedure)" }
@apidoc[Source.wireTap](Source) { scala="#wireTap(that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_]):FlowOps.this.Repr[Out]" java="#wireTap(org.apache.pekko.stream.Graph)" }
@apidoc[Flow.wireTap](Flow) { scala="#wireTap(that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_]):FlowOps.this.Repr[Out]" java="#wireTap(org.apache.pekko.stream.Graph)" }


## Description

With `wireTap(f)`, the stream calls `f` synchronously before forwarding each element. A slow function
slows the stream. If `f` throws a non-fatal exception, the stream still forwards the element.
The default supervision strategy (`Stop`) disables the tap for the rest of the stream.
With `Resume` or `Restart`, the tap runs again on the next element.

With the `Sink` overload, each element goes to the main output. If the tap outlet has demand, it also
receives the element. Otherwise the junction keeps the latest element for the tap, replacing any previous
pending element.

![wireTap marble diagram](../../../images/operators/wireTap.svg)

For example, suppose the main output receives `1`, `2` and `3` before the tap requests anything. The tap can
then receive `3` without waiting for the main output to request `4`.

The junction keeps at most one pending element for the tap. Buffers or asynchronous boundaries further
down the tap branch can hold additional elements. The stream can end without delivering the pending element.

Use @ref[alsoTo](alsoTo.md) if the side `Sink` should backpressure the main stream.

## Reactive Streams semantics

@@@div { .callout }

**emits** to the main output when an element is available and the main output has demand

**backpressures** when the main output backpressures

**completes** when upstream completes

**cancels** when the main output cancels

@@@

