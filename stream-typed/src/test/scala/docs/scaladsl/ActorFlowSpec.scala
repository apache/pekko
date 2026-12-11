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

package docs.scaladsl

import org.apache.pekko
import pekko.NotUsed
import pekko.pattern.StatusReply

//#imports
import pekko.stream.scaladsl.{ Flow, Sink, Source }
import pekko.stream.typed.scaladsl.ActorFlow
import pekko.actor.typed.ActorRef
import pekko.actor.typed.scaladsl.Behaviors
import pekko.util.Timeout

//#imports
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.stream.{ Attributes, WatchedActorTerminatedException }
import pekko.stream.scaladsl.Keep
import pekko.stream.testkit.TestSubscriber
import org.scalatest.wordspec.AnyWordSpecLike

import scala.concurrent.duration._
import scala.concurrent.{ Await, Future }

object ActorFlowSpec {
  // #ask-actor
  final case class Asking(s: String, replyTo: ActorRef[Reply])
  final case class Reply(msg: String)

  final case class AskingWithStatus(s: String, replyTo: ActorRef[StatusReply[String]])

  // #ask-actor
}

class ActorFlowSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike {
  import ActorFlowSpec._

  "ActorFlow" should {

    val replier = spawn(Behaviors.receiveMessage[Asking] {
      case Asking("TERMINATE", _) =>
        Behaviors.stopped

      case asking =>
        asking.replyTo ! Reply(asking.s + "!!!")
        Behaviors.same
    })

    val replierWithSuccess = spawn(Behaviors.receiveMessage[AskingWithStatus] {
      case AskingWithStatus("TERMINATE", _) =>
        Behaviors.stopped

      case asking =>
        asking.replyTo ! StatusReply.success(asking.s + "!!!")
        Behaviors.same
    })

    val replierWithError = spawn(Behaviors.receiveMessage[AskingWithStatus] {
      case AskingWithStatus("TERMINATE", _) =>
        Behaviors.stopped

      case asking =>
        asking.replyTo ! StatusReply.error("error!!!" + asking.s)
        Behaviors.same
    })

    "produce asked elements" in {
      val in: Future[Seq[Reply]] =
        Source
          .repeat("hello")
          .via(ActorFlow.ask(replier)((el, replyTo: ActorRef[Reply]) => Asking(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      in.futureValue shouldEqual List.fill(3)(Reply("hello!!!"))
    }

    "produce asked elements with context " in {
      val in: Future[Seq[(Reply, Long)]] =
        Source
          .repeat("hello")
          .zipWithIndex
          .via(ActorFlow.askWithContext(replier)((el, replyTo: ActorRef[Reply]) => Asking(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      in.futureValue shouldEqual List.fill(3)(Reply("hello!!!")).zipWithIndex.map { case (r, i) => r -> i.toLong }
    }

    "produced status success elements unwrap " in {
      val in: Future[Seq[String]] =
        Source
          .repeat("hello")
          .via(ActorFlow.askWithStatus(replierWithSuccess)((el, replyTo: ActorRef[StatusReply[String]]) =>
            AskingWithStatus(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      in.futureValue shouldEqual List.fill(3)("hello!!!")
    }

    "produced status success elements unwrap with context " in {
      val in: Future[Seq[(String, Long)]] =
        Source
          .repeat("hello")
          .zipWithIndex
          .via(ActorFlow.askWithStatusAndContext(replierWithSuccess)((el, replyTo: ActorRef[StatusReply[String]]) =>
            AskingWithStatus(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      in.futureValue shouldEqual List.fill(3)("hello!!!").zipWithIndex.map { case (r, i) => r -> i.toLong }
    }

    "produce status error elements unwrap " in {
      val in: Future[Seq[String]] =
        Source
          .repeat("hello")
          .via(ActorFlow.askWithStatus(replierWithError)((el, replyTo: ActorRef[StatusReply[String]]) =>
            AskingWithStatus(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      val v = in.failed.futureValue
      v shouldBe a[StatusReply.ErrorMessage]
      v.getMessage shouldEqual "error!!!hello"
    }

    "produce status error elements unwrap with context" in {
      val in: Future[Seq[(String, Long)]] =
        Source
          .repeat("hello")
          .zipWithIndex
          .via(ActorFlow.askWithStatusAndContext(replierWithError)((el, replyTo: ActorRef[StatusReply[String]]) =>
            AskingWithStatus(el, replyTo)))
          .take(3)
          .runWith(Sink.seq)

      val v = in.failed.futureValue
      v shouldBe a[StatusReply.ErrorMessage]
      v.getMessage shouldEqual "error!!!hello"
    }

    "produce asked elements in order" in {
      // #ask-actor
      val ref = spawn(Behaviors.receiveMessage[Asking] { asking =>
        asking.replyTo ! Reply(asking.s + "!!!")
        Behaviors.same
      })

      // #ask-actor

      // #ask
      implicit val timeout: Timeout = 1.second

      val askFlow: Flow[String, Reply, NotUsed] =
        ActorFlow.ask(ref)(Asking.apply)

      // explicit creation of the sent message
      val askFlowExplicit: Flow[String, Reply, NotUsed] =
        ActorFlow.ask(ref)(makeMessage = (el, replyTo: ActorRef[Reply]) => Asking(el, replyTo))

      val in: Future[Seq[String]] =
        Source(1 to 50).map(_.toString).via(askFlow).map(_.msg).runWith(Sink.seq)
      // #ask
      askFlowExplicit.map(identity)

      in.futureValue shouldEqual List.tabulate(51)(i => s"$i!!!").drop(1)
    }

    "signal ask timeout failure" in {
      import pekko.actor.typed.scaladsl.adapter._
      val dontReply = spawn(Behaviors.ignore[Asking])

      val c = TestSubscriber.manualProbe[Reply]()(system.toClassic)
      implicit val timeout: Timeout = 10.millis

      Source(1 to 5)
        .map(_.toString + " nope")
        .via(ActorFlow.ask[String, Asking, Reply](4)(dontReply)(Asking(_, _)))
        .to(Sink.fromSubscriber(c))
        .run()

      c.expectSubscription().request(10)
      c.expectError().getMessage should startWith("Ask timed out on [Actor")
    }

    for (async <- List(false, true)) {
      s"preserve a Watch failure from an upstream actor (async = $async)" in {
        import pekko.actor.typed.scaladsl.adapter._
        val watched = spawn(Behaviors.receiveMessage[String](_ => Behaviors.stopped))
        val replies = createTestProbe[Reply]()
        val ask = ActorFlow.ask(replier)((el, replyTo: ActorRef[Reply]) => Asking(el, replyTo))
        val flow = if (async) ask.async else ask
        flow.shape.in.s shouldBe "Watch.in"
        flow.getAttributes.get[Attributes.Name] shouldBe Some(Attributes.Name("ask"))

        val (upstream, downstream) = Source
          .single("hello")
          .concat(Source.maybe[String])
          .watch(watched.toClassic)
          .watchTermination(Keep.right)
          .via(flow)
          .toMat(Sink.foreach(replies.ref ! _))(Keep.both)
          .run()

        replies.expectMessage(Reply("hello!!!"))
        watched ! "finish"

        val original = intercept[WatchedActorTerminatedException](Await.result(upstream, 3.seconds))
        original.watchingStageName shouldBe "Watch"
        original.ref shouldBe watched.toClassic
        val downstreamFailure = intercept[WatchedActorTerminatedException](Await.result(downstream, 3.seconds))
        (downstreamFailure should be).theSameInstanceAs(original)
      }
    }

    "signal failure when target actor is terminated" in {
      import pekko.actor.typed.scaladsl.adapter._
      val (upstream, downstream) = Source
        .maybe[String]
        .watchTermination(Keep.right)
        .via(
          ActorFlow
            .ask(replier)((el, replyTo: ActorRef[Reply]) => Asking(el, replyTo))
            .withAttributes(Attributes.name("typed-ask")))
        .toMat(Sink.ignore)(Keep.both)
        .run()

      replier ! Asking("TERMINATE", system.deadLetters)
      val cancellation = intercept[WatchedActorTerminatedException](Await.result(upstream, 3.seconds))
      cancellation.watchingStageName shouldBe "Watch"
      cancellation.ref shouldBe replier.toClassic
      cancellation.getCause shouldBe null
      val failure = intercept[WatchedActorTerminatedException](Await.result(downstream, 3.seconds))
      failure.watchingStageName shouldBe "ask()"
      failure.ref shouldBe replier.toClassic
      failure.getCause shouldBe null
      failure.getMessage shouldBe s"Actor watched by [ask()] has terminated! Was: ${replier.toClassic}"
    }

  }

}
