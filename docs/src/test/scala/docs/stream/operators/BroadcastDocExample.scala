/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.operators

import org.apache.pekko
import pekko.testkit.PekkoSpec

class BroadcastDocExample extends PekkoSpec {

  "Broadcast the same input to three sinks with and without async boundaries" in {
    // #broadcast
    import scala.concurrent.Future
    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.ClosedShape
    import pekko.stream.scaladsl.{ Broadcast, GraphDSL, RunnableGraph, Sink, Source }

    val source: Source[Int, NotUsed] = Source(1 to 10)

    val countSink: Sink[Int, Future[Int]] = Sink.fold(0)((acc, _) => acc + 1)
    val minSink: Sink[Int, Future[Int]] = Sink.reduce[Int](math.min)
    val maxSink: Sink[Int, Future[Int]] = Sink.reduce[Int](math.max)

    val (count, min, max) =
      RunnableGraph
        .fromGraph(GraphDSL.createGraph(countSink, minSink, maxSink)(Tuple3.apply) {
          implicit builder => (countS, minS, maxS) =>
            import GraphDSL.Implicits._
            val broadcast = builder.add(Broadcast[Int](3))
            source           ~> broadcast
            broadcast.out(0) ~> countS
            broadcast.out(1) ~> minS
            broadcast.out(2) ~> maxS
            ClosedShape
        })
        .run()
    // #broadcast
    count.futureValue shouldBe 10
    min.futureValue shouldBe 1
    max.futureValue shouldBe 10

    // #broadcast-async
    val (asyncCount, asyncMin, asyncMax) =
      RunnableGraph
        .fromGraph(GraphDSL.createGraph(countSink.async, minSink.async, maxSink.async)(Tuple3.apply) {
          implicit builder => (countS, minS, maxS) =>
            import GraphDSL.Implicits._
            val broadcast = builder.add(Broadcast[Int](3))
            source           ~> broadcast
            broadcast.out(0) ~> countS
            broadcast.out(1) ~> minS
            broadcast.out(2) ~> maxS
            ClosedShape
        })
        .run()
    // #broadcast-async
    asyncCount.futureValue shouldBe 10
    asyncMin.futureValue shouldBe 1
    asyncMax.futureValue shouldBe 10
  }
}
