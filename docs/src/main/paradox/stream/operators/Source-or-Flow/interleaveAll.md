<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# interleaveAll

Emits a specifiable number of elements from the original source, then from the provided sources and repeats.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.interleaveAll](Source) { scala="#interleaveAll[U&gt;:Out](those:Seq[org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]],segmentSize:Int,eagerClose:Boolean):FlowOps.this.Repr[U]" java="#interleaveAll(java.util.List,int,boolean)" }
@apidoc[Flow.interleaveAll](Flow) { scala="#interleaveAll[U&gt;:Out](those:Seq[org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]],segmentSize:Int,eagerClose:Boolean):FlowOps.this.Repr[U]" java="#interleaveAll(java.util.List,int,boolean)" }


## Description

Emits a specifiable number of elements from the original source, then from the provided sources and repeats.
If one source completes the rest of the other stream will be emitted when `eagerClose` is false, otherwise 
the flow is complete.

![interleaveAll marble diagram](../../../images/operators/interleaveAll.svg)

## Example
Scala
:   @@snip [FlowInterleaveSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/FlowInterleaveAllSpec.scala) { #interleaveAll }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #interleaveAll }

## Reactive Streams semantics

@@@div { .callout }

**emits** when element is available from the currently consumed upstream

**backpressures** when downstream backpressures

**completes** when all upstreams have completed if `eagerClose` is false, or any upstream completes if `eagerClose` is true.

@@@
