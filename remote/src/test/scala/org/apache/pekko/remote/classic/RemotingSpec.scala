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

package org.apache.pekko.remote.classic

import java.io.NotSerializableException
import java.net.{ BindException, InetAddress, ServerSocket }
import java.util.concurrent.ThreadLocalRandom

import scala.annotation.{ nowarn, tailrec }
import scala.concurrent.duration._
import scala.concurrent.{ Await, Future }
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.actor._
import pekko.event.AddressTerminatedTopic
import pekko.pattern.ask
import pekko.remote._
import pekko.remote.transport.AssociationHandle.{ HandleEvent, HandleEventListener }
import pekko.remote.transport.Transport.InvalidAssociationException
import pekko.remote.transport._
import pekko.testkit.SocketUtil.temporaryServerAddress
import pekko.testkit._
import pekko.util.{ ByteString, OptionVal }

import com.typesafe.config._

object RemotingSpec {

  final case class ActorSelReq(s: String)

  class Echo1 extends Actor {
    var target: ActorRef = context.system.deadLetters

    def receive = {
      case (_: Props, n: String) => sender() ! context.actorOf(Props[Echo1](), n)
      case ex: Exception         => throw ex
      case ActorSelReq(s)        => sender() ! context.actorSelection(s)
      case x                     => target = sender(); sender() ! x
    }

    override def preStart(): Unit = {}
    override def preRestart(cause: Throwable, msg: Option[Any]): Unit = {
      target ! "preRestart"
    }
    override def postRestart(cause: Throwable): Unit = {}
    override def postStop(): Unit = {
      target ! "postStop"
    }
  }

  class Echo2 extends Actor {
    def receive = {
      case "ping"                => sender() ! (("pong", sender()))
      case a: ActorRef           => a ! (("ping", sender()))
      case ("ping", a: ActorRef) => sender() ! (("pong", a))
      case ("pong", a: ActorRef) => a ! (("pong", sender().path.toSerializationFormat))
    }
  }

  class Proxy(val one: ActorRef, val another: ActorRef) extends Actor {
    def receive = {
      case s if sender().path == one.path     => another ! s
      case s if sender().path == another.path => one ! s
    }
  }

  import PekkoSpec._
  val cfg: Config = ConfigFactory.parseString(s"""
    common-ssl-settings {
      key-store = "${resourcePath("keystore")}"
      trust-store = "${resourcePath("truststore")}"
      key-store-password = "changeme"
      key-password = "changeme"
      trust-store-password = "changeme"
      protocol = "TLSv1.2"
      enabled-algorithms = [TLS_RSA_WITH_AES_128_CBC_SHA, TLS_DHE_RSA_WITH_AES_256_GCM_SHA384]
    }

    common-netty-settings {
      port = 0
      hostname = "localhost"
    }

    pekko {
      actor.provider = remote
      # test is using Java serialization and not priority to rewrite
      actor.allow-java-serialization = on
      actor.warn-about-java-serializer-usage = off

      remote {
        use-unsafe-remote-features-outside-cluster = on
        artery.enabled = off
        classic {
          retry-gate-closed-for = 1 s
          log-remote-lifecycle-events = on

          enabled-transports = [
            "pekko.remote.classic.test",
            "pekko.remote.classic.netty.tcp",
            "pekko.remote.classic.netty.ssl"
          ]

          netty.tcp = $${common-netty-settings}
          netty.ssl = $${common-netty-settings}
          netty.ssl.security = $${common-ssl-settings}

          test {
            transport-class = "org.apache.pekko.remote.transport.TestTransport"
            applied-adapters = []
            registry-key = aX33k0jWKg
            local-address = "test://RemotingSpec@localhost:12345"
            maximum-payload-bytes = 32000 bytes
            scheme-identifier = test
          }
        }
      }

      actor.deployment {
        /blub.remote = "pekko.test://remote-sys@localhost:12346"
        /looker1/child.remote = "pekko.test://remote-sys@localhost:12346"
        /looker1/child/grandchild.remote = "pekko.test://RemotingSpec@localhost:12345"
        /looker2/child.remote = "pekko.test://remote-sys@localhost:12346"
        /looker2/child/grandchild.remote = "pekko.test://RemotingSpec@localhost:12345"
      }
    }
  """)

  def muteSystem(system: ActorSystem): Unit = {
    system.eventStream.publish(
      TestEvent.Mute(
        EventFilter.error(start = "AssociationError"),
        EventFilter.warning(start = "AssociationError"),
        EventFilter.warning(pattern = "received dead letter.*")))
  }
}

@nowarn
class RemotingSpec extends PekkoSpec(RemotingSpec.cfg) with ImplicitSender with DefaultTimeout {

  import RemotingSpec._

  val conf = ConfigFactory.parseString("""
      pekko.remote.artery.enabled = false
      pekko.remote.classic.test {
        local-address = "test://remote-sys@localhost:12346"
        maximum-payload-bytes = 48000 bytes
      }
    """).withFallback(system.settings.config).resolve()
  val remoteSystem = ActorSystem("remote-sys", conf)

  for ((name, proto) <- Seq("/gonk" -> "tcp", "/roghtaar" -> "ssl.tcp"))
    deploy(system, Deploy(name, scope = RemoteScope(getOtherAddress(remoteSystem, proto))))

  def getOtherAddress(sys: ActorSystem, proto: String) =
    sys.asInstanceOf[ExtendedActorSystem].provider.getExternalAddressFor(Address(s"pekko.$proto", "", "", 0)).get
  def port(sys: ActorSystem, proto: String) = getOtherAddress(sys, proto).port.get
  def deploy(sys: ActorSystem, d: Deploy): Unit = {
    sys.asInstanceOf[ExtendedActorSystem].provider.asInstanceOf[RemoteActorRefProvider].deployer.deploy(d)
  }

  val remote = remoteSystem.actorOf(Props[Echo2](), "echo")

  val here = RARP(system).provider.resolveActorRef("pekko.test://remote-sys@localhost:12346/user/echo")

  private def verifySend(msg: Any)(afterSend: => Unit): Unit = {
    val bigBounceId = s"bigBounce-${ThreadLocalRandom.current.nextInt()}"
    val bigBounceOther = remoteSystem.actorOf(Props(new Actor {
        def receive = {
          case x: Int => sender() ! byteStringOfSize(x)
          case x      => sender() ! x
        }
      }).withDeploy(Deploy.local), bigBounceId)
    val bigBounceHere =
      RARP(system).provider.resolveActorRef(s"pekko.test://remote-sys@localhost:12346/user/$bigBounceId")

    val eventForwarder = system.actorOf(Props(new Actor {
      def receive = {
        case x => testActor ! x
      }
    }).withDeploy(Deploy.local))
    system.eventStream.subscribe(eventForwarder, classOf[AssociationErrorEvent])
    system.eventStream.subscribe(eventForwarder, classOf[DisassociatedEvent])
    try {
      bigBounceHere ! msg
      afterSend
      expectNoMessage(500.millis.dilated)
    } finally {
      system.eventStream.unsubscribe(eventForwarder, classOf[AssociationErrorEvent])
      system.eventStream.unsubscribe(eventForwarder, classOf[DisassociatedEvent])
      eventForwarder ! PoisonPill
      bigBounceOther ! PoisonPill
    }
  }

  override def atStartup() = {
    muteSystem(system)
    remoteSystem.eventStream.publish(
      TestEvent.Mute(
        EventFilter[EndpointException](),
        EventFilter.error(start = "AssociationError"),
        EventFilter.warning(pattern = "received dead letter.*(InboundPayload|Disassociate|HandleListener)")))
  }

  private def byteStringOfSize(size: Int) = ByteString.fromArray(Array.fill(size)(42: Byte))

  val maxPayloadBytes = system.settings.config.getBytes("pekko.remote.classic.test.maximum-payload-bytes").toInt

  override def afterTermination(): Unit = {
    shutdown(remoteSystem)
    AssociationRegistry.clear()
  }

  "Remoting" must {

    "support remote look-ups" in {
      here ! "ping"
      expectMsg(("pong", testActor))
    }

    "send warning message for wrong address" in {
      filterEvents(EventFilter.warning(pattern = "Address is now gated for ", occurrences = 1)) {
        RARP(system).provider.resolveActorRef("pekko.test://nonexistingsystem@localhost:12346/user/echo") ! "ping"
      }
    }

    "support ask" in {
      Await.result(here ? "ping", timeout.duration) match {
        case ("pong", _: pekko.pattern.PromiseActorRef) => // good
        case m                                          => fail("" + m + " was not (pong, AskActorRef)")
      }
    }

    "send dead letters on remote if actor does not exist" in {
      EventFilter
        .warning(pattern = "dead.*buh", occurrences = 1)
        .intercept {
          RARP(system).provider.resolveActorRef("pekko.test://remote-sys@localhost:12346/does/not/exist") ! "buh"
        }(remoteSystem)
    }

    "not be exhausted by sending to broken connections" in {
      val tcpOnlyConfig = ConfigFactory
        .parseString("""pekko.remote.enabled-transports = ["pekko.remote.classic.netty.tcp"]""")
        .withFallback(remoteSystem.settings.config)
      val moreSystems = Vector.fill(5)(ActorSystem(remoteSystem.name, tcpOnlyConfig))
      moreSystems.foreach { sys =>
        sys.eventStream.publish(TestEvent
          .Mute(EventFilter[EndpointDisassociatedException](), EventFilter.warning(pattern = "received dead letter.*")))
        sys.actorOf(Props[Echo2](), name = "echo")
      }
      val moreRefs =
        moreSystems.map(sys => system.actorSelection(RootActorPath(getOtherAddress(sys, "tcp")) / "user" / "echo"))
      val aliveEcho = system.actorSelection(RootActorPath(getOtherAddress(remoteSystem, "tcp")) / "user" / "echo")
      val n = 100

      // first everything is up and running
      (1 to n).foreach { x =>
        aliveEcho ! "ping"
        moreRefs(x % moreSystems.size) ! "ping"
      }

      within(5.seconds) {
        receiveN(n * 2).foreach { reply =>
          reply should ===(("pong", testActor))
        }
      }

      // then we shutdown all but one system to simulate broken connections
      moreSystems.foreach { sys =>
        shutdown(sys)
      }

      (1 to n).foreach { x =>
        aliveEcho ! "ping"
        moreRefs(x % moreSystems.size) ! "ping"
      }

      // ping messages to aliveEcho should go through even though we use many different broken connections
      within(5.seconds) {
        receiveN(n).foreach { reply =>
          reply should ===(("pong", testActor))
        }
      }
    }

    "create and supervise children on remote node" in {
      val r = system.actorOf(Props[Echo1](), "blub")
      r.path.toString should ===(
        "pekko.test://remote-sys@localhost:12346/remote/pekko.test/RemotingSpec@localhost:12345/user/blub")
      r ! 42
      expectMsg(42)
      EventFilter[Exception]("crash", occurrences = 1).intercept {
        r ! new Exception("crash")
      }
      expectMsg("preRestart")
      r ! 42
      expectMsg(42)
      system.stop(r)
      expectMsg("postStop")
    }

    "not send to remote re-created actor with same name" in {
      val echo = remoteSystem.actorOf(Props[Echo1](), "otherEcho1")
      echo ! 71
      expectMsg(71)
      echo ! PoisonPill
      expectMsg("postStop")
      echo ! 72
      expectNoMessage(1.second)

      val echo2 = remoteSystem.actorOf(Props[Echo1](), "otherEcho1")
      echo2 ! 73
      expectMsg(73)
      // msg to old ActorRef (different uid) should not get through
      echo2.path.uid should not be (echo.path.uid)
      echo ! 74
      expectNoMessage(1.second)

      remoteSystem.actorSelection("/user/otherEcho1") ! 75
      expectMsg(75)

      system.actorSelection("pekko.test://remote-sys@localhost:12346/user/otherEcho1") ! 76
      expectMsg(76)

      remoteSystem.actorSelection("/user/otherEcho1") ! 77
      expectMsg(77)

      system.actorSelection("pekko.test://remote-sys@localhost:12346/user/otherEcho1") ! 78
      expectMsg(78)
    }

    "select actors across node boundaries" in {
      val l = system.actorOf(Props(new Actor {
          def receive = {
            case (p: Props, n: String) => sender() ! context.actorOf(p, n)
            case ActorSelReq(s)        => sender() ! context.actorSelection(s)
          }
        }), "looker2")
      // child is configured to be deployed on remoteSystem
      l ! ((Props[Echo1](), "child"))
      val child = expectMsgType[ActorRef]
      // grandchild is configured to be deployed on RemotingSpec (system)
      child ! ((Props[Echo1](), "grandchild"))
      val grandchild = expectMsgType[ActorRef]
      grandchild.asInstanceOf[ActorRefScope].isLocal should ===(true)
      grandchild ! 53
      expectMsg(53)
      val mysel = system.actorSelection(system / "looker2" / "child" / "grandchild")
      mysel ! 54
      expectMsg(54)
      lastSender should ===(grandchild)
      (lastSender should be).theSameInstanceAs(grandchild)
      mysel ! Identify(mysel)
      val grandchild2 = expectMsgType[ActorIdentity].ref
      grandchild2 should ===(Some(grandchild))
      system.actorSelection("/user/looker2/child") ! Identify(None)
      expectMsgType[ActorIdentity].ref should ===(Some(child))
      l ! ActorSelReq("child/..")
      expectMsgType[ActorSelection] ! Identify(None)
      (expectMsgType[ActorIdentity].ref.get should be).theSameInstanceAs(l)
      system.actorSelection(system / "looker2" / "child") ! ActorSelReq("..")
      expectMsgType[ActorSelection] ! Identify(None)
      (expectMsgType[ActorIdentity].ref.get should be).theSameInstanceAs(l)

      grandchild ! ((Props[Echo1](), "grandgrandchild"))
      val grandgrandchild = expectMsgType[ActorRef]

      system.actorSelection("/user/looker2/child") ! Identify("idReq1")
      expectMsg(ActorIdentity("idReq1", Some(child)))
      system.actorSelection(child.path) ! Identify("idReq2")
      expectMsg(ActorIdentity("idReq2", Some(child)))
      system.actorSelection("/user/looker2/*") ! Identify("idReq3")
      expectMsg(ActorIdentity("idReq3", Some(child)))

      system.actorSelection("/user/looker2/child/grandchild") ! Identify("idReq4")
      expectMsg(ActorIdentity("idReq4", Some(grandchild)))
      system.actorSelection(child.path / "grandchild") ! Identify("idReq5")
      expectMsg(ActorIdentity("idReq5", Some(grandchild)))
      system.actorSelection("/user/looker2/*/grandchild") ! Identify("idReq6")
      expectMsg(ActorIdentity("idReq6", Some(grandchild)))
      system.actorSelection("/user/looker2/child/*") ! Identify("idReq7")
      expectMsg(ActorIdentity("idReq7", Some(grandchild)))
      system.actorSelection(child.path / "*") ! Identify("idReq8")
      expectMsg(ActorIdentity("idReq8", Some(grandchild)))

      system.actorSelection("/user/looker2/child/grandchild/grandgrandchild") ! Identify("idReq9")
      expectMsg(ActorIdentity("idReq9", Some(grandgrandchild)))
      system.actorSelection(child.path / "grandchild" / "grandgrandchild") ! Identify("idReq10")
      expectMsg(ActorIdentity("idReq10", Some(grandgrandchild)))
      system.actorSelection("/user/looker2/child/*/grandgrandchild") ! Identify("idReq11")
      expectMsg(ActorIdentity("idReq11", Some(grandgrandchild)))
      system.actorSelection("/user/looker2/child/*/*") ! Identify("idReq12")
      expectMsg(ActorIdentity("idReq12", Some(grandgrandchild)))
      system.actorSelection(child.path / "*" / "grandgrandchild") ! Identify("idReq13")
      expectMsg(ActorIdentity("idReq13", Some(grandgrandchild)))

      val sel1 = system.actorSelection("/user/looker2/child/grandchild/grandgrandchild")
      system.actorSelection(sel1.toSerializationFormat) ! Identify("idReq18")
      expectMsg(ActorIdentity("idReq18", Some(grandgrandchild)))

      child ! Identify("idReq14")
      expectMsg(ActorIdentity("idReq14", Some(child)))
      watch(child)
      child ! PoisonPill
      expectMsg("postStop")
      expectMsgType[Terminated].actor should ===(child)
      l ! ((Props[Echo1](), "child"))
      val child2 = expectMsgType[ActorRef]
      child2 ! Identify("idReq15")
      expectMsg(ActorIdentity("idReq15", Some(child2)))
      system.actorSelection(child.path) ! Identify("idReq16")
      expectMsg(ActorIdentity("idReq16", Some(child2)))
      child ! Identify("idReq17")
      expectMsg(ActorIdentity("idReq17", None))

      child2 ! 55
      expectMsg(55)
      // msg to old ActorRef (different uid) should not get through
      child2.path.uid should not be (child.path.uid)
      child ! 56
      expectNoMessage(1.second)
      system.actorSelection(system / "looker2" / "child") ! 57
      expectMsg(57)
    }

    "not fail ask across node boundaries" in within(5.seconds) {
      import system.dispatcher
      val f = for (_ <- 1 to 1000) yield (here ? "ping").mapTo[(String, ActorRef)]
      Await.result(Future.sequence(f), timeout.duration).map(_._1).toSet should ===(Set("pong"))
    }

    "be able to use multiple transports and use the appropriate one (TCP)" in {
      val r = system.actorOf(Props[Echo1](), "gonk")
      r.path.toString should ===(
        s"pekko.tcp://remote-sys@localhost:${port(remoteSystem, "tcp")}/remote/pekko.tcp/RemotingSpec@localhost:${port(
            system, "tcp")}/user/gonk")
      r ! 42
      expectMsg(42)
      EventFilter[Exception]("crash", occurrences = 1).intercept {
        r ! new Exception("crash")
      }
      expectMsg("preRestart")
      r ! 42
      expectMsg(42)
      system.stop(r)
      expectMsg("postStop")
    }

    "be able to use multiple transports and use the appropriate one (SSL)" in {
      val r = system.actorOf(Props[Echo1](), "roghtaar")
      r.path.toString should ===(
        s"pekko.ssl.tcp://remote-sys@localhost:${port(remoteSystem,
            "ssl.tcp")}/remote/pekko.ssl.tcp/RemotingSpec@localhost:${port(system, "ssl.tcp")}/user/roghtaar")
      r ! 42
      expectMsg(10.seconds, 42)
      EventFilter[Exception]("crash", occurrences = 1).intercept {
        r ! new Exception("crash")
      }
      expectMsg("preRestart")
      r ! 42
      expectMsg(42)
      system.stop(r)
      expectMsg("postStop")
    }

    "drop unserializable messages" in {
      object Unserializable
      EventFilter[NotSerializableException](pattern = ".*No configured serialization.*", occurrences = 1).intercept {
        verifySend(Unserializable) {
          expectNoMessage(1.second) // No AssocitionErrorEvent should be published
        }
      }
    }

    "allow messages up to payload size" in {
      val maxProtocolOverhead = 500 // Make sure we're still under size after the message is serialized, etc
      val big = byteStringOfSize(maxPayloadBytes - maxProtocolOverhead)
      verifySend(big) {
        expectMsg(3.seconds, big)
      }
    }

    "drop sent messages over payload size" in {
      val droppedProbe = TestProbe()
      system.eventStream.subscribe(droppedProbe.ref, classOf[Dropped])
      val oversized = byteStringOfSize(maxPayloadBytes + 1)
      EventFilter[OversizedPayloadException](pattern = ".*Discarding oversized payload sent.*", occurrences = 1)
        .intercept {
          verifySend(oversized) {
            expectNoMessage(1.second) // No AssocitionErrorEvent should be published
          }
        }
      droppedProbe.expectMsgType[Dropped].message should ===(oversized)
    }

    "drop received messages over payload size" in {
      // Receiver should reply with a message of size maxPayload + 1, which will be dropped and an error logged
      EventFilter[OversizedPayloadException](pattern = ".*Discarding oversized payload received.*", occurrences = 1)
        .intercept {
          verifySend(maxPayloadBytes + 1) {
            expectNoMessage(1.second) // No AssocitionErrorEvent should be published
          }
        }
    }

    "be able to serialize a local actor ref from another actor system" in {
      val config = ConfigFactory
        .parseString(
          """
            pekko.remote.classic.enabled-transports = ["pekko.remote.classic.test", "pekko.remote.classic.netty.tcp"]
            pekko.remote.classic.test.local-address = "test://other-system@localhost:12347"
          """)
        .withFallback(remoteSystem.settings.config)
      val otherSystem = ActorSystem("other-system", config)
      try {
        val otherGuy = otherSystem.actorOf(Props[Echo2](), "other-guy")
        // check that we use the specified transport address instead of the default
        val otherGuyRemoteTcp = otherGuy.path.toSerializationFormatWithAddress(getOtherAddress(otherSystem, "tcp"))
        val remoteEchoHereTcp =
          RARP(system).provider
            .resolveActorRef(s"pekko.tcp://remote-sys@localhost:${port(remoteSystem, "tcp")}/user/echo")
        val proxyTcp = system.actorOf(Props(classOf[Proxy], remoteEchoHereTcp, testActor), "proxy-tcp")
        proxyTcp ! otherGuy
        expectMsg(3.seconds, ("pong", otherGuyRemoteTcp))
        // now check that we fall back to default when we haven't got a corresponding transport
        val otherGuyRemoteTest = otherGuy.path.toSerializationFormatWithAddress(getOtherAddress(otherSystem, "test"))
        val remoteEchoHereSsl =
          RARP(system).provider
            .resolveActorRef(s"pekko.ssl.tcp://remote-sys@localhost:${port(remoteSystem, "ssl.tcp")}/user/echo")
        val proxySsl = system.actorOf(Props(classOf[Proxy], remoteEchoHereSsl, testActor), "proxy-ssl")
        EventFilter
          .warning(start = "Error while resolving ActorRef", occurrences = 1)
          .intercept {
            proxySsl ! otherGuy
            expectMsg(3.seconds, ("pong", otherGuyRemoteTest))
          }(otherSystem)
      } finally {
        shutdown(otherSystem)
      }
    }

    "should not publish AddressTerminated even on InvalidAssociationExceptions" in {
      val localAddress = Address("pekko.test", "system1", "localhost", 1)
      val rawLocalAddress = localAddress.copy(protocol = "test")
      val remoteAddress = Address("pekko.test", "system2", "localhost", 2)

      val config = ConfigFactory.parseString(s"""
            pekko.remote.enabled-transports = ["pekko.remote.classic.test"]
            pekko.remote.retry-gate-closed-for = 5s

            pekko.remote.classic.test {
              registry-key = tFdVxq
              local-address = "test://${localAddress.system}@${localAddress.host.get}:${localAddress.port.get}"
            }
            """).withFallback(remoteSystem.settings.config)

      val thisSystem = ActorSystem("this-system", config)

      try {
        class HackyRef extends MinimalActorRef {
          @volatile var lastMsg: AnyRef = null

          override def provider: ActorRefProvider = RARP(thisSystem).provider

          override def path: ActorPath = thisSystem / "user" / "evilref"

          override def isTerminated: Boolean = false

          override def !(message: Any)(implicit sender: ActorRef): Unit = lastMsg = message.asInstanceOf[AnyRef]
        }

        val terminatedListener = new HackyRef

        // Set up all connection attempts to fail
        val registry = AssociationRegistry.get("tFdVxq")
        awaitCond(registry.transportsReady(rawLocalAddress))
        awaitCond {
          registry.transportFor(rawLocalAddress) match {
            case None                     => false
            case Some((testTransport, _)) =>
              testTransport.associateBehavior.pushError(new InvalidAssociationException("Test connection error"))
              true
          }
        }

        AddressTerminatedTopic(thisSystem).subscribe(terminatedListener)

        val probe = new TestProbe(thisSystem)
        val otherSelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/noonethere"))
        otherSelection.tell("ping", probe.ref)
        probe.expectNoMessage(1.second)

        terminatedListener.lastMsg should be(null)

      } finally shutdown(thisSystem)
    }

    "should stash inbound connections until UID is known for pending outbound" in {
      val localAddress = Address("pekko.test", "system1", "localhost", 1)
      val rawLocalAddress = localAddress.copy(protocol = "test")
      val remoteAddress = Address("pekko.test", "system2", "localhost", 2)
      val rawRemoteAddress = remoteAddress.copy(protocol = "test")

      val config = ConfigFactory.parseString(s"""
        pekko.remote.classic.enabled-transports = ["pekko.remote.classic.test"]
        pekko.remote.classic.retry-gate-closed-for = 5s
        pekko.remote.classic.log-remote-lifecycle-events = on

        pekko.remote.classic.test {
          registry-key = TRKAzR
          local-address = "test://${localAddress.system}@${localAddress.host.get}:${localAddress.port.get}"
        }
        """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("this-system", config)
      muteSystem(thisSystem)

      try {

        // Set up a mock remote system using the test transport
        val registry = AssociationRegistry.get("TRKAzR")
        val remoteTransport = new TestTransport(rawRemoteAddress, registry)
        val remoteTransportProbe = TestProbe()

        registry.registerTransport(
          remoteTransport,
          associationEventListenerFuture = Future.successful(new Transport.AssociationEventListener {
            override def notify(ev: Transport.AssociationEvent): Unit =
              remoteTransportProbe.ref ! ev
          }))

        // Hijack associations through the test transport
        awaitCond(registry.transportsReady(rawLocalAddress, rawRemoteAddress))
        val testTransport = registry.transportFor(rawLocalAddress).get._1
        testTransport.writeBehavior.pushConstant(true)

        // Force an outbound associate on the real system (which we will hijack)
        // we send no handshake packet, so this remains a pending connection
        val dummySelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/noonethere"))
        dummySelection.tell("ping", system.deadLetters)

        val remoteHandle = remoteTransportProbe.expectMsgType[Transport.InboundAssociation]
        remoteHandle.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = ()
        })

        // Now we initiate an emulated inbound connection to the real system
        val inboundHandleProbe = TestProbe()
        val inboundHandle = Await.result(remoteTransport.associate(rawLocalAddress), 3.seconds)
        inboundHandle.readHandlerPromise.success(new AssociationHandle.HandleEventListener {
          override def notify(ev: HandleEvent): Unit = inboundHandleProbe.ref ! ev
        })

        awaitAssert {
          registry.getRemoteReadHandlerFor(inboundHandle.asInstanceOf[TestAssociationHandle]).get
        }

        val handshakePacket =
          PekkoPduProtobufCodec.constructAssociate(HandshakeInfo(rawRemoteAddress, uid = 0))
        val brokenPacket = PekkoPduProtobufCodec.constructPayload(ByteString(0, 1, 2, 3, 4, 5, 6))

        // Finish the inbound handshake so now it is handed up to Remoting
        inboundHandle.write(handshakePacket)
        // Now bork the connection with a malformed packet that can only signal an error if the Endpoint is already registered
        // but not while it is stashed
        inboundHandle.write(brokenPacket)

        // No disassociation now, the connection is still stashed
        inboundHandleProbe.expectNoMessage(1.second)

        // Finish the handshake for the outbound connection. This will unstash the inbound pending connection.
        remoteHandle.association.write(handshakePacket)

        inboundHandleProbe.expectMsgType[AssociationHandle.Disassociated]
      } finally shutdown(thisSystem)

    }

    "should recover buffered unreliable messages without reordering across a failed passive read handoff" in {
      val localAddress = Address("pekko.test", "resume-system1", "localhost", 101)
      val rawLocalAddress = localAddress.copy(protocol = "test")
      val remoteAddress = Address("pekko.test", "resume-system2", "localhost", 102)
      val rawRemoteAddress = remoteAddress.copy(protocol = "test")
      val remoteUID = 17
      val receiverName = "handoff-receiver"

      val config = ConfigFactory.parseString(s"""
        pekko.remote.classic.enabled-transports = ["pekko.remote.classic.test"]
        pekko.remote.classic.retry-gate-closed-for = 5s
        pekko.remote.classic.log-remote-lifecycle-events = on
        pekko.remote.classic.passive-connection-buffer-size = 1

        pekko.remote.classic.test {
          registry-key = TwHFcESm
          local-address = "test://${localAddress.system}@${localAddress.host.get}:${localAddress.port.get}"
        }
        """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("this-system", config)
      muteSystem(thisSystem)

      try {
        val receiverProbe = TestProbe()(thisSystem)
        thisSystem.actorOf(Props(new Actor {
            def receive = {
              case message => receiverProbe.ref ! (message -> sender().path)
            }
          }).withDeploy(Deploy.local), receiverName)
        val associationEventProbe = TestProbe()(thisSystem)
        thisSystem.eventStream.subscribe(associationEventProbe.ref, classOf[AssociatedEvent])

        val registry = AssociationRegistry.get("TwHFcESm")
        val remoteTransport = new TestTransport(rawRemoteAddress, registry)
        val remoteTransportProbe = TestProbe()

        registry.registerTransport(
          remoteTransport,
          associationEventListenerFuture = Future.successful(new Transport.AssociationEventListener {
            override def notify(ev: Transport.AssociationEvent): Unit =
              remoteTransportProbe.ref ! ev
          }))

        awaitCond(registry.transportsReady(rawLocalAddress, rawRemoteAddress))

        val dummySelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/noonethere"))
        dummySelection.tell("ping", system.deadLetters)

        val outboundRemoteHandle = remoteTransportProbe.expectMsgType[Transport.InboundAssociation]
        val outboundHandleProbe = TestProbe()
        outboundRemoteHandle.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = outboundHandleProbe.ref ! ev
        })

        def handshakePacket(uid: Int): ByteString =
          PekkoPduProtobufCodec.constructAssociate(HandshakeInfo(rawRemoteAddress, uid))
        val originalHandshakePacket = handshakePacket(remoteUID)
        outboundHandleProbe.fishForMessage(3.seconds, "outbound handshake") {
          case AssociationHandle.InboundPayload(_) => true
          case _                                   => false
        }
        outboundRemoteHandle.association.write(originalHandshakePacket)

        val remoteSender =
          RARP(thisSystem).provider.resolveActorRef(remoteAddress.toString + "/user/handoff-sender")

        def payload(
            message: String,
            seqOption: Option[SeqNo] = None,
            senderOption: OptionVal[ActorRef] = OptionVal.None): ByteString = {
          val serializedMessage =
            MessageSerializer.serialize(thisSystem.asInstanceOf[ExtendedActorSystem], message)
          val recipient = new EmptyLocalActorRef(
            thisSystem.asInstanceOf[ExtendedActorSystem].provider,
            RootActorPath(localAddress) / "user" / receiverName,
            thisSystem.eventStream)

          PekkoPduProtobufCodec.constructPayload(
            PekkoPduProtobufCodec.constructMessage(
              localAddress,
              recipient,
              serializedMessage,
              senderOption,
              seqOption = seqOption))
        }

        def establishPassiveAssociation(): (TestAssociationHandle, TestProbe) = {
          val inboundHandleProbe = TestProbe()
          val inboundHandle =
            Await.result(remoteTransport.associate(rawLocalAddress), 3.seconds).asInstanceOf[TestAssociationHandle]
          inboundHandle.readHandlerPromise.success(new AssociationHandle.HandleEventListener {
            override def notify(ev: HandleEvent): Unit = inboundHandleProbe.ref ! ev
          })

          // TestTransport registers the read handler before marking the handle writable.
          // A false write sends nothing, so wait for the handshake to be accepted.
          awaitAssert {
            inboundHandle.write(originalHandshakePacket) should ===(true)
          }
          associationEventProbe.fishForMessage(3.seconds, "passive association") {
            case AssociatedEvent(`localAddress`, `remoteAddress`, true) => true
            case _                                                      => false
          }
          inboundHandle -> inboundHandleProbe
        }

        val brokenPacket = PekkoPduProtobufCodec.constructPayload(ByteString(0, 1, 2, 3, 4, 5, 6))

        def breakAssociation(handle: TestAssociationHandle, probe: TestProbe): Unit = {
          handle.write(brokenPacket)
          probe.fishForMessage(3.seconds, "read-only endpoint disassociation") {
            case _: AssociationHandle.Disassociated => true
            case _                                  => false
          }
        }

        outboundRemoteHandle.association.write(
          payload("before-handoff", senderOption = OptionVal.Some(remoteSender)))
        receiverProbe.expectMsg("before-handoff" -> remoteSender.path)

        val (failedHandle, failedHandleProbe) = establishPassiveAssociation()

        EventFilter
          .warning(pattern = ".*passive connection buffer.*full.*", occurrences = 1)
          .intercept {
            outboundRemoteHandle.association.write(payload("reliable-during-handoff", Some(SeqNo(0))))
            outboundRemoteHandle.association.write(
              payload("during-handoff", senderOption = OptionVal.Some(remoteSender)))
            outboundRemoteHandle.association.write(
              payload("buffer-overflow", senderOption = OptionVal.Some(remoteSender)))
          }(thisSystem)

        breakAssociation(failedHandle, failedHandleProbe)
        receiverProbe.expectMsg("during-handoff" -> remoteSender.path)
        receiverProbe.expectNoMessage(200.millis)

        // The read-only handle disassociation and resuming the outbound reader are handled by different actors.
        // Retry until the outbound reader has processed ResumeReading.
        awaitAssert {
          outboundRemoteHandle.association.write(
            payload("after-handoff-failure", senderOption = OptionVal.Some(remoteSender)))
          receiverProbe.expectMsg(500.millis, "after-handoff-failure" -> remoteSender.path)
        }

        val (orderingHandle, orderingHandleProbe) = establishPassiveAssociation()

        EventFilter
          .warning(pattern = ".*passive connection buffer.*full.*", occurrences = 1)
          .intercept {
            outboundRemoteHandle.association.write(
              payload("older-message", senderOption = OptionVal.Some(remoteSender)))
            outboundRemoteHandle.association.write(
              payload("ordering-buffer-overflow", senderOption = OptionVal.Some(remoteSender)))
          }(thisSystem)

        orderingHandle.write(payload("newer-message", senderOption = OptionVal.Some(remoteSender)))
        receiverProbe.expectMsg("newer-message" -> remoteSender.path)

        EventFilter
          .warning(pattern = "Reconnecting outbound endpoint.*message ordering", occurrences = 1)
          .intercept {
            breakAssociation(orderingHandle, orderingHandleProbe)
          }(thisSystem)
        outboundHandleProbe.fishForMessage(3.seconds, "original endpoint disassociation") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        receiverProbe.expectNoMessage(200.millis)

        val reconnectedRemoteHandle = awaitAssert {
          dummySelection.tell("reconnect", system.deadLetters)
          remoteTransportProbe.expectMsgType[Transport.InboundAssociation](500.millis)
        }
        val reconnectedHandleProbe = TestProbe()
        reconnectedRemoteHandle.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = reconnectedHandleProbe.ref ! ev
        })
        reconnectedHandleProbe.fishForMessage(3.seconds, "reconnected outbound handshake") {
          case AssociationHandle.InboundPayload(_) => true
          case _                                   => false
        }
        reconnectedRemoteHandle.association.write(originalHandshakePacket)
        associationEventProbe.fishForMessage(3.seconds, "reconnected outbound association") {
          case AssociatedEvent(`localAddress`, `remoteAddress`, false) => true
          case _                                                       => false
        }
        reconnectedRemoteHandle.association.write(
          payload("after-ordering-reconnect", senderOption = OptionVal.Some(remoteSender)))
        receiverProbe.expectMsg("after-ordering-reconnect" -> remoteSender.path)
      } finally shutdown(thisSystem)

    }

    "should properly quarantine stashed inbound connections" in {
      val localAddress = Address("pekko.test", "system1", "localhost", 1)
      val rawLocalAddress = localAddress.copy(protocol = "test")
      val remoteAddress = Address("pekko.test", "system2", "localhost", 2)
      val rawRemoteAddress = remoteAddress.copy(protocol = "test")
      val remoteUID = 16

      val config = ConfigFactory.parseString(s"""
        pekko.remote.classic.enabled-transports = ["pekko.remote.classic.test"]
        pekko.remote.classic.retry-gate-closed-for = 5s
        pekko.remote.classic.log-remote-lifecycle-events = on

        pekko.remote.classic.test {
          registry-key = JMeMndLLsw
          local-address = "test://${localAddress.system}@${localAddress.host.get}:${localAddress.port.get}"
        }
        """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("this-system", config)
      muteSystem(thisSystem)

      try {

        // Set up a mock remote system using the test transport
        val registry = AssociationRegistry.get("JMeMndLLsw")
        val remoteTransport = new TestTransport(rawRemoteAddress, registry)
        val remoteTransportProbe = TestProbe()

        registry.registerTransport(
          remoteTransport,
          associationEventListenerFuture = Future.successful(new Transport.AssociationEventListener {
            override def notify(ev: Transport.AssociationEvent): Unit =
              remoteTransportProbe.ref ! ev
          }))

        // Hijack associations through the test transport
        awaitCond(registry.transportsReady(rawLocalAddress, rawRemoteAddress))
        val testTransport = registry.transportFor(rawLocalAddress).get._1
        testTransport.writeBehavior.pushConstant(true)

        // Force an outbound associate on the real system (which we will hijack)
        // we send no handshake packet, so this remains a pending connection
        val dummySelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/noonethere"))
        dummySelection.tell("ping", system.deadLetters)

        val remoteHandle = remoteTransportProbe.expectMsgType[Transport.InboundAssociation]
        remoteHandle.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = ()
        })

        // Now we initiate an emulated inbound connection to the real system
        val inboundHandleProbe = TestProbe()
        val inboundHandle = Await.result(remoteTransport.associate(rawLocalAddress), 3.seconds)
        inboundHandle.readHandlerPromise.success(new AssociationHandle.HandleEventListener {
          override def notify(ev: HandleEvent): Unit = inboundHandleProbe.ref ! ev
        })

        awaitAssert {
          registry.getRemoteReadHandlerFor(inboundHandle.asInstanceOf[TestAssociationHandle]).get
        }

        val handshakePacket =
          PekkoPduProtobufCodec.constructAssociate(HandshakeInfo(rawRemoteAddress, uid = remoteUID))

        // Finish the inbound handshake so now it is handed up to Remoting
        inboundHandle.write(handshakePacket)

        // No disassociation now, the connection is still stashed
        inboundHandleProbe.expectNoMessage(1.second)

        // Quarantine unrelated connection
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(-1), "test")
        inboundHandleProbe.expectNoMessage(1.second)

        // Quarantine the connection
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(remoteUID.toLong), "test")

        // Even though the connection is stashed it will be disassociated
        inboundHandleProbe.expectMsgType[AssociationHandle.Disassociated]

      } finally shutdown(thisSystem)

    }

    "reject quarantined inbound TakeOver, keep balanced AssociatedEvents on same-UID TakeOver, and fence stale UIDs on cross-UID TakeOver" in {
      val uid1 = 21
      val uid2 = 22
      val receiverName = "takeover-receiver"

      val config = ConfigFactory.parseString("""
        pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.tcp"]
        pekko.remote.classic.netty.tcp.hostname = "localhost"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.classic.retry-gate-closed-for = 5s
        pekko.remote.classic.log-remote-lifecycle-events = on
        """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("takeover-system1", config)
      muteSystem(thisSystem)

      val remoteTransport = new pekko.remote.transport.netty.NettyTransport(
        thisSystem.asInstanceOf[ExtendedActorSystem],
        ConfigFactory.parseString("""
          hostname = "localhost"
          port = 0
          """).withFallback(thisSystem.settings.config.getConfig("pekko.remote.classic.netty.tcp")))

      try {
        val localAddress = RARP(thisSystem).provider.getDefaultAddress
        val rawLocalAddress = localAddress.copy(protocol = "tcp")

        val remoteTransportProbe = TestProbe()
        val (boundRemoteRaw, listenerPromise) = Await.result(remoteTransport.listen, 3.seconds.dilated)
        val rawRemoteAddress = boundRemoteRaw.copy(system = "takeover-system2")
        val remoteAddress = rawRemoteAddress.copy(protocol = "pekko.tcp")
        listenerPromise.success(new Transport.AssociationEventListener {
          override def notify(ev: Transport.AssociationEvent): Unit =
            remoteTransportProbe.ref ! ev
        })

        val receiverProbe = TestProbe()(thisSystem)
        thisSystem.actorOf(
          Props(new Actor {
            def receive = {
              case message => receiverProbe.ref ! message
            }
          }).withDeploy(Deploy.local),
          receiverName)

        val lifecycleProbe = TestProbe()(thisSystem)
        thisSystem.eventStream.subscribe(lifecycleProbe.ref, classOf[AssociatedEvent])
        thisSystem.eventStream.subscribe(lifecycleProbe.ref, classOf[DisassociatedEvent])
        thisSystem.eventStream.subscribe(lifecycleProbe.ref, classOf[QuarantinedEvent])

        def handshakePacket(uid: Int): ByteString =
          PekkoPduProtobufCodec.constructAssociate(HandshakeInfo(rawRemoteAddress, uid))

        def payload(message: String): ByteString = {
          val serializedMessage =
            MessageSerializer.serialize(thisSystem.asInstanceOf[ExtendedActorSystem], message)
          val recipient = new EmptyLocalActorRef(
            thisSystem.asInstanceOf[ExtendedActorSystem].provider,
            RootActorPath(localAddress) / "user" / receiverName,
            thisSystem.eventStream)
          PekkoPduProtobufCodec.constructPayload(
            PekkoPduProtobufCodec.constructMessage(
              localAddress,
              recipient,
              serializedMessage,
              OptionVal.None,
              seqOption = None))
        }

        def openRawInbound(uid: Int): (AssociationHandle, TestProbe) = {
          val probe = TestProbe()
          val handle = Await.result(remoteTransport.associate(rawLocalAddress), 3.seconds.dilated)
          handle.readHandlerPromise.success(new HandleEventListener {
            override def notify(ev: HandleEvent): Unit = probe.ref ! ev
          })
          awaitAssert {
            handle.write(handshakePacket(uid)) should ===(true)
          }
          (handle, probe)
        }

        def expectHandshakeReply(probe: TestProbe): Unit =
          probe.fishForMessage(3.seconds.dilated, "Associate handshake reply") {
            case AssociationHandle.InboundPayload(bytes) =>
              PekkoPduProtobufCodec.decodePdu(bytes) match {
                case _: PekkoPduCodec.Associate => true
                case _                          => false
              }
            case _ => false
          }

        def expectQuarantinedDisassociation(probe: TestProbe): Unit = {
          var sawQuarantinedPdu = false
          var sawDisassociated = false
          probe.fishForMessage(3.seconds.dilated, "Disassociate(Quarantined) and channel close") {
            case AssociationHandle.InboundPayload(bytes) =>
              PekkoPduProtobufCodec.decodePdu(bytes) match {
                case PekkoPduCodec.Disassociate(AssociationHandle.Quarantined) =>
                  sawQuarantinedPdu = true
                case _ =>
              }
              sawQuarantinedPdu && sawDisassociated
            case _: AssociationHandle.Disassociated =>
              sawDisassociated = true
              sawQuarantinedPdu && sawDisassociated
          }
          sawQuarantinedPdu should ===(true)
        }

        // 1. Establish outbound association + passive read-only association for uid1
        val dummySelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/noonethere"))
        dummySelection.tell("ping", system.deadLetters)
        val outboundHandle1 = remoteTransportProbe.expectMsgType[Transport.InboundAssociation](3.seconds.dilated)
        val outboundProbe1 = TestProbe()
        outboundHandle1.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = outboundProbe1.ref ! ev
        })
        expectHandshakeReply(outboundProbe1)
        outboundHandle1.association.write(handshakePacket(uid1)) should ===(true)
        lifecycleProbe.fishForMessage(3.seconds.dilated, "outbound associated uid1") {
          case AssociatedEvent(`localAddress`, `remoteAddress`, false) => true
          case _                                                       => false
        }

        val (passiveHandle1a, passiveProbe1a) = openRawInbound(uid1)
        expectHandshakeReply(passiveProbe1a)
        lifecycleProbe.fishForMessage(3.seconds.dilated, "passive associated uid1") {
          case AssociatedEvent(`localAddress`, `remoteAddress`, true) => true
          case _                                                      => false
        }
        passiveHandle1a.write(payload("from-uid1-a")) should ===(true)
        receiverProbe.expectMsg("from-uid1-a")

        // 2. Same-UID TakeOver for uid1: replaces passiveHandle1a in-place without emitting
        //    an unbalanced extra AssociatedEvent (the read-only EndpointWriter stays alive).
        val (passiveHandle1b, passiveProbe1b) = openRawInbound(uid1)
        expectHandshakeReply(passiveProbe1b)
        passiveProbe1a.fishForMessage(3.seconds.dilated, "replaced passiveHandle1a disassociated") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        awaitAssert {
          passiveHandle1b.write(payload("from-uid1-b")) should ===(true)
          receiverProbe.expectMsg(500.millis.dilated, "from-uid1-b")
        }
        lifecycleProbe.expectNoMessage(200.millis)

        // 3. Cross-UID inbound reconnect from restarted uid2 while uid1's read-only & writable
        //    endpoints are active: stops & fences uid1 via refuseUid (without QuarantinedEvent),
        //    emits paired DisassociatedEvent + AssociatedEvent, and rejects late uid1 reconnects.
        val (passiveHandle2, passiveProbe2) = openRawInbound(uid2)
        expectHandshakeReply(passiveProbe2)
        outboundProbe1.fishForMessage(3.seconds.dilated, "stale outbound uid1 disassociated") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        passiveProbe1b.fishForMessage(3.seconds.dilated, "stale passive uid1 disassociated") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        var sawRoDisassociated = false
        var sawUid2Associated = false
        var sawUnexpectedQuarantinedEvent = false
        lifecycleProbe.fishForMessage(3.seconds.dilated, "paired DisassociatedEvent and AssociatedEvent for uid2") {
          case DisassociatedEvent(`localAddress`, `remoteAddress`, true) =>
            sawRoDisassociated = true
            sawRoDisassociated && sawUid2Associated
          case AssociatedEvent(`localAddress`, `remoteAddress`, true) =>
            sawUid2Associated = true
            sawRoDisassociated && sawUid2Associated
          case QuarantinedEvent(`remoteAddress`, _) =>
            sawUnexpectedQuarantinedEvent = true
            false
          case _ => false
        }
        sawUnexpectedQuarantinedEvent should ===(false)
        passiveHandle2.write(payload("from-uid2")) should ===(true)
        receiverProbe.expectMsg("from-uid2")

        // Stale uid1 is fenced in addressToRefuseUid: a late inbound handshake from uid1 is rejected with Quarantined
        val (_, staleUid1ReplayProbe) = openRawInbound(uid1)
        expectQuarantinedDisassociation(staleUid1ReplayProbe)

        // Quarantining an older UID (uid0 = 20) while uid2's writable endpoint is active must record uid0
        // and reject late uid0 inbound connections without disturbing uid2.
        val uid0 = 20
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(uid0.toLong), "test-quarantine-old-uid0")
        lifecycleProbe.fishForMessage(3.seconds.dilated, "QuarantinedEvent for uid0") {
          case QuarantinedEvent(`remoteAddress`, id) if id == uid0.toLong => true
          case _                                                          => false
        }
        val (_, quarantinedUid0Probe) = openRawInbound(uid0)
        expectQuarantinedDisassociation(quarantinedUid0Probe)
        passiveHandle2.write(payload("still-alive-uid2")) should ===(true)
        receiverProbe.expectMsg("still-alive-uid2")

        // 4. Quarantine uid2, then immediately attempt an inbound TakeOver with quarantined uid2:
        //    must be rejected with Disassociate(Quarantined) rather than reviving uid2, while
        //    previously fenced/quarantined uid0 and uid1 also remain rejected.
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(uid2.toLong), "test-quarantine-4494")
        lifecycleProbe.fishForMessage(3.seconds.dilated, "QuarantinedEvent for uid2") {
          case QuarantinedEvent(`remoteAddress`, id) if id == uid2.toLong => true
          case _                                                          => false
        }
        passiveProbe2.fishForMessage(3.seconds.dilated, "quarantined passiveHandle2 stopped") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        val (quarantinedReplayHandle, quarantinedReplayProbe) = openRawInbound(uid2)
        expectQuarantinedDisassociation(quarantinedReplayProbe)
        val (_, staleUid1AfterUid2QuarantineProbe) = openRawInbound(uid1)
        expectQuarantinedDisassociation(staleUid1AfterUid2QuarantineProbe)
        val (_, quarantinedUid0AfterUid2QuarantineProbe) = openRawInbound(uid0)
        expectQuarantinedDisassociation(quarantinedUid0AfterUid2QuarantineProbe)
        quarantinedReplayHandle.write(payload("dropped-after-quarantine"))
        receiverProbe.expectNoMessage(200.millis)
      } finally {
        Await.ready(remoteTransport.shutdown(), 3.seconds.dilated)
        shutdown(thisSystem)
      }
    }

    "tear down and fence stale read-only incarnation on outbound GotUid when passive connections are disabled, and preserve live outbound probe across read-only shutdown" in {
      val uid1 = 31
      val uid2 = 32
      val uid3 = 33
      val receiverName = "gotuid-nonpassive-receiver"

      val config = ConfigFactory.parseString("""
        pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.tcp"]
        pekko.remote.classic.netty.tcp.hostname = "localhost"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.classic.use-passive-connections = off
        pekko.remote.classic.retry-gate-closed-for = 5s
        pekko.remote.classic.log-remote-lifecycle-events = on
        """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("gotuid-nonpassive-system1", config)
      muteSystem(thisSystem)

      val remoteTransport = new pekko.remote.transport.netty.NettyTransport(
        thisSystem.asInstanceOf[ExtendedActorSystem],
        ConfigFactory.parseString("""
          hostname = "localhost"
          port = 0
          """).withFallback(thisSystem.settings.config.getConfig("pekko.remote.classic.netty.tcp")))

      try {
        val localAddress = RARP(thisSystem).provider.getDefaultAddress
        val rawLocalAddress = localAddress.copy(protocol = "tcp")

        val remoteTransportProbe = TestProbe()
        val (boundRemoteRaw, listenerPromise) = Await.result(remoteTransport.listen, 3.seconds.dilated)
        val rawRemoteAddress = boundRemoteRaw.copy(system = "gotuid-nonpassive-system2")
        val remoteAddress = rawRemoteAddress.copy(protocol = "pekko.tcp")
        listenerPromise.success(new Transport.AssociationEventListener {
          override def notify(ev: Transport.AssociationEvent): Unit =
            remoteTransportProbe.ref ! ev
        })

        val receiverProbe = TestProbe()(thisSystem)
        thisSystem.actorOf(
          Props(new Actor {
            def receive = {
              case message => receiverProbe.ref ! message
            }
          }).withDeploy(Deploy.local),
          receiverName)

        val lifecycleProbe = TestProbe()(thisSystem)
        thisSystem.eventStream.subscribe(lifecycleProbe.ref, classOf[QuarantinedEvent])

        def handshakePacket(uid: Int): ByteString =
          PekkoPduProtobufCodec.constructAssociate(HandshakeInfo(rawRemoteAddress, uid))

        def payload(message: String): ByteString = {
          val serializedMessage =
            MessageSerializer.serialize(thisSystem.asInstanceOf[ExtendedActorSystem], message)
          val recipient = new EmptyLocalActorRef(
            thisSystem.asInstanceOf[ExtendedActorSystem].provider,
            RootActorPath(localAddress) / "user" / receiverName,
            thisSystem.eventStream)

          PekkoPduProtobufCodec.constructPayload(
            PekkoPduProtobufCodec.constructMessage(
              localAddress,
              recipient,
              serializedMessage,
              OptionVal.None,
              seqOption = None))
        }

        def openRawInbound(uid: Int): (AssociationHandle, TestProbe) = {
          val probe = TestProbe()
          val handle = Await.result(remoteTransport.associate(rawLocalAddress), 3.seconds.dilated)
          handle.readHandlerPromise.success(new HandleEventListener {
            override def notify(ev: HandleEvent): Unit = probe.ref ! ev
          })
          handle.write(handshakePacket(uid)) should ===(true)
          handle -> probe
        }

        def expectHandshakeReply(probe: TestProbe): Unit =
          probe.fishForMessage(3.seconds.dilated, "Associate handshake reply") {
            case AssociationHandle.InboundPayload(bytes) =>
              PekkoPduProtobufCodec.decodePdu(bytes) match {
                case _: PekkoPduCodec.Associate => true
                case _                          => false
              }
            case _ => false
          }

        def expectQuarantinedDisassociation(probe: TestProbe): Unit = {
          var sawQuarantinedPdu = false
          var sawDisassociated = false
          probe.fishForMessage(3.seconds.dilated, "Disassociate(Quarantined) and channel close") {
            case AssociationHandle.InboundPayload(bytes) =>
              PekkoPduProtobufCodec.decodePdu(bytes) match {
                case PekkoPduCodec.Disassociate(AssociationHandle.Quarantined) =>
                  sawQuarantinedPdu = true
                case _ =>
              }
              sawQuarantinedPdu && sawDisassociated
            case _: AssociationHandle.Disassociated =>
              sawDisassociated = true
              sawQuarantinedPdu && sawDisassociated
          }
          sawQuarantinedPdu should ===(true)
        }

        // 1. Inbound association from uid1 registers read-only endpoint (ro1, uid1) without a writable endpoint.
        val (roHandle1, roProbe1) = openRawInbound(uid1)
        expectHandshakeReply(roProbe1)
        roHandle1.write(payload("from-uid1")) should ===(true)
        receiverProbe.expectMsg("from-uid1")

        // 2. Outbound Send connects to restarted remote incarnation uid2 (GotUid(uid2)):
        //    must stop & unregister stale (ro1, uid1), fence uid1 without QuarantinedEvent,
        //    and reject late uid1 inbound reconnects so dual-incarnation split-brain cannot occur.
        val remoteReceiverSelection =
          thisSystem.actorSelection(ActorPath.fromString(remoteAddress.toString + "/user/echo"))
        remoteReceiverSelection.tell("outbound-1", system.deadLetters)
        val outboundAccepted2 = remoteTransportProbe.expectMsgType[Transport.InboundAssociation](3.seconds.dilated)
        val outboundProbe2 = TestProbe()
        outboundAccepted2.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = outboundProbe2.ref ! ev
        })
        expectHandshakeReply(outboundProbe2)
        outboundAccepted2.association.write(handshakePacket(uid2)) should ===(true)

        roProbe1.fishForMessage(3.seconds.dilated, "stale read-only uid1 torn down on GotUid(uid2)") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }
        lifecycleProbe.expectNoMessage(200.millis)

        val (_, lateUid1Probe) = openRawInbound(uid1)
        expectQuarantinedDisassociation(lateUid1Probe)

        val (roHandle2, roProbe2) = openRawInbound(uid2)
        expectHandshakeReply(roProbe2)
        roHandle2.write(payload("from-uid2")) should ===(true)
        receiverProbe.expectMsg("from-uid2")

        // 3. Quarantine uid2 (emitting a single QuarantinedEvent), open an inbound read-only connection
        //    from restarted uid3, start an outbound probe (Pass(_, None)), and shut down roHandle3 before
        //    the outbound probe completes its handshake: ShutDownAssociation on the read-only endpoint
        //    must NOT clobber or restore uid2's quarantine over the live outbound probe.
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(uid2.toLong), "quarantine-uid2")
        lifecycleProbe.fishForMessage(3.seconds.dilated, "QuarantinedEvent for uid2") {
          case QuarantinedEvent(`remoteAddress`, id) if id == uid2.toLong => true
          case _                                                          => false
        }
        roProbe2.fishForMessage(3.seconds.dilated, "quarantined roHandle2 disassociated") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }

        val (roHandle3, roProbe3) = openRawInbound(uid3)
        expectHandshakeReply(roProbe3)

        remoteReceiverSelection.tell("outbound-probe-to-uid3", system.deadLetters)
        val outboundAccepted3 = remoteTransportProbe.expectMsgType[Transport.InboundAssociation](3.seconds.dilated)
        val outboundProbe3 = TestProbe()
        outboundAccepted3.association.readHandlerPromise.success(new HandleEventListener {
          override def notify(ev: HandleEvent): Unit = outboundProbe3.ref ! ev
        })
        expectHandshakeReply(outboundProbe3)

        // Late cluster gossip quarantines an older incarnation uid0 while roHandle3(uid3) and unconfirmed
        // outbound probe Pass(_, None) are both live, then roHandle3 closes with Disassociate(Shutdown):
        // neither Quarantine(uid0) nor ShutDownAssociation on roHandle3 may clobber the live outbound probe.
        val uid0 = 30
        RARP(thisSystem).provider.quarantine(remoteAddress, Some(uid0.toLong), "late-gossip-uid0")
        lifecycleProbe.fishForMessage(3.seconds.dilated, "QuarantinedEvent for uid0") {
          case QuarantinedEvent(`remoteAddress`, id) if id == uid0.toLong => true
          case _                                                          => false
        }

        // Remote closes roHandle3 cleanly with Disassociate(Shutdown) while outboundAccepted3 is still unconfirmed
        roHandle3.write(PekkoPduProtobufCodec.constructDisassociate(AssociationHandle.Shutdown))
        roProbe3.fishForMessage(3.seconds.dilated, "roHandle3 closed after Shutdown PDU") {
          case _: AssociationHandle.Disassociated => true
          case _                                  => false
        }

        // Complete handshake on outboundAccepted3 and verify the live outbound writer still delivers payloads
        outboundAccepted3.association.write(handshakePacket(uid3)) should ===(true)
        awaitAssert {
          remoteReceiverSelection.tell("delivered-over-uid3", system.deadLetters)
          val receivedPayload = outboundProbe3.fishForMessage(500.millis.dilated, "outbound payload over uid3") {
            case AssociationHandle.InboundPayload(bytes) =>
              PekkoPduProtobufCodec.decodePdu(bytes) match {
                case _: PekkoPduCodec.Payload => true
                case _                        => false
              }
            case _ => false
          }
          receivedPayload should not be null
        }
      } finally {
        Await.ready(remoteTransport.shutdown(), 3.seconds.dilated)
        shutdown(thisSystem)
      }
    }

    // classic Netty rethrows the raw java.net.BindException from ActorSystem startup, so look for it in
    // the cause chain rather than relying on the message text
    @tailrec
    def isBindFailure(t: Throwable): Boolean =
      t match {
        case null                                                                 => false
        case _: BindException                                                     => true
        case _ if t.getMessage != null && t.getMessage.contains("Failed to bind") => true
        case _                                                                    => isBindFailure(t.getCause)
      }

    // retry a few times as the temporaryServerAddress can be taken by the time the new actor system
    // binds
    def selectionAndBind(
        config: Config,
        thisSystem: ActorSystem,
        probe: TestProbe,
        retries: Int = 3): (ActorSystem, ActorSelection) = {
      val otherAddress = temporaryServerAddress()
      val otherConfig = ConfigFactory.parseString(s"""
              pekko.remote.classic.netty.tcp.port = ${otherAddress.getPort}
              """).withFallback(config)
      val otherSelection =
        thisSystem.actorSelection(s"pekko.tcp://other-system@localhost:${otherAddress.getPort}/user/echo")
      otherSelection.tell("ping", probe.ref)
      probe.expectNoMessage(200.millis)
      try {
        (ActorSystem("other-system", otherConfig), otherSelection)
      } catch {
        case NonFatal(ex) if isBindFailure(ex) && retries > 0 =>
          selectionAndBind(config, thisSystem, probe, retries = retries - 1)
        case other =>
          throw other
      }
    }

    "recognize a bind failure when the configured port is already taken" in {
      val taken = new ServerSocket(0, 1, InetAddress.getByName("localhost"))
      try {
        val config = ConfigFactory.parseString(s"""
            pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.tcp"]
            pekko.remote.classic.netty.tcp.port = ${taken.getLocalPort}
            """).withFallback(remoteSystem.settings.config)
        val ex = intercept[Exception] {
          val sys = ActorSystem("taken-port-system", config)
          shutdown(sys)
        }
        isBindFailure(ex) shouldBe true
        isBindFailure(new IllegalStateException("something else")) shouldBe false
      } finally taken.close()
    }

    "be able to connect to system even if it's not there at first" in {
      val config = ConfigFactory.parseString(s"""
            pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.tcp"]
            pekko.remote.classic.netty.tcp.port = 0
            pekko.remote.classic.retry-gate-closed-for = 5s
            """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("this-system", config)
      try {
        muteSystem(thisSystem)
        val probe = new TestProbe(thisSystem)
        val (otherSystem, otherSelection) = selectionAndBind(config, thisSystem, probe)
        try {
          muteSystem(otherSystem)
          probe.expectNoMessage(2.seconds)
          otherSystem.actorOf(Props[Echo2](), "echo")
          within(5.seconds) {
            awaitAssert {
              otherSelection.tell("ping", probe.ref)
              assert(probe.expectMsgType[(String, ActorRef)](500.millis)._1 == "pong")
            }
          }
        } finally {
          shutdown(otherSystem)
        }
      } finally {
        shutdown(thisSystem)
      }
    }

    "allow other system to connect even if it's not there at first" in {
      val config = ConfigFactory.parseString(s"""
            pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.tcp"]
            pekko.remote.classic.netty.tcp.port = 0
            pekko.remote.classic.retry-gate-closed-for = 5s
            """).withFallback(remoteSystem.settings.config)
      val thisSystem = ActorSystem("this-system", config)
      try {
        muteSystem(thisSystem)
        val thisProbe = new TestProbe(thisSystem)
        thisSystem.actorOf(Props[Echo2](), "echo")
        // selectionAndBind retries on a fresh port, since the temporaryServerAddress can be taken
        // by the time the new actor system binds (see #1679)
        val (otherSystem, _) = selectionAndBind(config, thisSystem, thisProbe)
        try {
          muteSystem(otherSystem)
          thisProbe.expectNoMessage(2.seconds)
          val otherProbe = new TestProbe(otherSystem)
          val otherSender = otherProbe.ref
          val thisSelection =
            otherSystem.actorSelection(s"pekko.tcp://this-system@localhost:${port(thisSystem, "tcp")}/user/echo")
          within(5.seconds) {
            awaitAssert {
              thisSelection.tell("ping", otherSender)
              assert(otherProbe.expectMsgType[(String, ActorRef)](500.millis)._1 == "pong")
            }
          }
        } finally {
          shutdown(otherSystem)
        }
      } finally {
        shutdown(thisSystem)
      }
    }
  }
}
