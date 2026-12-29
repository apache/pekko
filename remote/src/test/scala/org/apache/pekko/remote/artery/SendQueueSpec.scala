/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.remote.artery

import java.util.Queue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._

import org.agrona.concurrent.ManyToOneConcurrentArrayQueue

import org.apache.pekko
import pekko.actor.Actor
import pekko.actor.Props
import pekko.stream.KillSwitches
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.ImplicitSender
import pekko.testkit.PekkoSpec
import pekko.testkit.TestDuration
import pekko.testkit.TestProbe

object SendQueueSpec {

  case class ProduceToQueue(from: Int, until: Int, queue: Queue[Msg])
  case class ProduceToQueueValue(from: Int, until: Int, queue: SendQueue.QueueValue[Msg])
  case class Msg(fromProducer: String, value: Int)

  /** Holds the producer after it has added a message to the queue, until `proceed` is counted down. */
  class PausingQueue extends ManyToOneConcurrentArrayQueue[String](16) {
    val added = new CountDownLatch(1)
    val proceed = new CountDownLatch(1)

    override def offer(e: String): Boolean = {
      val result = super.offer(e)
      added.countDown()
      proceed.await(10, TimeUnit.SECONDS)
      result
    }
  }

  def producerProps(producerId: String): Props =
    Props(new Producer(producerId))

  class Producer(producerId: String) extends Actor {
    def receive = {
      case ProduceToQueue(from, until, queue) =>
        var i = from
        while (i < until) {
          if (!queue.offer(Msg(producerId, i)))
            throw new IllegalStateException(s"offer failed from $producerId value $i")
          i += 1
        }
      case ProduceToQueueValue(from, until, queue) =>
        var i = from
        while (i < until) {
          if (!queue.offer(Msg(producerId, i)))
            throw new IllegalStateException(s"offer failed from $producerId value $i")
          i += 1
        }
    }

  }
}

class SendQueueSpec extends PekkoSpec("""
    pekko.stream.materializer.debug.fuzzing-mode = on
    pekko.stream.secret-test-fuzzing-warning-disable = yep
  """) with ImplicitSender {
  import SendQueueSpec._

  def sendToDeadLetters[T](pending: Vector[T]): Unit =
    pending.foreach(system.deadLetters ! _)

  def createQueue[E](capacity: Int): Queue[E] = {
    // new java.util.concurrent.LinkedBlockingQueue[E](capacity)
    new ManyToOneConcurrentArrayQueue[E](capacity)
  }

  "SendQueue" must {

    "deliver all messages" in {
      val queue = createQueue[String](128)
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

      downstream.request(10)
      sendQueue.inject(queue)
      sendQueue.offer("a")
      sendQueue.offer("b")
      sendQueue.offer("c")
      downstream.expectNext("a")
      downstream.expectNext("b")
      downstream.expectNext("c")
      downstream.cancel()
    }

    "deliver messages enqueued before materialization" in {
      val queue = createQueue[String](128)
      queue.offer("a")
      queue.offer("b")

      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

      downstream.request(10)
      downstream.expectNoMessage(200.millis)
      sendQueue.inject(queue)
      downstream.expectNext("a")
      downstream.expectNext("b")

      sendQueue.offer("c")
      downstream.expectNext("c")
      downstream.cancel()
    }

    "deliver bursts of messages" in {
      // this test verifies that the wakeup signal is triggered correctly
      val queue = createQueue[Int](128)
      val burstSize = 100
      val (sendQueue, downstream) = Source
        .fromGraph(new SendQueue[Int](sendToDeadLetters))
        .grouped(burstSize)
        .async
        .toMat(TestSink())(Keep.both)
        .run()

      downstream.request(10)
      sendQueue.inject(queue)

      for (round <- 1 to 100000) {
        for (n <- 1 to burstSize) {
          if (!sendQueue.offer(round * 1000 + n))
            fail(s"offer failed at round $round message $n")
        }
        downstream.expectNext(30.seconds, (1 to burstSize).map(_ + round * 1000).toList)
        downstream.request(1)
      }

      downstream.cancel()
    }

    "not lose the wakeup for a message that is offered while the stage finds the queue empty" in {
      // Every offer is made around the time that the stage finds the queue empty after the previous
      // message and asks for a wakeup. The stage must see the message or the producer must see the
      // request for a wakeup, the message is stranded in the queue when both miss.
      val queue = createQueue[Integer](128)
      val received = new AtomicLong
      val ((sendQueue, killSwitch), done) = Source
        .fromGraph(new SendQueue[Integer](sendToDeadLetters))
        .viaMat(KillSwitches.single)(Keep.both)
        .toMat(Sink.foreach(_ => received.incrementAndGet()))(Keep.both)
        .run()
      sendQueue.inject(queue)

      val timeout = 10.seconds.dilated
      val message = Integer.valueOf(1)
      var round = 1L
      while (round <= 500000L) {
        if (!sendQueue.offer(message))
          fail(s"offer failed at round $round")
        val deadline = System.nanoTime() + timeout.toNanos
        while (received.get() != round) {
          if (System.nanoTime() - deadline > 0)
            fail(s"message of round $round was not delivered within $timeout, the wakeup was lost")
          Thread.onSpinWait()
        }
        // vary when the next message is offered, relative to the stage finding the queue empty
        var spin = round & 31
        while (spin > 0) {
          Thread.onSpinWait()
          spin -= 1
        }
        round += 1
      }

      killSwitch.shutdown()
      Await.result(done, remainingOrDefault)
    }

    "support multiple producers" in {
      val numberOfProducers = 5
      val queue = createQueue[Msg](numberOfProducers * 512)
      val producers = Vector.tabulate(numberOfProducers)(i => system.actorOf(producerProps(s"producer-$i")))

      // send 100 per producer before materializing
      producers.foreach(_ ! ProduceToQueue(0, 100, queue))

      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[Msg](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

      sendQueue.inject(queue)
      producers.foreach(_ ! ProduceToQueueValue(100, 200, sendQueue))

      // send 100 more per producer
      downstream.request(producers.size * 200)
      val msgByProducer = downstream.expectNextN(producers.size * 200).groupBy(_.fromProducer)
      (0 until producers.size).foreach { i =>
        msgByProducer(s"producer-$i").map(_.value) should ===(0 until 200)
      }

      // send 500 per producer
      downstream.request(producers.size * 1000) // more than enough
      producers.foreach(_ ! ProduceToQueueValue(200, 700, sendQueue))
      val msgByProducer2 = downstream.expectNextN(producers.size * 500).groupBy(_.fromProducer)
      (0 until producers.size).foreach { i =>
        msgByProducer2(s"producer-$i").map(_.value) should ===(200 until 700)
      }

      downstream.cancel()
    }

    "deliver first message" in {

      def test(f: (Queue[String], SendQueue.QueueValue[String], TestSubscriber.Probe[String]) => Unit): Unit = {

        (1 to 100).foreach { _ =>
          val queue = createQueue[String](16)
          val (sendQueue, downstream) =
            Source.fromGraph(new SendQueue[String](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

          f(queue, sendQueue, downstream)
          downstream.expectNext(15.seconds, "a")

          sendQueue.offer("b")
          downstream.expectNext(15.seconds, "b")
          sendQueue.offer("c")
          sendQueue.offer("d")
          downstream.expectNext(15.seconds, "c")
          downstream.expectNext(15.seconds, "d")
          downstream.cancel()
        }
      }

      test { (queue, sendQueue, downstream) =>
        queue.offer("a")
        downstream.request(10)
        sendQueue.inject(queue)
      }
      test { (queue, sendQueue, downstream) =>
        sendQueue.inject(queue)
        queue.offer("a")
        downstream.request(10)
      }

      test { (queue, sendQueue, downstream) =>
        queue.offer("a")
        sendQueue.inject(queue)
        downstream.request(10)
      }
      test { (queue, sendQueue, downstream) =>
        downstream.request(10)
        queue.offer("a")
        sendQueue.inject(queue)
      }

      test { (queue, sendQueue, downstream) =>
        sendQueue.inject(queue)
        downstream.request(10)
        sendQueue.offer("a")
      }
      test { (queue, sendQueue, downstream) =>
        downstream.request(10)
        sendQueue.inject(queue)
        sendQueue.offer("a")
      }
      test { (queue, sendQueue, downstream) =>
        sendQueue.inject(queue)
        sendQueue.offer("a")
        downstream.request(10)
      }
    }

    "deliver messages offered directly to the queue when woken up" in {
      val queue = createQueue[String](128)
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

      downstream.request(10)
      sendQueue.inject(queue)
      sendQueue.offer("a")
      downstream.expectNext("a")
      // let the stage find the queue empty
      downstream.expectNoMessage(100.millis)

      // not offered via the QueueValue, so the stage is not woken up
      queue.offer("b")
      downstream.expectNoMessage(200.millis)

      sendQueue.wakeup()
      downstream.expectNext("b")
      downstream.cancel()
    }

    "support wakeup before the queue has been received" in {
      val queue = createQueue[String](128)
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](sendToDeadLetters)).toMat(TestSink())(Keep.both).run()

      downstream.request(10)
      sendQueue.wakeup()
      sendQueue.inject(queue)
      sendQueue.wakeup()
      sendQueue.offer("a")
      downstream.expectNext("a")
      downstream.cancel()
    }

    "pass messages offered after the stage has stopped to the postStopAction" in {
      val stopped = TestProbe()
      val queue = createQueue[String](128)
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](stopped.ref ! _)).toMat(TestSink())(Keep.both).run()

      downstream.request(10)
      sendQueue.inject(queue)
      sendQueue.offer("a")
      downstream.expectNext("a")
      downstream.cancel()
      // the stage has stopped
      stopped.expectMsg(Vector.empty[String])

      // accepted, so it must not be left in the queue of the stopped stage
      sendQueue.offer("b") shouldBe true
      stopped.expectMsg(Vector("b"))
      queue.isEmpty shouldBe true

      // same for a message offered directly to the queue, followed by the wakeup
      queue.offer("c")
      sendQueue.wakeup()
      stopped.expectMsg(Vector("c"))
      queue.isEmpty shouldBe true
    }

    "pass a message that is offered while the stage stops to the postStopAction once" in {
      val stopped = TestProbe()
      val queue = new PausingQueue
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](stopped.ref ! _)).toMat(TestSink())(Keep.both).run()
      sendQueue.inject(queue)

      // no demand, so the message stays in the queue
      import system.dispatcher
      val offered = Future(sendQueue.offer("a"))
      queue.added.await(10, TimeUnit.SECONDS) shouldBe true

      // the stage stops after the message was added, before the producer has seen that
      downstream.cancel()
      stopped.expectMsg(Vector("a"))

      queue.proceed.countDown()
      Await.result(offered, 10.seconds) shouldBe true
      // the producer finds that the stage has stopped, the message has already been drained
      stopped.expectNoMessage(100.millis)
      queue.isEmpty shouldBe true
    }

    "pass messages of a queue that is injected after the stage has stopped to the postStopAction" in {
      val stopped = TestProbe()
      val queue = createQueue[String](128)
      val (sendQueue, downstream) =
        Source.fromGraph(new SendQueue[String](stopped.ref ! _)).toMat(TestSink())(Keep.both).run()

      downstream.cancel()
      stopped.expectMsg(Vector.empty[String])

      queue.offer("a")
      sendQueue.inject(queue)
      stopped.expectMsg(Vector("a"))
      queue.isEmpty shouldBe true
    }

  }

}
