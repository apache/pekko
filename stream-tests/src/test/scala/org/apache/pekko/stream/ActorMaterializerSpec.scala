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

package org.apache.pekko.stream

import scala.annotation.nowarn
import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.{ Failure, Try }

import org.apache.pekko
import pekko.Done
import pekko.actor.ExtendedActorSystem
import pekko.actor.Extension
import pekko.actor.ExtensionId
import pekko.actor.ExtensionIdProvider
import pekko.actor.{ Actor, ActorRef, ActorSystem, Cancellable, PoisonPill, Props }
import pekko.stream.ActorMaterializerSpec.ActorWithMaterializer
import pekko.stream.impl.fusing.ActorGraphInterpreter
import pekko.stream.impl.{ PhasedFusingActorMaterializer, StreamSupervisor }
import pekko.stream.scaladsl.{ GraphDSL, Keep, RunnableGraph, Sink, Source }
import pekko.stream.testkit.{ StreamSpec, TestPublisher, TestSubscriber }
import pekko.testkit.TestKit
import pekko.testkit.{ ImplicitSender, TestProbe }

import com.typesafe.config.ConfigFactory

object IndirectMaterializerCreation extends ExtensionId[IndirectMaterializerCreation] with ExtensionIdProvider {
  def createExtension(system: ExtendedActorSystem): IndirectMaterializerCreation =
    new IndirectMaterializerCreation(system)

  def lookup: ExtensionId[IndirectMaterializerCreation] = this
}

@nowarn
class IndirectMaterializerCreation(ex: ExtendedActorSystem) extends Extension {
  // extension instantiation blocked on materializer (which has Await.result inside)
  implicit val mat: Materializer = ActorMaterializer()(ex)

  def futureThing(n: Int): Future[Int] = {
    Source.single(n).runWith(Sink.head)
  }

}

@nowarn
class ActorMaterializerSpec extends StreamSpec with ImplicitSender {

  private final class RecordingMaterializer(
      delegate: PhasedFusingActorMaterializer = SystemMaterializer(system).materializer
        .asInstanceOf[PhasedFusingActorMaterializer])
      extends PhasedFusingActorMaterializer(
        delegate.system,
        delegate.settings,
        delegate.defaultAttributes,
        delegate.dispatchers,
        delegate.supervisor,
        delegate.haveShutDown,
        delegate.flowNames) {
    // An empty interpreter can stop before GetChildren is processed. Record real child creation instead.
    val interpreters = new java.util.concurrent.ConcurrentLinkedQueue[ActorRef]()

    private val delays = new java.util.concurrent.ConcurrentLinkedQueue[FiniteDuration]()

    override def scheduleOnce(delay: FiniteDuration, task: Runnable): Cancellable = {
      delays.add(delay)
      super.scheduleOnce(delay, task)
    }

    def scheduled(delay: FiniteDuration): Int = java.util.Collections.frequency(delays, delay)

    override private[pekko] def actorOf(props: Props, name: String): ActorRef = {
      val child = super.actorOf(props, name)
      if (props.actorClass() == classOf[ActorGraphInterpreter]) interpreters.add(child)
      child
    }
  }

  private def delayCancellation(delay: FiniteDuration): Attributes = {
    import Attributes.CancellationStrategy
    Attributes(CancellationStrategy(CancellationStrategy.AfterDelay(delay, CancellationStrategy.PropagateFailure)))
  }

  "ActorMaterializer" must {

    "not create an interpreter for a direct publisher to subscriber connection" in {
      val m = new RecordingMaterializer()
      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Int]()

      Source.fromPublisher(upstream).to(Sink.fromSubscriber(downstream)).run()(m)
      downstream.request(1)
      upstream.sendNext(42)
      downstream.expectNext(42)
      upstream.sendComplete()
      downstream.expectComplete()
      m.interpreters shouldBe empty
    }

    "retain dispatcher validation after connecting a direct publisher and subscriber" in {
      val m = new RecordingMaterializer()
      def failureWith(defaults: Attributes): RuntimeException = {
        val upstream = TestPublisher.probe[Int]()
        val downstream = TestSubscriber.probe[Int]()
        val graph = Source.fromPublisher(upstream).to(Sink.fromSubscriber(downstream))

        val failure = intercept[RuntimeException](m.materialize(graph, defaults))
        downstream.cancel()
        upstream.expectCancellation()
        failure
      }

      val missing =
        new Attributes(m.defaultAttributes.attributeList.filterNot(_.isInstanceOf[ActorAttributes.Dispatcher]))
      val unknown = m.defaultAttributes and ActorAttributes.dispatcher("missing-dispatcher")
      failureWith(missing).getClass shouldBe classOf[IllegalStateException]
      failureWith(unknown).getClass shouldBe classOf[pekko.ConfigurationException]
    }

    "cancel a direct publisher without requesting or creating an interpreter" in {
      val delayed = delayCancellation(1.second)
      val sink = Sink.cancelled[Int]
      for (target <- List(sink, sink.addAttributes(delayed)); immediate <- List(true, false)) {
        val m = new RecordingMaterializer()
        val upstream = TestPublisher.manualProbe[Int](autoOnSubscribe = immediate)
        Source.fromPublisher(upstream).runWith(target)(m) shouldBe pekko.NotUsed
        val subscription = upstream.expectSubscription()
        if (!immediate) subscription.sendOnSubscribe()

        // expectCancellation would fish past any intervening request.
        upstream.expectEventPF { case TestPublisher.CancelSubscription(sub, cause) =>
          sub shouldBe subscription
          cause shouldBe SubscriptionWithCancelException.NoMoreElementsNeeded
        }
        m.interpreters shouldBe empty
      }
    }

    "avoid a cancellation delay when the source stops in preStart" in {
      val sink = Sink.cancelled[Int].addAttributes(delayCancellation(257.millis))
      val sources = List(Source.empty[Int], Source.failed[Int](new IllegalStateException("failed")))
      for (source <- sources; sourceFirst <- List(true, false)) {
        val m = new RecordingMaterializer()
        val delayed = source.addAttributes(delayCancellation(41.millis))
        RunnableGraph.fromGraph(GraphDSL.create() { implicit b =>
          import GraphDSL.Implicits._
          // Exercise both an already released outlet and a source that stops just after the sink starts.
          if (sourceFirst) {
            val from = b.add(delayed)
            from ~> b.add(sink)
          } else {
            val to = b.add(sink)
            b.add(delayed) ~> to
          }
          ClosedShape
        }).run()(m)

        // Include any timer scheduled while processing a queued terminal signal.
        m.interpreters should have size 1
        val interpreter = m.interpreters.element()
        val probe = TestProbe()
        probe.watch(interpreter)
        probe.expectTerminated(interpreter)
        m.scheduled(257.millis) shouldBe 0
        m.scheduled(41.millis) shouldBe 0
      }
    }

    "retain a live source's cancellation delay instead of the sink's" in {
      val m = new RecordingMaterializer()
      val source = Source.maybe[Int].addAttributes(delayCancellation(41.millis))
      val sink = Sink.cancelled[Int].addAttributes(delayCancellation(257.millis))
      source.toMat(sink)(Keep.left).run()(m).future.futureValue shouldBe None
      m.scheduled(41.millis) shouldBe 1
      m.scheduled(257.millis) shouldBe 0
    }

    "retain the subscriber boundary for an explicitly isolated cancelled sink" in {
      val m = new RecordingMaterializer()
      val upstream = TestPublisher.manualProbe[Int]()
      val sink = Sink.cancelled[Int].mapMaterializedValue(_ => 42).async("pekko.actor.default-blocking-io-dispatcher")
      Source.fromPublisher(upstream).runWith(sink)(m) shouldBe 42
      upstream.expectSubscription().expectCancellation() shouldBe SubscriptionWithCancelException.NoMoreElementsNeeded
      m.interpreters shouldBe empty
    }

    "keep the enclosing graph's async boundary when a cancelled sink has no attributes" in {
      val m = new RecordingMaterializer()
      val upstream = Source.maybe[Int].to(Sink.cancelled.withAttributes(Attributes.none)).async.run()(m)
      upstream.future.futureValue shouldBe None
      m.interpreters should have size 1
    }

    "create only the non-empty interpreter when the entire graph is async" in {
      val m = new RecordingMaterializer()
      Source.single(42).toMat(Sink.head)(Keep.right).async.run()(m).futureValue shouldBe 42
      m.interpreters should have size 1
    }

    "keep the non-empty root and the interpreter on the other side of an async boundary" in {
      val m = new RecordingMaterializer()
      Source.single(42).async.runWith(Sink.head)(m).futureValue shouldBe 42
      m.interpreters should have size 2
    }

    "not suffer from deadlock" in {
      val n = 4
      implicit val deadlockSystem = ActorSystem(
        "ActorMaterializerSpec-deadlock",
        ConfigFactory.parseString(s"""
          pekko.actor.default-dispatcher {
            executor = "fork-join-executor"
            fork-join-executor {
              parallelism-min = $n
              parallelism-factor = 0.5
              parallelism-max = $n
            }
          }
          # undo stream testkit specific dispatcher and run "normally"
          pekko.actor.default-mailbox.mailbox-type = "org.apache.pekko.dispatch.UnboundedMailbox"
          pekko.stream.materializer.dispatcher = "pekko.actor.default-dispatcher"
          """))
      try {
        import deadlockSystem.dispatcher

        // tricky part here is that the concurrent access is to the extension
        // so the threads are indirectly blocked and not waiting for the Await.result(ask) directly.
        val result = Future.sequence((1 to (n + 1)).map(n =>
          Future {
            IndirectMaterializerCreation(deadlockSystem).mat
          }))

        // with starvation these fail
        result.futureValue.size should ===(n + 1)

      } finally {
        TestKit.shutdownActorSystem(deadlockSystem)
      }
    }

    "report shutdown status properly" in {
      val m = ActorMaterializer.create(system)

      m.isShutdown should ===(false)
      m.shutdown()
      m.isShutdown should ===(true)
    }

    "properly shut down actors associated with it" in {
      val m = ActorMaterializer.create(system)

      val f = Source.fromPublisher(TestPublisher.probe[Int]()(system)).runFold(0)(_ + _)(m)

      m.shutdown()

      an[AbruptTerminationException] should be thrownBy Await.result(f, 3.seconds)
    }

    "refuse materialization after shutdown" in {
      val m = ActorMaterializer.create(system)
      m.shutdown()
      (the[IllegalStateException] thrownBy {
        Source(1 to 5).runWith(Sink.ignore)(m)
      } should have).message("Trying to materialize stream after materializer has been shutdown")
    }

    "refuse materialization when shutdown while materializing" in {
      val m = ActorMaterializer.create(system)

      (the[IllegalStateException] thrownBy {
        Source(1 to 5)
          .mapMaterializedValue { _ =>
            // shutdown while materializing
            m.shutdown()
            Thread.sleep(100)
          }
          .runWith(Sink.ignore)(m)
      } should have).message("Materializer shutdown while materializing stream")
    }

    "shut down the supervisor actor it encapsulates" in {
      val m = ActorMaterializer.create(system).asInstanceOf[PhasedFusingActorMaterializer]

      Source.maybe[Any].to(Sink.ignore).run()(m)
      m.supervisor ! StreamSupervisor.GetChildren
      expectMsgType[StreamSupervisor.Children]
      m.shutdown()

      m.supervisor ! StreamSupervisor.GetChildren
      expectNoMessage(1.second)
    }

    "terminate if ActorContext it was created from terminates" in {
      val p = TestProbe()

      val a = system.actorOf(Props(new ActorWithMaterializer(p)).withDispatcher("pekko.test.stream-dispatcher"))

      p.expectMsg("hello")
      a ! PoisonPill
      val Failure(_) = p.expectMsgType[Try[Done]]: @unchecked
    }

    "report correctly if it has been shut down from the side" in {
      val sys = ActorSystem()
      val m = ActorMaterializer.create(sys)
      Await.result(sys.terminate(), Duration.Inf)
      m.isShutdown should ===(true)
    }
  }

}

object ActorMaterializerSpec {

  @nowarn("msg=deprecated")
  class ActorWithMaterializer(p: TestProbe) extends Actor {
    private val settings: ActorMaterializerSettings =
      ActorMaterializerSettings(context.system).withDispatcher("pekko.test.stream-dispatcher")
    implicit val mat: Materializer = ActorMaterializer(settings)(context)

    Source
      .repeat("hello")
      .take(1)
      .concat(Source.maybe)
      .map(p.ref ! _)
      .runWith(Sink.onComplete(signal => {
        p.ref ! signal
      }))

    def receive = Actor.emptyBehavior
  }
}
