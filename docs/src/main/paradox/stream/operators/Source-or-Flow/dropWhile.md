<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# dropWhile

Drop elements as long as a predicate function returns true for the element

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.dropWhile](Source) { scala="#dropWhile(p:Out=&gt;Boolean):FlowOps.this.Repr[Out]" java="#dropWhile(org.apache.pekko.japi.function.Predicate)" }
@apidoc[Flow.dropWhile](Flow) { scala="#dropWhile(p:Out=&gt;Boolean):FlowOps.this.Repr[Out]" java="#dropWhile(org.apache.pekko.japi.function.Predicate)" }


## Description

Drop elements as long as a predicate function returns true for the element

![dropWhile marble diagram](../../../images/operators/dropWhile.svg)

## Example

Given a `Source` of ordered numbers we can drop all the negative ones with the `dropWhile` operator. 
Mind that after the first non negative number is encountered, all the consecutive elements will be emitted despite the predicate provided.  

Scala
:  @@snip [Drop.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Drop.scala) { #dropWhile }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #dropWhile }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the predicate returned false and for all following stream elements

**backpressures** when predicate returned false and downstream backpressures

**completes** when upstream completes

@@@

