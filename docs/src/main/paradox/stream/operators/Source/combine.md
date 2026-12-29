<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.combine

Combine several sources, using a given strategy such as merge or concat, into one source.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.combine](Source$) { scala="#combine[T,U](first:org.apache.pekko.stream.scaladsl.Source[T,_],second:org.apache.pekko.stream.scaladsl.Source[T,_],rest:org.apache.pekko.stream.scaladsl.Source[T,_]*)(fanInStrategy:Int=&gt;org.apache.pekko.stream.Graph[org.apache.pekko.stream.UniformFanInShape[T,U],org.apache.pekko.NotUsed]):org.apache.pekko.stream.scaladsl.Source[U,org.apache.pekko.NotUsed]" java="#combine(org.apache.pekko.stream.javadsl.Source,org.apache.pekko.stream.javadsl.Source,java.lang.Iterable,org.apache.pekko.japi.function.Function)" }


## Description

Provides a way to create a "fan-in" of multiple sources without having to use the more advanced @ref:[GraphDSL](../../stream-graphs.md#constructing-graphs).

![Source.combine marble diagram](../../../images/operators/Source/combine.svg)

The `fanInStrategy` function takes the number of sources and builds a graph with one inlet per source and one outlet.
You can use @scala[`Merge(_)` or `Concat(_)`]@java[`Merge::create` or `Concat::create`], or supply your own function.

When you pass the first two sources separately, as in the examples below, the combined source materializes to `NotUsed`.
To keep the input sources' materialized values, pass all the sources together as @scala[a `Seq`]@java[an `Iterable`].
If each source materializes to `M`, the combined source then materializes to @scala[`Seq[M]`]@java[`java.util.List<M>`].

Combine is most useful when you have more sources than 2 or want to use a custom operator, as there are more concise 
operators for 2-source @ref:[concat](../Source-or-Flow/concat.md) and @ref:[merge](../Source-or-Flow/merge.md) 

Some of the built-in operators that can be used as strategy are:
 
 * @apidoc[stream.*.Merge] 
 * @apidoc[stream.(javadsl|scaladsl).Concat] 
 * @apidoc[MergePrioritized]
 * @apidoc[MergeLatest]
 * @apidoc[ZipN]
 * @apidoc[ZipWithN]

## Examples

In this example we `Merge` three different 
sources of integers. The three sources will immediately start contributing elements to the combined source. The individual 
elements from each source will be in order but the order compared to elements from other sources is not deterministic:

Scala
:   @@snip [Combine.scala](/docs/src/test/scala/docs/stream/operators/source/Combine.scala) { #imports #source-combine-merge }   

Java
:   @@snip [Combine.java](/docs/src/test/java/jdocs/stream/operators/source/Combine.java) { #imports #source-combine-merge }


If we instead use `Concat` the first source 
will get to emit elements until it completes, then the second source until that completes and so on until all the sources has completed.

Scala
:   @@snip [Combine.scala](/docs/src/test/scala/docs/stream/operators/source/Combine.scala) { #source-combine-concat }   

Java
:   @@snip [Combine.java](/docs/src/test/java/jdocs/stream/operators/source/Combine.java) { #source-combine-concat }


## Reactive Streams semantics

@@@div { .callout }

**emits** when there is demand, but depending on the strategy

**completes** depends on the strategy

@@@
