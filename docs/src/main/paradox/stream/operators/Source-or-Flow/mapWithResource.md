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

# mapWithResource

Map elements with the help of a resource that can be opened, transform each element (in a blocking way) and closed.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Flow.mapWithResource](Flow) { scala="#mapWithResource[R,T](create:()=%3ER)(f:(R,Out)=%3ET,close:R=%3EOption[T]):FlowOps.this.Repr[T]" java="#mapWithResource(org.apache.pekko.japi.function.Creator,org.apache.pekko.japi.function.Function2,org.apache.pekko.japi.function.Function)" }

1. `create`: Open a resource.
2. `f`: Map each element using the current resource.
3. `close`: Close the current resource and optionally return an element to emit.

@apidoc[Flow.mapWithResource](Flow) { scala="#mapWithResource[R%3C:AutoCloseable,T](create:()=%3ER,f:(R,Out)=%3ET):FlowOps.this.Repr[T]" java="#mapWithResource(org.apache.pekko.japi.function.Creator,org.apache.pekko.japi.function.Function2)" }

1. `create`: Open an `AutoCloseable` resource.
2. `f`: Map each element using the current resource.

## Description

Transform each stream element with the help of a resource.
The functions are by default called on Pekko's dispatcher for blocking IO to avoid interfering with other stream operations.
See @ref:[Blocking Needs Careful Management](../../../typed/dispatchers.md#blocking-needs-careful-management) for an explanation on why this is important.
The stage calls `create` before processing any input. For each element, `f` receives the current resource
and must return a non-null element.

![mapWithResource marble diagram](../../../images/operators/mapWithResource.svg)

The stage calls `close` once per successful acquisition. When upstream completes or fails, the stage
waits for demand to emit any value returned by `close` before signaling completion or failure.
Downstream cancellation discards any pending value. Cleanup on abrupt stage termination does not emit
an element. The `AutoCloseable` overload calls the resource's own `close()` and has no close result to emit.

Early completion can be done with combination of the @apidoc[Flow.takeWhile](Flow) operator.

See also @ref:[unfoldResource](../Source/unfoldResource.md), @ref:[unfoldResourceAsync](../Source/unfoldResourceAsync.md).

You can configure the default dispatcher for this Flow by changing the `pekko.stream.materializer.blocking-io-dispatcher`
or set it for a given Flow by using ActorAttributes.

## Mapper failures

If `f` throws a non-fatal exception, the default supervision directive, `Stop`, fails the stream.
If the explicit `close` callback returns an element, the stage can emit it before signaling that failure.
Two other directives skip the failed input without retrying it, assuming creation and cleanup succeed:

* `Resume` keeps the resource. Changes the mapper made before throwing are not rolled back.
* `Restart` closes the resource and calls `create` again. Make sure the factory returns a usable resource each time.
  A value returned by `close` can appear **between** mapped elements.

For example, suppose `create` numbers resources from 1, `f` returns `resource:input` but throws on input `2`,
and `close` returns `close-id` for the resource it closed. With inputs `1, 2, 3` followed by normal completion:

* `Resume` emits `1:1`, `1:3`, `close-1`.
* `Restart` emits `1:1`, `close-1`, `2:3`, `close-2`. Each acquisition has its own close.

## Examples

Imagine we have a database API which may potentially block when we perform a query,
and the database connection can be reused for each query.

Scala
:   @@snip [UnfoldResource.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/MapWithResource.scala) { #mapWithResource-blocking-api }

Java
:   @@snip [UnfoldResource.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/MapWithResource.java) { #mapWithResource-blocking-api }

Let's see how we make use of the API above safely through `mapWithResource`:

Scala
:   @@snip [UnfoldResource.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/MapWithResource.scala) { #mapWithResource }

Java
:   @@snip [UnfoldResource.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/MapWithResource.java) { #mapWithResource }

@java[The three-argument overload accepts Pekko callbacks that can throw checked exceptions.
To reuse a `Supplier`, `BiFunction` and `Function` from `java.util.function`, pass method references:
`source.mapWithResource(open::get, map::apply, close::apply)`.]

In this example we retrieve data from two tables with the same shared connection, and transform the results
to individual records with @scala[`mapConcat(identity)`]@java[`mapConcat(elems -> elems)`], once done the connection is closed.


## Reactive Streams semantics

@@@div { .callout }

**emits** when `f` or `close` returns an element and downstream is ready to consume it

**backpressures** downstream backpressures

**completes** upstream completes

**cancels** downstream cancels

@@@