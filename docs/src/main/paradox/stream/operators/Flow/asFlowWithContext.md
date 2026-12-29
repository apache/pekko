<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Flow.asFlowWithContext

Extracts context data from the elements of a `Flow` so that it can be turned into a `FlowWithContext` which can propagate that context per element along a stream.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Flow.asFlowWithContext](Flow) { scala="#asFlowWithContext[U,CtxU,CtxOut](collapseContext:(U,CtxU)=&gt;In)(extractContext:Out=&gt;CtxOut):org.apache.pekko.stream.scaladsl.FlowWithContext[U,CtxU,Out,CtxOut,Mat]" java="#asFlowWithContext(org.apache.pekko.japi.function.Function2,org.apache.pekko.japi.function.Function)" }

## Description

See @ref[Context Propagation](../../stream-context.md) for a general overview of context propagation.

Extracts context data from the elements of a @apidoc[Flow] so that it can be turned into a @apidoc[FlowWithContext] which can propagate that context per element along a stream.
The first function passed into `asFlowWithContext` must turn each incoming pair of element and context value into an element of this @apidoc[Flow].
The second function passed into `asFlowWithContext` must turn each outgoing element of this @apidoc[Flow] into an outgoing context value.

See also:

* @ref[Context Propagation](../../stream-context.md)
* @ref[`Source.asSourceWithContext`](../Source/asSourceWithContext.md) Turns a `Source` into a `SourceWithContext` which can propagate a context per element along a stream.

## Example

The input is the text `"order"` with context `7`. The regular flow appends `!` to the text and adds `100` to the tag.

The first converter (`collapseContext`) combines the text and its context into a @scala[tuple]@java[pair]
**before** the regular flow runs. The second converter (`extractContext`) reads the tag from each
**output** of the regular flow. The context is now `107`, not `7`.

At this point the data is still the whole output @scala[tuple]@java[pair]. The final `map` selects
the text `"order!"` as the data and keeps `107` as its context.

Scala
:  @@snip [snip](/docs/src/test/scala/docs/stream/operators/WithContextSpec.scala) { #asFlowWithContext }

Java
:  @@snip [snip](/docs/src/test/java/jdocs/stream/operators/WithContextTest.java) { #imports #asFlowWithContext }
