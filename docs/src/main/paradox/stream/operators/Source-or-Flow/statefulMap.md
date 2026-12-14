<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# statefulMap

Transform each stream element with the help of a state.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Flow.statefulMap](Flow) { scala="#statefulMap%5BS%2CT%5D%28create%3A%28%29%3D%3ES%29%28f%3A%28S%2COut%29%20%3D%3E%28S%2CT%29%2ConComplete%3AS%3D%3EOption%5BT%5D%29%3ARepr%5BT%5D" java="#statefulMap(org.apache.pekko.japi.function.Creator,org.apache.pekko.japi.function.Function2,org.apache.pekko.japi.function.Function)" }

## Description

Transform each stream element with the help of a state. 

![statefulMap marble diagram](../../../images/operators/statefulMap.svg)

The state creation function is invoked once when the stream is materialized and the returned state is passed to the mapping function for mapping the first element. 

The mapping function returns a mapped element to emit downstream and a state to pass to the next mapping function. The state can be the same for each mapping return, be a new immutable state but it is also safe to use a mutable state.

`onComplete` closes the current state once, whether upstream completes or fails, or downstream cancels. On upstream completion or failure, the operator waits for demand to emit any final element returned by `onComplete` before signaling completion or failure. Downstream cancellation discards any pending final element without calling `onComplete` a second time.

The `statefulMap` operator adheres to the
ActorAttributes.SupervisionStrategy attribute.

For mapping stream elements without keeping a state see @ref:[map](map.md).

## Examples

In the first example, we implement an `zipWithIndex` operator like @ref:[zipWithIndex](zipWithIndex.md), it always associates a unique index
with each element of the stream, the index starts from 0.

Scala
:  @@snip [StatefulMap.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMap.scala) { #zipWithIndex }

Java
:   @@snip [StatefulMap.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMap.java) { #zipWithIndex }



In the second example, the elements are buffered until the incoming element is different, and then emitted downstream.
When upstream completes, if there are buffered elements, they are emitted before completing.

Scala
:  @@snip [StatefulMap.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMap.scala) { #bufferUntilChanged }

Java
:   @@snip [StatefulMap.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMap.java) { #bufferUntilChanged }

In the third example, repeated incoming elements are only emitted once and then dropped.

Scala
:  @@snip [StatefulMap.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMap.scala) { #distinctUntilChanged }

Java
:   @@snip [StatefulMap.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMap.java) { #distinctUntilChanged }

In the fourth example, we combine the @ref:[statefulMap](statefulMap.md) and @ref:[mapConcat](mapConcat.md) to implement 
a @ref:[statefulMapConcat](statefulMapConcat.md) like behavior.

Scala
:  @@snip [StatefulMap.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMap.scala) { #statefulMapConcatLike }

Java
:   @@snip [StatefulMap.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMap.java) { #statefulMapConcatLike }


## Reactive Streams semantics

@@@div { .callout }

**emits** a mapped element or an element returned by `onComplete` when downstream has demand

**backpressures** downstream backpressures

**completes** upstream completes and any final element has been emitted

**cancels** downstream cancels

@@@
