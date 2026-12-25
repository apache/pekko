<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# recoverWith

Allow switching to alternative Source when a failure has happened upstream.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[Source.recoverWith](Source) { scala="#recoverWith[T&gt;:Out](pf:PartialFunction[Throwable,org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],org.apache.pekko.NotUsed]]):FlowOps.this.Repr[T]" java="#recoverWith(java.lang.Class,org.apache.pekko.japi.function.Creator)" }
@apidoc[Flow.recoverWith](Flow) { scala="#recoverWith[T&gt;:Out](pf:PartialFunction[Throwable,org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],org.apache.pekko.NotUsed]]):FlowOps.this.Repr[T]" java="#recoverWith(java.lang.Class,org.apache.pekko.japi.function.Creator)" }


## Description

When the recovery function matches a failure and returns an alternative source, the operator
switches to that source. Matching a failure does not guarantee successful completion. The replacement
source can emit further elements or complete without emitting any.

![recoverWith marble diagram](../../../images/operators/recoverWith.svg)

@java[The class-based overload matches the specified exception class and its subclasses. It calls
`creator.create()` without passing the exception. Use the partial-function overload if the fallback
depends on the exception. Both forms can recover from matching failures of the replacement source
without a limit. To limit the number of replacements, use @ref[`recoverWithRetries`](recoverWithRetries.md).]

Throwing an exception inside `recoverWith` _will_ be logged on ERROR level automatically.

If the alternative comes from @ref[`fromJavaStream`](../Source/fromJavaStream.md), its Java stream is closed when the
alternative source stops, including on failure or cancellation.

## Reactive Streams semantics

@@@div { .callout }

**emits** when an element is available from the original upstream or the current recovery source

**backpressures** downstream backpressures, after failure happened it backpressures to alternative Source

**completes** when the original upstream or the current recovery source completes normally

@@@
