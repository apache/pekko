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

package org.apache.pekko.stream.scaladsl

import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.nowarn
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.NotUsed
import pekko.stream._
import pekko.stream.stage.{ GraphStage, GraphStageLogic }
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.Utils._
import pekko.stream.testkit.scaladsl.TestSink

import com.typesafe.config.ConfigFactory

@nowarn // tests deprecated APIs
class FlowRecoverWithSpec
    extends StreamSpec(ConfigFactory.parseString("""
    pekko.stream.materializer.initial-input-buffer-size = 1
    pekko.stream.materializer.max-input-buffer-size = 1
    """)) {

  val settings = ActorMaterializerSettings(system)

  implicit val materializer: Materializer = ActorMaterializer(settings)

  val ex = new RuntimeException("ex") with NoStackTrace

  "A RecoverWith" must {
    "recover when there is a handler" in {
      Source(1 to 4)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWith { case _: Throwable => Source(List(0, -1)) }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(1 to 2)
        .request(1)
        .expectNext(0)
        .request(1)
        .expectNext(-1)
        .expectComplete()
    }

    "recover with empty source" in {
      Source(1 to 4)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWith { case _: Throwable => Source.empty }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(1 to 2)
        .request(1)
        .expectComplete()
    }

    "materialize an empty recovery source with a materialized value callback" in {
      val materializations = new AtomicInteger(0)
      val empty = Source.empty[Int].mapMaterializedValue { _ =>
        val _ = materializations.incrementAndGet()
        NotUsed
      }

      val result = Source.failed[Int](ex)
        .recoverWith { case `ex` => empty }
        .runWith(Sink.seq)

      result.futureValue shouldBe Seq.empty
      materializations.get() shouldBe 1
    }

    "recover with a completed future source" in {
      Source.failed(ex)
        .recoverWith { case _: Throwable => Source.future(Future.successful(3)) }
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(3)
        .expectComplete()
    }

    "recover with a failed future source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source.failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 100) {
              Source.future(Future.failed(ex))
            } else {
              Source.single(101)
            }
        }
        .runWith(TestSink[Int]())
        .request(100)
        .expectNext(101)
        .expectComplete()
      counter.get() shouldBe 100
    }

    "recover with a failed source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source.failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 100) {
              Source.failed(ex)
            } else {
              Source.single(101)
            }
        }
        .runWith(TestSink[Int]())
        .request(100)
        .expectNext(101)
        .expectComplete()
      counter.get() shouldBe 100
    }

    "recover with a java stream source" in {
      Source.failed(ex)
        .recoverWith { case _: Throwable => Source.fromJavaStream(() => java.util.stream.Stream.of(1, 2, 3)) }
        .runWith(TestSink[Int]())
        .request(4)
        .expectNextN(1 to 3)
        .expectComplete()
    }

    "close the Java recovery stream after consuming its elements" in {
      val closes = new AtomicInteger(0)
      val replacement = Source.fromJavaStream(() =>
        java.util.stream.Stream.of(1, 2, 3).onClose(() => {
          val _ = closes.incrementAndGet()
        }))
      val probe = Source.failed[Int](ex)
        .recoverWith { case `ex` => replacement }
        .runWith(TestSink[Int]())

      probe.request(1).expectNext(1)
      closes.get() shouldBe 0
      probe.request(3).expectNextN(2 to 3).expectComplete()
      awaitAssert(closes.get() shouldBe 1)
    }

    "close the Java recovery stream when it is empty" in {
      val closes = new AtomicInteger(0)
      val replacement = Source.fromJavaStream(() =>
        java.util.stream.Stream.empty[Int]().onClose(() => {
          val _ = closes.incrementAndGet()
        }))

      Source.failed[Int](ex)
        .recoverWithRetries(1, { case `ex` => replacement })
        .runWith(Sink.seq)
        .futureValue shouldBe Seq.empty
      awaitAssert(closes.get() shouldBe 1)
    }

    "close the Java recovery stream after downstream cancellation" in {
      val closed = Promise[Unit]()
      val replacement = Source.fromJavaStream(() =>
        java.util.stream.Stream.of(1, 2, 3).onClose(() => {
          val _ = closed.trySuccess(())
        }))
      val probe = Source.failed[Int](ex)
        .recoverWith { case `ex` => replacement }
        .runWith(TestSink[Int]())

      probe.request(1).expectNext(1)
      closed.isCompleted shouldBe false
      probe.cancel()
      val _ = closed.future.futureValue
    }

    "close the Java recovery stream after a traversal failure" in {
      val closed = Promise[Unit]()
      val failure = new IllegalArgumentException("Java stream traversal")
      val replacement = Source.fromJavaStream(() =>
        java.util.stream.Stream
          .of(1, 2, 3)
          .map[Int](i => if (i == 2) throw failure else i)
          .onClose(() => {
            val _ = closed.trySuccess(())
          }))
      val probe = Source.failed[Int](ex)
        .recoverWith { case `ex` => replacement }
        .runWith(TestSink[Int]())

      probe.request(1).expectNext(1)
      closed.isCompleted shouldBe false
      probe.request(1).expectError(failure)
      val _ = closed.future.futureValue
    }

    "recover with single source" in {
      Source(1 to 4)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWith { case _: Throwable => Source.single(3) }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(1 to 2)
        .request(1)
        .expectNext(3)
        .expectComplete()
    }

    "cancel substream if parent is terminated when there is a handler" in {
      Source(1 to 4)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWith { case _: Throwable => Source(List(0, -1)) }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(1 to 2)
        .request(1)
        .expectNext(0)
        .cancel()
    }

    "failed stream if handler is not for such exception type" in {
      Source(1 to 3)
        .map { a =>
          if (a == 2) throw ex else a
        }
        .recoverWith { case _: IndexOutOfBoundsException => Source.single(0) }
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(1)
        .request(1)
        .expectError(ex)
    }

    "be able to recover with the same unmaterialized source if configured" in {
      val src = Source(1 to 3).map { a =>
        if (a == 3) throw ex else a
      }
      src
        .recoverWith { case _: Throwable => src }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(1 to 2)
        .request(2)
        .expectNextN(1 to 2)
        .request(2)
        .expectNextN(1 to 2)
        .cancel()
    }

    "not influence stream when there is no exceptions" in {
      Source(1 to 3)
        .map(identity)
        .recoverWith { case _: Throwable => Source.single(0) }
        .runWith(TestSink[Int]())
        .request(3)
        .expectNextN(1 to 3)
        .expectComplete()
    }

    "finish stream if it's empty" in {
      Source
        .empty[Int]
        .map(identity)
        .recoverWith { case _: Throwable => Source.single(0) }
        .runWith(TestSink[Int]())
        .request(3)
        .expectComplete()
    }

    "switch the second time if alternative source throws exception" in {
      Source(1 to 3)
        .map { a =>
          if (a == 3) throw new IndexOutOfBoundsException() else a
        }
        .recoverWith {
          case t: IndexOutOfBoundsException =>
            Source(List(11, 22)).map(m => if (m == 22) throw new IllegalArgumentException() else m)
          case t: IllegalArgumentException => Source(List(33, 44))
        }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(List(1, 2))
        .request(2)
        .expectNextN(List(11, 33))
        .request(1)
        .expectNext(44)
        .expectComplete()
    }

    "terminate with exception if partial function fails to match after an alternative source failure" in {
      Source(1 to 3)
        .map { a =>
          if (a == 3) throw new IndexOutOfBoundsException() else a
        }
        .recoverWith {
          case t: IndexOutOfBoundsException =>
            Source(List(11, 22)).map(m => if (m == 22) throw ex else m)
        }
        .runWith(TestSink[Int]())
        .request(2)
        .expectNextN(List(1, 2))
        .request(1)
        .expectNextN(List(11))
        .request(1)
        .expectError(ex)
    }

    "terminate with exception after set number of retries" in {
      Source(1 to 3)
        .map { a =>
          if (a == 3) throw new IndexOutOfBoundsException() else a
        }
        .recoverWithRetries(3,
          {
            case t: Throwable =>
              Source(List(11, 22, 33)).map(m => if (m == 33) throw ex else m)
          })
        .runWith(TestSink[Int]())
        .request(100)
        .expectNextN(List(1, 2))
        .expectNextN(List(11, 22))
        .expectNextN(List(11, 22))
        .expectNextN(List(11, 22))
        .expectError(ex)
    }

    "terminate with exception after set number of retries with failed source" in {
      Source
        .failed[Int](ex)
        .recoverWithRetries(3,
          {
            case _: Throwable => Source.failed(ex)
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex)
    }

    "terminate with exception after set number of retries with failed future source" in {
      Source
        .failed[Int](ex)
        .recoverWithRetries(3,
          {
            case _: Throwable => Source.future(Future.failed(ex))
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex)
    }

    "count retries correctly with failed source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(5,
          {
            case _: Throwable =>
              if (counter.incrementAndGet() < 5) {
                Source.failed(ex)
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 5
    }

    "count retries correctly with failed future source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(5,
          {
            case _: Throwable =>
              if (counter.incrementAndGet() < 5) {
                Source.future(Future.failed(ex))
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 5
    }

    "exhaust retries with failed source and then fail" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(3,
          {
            case _: Throwable =>
              counter.incrementAndGet()
              Source.failed(ex)
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex)
      counter.get() shouldBe 3
    }

    "exhaust retries with failed future source and then fail" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(3,
          {
            case _: Throwable =>
              counter.incrementAndGet()
              Source.future(Future.failed(ex))
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex)
      counter.get() shouldBe 3
    }

    "not attempt recovering when attempts is zero" in {
      Source(1 to 3)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWithRetries(0, { case t: Throwable => Source(List(22, 33)) })
        .runWith(TestSink[Int]())
        .request(100)
        .expectNextN(List(1, 2))
        .expectError(ex)
    }

    "recover infinitely when negative (-1) number of attempts given" in {
      val oneThenBoom = Source(1 to 2).map { a =>
        if (a == 2) throw ex else a
      }

      oneThenBoom
        .recoverWithRetries(-1, { case t: Throwable => oneThenBoom })
        .runWith(TestSink[Int]())
        .request(5)
        .expectNextN(List(1, 2, 3, 4, 5).map(_ => 1))
        .cancel()
    }

    "recover infinitely when negative (smaller than -1) number of attempts given" in {
      val oneThenBoom = Source(1 to 2).map { a =>
        if (a == 2) throw ex else a
      }

      oneThenBoom
        .recoverWithRetries(-10, { case t: Throwable => oneThenBoom })
        .runWith(TestSink[Int]())
        .request(5)
        .expectNextN(List(1, 2, 3, 4, 5).map(_ => 1))
        .cancel()
    }

    "fail correctly when materialization of recover source fails" in {
      val matFail = TE("fail!")
      object FailingInnerMat extends GraphStage[SourceShape[String]] {
        val out = Outlet[String]("out")
        val shape = SourceShape(out)
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          throw matFail
        }
      }

      val result = Source
        .failed(TE("trigger"))
        .recoverWithRetries(1,
          {
            case _: TE => Source.fromGraph(FailingInnerMat)
          })
        .runWith(Sink.ignore)

      result.failed.futureValue should ===(matFail)

    }

    "fail when failed source carries an exception not matched by the partial function" in {
      val ex2 = new IllegalArgumentException("ex2") with NoStackTrace
      Source
        .failed[Int](ex)
        .recoverWithRetries(3,
          {
            case _: RuntimeException => Source.failed(ex2)
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex2)
    }

    "allow exactly one retry with recoverWithRetries(1, ...)" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(1,
          {
            case _: Throwable =>
              counter.incrementAndGet()
              Source.single(42)
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 1
    }

    "fail after exactly one retry with failed source and recoverWithRetries(1, ...)" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(1,
          {
            case _: Throwable =>
              counter.incrementAndGet()
              Source.failed(ex)
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(ex)
      counter.get() shouldBe 1
    }

    "recover with iterable source from failed source" in {
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => Source(List(1, 2, 3)) }
        .runWith(TestSink[Int]())
        .request(4)
        .expectNextN(List(1, 2, 3))
        .expectComplete()
    }

    "terminate after set number of retries with iterable source" in {
      Source(1 to 3)
        .map { a =>
          if (a == 3) throw ex else a
        }
        .recoverWithRetries(2, { case _: Throwable => Source(List(11, 22, 33)).map(m => if (m == 33) throw ex else m) })
        .runWith(TestSink[Int]())
        .request(100)
        .expectNextN(List(1, 2))
        .expectNextN(List(11, 22))
        .expectNextN(List(11, 22))
        .expectError(ex)
    }

    "recover with a pending future source" in {
      val promise = Promise[Int]()
      val probe = Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => Source.future(promise.future) }
        .runWith(TestSink[Int]())
      probe.request(1)
      probe.expectNoMessage(200.millis)
      promise.success(42)
      probe
        .expectNext(42)
        .expectComplete()
    }

    "recover infinitely with failed source when negative (-1) number of attempts given" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(-1,
          {
            case _: Throwable =>
              if (counter.incrementAndGet() < 100) {
                Source.failed(ex)
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 100
    }

    "recover infinitely with failed future source when negative (-1) number of attempts given" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(-1,
          {
            case _: Throwable =>
              if (counter.incrementAndGet() < 100) {
                Source.future(Future.failed(ex))
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 100
    }

    "count retries correctly with mixed failed source and failed future source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(5,
          {
            case _: Throwable =>
              val count = counter.incrementAndGet()
              if (count < 5) {
                if (count % 2 == 1) Source.failed(ex)
                else Source.future(Future.failed(ex))
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 5
    }

    "recover with failed source then iterable source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 3) {
              Source.failed(ex)
            } else {
              Source(List(10, 20, 30))
            }
        }
        .runWith(TestSink[Int]())
        .request(4)
        .expectNextN(List(10, 20, 30))
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover with failed source then java stream source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 3) {
              Source.failed(ex)
            } else {
              Source.fromJavaStream(() => java.util.stream.Stream.of(10, 20))
            }
        }
        .runWith(TestSink[Int]())
        .request(3)
        .expectNextN(List(10, 20))
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover with failed source then empty source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 3) {
              Source.failed(ex)
            } else {
              Source.empty
            }
        }
        .runWith(TestSink[Int]())
        .request(1)
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover with failed source then single source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 3) {
              Source.failed(ex)
            } else {
              Source.single(99)
            }
        }
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(99)
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover with failed source then completed future source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWith {
          case _: Throwable =>
            if (counter.incrementAndGet() < 3) {
              Source.failed(ex)
            } else {
              Source.future(Future.successful(77))
            }
        }
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(77)
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover with failed source carrying different exception types" in {
      val ex2 = new IllegalStateException("ex2") with NoStackTrace
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .recoverWithRetries(5,
          {
            case _: RuntimeException =>
              if (counter.incrementAndGet() < 3) {
                Source.failed(ex2)
              } else {
                Source.single(42)
              }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 3
    }

    "recover on a Flow" in {
      Source(1 to 4)
        .via(
          Flow[Int]
            .map { a =>
              if (a == 3) throw ex else a
            }
            .recoverWith { case _: Throwable => Source.single(99) })
        .runWith(TestSink[Int]())
        .request(3)
        .expectNextN(List(1, 2, 99))
        .expectComplete()
    }

    "recover on a Flow with failed source retries" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger(0)
      Source
        .failed[Int](ex)
        .via(
          Flow[Int]
            .recoverWithRetries(5,
              {
                case _: Throwable =>
                  if (counter.incrementAndGet() < 3) {
                    Source.failed(ex)
                  } else {
                    Source.single(42)
                  }
              }))
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
      counter.get() shouldBe 3
    }

    "honor supervision strategy on recovery IteratorSource and IterableSource" in {
      def flakyOnceIterator(value: Int): Iterator[Int] = new Iterator[Int] {
        private var thrown = false
        private var emitted = false
        override def hasNext: Boolean = {
          if (!thrown) {
            thrown = true
            throw ex
          }
          !emitted
        }
        override def next(): Int = {
          emitted = true
          value
        }
      }

      val recoveryIterator = Source
        .fromIterator(() => flakyOnceIterator(42))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => recoveryIterator }
        .runWith(Sink.seq)
        .futureValue should ===(Seq(42))

      val attempts = new AtomicInteger(0)
      val recoveryIterable = Source(new scala.collection.immutable.Iterable[Int] {
        override def iterator: Iterator[Int] =
          if (attempts.incrementAndGet() == 1) Iterator(1, 2).map(v => if (v == 2) throw ex else v)
          else Iterator(3, 4)
      }).withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => recoveryIterable }
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 3, 4))

      // Outer enclosing supervision strategy on recoverWith / recoverWithRetries must propagate to recovery sources
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => Source.fromIterator(() => flakyOnceIterator(7)) }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(7))

      Source
        .failed[Int](ex)
        .recoverWithRetries(1, { case _: Throwable => Source.fromIterator(() => flakyOnceIterator(8)) })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(8))

      // LinearTraversalBuilder wrapping a pending AtomicTraversalBuilder (ModuleGraph from GraphStage.withAttributes)
      val wrappedAtomicStage = Source.fromGraph(
        new pekko.stream.impl.fusing.IteratorSource(
          () => flakyOnceIterator(55),
          pekko.stream.impl.Stages.DefaultAttributes.iterableSource)
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider)))
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => wrappedAtomicStage }
        .runWith(Sink.seq)
        .futureValue should ===(Seq(55))

      // Inner stoppingDecider on recovery source must override outer enclosing resumingDecider
      val innerStopping = Source
        .fromIterator(() => flakyOnceIterator(1))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
      Source
        .failed[Int](ex)
        .recoverWithRetries(1, { case _: Throwable => innerStopping })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .failed
        .futureValue should ===(ex)
    }

    "fail without recovering again when a custom decider stops a recovery iterator" in {
      val recoveries = new AtomicInteger(0)
      val stop: Supervision.Decider = _ => Supervision.Stop
      val probe = Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable =>
          recoveries.incrementAndGet()
          Source.fromIterator(() => Iterator(1, 2).map(v => if (v == 2) throw ex else v))
        }
        .withAttributes(ActorAttributes.supervisionStrategy(stop))
        .runWith(TestSink[Int]())
      probe.requestNext(1)
      probe.request(1).expectError(ex)
      recoveries.get() should ===(1)
    }

    "complete without demand when the recovery iterator is empty" in {
      Source
        .failed[Int](ex)
        .recoverWith { case _: Throwable => Source.fromIterator(() => Iterator.empty) }
        .runWith(TestSink[Int]())
        .ensureSubscription()
        .expectComplete()
    }
  }
}
