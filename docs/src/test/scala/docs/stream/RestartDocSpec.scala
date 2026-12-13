/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.{ KillSwitches, RestartSettings }
import pekko.stream.scaladsl._
import pekko.testkit.PekkoSpec

import docs.CompileOnlySpec
import docs.stream.operators.source.Restart

import scala.concurrent.duration._
import scala.concurrent._

class RestartDocSpec extends PekkoSpec with CompileOnlySpec {
  import system.dispatcher

  // Mock pekko-http interfaces
  object Http {
    def apply() = this
    def singleRequest(req: HttpRequest) = Future.successful(())
  }
  case class HttpRequest(uri: String)
  case class Unmarshal(b: Any) {
    def to[T]: Future[T] = Promise[T]().future
  }
  case class ServerSentEvent()

  def doSomethingElse(): Unit = ()

  "Restart stages" should {

    "restart a failed read and stop when the next source completes" in {
      val attempts = new AtomicInteger()
      val failedReads = new AtomicInteger()
      val settings = RestartSettings(1.millis, 10.millis, 0.0).withMaxRestarts(2, 1.minute)

      val restarting = Restart.restartingSource(settings,
        () =>
          if (attempts.incrementAndGet() == 1)
            Source.single(() => {
              failedReads.incrementAndGet()
              throw new IllegalStateException("Read failed")
            })
          else Source(List(() => 1, () => 2, () => 3)))

      Await.result(restarting.runWith(Sink.seq), 5.seconds) should ===(Seq(1, 2, 3))
      failedReads.get() should ===(1)
      attempts.get() should ===(2)
    }

    "demonstrate a restart with backoff source" in compileOnlySpec {

      // #restart-with-backoff-source
      val settings = RestartSettings(
        minBackoff = 3.seconds,
        maxBackoff = 30.seconds,
        randomFactor = 0.2 // adds 20% "noise" to vary the intervals slightly
      ).withMaxRestarts(20, 5.minutes) // limits the amount of restarts to 20 within 5 minutes

      val restartSource = RestartSource.withBackoff(settings) { () =>
        // Create a source from a future of a source
        Source.futureSource {
          // Make a single request with pekko-http
          Http()
            .singleRequest(HttpRequest(uri = "http://example.com/eventstream"))
            // Unmarshall it as a source of server sent events
            .flatMap(Unmarshal(_).to[Source[ServerSentEvent, NotUsed]])
        }
      }
      // #restart-with-backoff-source

      // #with-kill-switch
      val killSwitch = restartSource
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.foreach(event => println(s"Got event: $event")))(Keep.left)
        .run()

      doSomethingElse()

      killSwitch.shutdown()
      // #with-kill-switch
    }

  }
}
