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

package docs.stream.operators.source

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.stream.{ KillSwitches, RestartSettings, UniqueKillSwitch }
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.RestartSource
import pekko.stream.scaladsl.Sink

import scala.concurrent.duration._
// #imports
import pekko.stream.scaladsl.Source
// #imports

object Restart {
  // #restart-failure-inner-failure
  def restartingSource(
      settings: RestartSettings,
      newAttempt: () => Source[() => Int, NotUsed]): Source[Int, NotUsed] =
    RestartSource.onFailuresWithBackoff(settings)(() => newAttempt().map(read => read()))

  private def exampleSource(): Source[Int, NotUsed] = {
    val flakySource: Source[() => Int, NotUsed] =
      Source(List(() => 1, () => 2, () => 3, () => throw new RuntimeException("Read failed")))
    restartingSource(RestartSettings(1.second, 10.seconds, 0.1), () => flakySource)
  }

  def runExample(implicit system: ActorSystem): Unit =
    exampleSource().runWith(Sink.foreach(n => system.log.info("{}", n)))
  // #restart-failure-inner-failure

  def onRestartWithBackoffInnerComplete()(implicit system: ActorSystem): Unit = {
    // #restart-failure-inner-complete
    val finiteSource = Source.tick(1.second, 1.second, "tick").take(3)
    val forever = RestartSource.onFailuresWithBackoff(RestartSettings(1.second, 10.seconds, 0.1))(() => finiteSource)
    forever.runWith(Sink.foreach(println))
    // prints
    // tick
    // tick
    // tick
    // #restart-failure-inner-complete
  }

  // #restart-failure-inner-complete-kill-switch
  def runWithKillSwitch(implicit system: ActorSystem): UniqueKillSwitch =
    exampleSource()
      .viaMat(KillSwitches.single)(Keep.right)
      .toMat(Sink.foreach(println))(Keep.left)
      .run()
  // #restart-failure-inner-complete-kill-switch
}
