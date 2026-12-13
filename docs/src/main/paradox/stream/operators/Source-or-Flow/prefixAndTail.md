<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# prefixAndTail

Take up to *n* elements from the stream (less than *n* only if the upstream completes before emitting *n* elements) and returns a pair containing a strict sequence of the taken element and a stream representing the remaining elements.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)

## Signature

@apidoc[Source.prefixAndTail](Source) { scala="#prefixAndTail[U&gt;:Out](n:Int):FlowOps.this.Repr[(Seq[Out],org.apache.pekko.stream.scaladsl.Source[U,org.apache.pekko.NotUsed])]" java="#prefixAndTail(int)" }
@apidoc[Flow.prefixAndTail](Flow) { scala="#prefixAndTail[U&gt;:Out](n:Int):FlowOps.this.Repr[(Seq[Out],org.apache.pekko.stream.scaladsl.Source[U,org.apache.pekko.NotUsed])]" java="#prefixAndTail(int)" }


## Description

The outer stream emits one pair: a prefix of up to *n* elements and a source for the remaining elements.
If upstream completes early, the pair contains the available prefix and an empty tail.
For zero or negative *n*, the prefix is empty and the tail contains the entire input.

For example, if the first element of a record is its header, `prefixAndTail(1)` emits a pair containing
that header and a source for the body. The outer stream then completes. This does not mean that the body has been processed.
Consume or cancel a live tail promptly. To know whether processing succeeded, observe the result of the tail consumer.

An upstream failure before the pair is emitted fails the outer stream. After the pair is emitted,
an upstream failure is signalled on the still-open tail instead.

## Reactive Streams semantics

@@@div { .callout }

**emits** one pair on demand when the prefix is ready or upstream completes normally

**backpressures** when the outer stream has no demand for the pair, or the live tail backpressures

**completes** the outer stream after emitting the pair, without waiting for the tail to be consumed

@@@
