<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# sliding

Provide a sliding window over the incoming stream and pass the windows as groups of elements downstream.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.sliding](Source) { scala="#sliding(n:Int,step:Int):FlowOps.this.Repr[Seq[Out]]" java="#sliding(int,int)" }
@apidoc[Flow.sliding](Flow) { scala="#sliding(n:Int,step:Int):FlowOps.this.Repr[Seq[Out]]" java="#sliding(int,int)" } 

## Description

Provide a sliding window over the incoming stream and pass the windows as groups of elements downstream.

![sliding marble diagram](../../../images/operators/sliding.svg)

The `step` is the distance between the starts of consecutive windows. If it is larger than the window
size, elements between windows are skipped. The last window can be shorter if upstream completes
before filling it. If upstream ends in a gap between windows, no additional window is emitted.

## Examples

In this first sample we just see the behavior of the operator itself, first with a window of 2 elements and @scala[the default
`step` which is 1]@java[a step value of 1].

Scala
:   @@snip [Sliding.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Sliding.scala) { #sliding-1 }

Java
:   @@snip [Sliding.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Sliding.java) { #sliding-1 }

Here each window starts two elements after the previous one. Upstream ends before the last window fills,
so it contains only two elements:

Scala
:   @@snip [Sliding.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Sliding.scala) { #sliding-2 }

Java
:   @@snip [Sliding.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Sliding.java) { #sliding-2 }

With gaps, `sliding(2, 3)` on the elements `1, 2, 3, 4, 5, 6, 7` emits `[1, 2]`, `[4, 5]`, and
`[7]`. Elements `3` and `6` are skipped. If the input ends at `6`, only the first two windows are
emitted.

One use case for sliding is to implement a moving average, here we do that with a "period" of `5`:

Scala
:   @@snip [Sliding.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Sliding.scala) { #moving-average }

Java
:   @@snip [Sliding.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Sliding.java) { #moving-average }

Sliding can also be used to do simple windowing, see @ref[splitAfter](splitAfter.md).


## Reactive Streams semantics

@@@div { .callout }

**emits** when a window fills, or when upstream completes with a nonempty partial window

**backpressures** when a group has been assembled and downstream backpressures

**completes** when upstream completes

@@@

