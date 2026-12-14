<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# zipAll

Combines elements from two sources into @scala[tuples] @java[*Pair*] handling early completion of either source.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.zipAll](Source) { scala="#zipAll[U,A&gt;:Out](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_],thisElem:A,thatElem:U):FlowOps.this.Repr[(A,U)]" java="#zipAll(org.apache.pekko.stream.Graph,java.lang.Object,java.lang.Object)" }
@apidoc[Flow.zipAll](Flow) { scala="#zipAll[U,A&gt;:Out](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_],thisElem:A,thatElem:U):FlowOps.this.Repr[(A,U)]" java="#zipAll(org.apache.pekko.stream.Graph,java.lang.Object,java.lang.Object)" }


## Description

Combines elements from two sources into @scala[tuples] @java[*Pair*] and passes downstream.
If either source completes, a default value is combined with each value from the other source until it completes.

![zipAll marble diagram](../../../images/operators/zipAll.svg)

See also:

 * @ref:[zip](zip.md)
 * @ref:[zipWith](zipWith.md)
 * @ref:[zipWithIndex](zipWithIndex.md)

## Example

Scala
:   @@snip [Zip.scala](/docs/src/test/scala/docs/stream/operators/source/Zip.scala) { #zipAll-simple }

Java
:   @@snip [Zip.java](/docs/src/test/java/jdocs/stream/operators/source/Zip.java) { #zipAll-simple }

### Keeping both materialized values in Java

For `zipAllMat`, use `Pair::create` instead of `Keep.both()`: the method takes
a Scala `Function2`, not the Java function type returned by `Keep.both()`.
The materialized pair contains the left and right materialized values, in that order.

@@snip [Zip.java](/docs/src/test/java/jdocs/stream/operators/source/Zip.java) { #zipAllMat-keep-both }


## Reactive Streams semantics

@@@div { .callout }

**emits** at first emits when both inputs emit, and then as long as any input emits (coupled to the default value of the completed input)

**backpressures** both upstreams when downstream backpressures but also on an upstream that has emitted an element until the other upstream has emitted an element

**completes** when both upstreams complete

@@@
