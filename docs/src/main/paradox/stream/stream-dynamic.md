<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Dynamic stream handling

## Dependency

To use Pekko Streams, add the module to your project:

@@dependency[sbt,Maven,Gradle] {
  bomGroup=org.apache.pekko bomArtifact=pekko-bom_$scala.binary.version$ bomVersionSymbols=PekkoVersion
  symbol1=PekkoVersion
  value1="$pekko.version$"
  group="org.apache.pekko"
  artifact="pekko-stream_$scala.binary.version$"
  version=PekkoVersion
}

<a id="kill-switch"></a>
## Controlling stream completion with KillSwitch

A @apidoc[stream.KillSwitch] lets you stop a stream from the outside. For each stage controlled by the switch:

 * @apidoc[shutdown()](stream.KillSwitch) {scala="#shutdown():Unit" java="#shutdown()"}
   cancels its open inputs and completes its open outputs normally.
 * @apidoc[abort(error)](stream.KillSwitch) {scala="#abort(ex:Throwable):Unit" java="#abort(java.lang.Throwable)"}
   cancels its open inputs and fails its open outputs with the supplied error.

Only the first termination request takes effect.

Scala
:   @@snip [KillSwitch.scala](/stream/src/main/scala/org/apache/pekko/stream/KillSwitch.scala) { #kill-switch }

<a id="unique-kill-switch"></a>
### UniqueKillSwitch

The following factories return graphs that materialize to a new, independent @apidoc[stream.UniqueKillSwitch] on each run:

 * `KillSwitches.single` controls one flow (@apidoc[stream.FlowShape]).
 * `KillSwitches.singleBidi` controls both directions of one bidirectional stage (@apidoc[stream.BidiShape]).
   You cannot use the switch to stop just one direction.

Ordinary stream signals are different. The bidirectional stage forwards completion or failure from one
upstream to its matching downstream, and cancellation in the reverse direction. Other operators in the
graph can still couple the two directions.

The following examples use `KillSwitches.single`.

 * **Shutdown**

Scala
:   @@snip [KillSwitchDocSpec.scala](/docs/src/test/scala/docs/stream/KillSwitchDocSpec.scala) { #unique-shutdown }

Java
:   @@snip [KillSwitchDocTest.java](/docs/src/test/java/jdocs/stream/KillSwitchDocTest.java) { #unique-shutdown }

 * **Abort**

Scala
:   @@snip [KillSwitchDocSpec.scala](/docs/src/test/scala/docs/stream/KillSwitchDocSpec.scala) { #unique-abort }

Java
:   @@snip [KillSwitchDocTest.java](/docs/src/test/java/jdocs/stream/KillSwitchDocTest.java) { #unique-abort }

<a id="shared-kill-switch"></a>
### SharedKillSwitch

A @apidoc[stream.SharedKillSwitch] allows to control the completion of an arbitrary number operators of @apidoc[stream.FlowShape]. It can be
materialized multiple times via its @apidoc[flow](stream.SharedKillSwitch) {scala="#flow[T]:org.apache.pekko.stream.Graph[org.apache.pekko.stream.FlowShape[T,T],org.apache.pekko.stream.SharedKillSwitch]" java="#flow()"} method, and all materialized operators linked to it are controlled by the switch.
The switch retains the first termination signal it accepts, whether from `shutdown()` or `abort(error)`.
It also applies to flows materialized later: they cancel upstream and either complete downstream normally
(shutdown) or fail it with the original error (abort). Use a new switch for a new lifecycle.

 * **Shutdown**

Scala
:   @@snip [KillSwitchDocSpec.scala](/docs/src/test/scala/docs/stream/KillSwitchDocSpec.scala) { #shared-shutdown }

Java
:   @@snip [KillSwitchDocTest.java](/docs/src/test/java/jdocs/stream/KillSwitchDocTest.java) { #shared-shutdown }

 * **Abort**

Scala
:   @@snip [KillSwitchDocSpec.scala](/docs/src/test/scala/docs/stream/KillSwitchDocSpec.scala) { #shared-abort }

Java
:   @@snip [KillSwitchDocTest.java](/docs/src/test/java/jdocs/stream/KillSwitchDocTest.java) { #shared-abort }

@@@ note

A @apidoc[stream.UniqueKillSwitch] is always a result of a materialization, whilst @apidoc[stream.SharedKillSwitch] needs to be constructed
before any materialization takes place.

@@@

## Dynamic fan-in and fan-out with MergeHub, BroadcastHub and PartitionHub

There are many cases when consumers or producers of a certain service (represented as a Sink, Source, or possibly Flow)
are dynamic and not known in advance. The Graph DSL does not allow to represent this, all connections of the graph
must be known in advance and must be connected upfront. To allow dynamic fan-in and fan-out streaming, the Hubs
should be used. They provide means to construct @apidoc[stream.*.Sink] and @apidoc[stream.*.Source] pairs that are "attached" to each
other, but one of them can be materialized multiple times to implement dynamic fan-in or fan-out.

### Using the MergeHub

A @apidoc[stream.*.MergeHub$] allows to implement a dynamic fan-in junction point in a graph where elements coming from
different producers are emitted in a First-Comes-First-Served fashion. If the consumer cannot keep up then *all* of the
producers are backpressured. The hub itself comes as a @apidoc[stream.*.Source] to which the single consumer can be attached.
It is not possible to attach any producers until this `Source` has been materialized (started). This is ensured
by the fact that we only get the corresponding @apidoc[stream.*.Sink] as a materialized value. Usage might look like this:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #merge-hub }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #merge-hub }

This sequence, while might look odd at first, ensures proper startup order. Once we get the `Sink`,
we can use it as many times as wanted. Everything that is fed to it will be delivered to the consumer we attached
previously until it cancels.

To drain a MergeHub, create it with
@scala[@scaladoc[MergeHub.sourceWithDraining](pekko.stream.scaladsl.MergeHub$#sourceWithDraining[T]():org.apache.pekko.stream.scaladsl.Source[T,(org.apache.pekko.stream.scaladsl.Sink[T,org.apache.pekko.NotUsed],org.apache.pekko.stream.scaladsl.MergeHub.DrainingControl)])]@java[@javadoc[MergeHub.withDraining](pekko.stream.javadsl.MergeHub#withDraining(java.lang.Class))].
The materialized value includes a `DrainingControl` alongside the producer `Sink`. Call `drainAndComplete()` to
start draining. The hub completes after the already-connected producers finish and their queued elements have been
delivered downstream.

### Using the BroadcastHub

A @apidoc[stream.*.BroadcastHub$] can be used to consume elements from a common producer by a dynamic set of consumers. The
rate of the producer will be automatically adapted to the slowest consumer. In this case, the hub is a @apidoc[stream.*.Sink]
to which the single producer must be attached first. Consumers can only be attached once the `Sink` has
been materialized (i.e. the producer has been started). One example of using the `BroadcastHub`:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #broadcast-hub }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #broadcast-hub }

The resulting @apidoc[stream.*.Source] can be materialized any number of times, each materialization effectively attaching
a new subscriber. If there are no subscribers attached to this hub then it will not drop any elements but instead
backpressure the upstream producer until subscribers arrive. This behavior can be tweaked by using the operators
@apidoc[.buffer](stream.*.Source) {scala="#buffer(size:Int,overflowStrategy:org.apache.pekko.stream.OverflowStrategy):FlowOps.this.Repr[Out]" java="#buffer(int,org.apache.pekko.stream.OverflowStrategy)"} for example with a drop strategy, or attaching a subscriber that drops all messages. If there
are no other subscribers, this will ensure that the producer is kept drained (dropping all elements) and once a new
subscriber arrives it will adaptively slow down, ensuring no more messages are dropped.

### Combining dynamic operators to build a simple Publish-Subscribe service

The features provided by the Hub implementations are limited by default. This is by design, as various combinations
can be used to express additional features like unsubscribing producers or consumers externally. We show here
an example that builds a @apidoc[stream.*.Flow] representing a publish-subscribe channel. The input of the `Flow` is
published to all subscribers while the output streams all the elements published.

First, we connect a @apidoc[stream.*.MergeHub$] and a @apidoc[stream.*.BroadcastHub$] together to form a publish-subscribe channel. Once
we materialize this small stream, we get back a pair of @apidoc[stream.*.Source] and @apidoc[stream.*.Sink] that together define
the publish and subscribe sides of our channel.

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #pub-sub-1 }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #pub-sub-1 }

We now use a few tricks to add more features. First of all, we attach a @apidoc[Sink.ignore](stream.*.Sink$) {scala="#ignore:org.apache.pekko.stream.scaladsl.Sink[Any,scala.concurrent.Future[org.apache.pekko.Done]]" java="#ignore()"}
at the broadcast side of the channel to keep it drained when there are no subscribers. If this behavior is not the
desired one this line can be dropped.

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #pub-sub-2 }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #pub-sub-2 }

We now wrap the @apidoc[stream.*.Sink] and @apidoc[stream.*.Source] in a @apidoc[stream.*.Flow] using @apidoc[Flow.fromSinkAndSource](stream.*.Flow$) {scala="#fromSinkAndSource[I,O](sink:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[I],_],source:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[O],_]):org.apache.pekko.stream.scaladsl.Flow[I,O,org.apache.pekko.NotUsed]" java="#fromSinkAndSource(org.apache.pekko.stream.Graph,org.apache.pekko.stream.Graph)"}. This bundles
up the two sides of the channel into one and forces users of it to always define a publisher and subscriber side
(even if the subscriber side is dropping). We attach `KillSwitches.singleBidi` so that one command
stops both publishing and receiving for that registration. Other registrations have their own switches.
Finally, we add `backpressureTimeout` on the consumer side to ensure that subscribers that block the channel for more
than 3 seconds are forcefully removed (and their stream failed).

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #pub-sub-3 }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #pub-sub-3 }

The resulting Flow now has a type of `Flow[String, String, UniqueKillSwitch]` representing a publish-subscribe
channel which can be used any number of times to attach new producers or consumers. In addition, it materializes
to a `UniqueKillSwitch` (see @ref:[UniqueKillSwitch](#unique-kill-switch)) that can be used to deregister a single user externally:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #pub-sub-4 }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #pub-sub-4 }

### Using the PartitionHub

**This is a @ref:[may change](../common/may-change.md) feature***

A @apidoc[stream.*.PartitionHub$] can be used to route elements from a common producer to a dynamic set of consumers.
The selection of consumer is done with a function. Each element can be routed to only one consumer. 

Attach the producer to the hub's @apidoc[stream.*.Sink] first. Each materialization of the resulting
@apidoc[stream.*.Source] attaches a new consumer. For example:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #partition-hub }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #partition-hub }

The `partitioner` receives the number of active consumers (`size`) and the element. Return an index
from `0` to `size - 1` to select one consumer, or `-1` to drop the element without selecting a consumer.

The example sets `startAfterNrOfConsumers` to two. The hub waits for two consumers before it starts
routing elements. This threshold applies only at startup, not when a consumer later disconnects.
With no consumers attached, a running hub keeps any incoming jobs pending instead of dropping them.
It never calls the partitioner with `size == 0`.

Pending jobs and jobs queued for all consumers count towards the same `bufferSize` limit. When this
shared buffer fills, the hub backpressures the producer. A backlog of jobs routed to one slow consumer
can fill it even if other consumers are ready.

Once the hub has processed upstream completion, a new consumer completes without receiving any jobs,
even if existing consumers are still draining their queues.

Unlike `BroadcastHub`, which gives each active subscriber a copy, `PartitionHub` routes an element
to at most one consumer. A drain such as `Sink.ignore` counts towards the startup threshold and remains
eligible for routing when a worker joins. For example, with just a drain and a worker connected,
routing consecutive non-negative job numbers by `job % size` sends the even jobs to one and the odd
jobs to the other. The drain discards its share.

If every job should go to a worker, do not leave a drain among the eligible consumers. Backpressure
does not change the partitioner's choice. Adding
@apidoc[.buffer](stream.*.Source) {scala="#buffer(size:Int,overflowStrategy:org.apache.pekko.stream.OverflowStrategy):FlowOps.this.Repr[Out]" java="#buffer(int,org.apache.pekko.stream.OverflowStrategy)"}
with a dropping overflow strategy can also discard jobs.

The above example illustrates a stateless partition function. For more advanced stateful routing the @java[@javadoc[ofStateful](pekko.stream.javadsl.PartitionHub$#ofStateful(java.lang.Class,org.apache.pekko.japi.function.Creator,int))]
@scala[@scaladoc[statefulSink](pekko.stream.scaladsl.PartitionHub$#statefulSink[T](partitioner:()=%3E(org.apache.pekko.stream.scaladsl.PartitionHub.ConsumerInfo,T)=%3ELong,startAfterNrOfConsumers:Int,bufferSize:Int):org.apache.pekko.stream.scaladsl.Sink[T,org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]])] can be used. Here is an example of a stateful round-robin function:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #partition-hub-stateful }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #partition-hub-stateful }

Note that it is a factory of a function to be able to hold stateful variables that are 
unique for each materialization. @java[In this example the `partitioner` function is implemented as a class to
be able to hold the mutable variable. A new instance of `RoundRobin` is created for each materialization of the hub.]

@@@ div { .group-java }
@@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #partition-hub-stateful-function }
@@@

The function takes two parameters; the first is information about active consumers, including an array of 
consumer identifiers and the second is the stream element. The function should return the selected consumer
identifier for the given element. The function will never be called when there are no active consumers, i.e. 
there is always at least one element in the array of identifiers.

Another interesting type of routing is to prefer routing to the fastest consumers. The @apidoc[ConsumerInfo](stream.*.PartitionHub.ConsumerInfo)
has an accessor `queueSize` that is approximate number of buffered elements for a consumer.
Larger value than other consumers could be an indication of that the consumer is slow.
Note that this is a moving target since the elements are consumed concurrently. Here is an example of
a hub that routes to the consumer with least buffered elements:

Scala
:   @@snip [HubsDocSpec.scala](/docs/src/test/scala/docs/stream/HubsDocSpec.scala) { #partition-hub-fastest }

Java
:   @@snip [HubDocTest.java](/docs/src/test/java/jdocs/stream/HubDocTest.java) { #partition-hub-fastest }
