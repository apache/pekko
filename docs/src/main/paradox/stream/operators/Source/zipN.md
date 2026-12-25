<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.zipN

Combine the elements of multiple sources into a source of sequences of value.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.zipN](Source$) { scala="#zipN[T](sources:Seq[org.apache.pekko.stream.scaladsl.Source[T,_]]):org.apache.pekko.stream.scaladsl.Source[Seq[T],org.apache.pekko.NotUsed]" java="#zipN(java.util.List)" } 

## Description

Collects one element for every upstream and when all upstreams has emitted one element all of them are emitted downstream as a collection.
The element order in the downstream collection will be the same order as the sources were listed.

![Source.zipN marble diagram](../../../images/operators/Source/zipN.svg)

Since the sources are provided as a list the individual types are lost and @scala[the downstream sequences will end up containing the closest supertype shared by all sources]@java[you may have to make sure to have sources type casted to the same common supertype of all stream elements to use `zipN`].

See also:

 * @ref:[zipWithN](zipWithN.md)
 * @ref:[zip](../Source-or-Flow/zip.md)
 * @ref:[zipAll](../Source-or-Flow/zipAll.md)
 * @ref:[zipWith](../Source-or-Flow/zipWith.md)  
 * @ref:[zipWithIndex](../Source-or-Flow/zipWithIndex.md)  

## Example

In this sample we zip a stream of characters, a stream of numbers and a stream of colors. Into a single `Source`
where each element is a @scala[`Vector`]@java[`List`] of `[character, number, color]`:

Scala
:   @@snip [Zip.scala](/docs/src/test/scala/docs/stream/operators/source/Zip.scala) { #zipN-simple }

Java
:   @@snip [Zip.java](/docs/src/test/java/jdocs/stream/operators/source/Zip.java) { #zipN-simple }

Note how it stops as soon as any of the original sources reaches its end.

## Reactive Streams semantics

@@@div { .callout }

**emits** when all of the inputs has an element available

**completes** when any upstream completes

**backpressures** all upstreams when downstream backpressures but also on an upstream that has emitted an element until all other upstreams has emitted elements

@@@

