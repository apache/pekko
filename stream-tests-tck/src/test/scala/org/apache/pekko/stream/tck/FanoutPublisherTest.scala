/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.tck

import scala.collection.immutable

import org.apache.pekko
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.reactivestreams.Publisher

class FanoutPublisherTest extends PekkoPublisherVerification[Int] {

  override def createFailedPublisher(): Publisher[Int] =
    Source.failed[Int](new IllegalStateException("upstream failed")).runWith(Sink.asPublisher(true))

  def createPublisher(elements: Long): Publisher[Int] = {
    val iterable: immutable.Iterable[Int] =
      if (elements == 0) new immutable.Iterable[Int] { override def iterator = Iterator.from(0) }
      else
        0 until elements.toInt

    Source(iterable).runWith(Sink.asPublisher(true))
  }

}
