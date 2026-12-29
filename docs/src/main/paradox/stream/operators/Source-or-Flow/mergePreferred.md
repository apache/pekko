<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# mergePreferred

Merge two sources, giving one input preference when both have elements ready.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.mergePreferred](Source) { scala="#mergePreferred[U&gt;:Out,M](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],M],preferred:Boolean,eagerComplete:Boolean):FlowOps.this.Repr[U]" java="#mergePreferred(org.apache.pekko.stream.Graph,boolean,boolean)" }
@apidoc[Flow.mergePreferred](Flow) { scala="#mergePreferred[U&gt;:Out,M](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],M],preferred:Boolean,eagerComplete:Boolean):FlowOps.this.Repr[U]" java="#mergePreferred(org.apache.pekko.stream.Graph,boolean,boolean)" }

## Description

In `left.mergePreferred(right, ...)`, set `preferred` to `true` to favor `left` (the source or flow on
which you call the operator), or to `false` to favor `right` (the source passed as the argument).

![mergePreferred marble diagram](../../../images/operators/mergePreferred.svg)

If only one input has an element ready, it can emit without waiting for the preferred input.
Preference does not guarantee which element comes first or a fixed order between inputs.

## Example
Scala
:   @@snip [FlowMergeSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/FlowMergeSpec.scala) { #mergePreferred }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #mergePreferred }


## Reactive Streams semantics

@@@div { .callout }

**emits** when one of the inputs has an element available, preferring a defined input if multiple have elements available

**backpressures** when downstream backpressures

**completes** when all upstreams complete (This behavior is changeable to completing when any upstream completes by setting `eagerComplete=true`.)

@@@
