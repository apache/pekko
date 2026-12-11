/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.snapshot

import java.net.InetSocketAddress
import java.util.Optional
import javax.net.ssl.SSLContext

import scala.concurrent.Promise

import org.apache.pekko
import pekko.stream.ActorAttributes.Dispatcher
import pekko.stream.Attributes.{ Name, SourceLocation }
import pekko.stream.javadsl
import pekko.stream.scaladsl.{ Flow, GraphDSL, Keep, Merge, Partition, ResourceMapperFixtures, Sink, Source, Tcp }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.{ FlowShape, Materializer }
import pekko.testkit.PekkoSpec

class MaterializerStateSpec extends PekkoSpec() {

  "The MaterializerSnapshotting" must {

    "snapshot a running stream" in {
      implicit val mat = Materializer(system)
      try {
        Source.maybe[Int].map(_.toString).zipWithIndex.runWith(Sink.seq)

        awaitAssert({
            val snapshot = MaterializerState.streamSnapshots(mat).futureValue

            snapshot should have size 1
            snapshot.head.activeInterpreters should have size 1
            snapshot.head.activeInterpreters.head.logics should have size 4 // all 4 operators
          }, remainingOrDefault)
      } finally {
        mat.shutdown()
      }
    }

    "attribute live resource mapping to the Scala and Java callbacks" in {
      val input = Source.single(2).concat(Source.maybe[Int])
      val scalaSource = input.mapWithResource(() => 3)(ResourceMapperFixtures.ScalaMapper, _ => None)
      val javaFlow = javadsl.Flow.create[Int]().mapWithResource[Int, Int](
        () => 3,
        ResourceMapperFixtures.JavaMapper,
        _ => Optional.empty[Int]())

      Seq(scalaSource, input.via(javaFlow.asScala)).foreach { source =>
        implicit val mat = Materializer(system)
        try {
          val subscriber = source.runWith(TestSink[Int]())
          subscriber.request(1).expectNext(5)

          awaitAssert({
              val logics = MaterializerState
                .streamSnapshots(mat)
                .futureValue
                .flatMap(_.activeInterpreters.flatMap(_.logics))
              val resource = logics.filter(_.attributes.get[Name].contains(Name("mapWithResource")))
              resource should have size 1
              val location = resource.head.attributes.get[SourceLocation].map(_.locationName.takeWhile(_ != ':'))
              location shouldBe Some("org.apache.pekko.stream.scaladsl-FlowMapWithResourceSpec.scala")

              val upstream = logics.filter(_.attributes.get[Name].contains(Name("MaybeSource")))
              upstream should have size 1
              upstream.head.attributes.get[SourceLocation] shouldBe None
            }, remainingOrDefault)
        } finally {
          mat.shutdown()
        }
      }
    }

    "retain mapper attributes in an identity Scala Flow" in {
      val flow = Flow[Int].mapWithResource(() => 3)(ResourceMapperFixtures.ScalaMapper, _ => None)
      implicit val mat = Materializer(system)
      try {
        val subscriber = Source.single(2).concat(Source.maybe[Int]).via(flow).runWith(TestSink[Int]())
        subscriber.request(1).expectNext(5)

        awaitAssert({
            val operators = MaterializerState
              .streamSnapshots(mat)
              .futureValue
              .flatMap(_.activeInterpreters.flatMap(_.logics))
              .filter(_.attributes.get[Name].contains(Name("mapWithResource")))
            operators should have size 1

            val attributes = operators.head.attributes
            attributes.get[SourceLocation].map(_.locationName.takeWhile(_ != ':')) shouldBe
            Some("org.apache.pekko.stream.scaladsl-FlowMapWithResourceSpec.scala")
            attributes.get[Dispatcher] shouldBe
            Some(Dispatcher("pekko.stream.materializer.blocking-io-dispatcher"))
          }, remainingOrDefault)
      } finally {
        mat.shutdown()
      }
    }

    "snapshot a running stream on the default dispatcher" in {
      val promise = Promise[Int]()
      Source.future(promise.future).map(_.toString).zipWithIndex.runWith(Sink.seq)

      awaitAssert({
          val snapshot = MaterializerState.streamSnapshots(system).futureValue

          snapshot should have size 1
          snapshot.head.activeInterpreters should have size 1
          snapshot.head.activeInterpreters.head.logics should have size 4 // all 4 operators
        }, remainingOrDefault)
      promise.success(1)
    }

    "snapshot a running stream that includes a TLSActor" in {
      Source.never
        .via(Tcp(system).outgoingConnectionWithTls(InetSocketAddress.createUnresolved("pekko.io", 443),
          () => {
            val engine = SSLContext.getDefault.createSSLEngine("pekko.io", 443)
            engine.setUseClientMode(true)
            engine
          }))
        .runWith(Sink.seq)

      val snapshots = MaterializerState.streamSnapshots(system).futureValue
      snapshots.size should be(2)
      snapshots.toString should include("TLS-")
    }

    "snapshot a stream that has a stopped stage" in {
      implicit val mat = Materializer(system)
      try {
        val probe = TestSink[String]()
        val out = Source
          .single("one")
          .concat(Source.maybe[String]) // make sure we leave it running
          .runWith(probe)
        out.requestNext("one")
        awaitAssert({
            val snapshot = MaterializerState.streamSnapshots(mat).futureValue
            snapshot should have size 1
            snapshot.head.activeInterpreters should have size 1
            snapshot.head.activeInterpreters.head.stoppedLogics should have size 2 // Source.single and a detach
          }, remainingOrDefault)

      } finally {
        mat.shutdown()
      }
    }

    "snapshot a more complicated graph" in {
      implicit val mat = Materializer(system)
      try {
        // snapshot before anything is running
        MaterializerState.streamSnapshots(mat).futureValue

        val graph = Flow.fromGraph(GraphDSL.create() { implicit b =>
          import GraphDSL.Implicits._
          val partition = b.add(Partition[String](4,
            {
              case "green" => 0
              case "red"   => 1
              case "blue"  => 2
              case _       => 3
            }))
          val merge = b.add(Merge[String](4, eagerComplete = false))
          val discard = b.add(Sink.ignore.async)
          val one = b.add(Source.single("purple"))

          partition.out(0)                                              ~> merge.in(0)
          partition.out(1).via(Flow[String].map(_.toUpperCase()).async) ~> merge.in(1)
          partition.out(2).groupBy(2, identity).mergeSubstreams         ~> merge.in(2)
          partition.out(3)                                              ~> discard

          one ~> merge.in(3)

          FlowShape(partition.in, merge.out)
        })

        val callMeMaybe =
          Source.maybe[String].viaMat(graph)(Keep.left).toMat(Sink.ignore)(Keep.left).run()

        // just check that we can snapshot without errors
        MaterializerState.streamSnapshots(mat).futureValue
        callMeMaybe.success(Some("green"))
        MaterializerState.streamSnapshots(mat).futureValue
        Thread.sleep(100) // just to give it a bigger chance to cover different states of shutting down
        MaterializerState.streamSnapshots(mat).futureValue

      } finally {
        mat.shutdown()
      }
    }

  }

}
