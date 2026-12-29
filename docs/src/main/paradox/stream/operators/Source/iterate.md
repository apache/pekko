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

# Source.iterate

Creates a sequential `Source` by iterating with the given predicate, function and seed.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.iterate](Source$) { scala="#iterate%5BT](seed:T)(p:T=&gt;Boolean,f:T=&gt;T):org.apache.pekko.stream.scaladsl.Source%5BT,org.apache.pekko.NotUsed]" java="#iterate(java.lang.Object,org.apache.pekko.japi.function.Predicate,org.apache.pekko.japi.function.Function)" }


## Description

Creates a sequential Source by iterating with the given predicate `p` and function `f`,
starting with the given seed value. Each value is tested before it is emitted. The first value
for which `p` returns false is excluded. If that value is the seed, the source is empty.

![Source.iterate marble diagram](../../../images/operators/Source/iterate.svg)

@@@ warning

The same `seed` value will be used for every materialization of the `Source` so it is **mandatory** that the state is immutable. For example a `java.util.Iterator`, `Array` or Java standard library collection would not be safe as the `f` function could mutate the value. If you must use a mutable value, combining with @ref:[Source.lazySource](lazySource.md) to make sure a new mutable `seed` value is created for each materialization is one solution.

@@@

## Examples

The next example shows how to create a source that counts from 1 to `n`:

Scala
 :   @@snip [Iterate.scala](/docs/src/test/scala/docs/stream/operators/source/Iterate.scala) { #countTo }
 
Java
 :   @@snip [Iterate.java](/docs/src/test/java/jdocs/stream/operators/source/Iterate.java) { #countTo }


## Reactive Streams semantics

@@@div { .callout }

**emits** when downstream requests an element and the next candidate satisfies `p`.

**completes** when a requested candidate fails `p`. The next candidate is not computed without demand.

@@@

