<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Substreams

## Dependency

To use Pekko Streams, add the module to your project:

@@dependency[sbt,Maven,Gradle] {
  bomGroup=org.apache.pekko bomArtifact=pekko-bom_$scala.binary.version$ bomVersionSymbols=PekkoVersion
  symbol1=PekkoVersion
  value1="$pekko.version$"
  group="org.apache.pekko"
  artifact="pekko-stream_$scala.binary.version$"
  version=PekkoVersion
}

## Introduction

Substreams are represented as @java[@javadoc[SubSource](pekko.stream.javadsl.SubSource) or] @apidoc[stream.*.SubFlow] instances, on which you can multiplex a single @java[@apidoc[stream.*.Source] or] @apidoc[stream.*.Flow]
into a stream of streams.

SubFlows cannot contribute to the super-flow’s materialized value since they are materialized later,
during the runtime of the stream processing.

operators that create substreams are listed on @ref[Nesting and flattening operators](operators/index.md#nesting-and-flattening-operators)

## Nesting operators

### groupBy

A typical operation that generates substreams is @apidoc[groupBy](stream.*.Source) {scala="#groupBy[K](maxSubstreams:Int,f:Out=%3EK,allowClosedSubstreamRecreation:Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#groupBy(int,org.apache.pekko.japi.function.Function,boolean)"}.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #groupBy1 }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #groupBy1 }

![stream-substream-groupBy1.png](../images/stream-substream-groupBy1.png)

This operation splits the incoming stream into separate output
streams, one for each element key. The key is computed for each element
using the given function, which is `f` in the above diagram. When a new key is encountered for the first time
a new substream is opened and subsequently fed with all elements belonging to that key.
If `allowClosedSubstreamRecreation` is set to `true` a substream belonging to a specific key
will be recreated if it was closed before, otherwise elements belonging to that key will be dropped.

If you add a @apidoc[stream.*.Sink] or @apidoc[stream.*.Flow] right after the `groupBy` operator,
all transformations are applied to all encountered substreams in the same fashion.
So, if you add the following `Sink`, that is added to each of the substreams as in the below diagram.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #groupBy2 }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #groupBy2 }

![stream-substream-groupBy2.png](../images/stream-substream-groupBy2.png)

Also substreams, more precisely, @apidoc[stream.*.SubFlow] @java[and @javadoc[SubSource](pekko.stream.javadsl.SubSource)] have methods that allow you to
merge or concat substreams into the main stream again.

The @apidoc[mergeSubstreams](stream.*.SubFlow) {scala="#mergeSubstreams:F[Out]" java="#mergeSubstreams()"} method merges an unbounded number of substreams back to the main stream.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #groupBy3 }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #groupBy3 }

![stream-substream-groupBy3.png](../images/stream-substream-groupBy3.png)

You can limit how many substreams the merge consumes at a time
with either the @apidoc[mergeSubstreamsWithParallelism](stream.*.SubFlow) {scala="#mergeSubstreamsWithParallelism(parallelism:Int):F[Out]" java="#mergeSubstreamsWithParallelism(int)"} or @apidoc[concatSubstreams](stream.*.SubFlow) {scala="#concatSubstreams:F[Out]" java="#concatSubstreams()"} method.

Here, `groupBy` allows three keys. The input contains all three remainders, and each group stays open
until the input ends. Giving the merge three slots lets it consume all three groups at once. This bound
fits this example, not every use of `groupBy`. The result contains all ten numbers in order within
each group, but the groups can interleave.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #boundedMerge }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #boundedMerge }

**Counterexamples: do not run these graphs.** With the same input, a two-slot merge and
`concatSubstreams` (one slot) can both deadlock. The snippets only build the graphs.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #groupBy4 }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #groupBy4 }

In the diagram below, elements 1 and 2 occupy both merge slots with their groups. Element 3 opens a
third group, but the merge cannot accept it until a slot is free. While that group is waiting,
`groupBy` cannot pull the rest of the input, so the first two groups cannot finish and free a slot.
With `concatSubstreams`, the same dependency arises at element 2.

![stream-substream-groupBy4.png](../images/stream-substream-groupBy4.png)

### splitWhen and splitAfter

@apidoc[splitWhen](stream.*.Source) {scala="#splitWhen(p:Out=%3EBoolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitWhen(org.apache.pekko.japi.function.Predicate)"} and @apidoc[splitAfter](stream.*.Source) {scala="#splitAfter(p:Out=%3EBoolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitAfter(org.apache.pekko.japi.function.Predicate)"} are two other operations which generate substreams.

The difference from @apidoc[groupBy](stream.*.Source) {scala="#groupBy[K](maxSubstreams:Int,f:Out=%3EK,allowClosedSubstreamRecreation:Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#groupBy(int,org.apache.pekko.japi.function.Function,boolean)"} is that, if the predicate for `splitWhen` and `splitAfter` returns true,
a new substream is generated, and the succeeding elements after split will flow into the new substream.

`splitWhen` flows the element on which the predicate returned true to a new substream,
 whereas `splitAfter` flows the next element to the new substream after the element on which predicate returned true.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #splitWhenAfter }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #splitWhenAfter }

To count characters per line, split after each line feed (`\n`). The line feed belongs to the line
it ends, so filter it out **after** splitting. A blank line then has no characters left to count.
Starting each substream's `fold` at zero gives that line a count of zero. Use `concatSubstreams`
to keep the counts in input order. Both examples count UTF-16 code units.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #wordCount }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #lineLengths }

    @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #wordCount }

For this finite input, `Sink.seq` collects the counts `[23, 16, 26]`. A final line feed ends the last
line without adding another one. For example, `a\n\nbc` gives `[1, 0, 2]`: the second line is blank
and the last line has no trailing line feed.

![stream-substream-splitWhen-splitAfter.png](../images/stream-substream-splitWhen-splitAfter.png)

@@@ warning

`mergeSubstreams` and `mergeSubstreamsWithParallelism` (for `parallelism > 1`) emit elements from
concurrent substreams as they become available and **do not preserve ordering across substreams**.
If a substream created by `splitWhen` or `splitAfter` contains an asynchronous boundary or a
separate dispatcher (such as `ActorAttributes.IODispatcher`), a smaller or faster later substream
can overtake an earlier one. With `splitWhen` or `splitAfter`, use `concatSubstreams` when downstream logic depends on
substream order (for example, before zipping substream results with sequential indices or part numbers).

@@@

If substreams produced by `splitWhen` or `splitAfter` perform asynchronous work (for example,
`mapAsync` or writing buffered chunks on `ActorAttributes.IODispatcher`) and you want up to
`parallelism` substreams to run concurrently while still emitting elements strictly in
substream order, use @apidoc[concatSubstreams(parallelism)](stream.*.SubFlow) {scala="#concatSubstreams(parallelism:Int):F[Out]" java="#concatSubstreams(int)"}
instead of the sequential @apidoc[concatSubstreams](stream.*.SubFlow) {scala="#concatSubstreams:F[Out]" java="#concatSubstreams()"}.
Do **not** use `concatSubstreams(parallelism)` with `groupBy`: even when
`parallelism >= maxSubstreams`, holding back elements from a non-head group while the head group is
still open can still deadlock `groupBy`.

#### A sink result for each segment

Suppose an empty line ends a batch of numbers. A simple sum only needs a `fold` on each substream.
If you already have a sink that produces a result when it finishes, you can instead emit each result
as an element of the outer stream.

`prefixAndTail(0)` takes no elements, so each tail is a live `Source` for the entire segment.
`concatSubstreams` puts these sources in input order. For each source, `mapAsync(1)` runs the sink and
waits for its materialized `Future` or `CompletionStage` before starting the next sink.
Use a non-null result for each segment: `mapAsync` skips `null`. For a completion signal in Java,
convert a `CompletionStage<Void>` to a `CompletionStage<Done>` with `stage.thenApply(ignored -> Done.getInstance())`.
The examples use an actor system named `system` (implicit in Scala).

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #segmentSink }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #segmentSink }

`splitAfter` includes the empty line in the segment it ends. Filtering it out **after** splitting means
two consecutive empty lines give the sink an empty batch. The last batch ends when the input completes.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #segmentResults }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #segmentResults }

This prints `5`, `7`, `0` and `11` in order. With the default supervision strategy, a failed sink result fails
the outer stream, even for the last segment.

Subscribe to each tail once and promptly. If a sink takes a long time to report its result after consuming
a segment, the next tail may time out before it is used. Cancelling the outer stream does not automatically
cancel an already running sink. Do not apply this serial pattern to `groupBy`: a waiting key can backpressure
the input that the active key needs to finish.

## Flattening operators

### flatMapConcat

@apidoc[flatMapConcat](stream.*.Source) {scala="#flatMapConcat[T,M](f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapConcat(org.apache.pekko.japi.function.Function)"} and @apidoc[flatMapMerge](stream.*.Source) {scala="#flatMapMerge[T,M](breadth:Int,f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapMerge(int,org.apache.pekko.japi.function.Function)"} are substream operations different from @apidoc[groupBy](stream.*.Source) {scala="#groupBy[K](maxSubstreams:Int,f:Out=%3EK,allowClosedSubstreamRecreation:Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#groupBy(int,org.apache.pekko.japi.function.Function,boolean)"} and `splitWhen/After`.

`flatMapConcat` takes a function, which is `f` in the following diagram.
The function `f` of `flatMapConcat` transforms each input element into a @apidoc[stream.*.Source] that is then flattened
into the output stream by concatenation.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #flatMapConcat }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #flatMapConcat }

![stream-substream-flatMapConcat1.png](../images/stream-substream-flatMapConcat1.png)

Like the `concat` operation on @apidoc[stream.*.Flow], it fully consumes one @apidoc[stream.*.Source] after the other.
So, there is only one substream actively running at a given time.

Then once the active substream is fully consumed, the next substream can start running.
Elements from all the substreams are concatenated to the sink.

![stream-substream-flatMapConcat2.png](../images/stream-substream-flatMapConcat2.png)

### flatMapMerge

`flatMapMerge` is similar to `flatMapConcat`, but it doesn't wait for one `Source` to be fully consumed.
 Instead, up to `breadth` number of streams emit elements at any given time.

Scala
:   @@snip [SubstreamDocSpec.scala](/docs/src/test/scala/docs/stream/SubstreamDocSpec.scala) { #flatMapMerge }

Java
:   @@snip [SubstreamDocTest.java](/docs/src/test/java/jdocs/stream/SubstreamDocTest.java) { #flatMapMerge }

![stream-substream-flatMapMerge.png](../images/stream-substream-flatMapMerge.png)
