<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# alsoToAll

Attaches the given @apidoc[Sink]s to this @apidoc[Flow], meaning that elements that pass through this @apidoc[Flow] will also be sent to all those @apidoc[Sink]s.

@ref[Fan-out operators](../index.md#fan-out-operators)

## Signature

@apidoc[Source.alsoToAll](Source) { scala="#alsoToAll(those:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_]*):FlowOps.this.Repr[Out]" java="#alsoToAll(org.apache.pekko.stream.Graph*)" }
@apidoc[Flow.alsoToAll](Flow) { scala="#alsoToAll(those:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_]*):FlowOps.this.Repr[Out]" java="#alsoToAll(org.apache.pekko.stream.Graph*)" }

## Description

Attaches the given @apidoc[Sink]s to this @apidoc[Flow], meaning that elements that pass through this @apidoc[Flow]
will also be sent to all those @apidoc[Sink]s.

![alsoToAll marble diagram](../../../images/operators/alsoToAll.svg)

## Reactive Streams semantics

@@@div { .callout }

**emits** when an element is available and demand exists both from the @apidoc[Sink]s and the downstream

**backpressures** when downstream or any of the @apidoc[Sink]s backpressures

**completes** when upstream completes

**cancels** when downstream or any of the @apidoc[Sink]s cancels

@@@


