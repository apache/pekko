<!--
   Licensed to the Apache Software Foundation (ASF) under one or more
   contributor license agreements. See the NOTICE file distributed with
   this work for additional information regarding copyright ownership.
   The ASF licenses this file to You under the Apache License, Version 2.0
   (the "License"); you may not use this file except in compliance with
   the License. You may obtain a copy of the License at

      http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
-->

# gather

Transform each input element into zero or more output elements using a stateful gatherer.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.gather](Source) { scala="#gather[T](create:()=&gt;org.apache.pekko.stream.scaladsl.Gatherer[Out,T]):FlowOps.this.Repr[T]" java="#gather(org.apache.pekko.japi.function.Creator)" }
@apidoc[Flow.gather](Flow) { scala="#gather[T](create:()=&gt;org.apache.pekko.stream.scaladsl.Gatherer[Out,T]):FlowOps.this.Repr[T]" java="#gather(org.apache.pekko.japi.function.Creator)" }

## Description

Transform each input element into zero or more output elements without requiring tuple or collection allocations
imposed by the operator API itself.

A new `Gatherer` is created for each materialization and can keep mutable state in fields or closures.
The provided `GatherCollector` can emit zero or more output elements for each input element.

The collector is only valid while the callback is running. Emitted elements MUST NOT be `null`.

The `onComplete` callback is invoked once whenever the stage terminates or restarts: on upstream completion,
upstream failure, supervision stop or restart, downstream cancellation, or abrupt stage termination.
Its outputs are drained before failure, completion, or restart, and are ignored on downstream cancellation
and abrupt termination.

The `gather` operator adheres to the @apidoc[ActorAttributes.SupervisionStrategy] attribute.

Each callback runs synchronously. The stage buffers that callback's outputs until downstream consumes them;
it does not request another input until the current outputs have drained and downstream has demand.
For stateless mapping, use @ref:[map](map.md) or @ref:[mapConcat](mapConcat.md).

## Examples

In the first example, we implement a `zipWithIndex` operator like @ref:[zipWithIndex](zipWithIndex.md):

Scala
:  @@snip [Gather.scala](/docs/src/test/scala/docs/stream/operators/flow/Gather.scala) { #zipWithIndex }

Java
:   @@snip [Gather.java](/docs/src/test/java/jdocs/stream/operators/flow/Gather.java) { #zipWithIndex }

In the second example, elements are buffered until a different element arrives, then emitted:

Scala
:  @@snip [Gather.scala](/docs/src/test/scala/docs/stream/operators/flow/Gather.scala) { #bufferUntilChanged }

Java
:   @@snip [Gather.java](/docs/src/test/java/jdocs/stream/operators/flow/Gather.java) { #bufferUntilChanged }

In the third example, repeated incoming elements are only emitted once:

Scala
:  @@snip [Gather.scala](/docs/src/test/scala/docs/stream/operators/flow/Gather.scala) { #distinctUntilChanged }

Java
:   @@snip [Gather.java](/docs/src/test/java/jdocs/stream/operators/flow/Gather.java) { #distinctUntilChanged }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the gatherer emits an element and downstream is ready to consume it

**backpressures** when downstream backpressures or output from the previous input is pending

**completes** upstream completes and the gatherer has emitted all pending elements, including `onComplete`

**cancels** downstream cancels

@@@
