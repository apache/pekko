<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# recoverWithRetries

RecoverWithRetries allows to switch to alternative Source on flow failure.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[Source.recoverWithRetries](Source) { scala="#recoverWithRetries[T&gt;:Out](attempts:Int,pf:PartialFunction[Throwable,org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],org.apache.pekko.NotUsed]]):FlowOps.this.Repr[T]" java="#recoverWithRetries(int,java.lang.Class,org.apache.pekko.japi.function.Creator)" }
@apidoc[Flow.recoverWithRetries](Flow) { scala="#recoverWithRetries[T&gt;:Out](attempts:Int,pf:PartialFunction[Throwable,org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],org.apache.pekko.NotUsed]]):FlowOps.this.Repr[T]" java="#recoverWithRetries(int,java.lang.Class,org.apache.pekko.japi.function.Creator)" }


## Description

Switch to a replacement source on a matching failure. The `attempts` limit counts replacements
across the whole stream, including failures of replacement sources. Zero disables recovery and
a negative value removes the limit, as in @ref[`recoverWith`](recoverWith.md).
A failure that does not match or occurs after the limit is reached propagates downstream.

The partial function receives the exception and selects a replacement source.
@java[Alternatively, pass an exception class and a `Creator`. The class also matches subclasses.
On a match with attempts left, `creator.create()` supplies a new source without receiving the exception.]

![recoverWithRetries marble diagram](../../../images/operators/recoverWithRetries.svg)

Matching a failure does not guarantee successful completion. A selected replacement source can emit
further elements or complete without emitting any.

Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
This operators can recover the failure signal, but not the skipped elements, which will be dropped.

If the alternative comes from @ref[`fromJavaStream`](../Source/fromJavaStream.md), its Java stream is closed when the
alternative source stops, including on failure or cancellation.

## Reactive Streams semantics

@@@div { .callout }

**emits** when an element is available from the original upstream or the current recovery source

**backpressures** when downstream backpressures

**completes** when the original upstream or the current recovery source completes normally

@@@

