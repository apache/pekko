<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# statefulMapConcat

Transform each element into zero or more elements that are individually passed downstream.

@ref[Simple operators](../index.md#simple-operators)

@@@ note

A plain mapping function is only called for input elements. To emit final elements when upstream completes normally,
have the factory return a @apidoc[StatefulMapConcatAccumulator] and override its `onComplete()` method.

For stateful mapping to a single element per input, see @ref:[statefulMap](./statefulMap.md).

@@@

## Signature

@apidoc[Flow.statefulMapConcat](Flow) { scala="#statefulMapConcat[T](f:()=&gt;Out=&gt;IterableOnce[T]):FlowOps.this.Repr[T]" java="#statefulMapConcat(org.apache.pekko.japi.function.Creator)" } 

## Description

Transform each element into zero or more elements that are individually passed downstream. The difference to `mapConcat` is that
the transformation function is created from a factory for every materialization of the flow. This makes it possible to create and
use mutable state for the operation, each new materialization of the stream will have its own state.

![statefulMapConcat marble diagram](../../../images/operators/statefulMapConcat.svg)

For cases where no state is needed but only a way to emit zero or more elements for every incoming element you can use @ref:[mapConcat](mapConcat.md)

## Examples

In this first sample we keep a counter, and combine each element with an id that is unique for the stream materialization
(replicating the @ref:[zipWithIndex](zipWithIndex.md) operator):

Scala
:  @@snip [StatefulMapConcat.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMapConcat.scala) { #zip-with-index }

Java
:   @@snip [StatefulMapConcat.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMapConcat.java) { #zip-with-index }

In this sample we let the value of the elements have an effect on the following elements, if an element starts
with `deny:word` we add it to a deny list and filter out any subsequent entries of `word`:

Scala
:  @@snip [StatefulMapConcat.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMapConcat.scala) { #denylist }

Java
:   @@snip [StatefulMapConcat.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMapConcat.java) { #denylist }

If you use a plain mapping function, you can append an explicit end marker to the input to emit elements based on its state.

In this sample we collect all elements starting with the letter `b` and emit those once we have reached the end of the stream using
a special end element. The end element is a special string to keep the sample concise, in a real application it may make sense to use types instead.

Scala
:  @@snip [StatefulMapConcat.scala](/docs/src/test/scala/docs/stream/operators/flow/StatefulMapConcat.scala) { #bs-last }

Java
:   @@snip [StatefulMapConcat.java](/docs/src/test/java/jdocs/stream/operators/flow/StatefulMapConcat.java) { #bs-last }

When defining aggregates like this you should consider if it is safe to let the state grow without bounds or if you should
rather drop elements or throw an exception if the collected set of elements grows too big.

For even more fine grained capabilities than can be achieved with `statefulMapConcat` take a look at @ref[stream customization](../../stream-customize.md).


## Reactive Streams semantics

@@@div { .callout }

**emits** elements returned by the mapping function or by the accumulator's `onComplete()` method

**backpressures** when downstream backpressures or there are still available elements from the previously calculated collection

**completes** when upstream completes and all remaining elements, including any returned by `onComplete()`, have been emitted

@@@
