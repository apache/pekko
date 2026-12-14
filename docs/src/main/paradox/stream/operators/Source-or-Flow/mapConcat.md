<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# mapConcat

Transform each element into zero or more elements that are individually passed downstream.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.mapConcat](Source) { scala="#mapConcat[T](f:Out=&gt;IterableOnce[T]):FlowOps.this.Repr[T]" java="#mapConcat(org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.mapConcat](Flow) { scala="#mapConcat[T](f:Out=&gt;IterableOnce[T]):FlowOps.this.Repr[T]" java="#mapConcat(org.apache.pekko.japi.function.Function)" }


## Description

Transform each element into zero or more elements that are individually passed downstream.
This can be used to flatten collections into individual stream elements.
Returning an empty iterable results in zero elements being passed downstream
rather than the stream being cancelled.

![mapConcat marble diagram](../../../images/operators/mapConcat.svg)

If the mapping function or its iterator throws, `Stop` fails the stream. With
`Resume` or `Restart`, the operator discards the rest of that input element's
output and continues with the next input element, if any. Output elements
already emitted are not affected.

See also @ref:[statefulMapConcat](statefulMapConcat.md), @ref:[flatMapConcat](flatMapConcat.md), @ref:[flatMapMerge](flatMapMerge.md)

## Example

The following takes a stream of integers and emits each element twice downstream.

Scala
:  @@snip [MapConcat.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/MapConcat.scala) { #map-concat }

Java
:  @@snip [MapConcat.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/MapConcat.java) { #map-concat }


## Reactive Streams semantics

@@@div { .callout }

**emits** when the mapping function returns an element or there are still remaining elements from the previously calculated collection

**backpressures** when downstream backpressures or there are still available elements from the previously calculated collection

**completes** when upstream completes and all remaining elements has been emitted

@@@

