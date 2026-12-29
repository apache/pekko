/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.cookbook

import java.util.concurrent.atomic.AtomicInteger
import org.apache.pekko
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.BackpressureTimeoutException
import pekko.testkit.TimingTest
import pekko.{ Done, NotUsed }

import scala.concurrent._
import scala.concurrent.duration._

class RecipeAdhocSource extends RecipeSpec {

  // #adhoc-source
  def adhocSource[T](source: Source[T, ?], timeout: FiniteDuration, maxRetries: Int): Source[T, ?] =
    Source.lazySource(() =>
      source
        .backpressureTimeout(timeout)
        .recoverWithRetries(maxRetries,
          {
            case t: TimeoutException =>
              Source.lazySource(() => source.backpressureTimeout(timeout)).mapMaterializedValue(_ => NotUsed)
          }))
  // #adhoc-source

  "Recipe for adhoc source" must {
    "materialize an empty source only on demand" in {
      val starts = new AtomicInteger()
      val source = Source.empty[String].mapMaterializedValue(_ => starts.incrementAndGet())
      val sink = adhocSource(source, 200.milliseconds, 3).runWith(TestSink[String]())

      sink.ensureSubscription()
      starts.get() should be(0)
      sink.request(1).expectComplete()
      starts.get() should be(1)
    }

    "materialize each run on its own demand" in {
      val starts = new AtomicInteger()
      val source = Source.single("a").mapMaterializedValue(_ => starts.incrementAndGet())
      val recipe = adhocSource(source, 200.milliseconds, 3)
      val first = recipe.runWith(TestSink[String]())
      val second = recipe.runWith(TestSink[String]())

      first.ensureSubscription()
      second.ensureSubscription()
      starts.get() should be(0)
      first.requestNext("a").expectComplete()
      starts.get() should be(1)
      second.requestNext("a").expectComplete()
      starts.get() should be(2)
    }

    "shut down the source when the next demand times out" taggedAs TimingTest in {
      val shutdown = Promise[Done]()
      val sink = adhocSource(Source.repeat("a").watchTermination { (_, term) =>
          shutdown.completeWith(term)
        }, 200.milliseconds, 3).runWith(TestSink[String]())

      sink.requestNext("a")
      Thread.sleep(200)
      shutdown.future.failed.futureValue shouldBe a[TimeoutException]
    }

    "not shut down the source when there are still demands" taggedAs TimingTest in {
      val shutdown = Promise[Done]()
      val sink = adhocSource(Source.repeat("a").watchTermination { (_, term) =>
          shutdown.completeWith(term)
        }, 200.milliseconds, 3).runWith(TestSink[String]())

      sink.requestNext("a")
      Thread.sleep(100)
      sink.requestNext("a")
      Thread.sleep(100)
      sink.requestNext("a")
      Thread.sleep(100)
      sink.requestNext("a")
      Thread.sleep(100)
      sink.requestNext("a")
      Thread.sleep(100)

      shutdown.isCompleted should be(false)
    }

    "restart upon demand again after timeout" taggedAs TimingTest in {
      val shutdown = Promise[Done]()
      val startedCount = new AtomicInteger(0)

      val source = Source.empty.mapMaterializedValue(_ => startedCount.incrementAndGet()).concat(Source.repeat("a"))

      val sink = adhocSource(source.watchTermination { (_, term) =>
          shutdown.completeWith(term)
        }, 200.milliseconds, 3).runWith(TestSink[String]())

      sink.requestNext("a")
      startedCount.get() should be(1)
      Thread.sleep(200)
      shutdown.future.failed.futureValue shouldBe a[TimeoutException]
    }

    "restart up to specified maxRetries" taggedAs TimingTest in {
      val shutdown = Promise[Done]()
      val startedCount = new AtomicInteger(0)

      val source = Source.empty.mapMaterializedValue(_ => startedCount.incrementAndGet()).concat(Source.repeat("a"))

      val sink = adhocSource(source.watchTermination { (_, term) =>
          shutdown.completeWith(term)
        }, 200.milliseconds, 3).runWith(TestSink[String]())

      sink.requestNext("a")
      startedCount.get() should be(1)

      Thread.sleep(500)
      shutdown.isCompleted should be(true)

      Thread.sleep(500)
      sink.requestNext("a")
      startedCount.get() should be(2)

      Thread.sleep(500)
      sink.requestNext("a")
      startedCount.get() should be(3)

      Thread.sleep(500)
      sink.requestNext("a")
      startedCount.get() should be(4) // startCount == 4, which means "re"-tried 3 times

      Thread.sleep(500)
      sink.expectError().getClass should be(classOf[BackpressureTimeoutException])
      sink.request(1) // send demand
      sink.expectNoMessage(200.milliseconds) // but no more restart
    }
  }
}
