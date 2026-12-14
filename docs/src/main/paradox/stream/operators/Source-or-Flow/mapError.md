<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# mapError

Transform a matching upstream failure into another failure, not a fallback element.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[Source.mapError](Source) { scala="#mapError(pf:PartialFunction[Throwable,Throwable]):FlowOps.this.Repr[Out]" java="#mapError(java.lang.Class,org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.mapError](Flow) { scala="#mapError(pf:PartialFunction[Throwable,Throwable]):FlowOps.this.Repr[Out]" java="#mapError(java.lang.Class,org.apache.pekko.japi.function.Function)" }


## Description

`mapError` changes the failure signal, not the elements. If the mapper matches the upstream failure,
downstream receives the exception returned by the mapper. Otherwise, the original failure passes
through unchanged. Use @ref[`recover`](recover.md) to emit a final element and complete normally instead.

![mapError marble diagram](../../../images/operators/mapError.svg)

Return the mapped exception rather than throwing it. Returning it does not log a stage error.
A non-fatal exception thrown by the mapper is subject to the stage's error logging settings.

A failure can overtake buffered elements. Mapping the failure cannot restore skipped elements.

## Example

When the input is `0`, the division in `map` throws an `ArithmeticException`. The mapper returns an
`UnsupportedOperationException`, so `Sink.seq` fails with that exception instead of producing a list.

Scala
:  @@snip [MapError.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/MapError.scala) { #map-error }

Java
:  @@snip [MapError.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/MapError.java) { #map-error }

## Reactive Streams semantics

@@@div { .callout }

**emits** when upstream provides an element and downstream has demand. The element passes through unchanged.

**backpressures** when downstream backpressures

**completes** when upstream completes normally

**fails** when upstream fails, with the mapped exception on a match or the original exception otherwise

@@@
