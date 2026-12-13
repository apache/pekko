/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.operators.sourceorflow

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import scala.concurrent.ExecutionContext
import scala.util.{ Failure, Success }

object WatchTermination {

  def watchTerminationExample()(implicit system: ActorSystem): Unit = {
    implicit val ec: ExecutionContext = system.dispatcher

    // #watchTermination
    val (termination, elements) =
      Source(1 to 4)
        .watchTermination(Keep.right)
        .take(3)
        .toMat(Sink.seq)(Keep.both)
        .run()

    termination.onComplete {
      case Success(_)     => println("The watch completed successfully")
      case Failure(cause) => println(cause.getMessage)
    }
    elements.foreach(println)
    // #watchTermination
  }
}
