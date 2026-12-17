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

# mapOption

Transform each element in the stream by calling a mapping function with it and emits the contained item if present.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.mapOption](Source) { scala="#mapOption[T](f:Out=&gt;scala.Option[T]):FlowOps.this.Repr[T]" java="#mapOption(org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.mapOption](Flow) { scala="#mapOption[T](f:Out=&gt;scala.Option[T]):FlowOps.this.Repr[T]" java="#mapOption(org.apache.pekko.japi.function.Function)" }

## Description

The mapping function returns an @scala[`Option`]@java[`Optional`] for each input.
`mapOption` emits the value if present and skips the input otherwise.
Returning `null`@scala[ or `Some(null)`] fails the stream with a `NullPointerException` by default.
With a resuming or restarting supervision strategy, the stream skips the input that caused the exception.

![mapOption marble diagram](../../../images/operators/mapOption.svg)

## Examples

@java[To use a lookup that can return `null`, wrap its result with `Optional.ofNullable` inside the mapping function.
Here, ID `3` has no entry, so the function returns `Optional.empty()` for that input.
Both occurrences of ID `2` match, so the stream emits `Lin`, `Lin`, then `Sam`.]

Scala
:  @@snip [MapOption.scala](/docs/src/test/scala/docs/stream/operators/MapOption.scala) { #imports #mapOption }

Java
:  @@snip [FlowDocTest.java](/docs/src/test/java/jdocs/stream/FlowDocTest.java) { #mapOption }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the mapping function returns a non-empty @scala[`Option`]@java[`Optional`]

**backpressures** when downstream backpressures

**completes** when upstream completes

@@@
