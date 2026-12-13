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

package docs.stream.cookbook

import org.apache.pekko
import pekko.stream.scaladsl._

import scala.concurrent.Future

class RecipeSeq extends RecipeSpec {

  "Draining to a strict sequence" must {

    "collect the whole input" in {
      // #collect-all
      val all: Future[Seq[String]] = Source(List("a", "b", "c")).runWith(Sink.seq)
      // #collect-all
      all.futureValue should ===(Seq("a", "b", "c"))
    }

    "collect a prefix with take" in {
      // #collect-bounded
      val prefix: Future[Seq[String]] = Source(List("a", "b", "c")).take(2).runWith(Sink.seq)
      // #collect-bounded
      prefix.futureValue should ===(Seq("a", "b"))
    }

    "accept exactly the maximum number of elements with limit" in {
      // #collect-bounded
      val limited: Future[Seq[String]] = Source(List("a", "b", "c")).limit(3).runWith(Sink.seq)
      // #collect-bounded
      limited.futureValue should ===(Seq("a", "b", "c"))
    }
  }
}
