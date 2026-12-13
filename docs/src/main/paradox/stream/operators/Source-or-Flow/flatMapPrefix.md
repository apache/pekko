<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# flatMapPrefix

Use the first `n` elements from the stream to determine how to process the rest.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)

## Signature

@apidoc[Source.flatMapPrefix](Source) { scala="#flatMapPrefix[Out2,Mat2](n:Int)(f:Seq[Out]=&gt;org.apache.pekko.stream.scaladsl.Flow[Out,Out2,Mat2]):FlowOps.this.Repr[Out2]" java="#flatMapPrefix(int,org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.flatMapPrefix](Flow) { scala="#flatMapPrefix[Out2,Mat2](n:Int)(f:Seq[Out]=&gt;org.apache.pekko.stream.scaladsl.Flow[Out,Out2,Mat2]):FlowOps.this.Repr[Out2]" java="#flatMapPrefix(int,org.apache.pekko.japi.function.Function)" }


## Description

Take up to *n* elements from the stream (less than *n* only if the upstream completes before emitting *n* elements),
then apply *f* on these elements in order to obtain a flow, this flow is then materialized and the rest of the input is processed by this flow (similar to via).
This method returns a flow consuming the rest of the stream producing the materialized flow's output.

## Example

Use `flatMapPrefix(1)` to choose a flow based on the first element. The factory sees the prefix,
but the flow it returns receives only the remaining elements. If the input completes without
emitting an element, the factory receives an empty prefix.

In this example, a first element of `1` selects a flow that multiplies by ten.
Any other first element selects a flow that passes its input through unchanged.

Scala
:   ```scala
    def scale(keepFirst: Boolean): Flow[Int, Int, NotUsed] =
      Flow[Int].flatMapPrefix(1) { prefix =>
        val data = if (keepFirst) Flow[Int].prepend(Source(prefix)) else Flow[Int]
        if (prefix.headOption.contains(1)) data.map(_ * 10) else data
      }
    ```

Java
:   ```java
    static Flow<Integer, Integer, NotUsed> scale(boolean keepFirst) {
      return Flow.of(Integer.class)
          .flatMapPrefix(
              1,
              prefix -> {
                var data = Flow.of(Integer.class);
                if (keepFirst) data = data.prepend(Source.from(prefix));
                return !prefix.isEmpty() && prefix.get(0) == 1 ? data.map(n -> n * 10) : data;
              });
    }
    ```

For input `[1, 2, 3]`, `scale(false)` treats the first element as a header and emits `[20, 30]`.
With `scale(true)`, @ref:[`prepend`](prepend.md) puts the first element back before the transformation,
so the output is `[10, 20, 30]`. Both versions emit nothing for empty input.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the materialized flow emits.
    Notice the first `n` elements are buffered internally before materializing the flow and connecting it to the rest of the upstream - producing elements at its own discretion (might 'swallow' or multiply elements).

**backpressures** when the materialized flow backpressures

**completes** when the materialized flow completes.
    If upstream completes before producing `n` elements, `f` will be applied with the provided elements,
    the resulting flow will be materialized and signalled for upstream completion, it can then continue to emit elements at its own discretion.


@@@


