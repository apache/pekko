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

![prefixAndTail marble diagram](../../../images/operators/prefixAndTail.svg)

For example, if the first element of a record is its header, `prefixAndTail(1)` emits a pair containing
that header and a source for the body. The outer stream then completes. This does not mean that the body has been processed.
To find out whether processing succeeded, observe the result of the tail consumer.

Materialize a live tail promptly, even if only to cancel it. The subscription timer starts when the
operator creates the live tail. If the tail is still unmaterialized when the timer fires, the default
`cancel` mode times out the tail and cancels upstream. You do not have to finish processing the tail
within this interval.

`pekko.stream.materializer.subscription-timeout.timeout` defaults to `5s`.
`pekko.stream.materializer.subscription-timeout.mode` defaults to `cancel`; `warn` only logs a warning
and `noop` does nothing. You can override both settings for this operator with
`ActorAttributes.streamSubscriptionTimeout`.

An upstream failure before the pair is emitted fails the outer stream. After the pair is emitted,
an upstream failure is signalled on the still-open tail instead.

## Reactive Streams semantics

@@@div { .callout }

**emits** one pair on demand when the prefix is ready or upstream completes normally

**backpressures** when the outer stream has no demand for the pair, or the live tail backpressures

**completes** the outer stream after emitting the pair, without waiting for the tail to be consumed

**cancels** upstream if downstream cancels before the pair is emitted, the live tail is cancelled,
or an unmaterialized tail times out in `cancel` mode

@@@
