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

package org.apache.pekko.stream.scaladsl

import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.actor.{ Actor, ActorRef, Props }
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit.TestProbe

object ActorRefSinkSpec {
  case class Fw(ref: ActorRef) extends Actor {
    def receive = {
      case msg => ref.forward(msg)
    }
  }

  val te = new RuntimeException("oh dear") with NoStackTrace
}

class ActorRefSinkSpec extends StreamSpec {
  import ActorRefSinkSpec._

  "A ActorRefSink" must {

    "send the elements to the ActorRef" in {
      Source(List(1, 2, 3)).runWith(Sink.actorRef(testActor, onCompleteMessage = "done", _ => "failure"))
      expectMsg(1)
      expectMsg(2)
      expectMsg(3)
      expectMsg("done")
    }

    "cancel stream without creating a failure message when the target actor terminates" in {
      val target = TestProbe()
      val failures = new AtomicInteger
      assertAllStagesStopped {
        val publisher = TestSource[Int]()
          .to(Sink.actorRef(target.ref, onCompleteMessage = "done",
            _ => {
              failures.incrementAndGet()
              "failure"
            }))
          .run()
          .sendNext(1)
          .sendNext(2)
        target.expectMsg(1)
        target.expectMsg(2)
        system.stop(target.ref)
        publisher.expectCancellation()
      }
      failures.get() shouldBe 0
    }

    "sends error message if upstream fails" in {
      val actorProbe = TestProbe()
      val probe = TestSource[String]().to(Sink.actorRef(actorProbe.ref, "complete", _ => "failure")).run()
      probe.sendError(te)
      actorProbe.expectMsg("failure")
    }
  }

}
