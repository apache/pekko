<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.unfoldResource

Wrap any resource that can be opened, queried for next element (in a blocking way) and closed using three distinct functions into a source.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.unfoldResource](Source$) { scala="#unfoldResource[T,S](create:()=&gt;S,read:S=&gt;Option[T],close:S=&gt;Unit):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#unfoldResource(org.apache.pekko.japi.function.Creator,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Procedure)" }


## Description

`Source.unfoldResource` allows us to safely extract stream elements from blocking resources by providing it with three functions: 

![Source.unfoldResource marble diagram](../../../images/operators/Source/unfoldResource.svg)

1. `create`: Open or create the resource
1. `read`: Fetch the next element or signal that we reached the end of the stream by returning a @java[`Optional.empty`]@scala[`None`]
1. `close`: Close the resource, invoked on end of stream or if the stream fails

The functions are by default called on Pekko's dispatcher for blocking IO to avoid interfering with other stream operations. 
See @ref:[Blocking Needs Careful Management](../../../typed/dispatchers.md#blocking-needs-careful-management) for an explanation on why this is important.

Note that there are pre-built `unfoldResource`-like operators to wrap `java.io.InputStream`s in 
@ref:[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters), 
`Iterator` in @ref:[fromIterator](fromIterator.md) and File IO in @ref:[File IO Sinks and Sources](../index.md#file-io-sinks-and-sources).
Additional prebuilt technology specific connectors can also be found in [Pekko Connectors]($pekko.doc.dns$/docs/pekko-connectors/current/).

## Examples

Imagine we have a database API which may potentially block both when we initially perform a query and 
on retrieving each result from the query. It also gives us an iterator like way to determine if we have reached
the end of the result and a close method that must be called to free resources:

Scala
:   @@snip [UnfoldResource.scala](/docs/src/test/scala/docs/stream/operators/source/UnfoldResource.scala) { #unfoldResource-blocking-api }

Java
:   @@snip [UnfoldResource.java](/docs/src/test/java/jdocs/stream/operators/source/UnfoldResource.java) { #unfoldResource-blocking-api }

Let's see how we use the API above safely through `unfoldResource`:

Scala
:   @@snip [UnfoldResource.scala](/docs/src/test/scala/docs/stream/operators/source/UnfoldResource.scala) { #unfoldResource }

Java
:   @@snip [UnfoldResource.java](/docs/src/test/java/jdocs/stream/operators/source/UnfoldResource.java) { #unfoldResource }

If the resource produces more than one element at a time, combining `unfoldResource` with 
@scala[`mapConcat(identity)`]@java[`mapConcat(elems -> elems)`] will give you a stream of individual elements.
See @ref:[mapConcat](../Source-or-Flow/mapConcat.md) for details.

@@@div { .group-java }

### Reading a finite blocking queue

When a `BlockingQueue` is temporarily empty, `take()` waits for an entry. To signal the end of the
stream, put `Optional.empty()` after the last value. Here each run gets a fresh, preloaded queue
and collects `[A, B, A, C]`. The close function does nothing because `ArrayBlockingQueue` has no
close method.

@@snip [SourceTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/SourceTest.java) { #unfold-resource-queue }

@@@

## Reactive Streams semantics

@@@div { .callout }

**emits** when there is demand and the `read` function returns a value

**completes** when the `read` function returns @scala[`None`]@java[an empty `Optional`]

@@@
