<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# divertTo

Each upstream element will either be diverted to the given sink, or the downstream consumer according to the predicate function applied to the element.

@ref[Fan-out operators](../index.md#fan-out-operators)

## Signature

@apidoc[Source.divertTo](Source) { scala="#divertTo(that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_],when:Out=&gt;Boolean):FlowOps.this.Repr[Out]" java="#divertTo(org.apache.pekko.stream.Graph,org.apache.pekko.japi.function.Predicate)" }
@apidoc[Flow.divertTo](Flow) { scala="#divertTo(that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[Out],_],when:Out=&gt;Boolean):FlowOps.this.Repr[Out]" java="#divertTo(org.apache.pekko.stream.Graph,org.apache.pekko.japi.function.Predicate)" }


## Description

Each upstream element will either be diverted to the given sink, or the downstream consumer according to the predicate function applied to the element.

![divertTo marble diagram](../../../images/operators/divertTo.svg)

## Reactive Streams semantics

@@@div { .callout }

**emits** when the chosen output stops backpressuring and there is an input element available

**backpressures** when the chosen output backpressures

**completes** when upstream completes and no output is pending

**cancels** when any of the downstreams cancel

@@@

