<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# preMaterialize

Materializes this Graph, immediately returning (1) its materialized value, and (2) a new pre-materialized Graph.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.preMaterialize](Source) { scala="#preMaterialize()(implicitmaterializer:org.apache.pekko.stream.Materializer):(Mat,org.apache.pekko.stream.scaladsl.Source[Out,org.apache.pekko.NotUsed])" java="#preMaterialize(org.apache.pekko.actor.ClassicActorSystemProvider)" java="#preMaterialize(org.apache.pekko.stream.Materializer)" }
@apidoc[Flow.preMaterialize](Flow) { scala="#preMaterialize()(implicitmaterializer:org.apache.pekko.stream.Materializer):(Mat,org.apache.pekko.stream.scaladsl.Flow[In,Out,org.apache.pekko.NotUsed])" java="#preMaterialize(org.apache.pekko.actor.ClassicActorSystemProvider)" java="#preMaterialize(org.apache.pekko.stream.Materializer)" }


## Description

Materializes this Graph, immediately returning (1) its materialized value, and (2) a new pre-materialized Graph.

Note that `preMaterialize` is implemented through a reactive streams `Publisher` for a `Source` or a `Publisher`
and `Subscriber` pair for a `Flow` which means that a buffer is introduced and that errors are not propagated upstream
but are turned into cancellations without error details.

@@@ warning

`Source.preMaterialize` and `Flow.preMaterialize` start an output publisher. Run the graph with a downstream
consumer promptly, or wait until the consumer is ready before calling `preMaterialize`. Building the graph
alone does not subscribe.

The timeout is for the **first subscriber to register**, not for demand or the first element. The publisher
uses the settings in effect at pre-materialization. Changing attributes on the returned graph does not reset
the timeout. The defaults for `pekko.stream.materializer.subscription-timeout` are `timeout = 5s` and
`mode = cancel`. In `warn` mode the timeout only logs a warning; `noop` disables the check.

In `cancel` mode:

* The returned `Source` supports multiple subscribers. The first registration ends the check; it does not
  restart for later subscribers. If the publisher times out before anyone subscribes, a late subscriber
  can receive a timeout error.
* The returned `Flow` is single-use. Timeout cancellation can take its only output subscription slot,
  so even the first application subscriber may be rejected as an additional subscriber.

@@@
