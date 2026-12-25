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

package org.apache.pekko.stream.io

import java.io.IOException
import java.net._
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.nowarn
import scala.collection.immutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.Actor
import pekko.actor.ActorIdentity
import pekko.actor.ActorRef
import pekko.actor.ActorSystem
import pekko.actor.ExtendedActorSystem
import pekko.actor.Identify
import pekko.actor.Kill
import pekko.actor.Status
import pekko.io.Dns
import pekko.io.DnsProvider
import pekko.io.Inet
import pekko.io.Inet.SocketOption
import pekko.io.SimpleDnsCache
import pekko.io.Tcp._
import pekko.io.dns.DnsProtocol
import pekko.stream._
import pekko.stream.impl.io.IncomingConnectionStage
import pekko.stream.impl.io.OutgoingConnectionStage
import pekko.stream.impl.io.TcpConnectionStage.{ AwaitingSubmission, ObservedSubmissionState }
import pekko.stream.impl.io.TcpTransportTerminationTracker
import pekko.stream.impl.io.TcpTransportTerminationUnconfirmedException
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Tcp.IncomingConnection
import pekko.stream.scaladsl.Tcp.ServerBinding
import pekko.stream.scaladsl._
import pekko.stream.testkit._
import pekko.testkit.EventFilter
import pekko.testkit.SocketUtil.{ temporaryServerAddress, temporaryServerHostnameAndPort }
import pekko.testkit.TestKit
import pekko.testkit.TestLatch
import pekko.testkit.TestProbe
import pekko.testkit.WithLogCapturing
import pekko.util.ByteString

import org.scalatest.concurrent.PatienceConfiguration
import org.scalatest.concurrent.PatienceConfiguration.Timeout

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

@nowarn("msg=never used")
class NonResolvingDnsActor(cache: SimpleDnsCache, config: Config) extends Actor {
  def receive = {
    case msg =>
      throw new RuntimeException(s"Unexpected resolve message $msg")
  }
}

@nowarn("msg=never used")
class NonResolvingDnsManager(ext: pekko.io.DnsExt) extends Actor {

  def receive = {
    case msg =>
      throw new RuntimeException(s"Unexpected resolve message $msg")
  }
}

class FailingDnsResolver extends DnsProvider {
  override val cache: Dns = new Dns {
    override def cached(request: DnsProtocol.Resolve): Option[DnsProtocol.Resolved] = None
    override def resolve(
        request: DnsProtocol.Resolve,
        system: ActorSystem,
        sender: ActorRef): Option[DnsProtocol.Resolved] = {
      sender ! DnsProtocol.Resolved(request.name, Seq.empty, Seq.empty)
      None
    }
  }
  override def actorClass = classOf[NonResolvingDnsActor]
  override def managerClass = classOf[NonResolvingDnsManager]
}

class TcpSpec extends StreamSpec("""
    pekko.loglevel = debug
    pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
    pekko.io.tcp.trace-logging = true
    pekko.stream.materializer.subscription-timeout.timeout = 2s
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 2
  """) with TcpHelper with WithLogCapturing {

  "Outgoing TCP stream" must {

    "work in the happy case" in {
      val testData = ByteString(1, 2, 3, 4, 5)

      val server = new Server()

      val tcpReadProbe = new TcpReadProbe()
      val tcpWriteProbe = new TcpWriteProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      validateServerClientCommunication(testData, serverConnection, tcpReadProbe, tcpWriteProbe)

      tcpWriteProbe.close()
      tcpReadProbe.close()

      server.close()
    }

    "observe actual TCP channel deregistration after both sides have closed" in {
      val server = new Server()
      try {
        val channelSeen = Promise[SocketChannel]()
        val observeChannel = new SocketOption {
          override def beforeConnect(socket: Socket): Unit = {
            val _ = channelSeen.success(socket.getChannel)
          }
        }
        val tcpWriteProbe = new TcpWriteProbe()
        val tcpReadProbe = new TcpReadProbe()
        val outgoing = Tcp().outgoingConnectionWithTransportTermination(
          server.address,
          localAddress = None,
          options = observeChannel :: Nil,
          halfClose = true,
          connectTimeout = Duration.Inf,
          idleTimeout = Duration.Inf)
        val receipt = Source
          .fromPublisher(tcpWriteProbe.publisherProbe)
          .viaMat(outgoing)(Keep.right)
          .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
          .run()
        val serverConnection = server.waitAccept()
        receipt.connection.futureValue.remoteAddress shouldBe server.address
        val clientChannel = channelSeen.future.futureValue
        clientChannel.isOpen shouldBe true
        clientChannel.isRegistered shouldBe true
        receipt.transportTerminated.value shouldBe None

        // Capture the channel state on receipt completion, rather than polling for later cleanup.
        val observed = receipt.transportTerminated.map { result =>
          (result, clientChannel.isOpen, clientChannel.isRegistered)
        }(ExecutionContext.parasitic)

        val reply = ByteString("from-server")
        serverConnection.write(reply)
        tcpReadProbe.read(reply.size) shouldBe reply
        serverConnection.confirmedClose()
        tcpReadProbe.subscriberProbe.expectComplete()
        receipt.transportTerminated.value shouldBe None

        val request = ByteString("from-client")
        serverConnection.read(request.size)
        tcpWriteProbe.write(request)
        serverConnection.waitRead() shouldBe request
        tcpWriteProbe.close()

        observed.futureValue shouldBe ((Done, false, false))
        serverConnection.expectClosed(ConfirmedClosed)
        serverConnection.expectTerminated()
      } finally server.close()
    }

    "settle observed TCP materialization before stage startup when its transport ActorSystem stops" in {
      val owner = ActorSystem("observed-tcp-owner", ConfigFactory.parseString("pekko.actor.provider = local"))
      val manager = TestProbe()
      try {
        val tracker = new TcpTransportTerminationTracker(owner)
        val address = new InetSocketAddress(InetAddress.getLoopbackAddress, 8080)
        val receivingMaterializer = SystemMaterializer(system).materializer
        val outgoing = new OutgoingConnectionStage(manager.ref, address).withTransportTermination(tracker)
        val observed = Source.maybe[ByteString].viaMat(outgoing)(Keep.right)

        val ((establishmentFailure, cleanup), stoppedAtStartup) = observed
          .mapMaterializedValue { receipt =>
            // The real materializer runs this transform during fused assembly, before starting the stage.
            receipt.connection.value shouldBe None
            receipt.transportTerminated.value shouldBe None
            tracker.pendingCount shouldBe 1

            val _ = owner.terminate().futureValue
            system.whenTerminated.value shouldBe None

            val establishment = receipt.connection.failed.futureValue
            val cleanup = receipt.transportTerminated.futureValue
            tracker.pendingCount shouldBe 0
            (establishment, cleanup)
          }
          .toMat(Sink.ignore)(Keep.both)
          .run()(receivingMaterializer)

        establishmentFailure shouldBe a[StreamTcpException]
        cleanup shouldBe Done
        stoppedAtStartup.failed.futureValue.getMessage shouldBe
        "The TCP connection's ActorSystem stopped before submission."

        val (refused, refusedCompletion) = observed.toMat(Sink.ignore)(Keep.both).run()(receivingMaterializer)
        val refusal = refused.connection.failed.futureValue
        refusal shouldBe a[StreamTcpException]
        refused.transportTerminated.futureValue shouldBe Done
        (refusedCompletion.failed.futureValue should be).theSameInstanceAs(refusal)
        tracker.pendingCount shouldBe 0
        manager.expectNoMessage(100.millis)
      } finally {
        system.stop(manager.ref)
        TestKit.shutdownActorSystem(owner)
      }
    }

    "allow observed TCP cleanup to be confirmed after its manager stops" in {
      val owner = ActorSystem("observed-tcp-manager-owner", ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val manager = TestProbe()(owner)
        val tracker = new TcpTransportTerminationTracker(owner)
        val address = new InetSocketAddress(InetAddress.getLoopbackAddress, 8080)
        val outgoing = new OutgoingConnectionStage(manager.ref, address).withTransportTermination(tracker)
        val (receipt, completion) = Source.maybe[ByteString]
          .viaMat(outgoing)(Keep.right)
          .toMat(Sink.ignore)(Keep.both)
          .run()(SystemMaterializer(owner).materializer)
        val submitted = manager.expectMsgType[ConnectWithTransportTermination]

        owner.stop(manager.ref)
        val failure = receipt.connection.failed.futureValue
        failure.getMessage shouldBe "The IO manager actor (TCP) has terminated. Stopping now."
        (completion.failed.futureValue should be).theSameInstanceAs(failure)
        owner.whenTerminated.value shouldBe None
        receipt.transportTerminated.value shouldBe None

        // Model a later authoritative cleanup result on the actual command's promise.
        submitted.termination.trySuccess(Done) shouldBe true
        receipt.transportTerminated.futureValue shouldBe Done
        tracker.pendingCount shouldBe 0
      } finally TestKit.shutdownActorSystem(owner)
    }

    "not adopt a queued TCP establishment when the observed transport owner has stopped" in {
      val owner = ActorSystem("observed-tcp-late-owner", ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val receivingMaterializer = Materializer(system)
        val manager = TestProbe()
        val worker = TestProbe()
        try {
          val tracker = new TcpTransportTerminationTracker(owner)
          val remote = new InetSocketAddress(InetAddress.getLoopbackAddress, 8080)
          val local = new InetSocketAddress(InetAddress.getLoopbackAddress, 8081)
          val outgoing = new OutgoingConnectionStage(manager.ref, remote).withTransportTermination(tracker)
          val (receipt, completion) = Source.maybe[ByteString]
            .viaMat(outgoing)(Keep.right)
            .toMat(Sink.ignore)(Keep.both)
            .run()(receivingMaterializer)
          manager.expectMsgType[ConnectWithTransportTermination]
          val stageActor = manager.lastSender
          val _ = owner.terminate().futureValue
          val establishmentFailure = receipt.connection.failed.futureValue
          establishmentFailure shouldBe a[StreamTcpException]
          receipt.transportTerminated.failed.futureValue shouldBe a[TcpTransportTerminationUnconfirmedException]

          // A live substitute for the worker keeps DeathWatch from masking adoption of this late notification.
          worker.send(stageActor, Connected(remote, local))
          val refusal = completion.failed.futureValue
          refusal shouldBe a[StreamTcpException]
          refusal.getMessage shouldBe "The TCP transport's ActorSystem stopped before the connection could be adopted."
          receipt.connection.failed.futureValue shouldBe establishmentFailure
          worker.expectNoMessage(100.millis)
        } finally {
          receivingMaterializer.shutdown()
          system.stop(manager.ref)
          system.stop(worker.ref)
        }
      } finally TestKit.shutdownActorSystem(owner)
    }

    "settle derived observed TCP results when fused graph assembly fails before submission" in {
      val owner = ActorSystem("observed-tcp-rollback-owner", ConfigFactory.parseString("pekko.actor.provider = local"))
      val manager = TestProbe()
      try {
        val tracker = new TcpTransportTerminationTracker(owner)
        val address = new InetSocketAddress(InetAddress.getLoopbackAddress, 8080)
        val outgoing = new OutgoingConnectionStage(manager.ref, address).withTransportTermination(tracker)
        val failure = new IllegalStateException("could not assemble the observed graph")
        var connection = Option.empty[Future[InetSocketAddress]]
        var cleanup = Option.empty[Future[Done]]
        val graph = Source.maybe[ByteString]
          .viaMat(outgoing)(Keep.right)
          .mapMaterializedValue[Done] { receipt =>
            // Only downstream Future transformations escape the failing materialized-value callback.
            connection = Some(receipt.connection.map(_.remoteAddress)(ExecutionContext.parasitic))
            cleanup = Some(receipt.transportTerminated.map(identity)(ExecutionContext.parasitic))
            throw failure
          }
          .to(Sink.ignore)

        val thrown = intercept[IllegalStateException](graph.run())

        (thrown should be).theSameInstanceAs(failure)
        (connection.get.failed.futureValue should be).theSameInstanceAs(failure)
        cleanup.get.futureValue shouldBe Done
        tracker.pendingCount shouldBe 0
        owner.whenTerminated.value shouldBe None
        system.whenTerminated.value shouldBe None
        manager.expectNoMessage(100.millis)
      } finally {
        system.stop(manager.ref)
        TestKit.shutdownActorSystem(owner)
      }
    }

    "preserve each confirmed observed TCP outcome independently of orderly shutdown" in {
      val owner = ActorSystem("observed-tcp-outcomes", ConfigFactory.parseString("pekko.actor.provider = local"))
      try {
        val tracker = new TcpTransportTerminationTracker(owner)
        val local = new InetSocketAddress(InetAddress.getLoopbackAddress, 8080)

        def registerClaimed(connection: Promise[InetSocketAddress], cleanup: Promise[Done]): Unit = {
          val submission = new AtomicReference[ObservedSubmissionState](AwaitingSubmission)
          tracker.registerBeforeSubmit(connection, cleanup, submission) shouldBe None
          val _ = tracker.tryClaimBeforeSubmit(submission) shouldBe true
        }

        val finishedConnection = Promise[InetSocketAddress]()
        val finishedCleanup = Promise[Done]()
        registerClaimed(finishedConnection, finishedCleanup)
        finishedConnection.success(local)
        finishedCleanup.success(Done)
        tracker.pendingCount shouldBe 0

        val pendingConnection = Promise[InetSocketAddress]()
        val verifiedCleanup = Promise[Done]()
        registerClaimed(pendingConnection, verifiedCleanup)
        verifiedCleanup.success(Done)
        tracker.pendingCount shouldBe 1

        val establishedConnection = Promise[InetSocketAddress]()
        val pendingCleanup = Promise[Done]()
        registerClaimed(establishedConnection, pendingCleanup)
        establishedConnection.success(local)
        tracker.pendingCount shouldBe 2

        owner.terminate().futureValue

        verifiedCleanup.future.futureValue shouldBe Done
        pendingConnection.future.failed.futureValue shouldBe a[StreamTcpException]
        establishedConnection.future.futureValue shouldBe local
        val unconfirmed = pendingCleanup.future.failed.futureValue
        unconfirmed shouldBe a[TcpTransportTerminationUnconfirmedException]
        pendingCleanup.trySuccess(Done) shouldBe false
        pendingCleanup.future.failed.futureValue shouldBe unconfirmed
        tracker.pendingCount shouldBe 0

        val lateTracker = new TcpTransportTerminationTracker(owner)
        val lateConnection = Promise[InetSocketAddress]()
        val noStart = Promise[Done]()
        val submission = new AtomicReference[ObservedSubmissionState](AwaitingSubmission)
        val refusal = lateTracker.registerBeforeSubmit(lateConnection, noStart, submission).get
        lateTracker.tryClaimBeforeSubmit(submission) shouldBe false
        lateConnection.future.failed.futureValue shouldBe refusal
        noStart.future.futureValue shouldBe Done
        lateTracker.pendingCount shouldBe 0
      } finally TestKit.shutdownActorSystem(owner)
    }

    "be able to write a sequence of ByteStrings" in {
      val server = new Server()
      val testInput = (0 to 255).map(ByteString(_))
      val expectedOutput = ByteString(Array.tabulate(256)(_.asInstanceOf[Byte]))

      Source(testInput).via(Tcp().outgoingConnection(server.address)).to(Sink.ignore).run()

      val serverConnection = server.waitAccept()
      serverConnection.read(256)
      serverConnection.waitRead() should be(expectedOutput)
    }

    "be able to read a sequence of ByteStrings" in {
      val server = new Server()
      val testInput = (0 to 255).map(ByteString(_))
      val expectedOutput = ByteString(Array.tabulate(256)(_.asInstanceOf[Byte]))

      val idle = new TcpWriteProbe() // Just register an idle upstream
      val resultFuture =
        Source
          .fromPublisher(idle.publisherProbe)
          .via(Tcp().outgoingConnection(server.address))
          .runFold(ByteString.empty)((acc, in) => acc ++ in)
      val serverConnection = server.waitAccept()

      for (in <- testInput) {
        serverConnection.write(in)
      }

      serverConnection.confirmedClose()
      Await.result(resultFuture, 3.seconds) should be(expectedOutput)

    }

    "fail the materialized future when the connection fails" in {
      val cause = new IOException("failed to configure the socket")
      val failBeforeConnect = new Inet.SocketOption {
        override def beforeConnect(s: Socket): Unit = throw cause
      }
      // Fail before connecting rather than assuming that a particular port is unreachable.
      val address = new InetSocketAddress(InetAddress.getLoopbackAddress, 1)
      val tcpWriteProbe = new TcpWriteProbe()
      val future = Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .viaMat(Tcp().outgoingConnection(address, options = List(failBeforeConnect)))(Keep.right)
        .toMat(Sink.ignore)(Keep.left)
        .run()

      val failure = future.failed.futureValue
      failure shouldBe a[StreamTcpException]
      assert(failure.getCause eq cause)
    }

    "work when client closes write, then remote closes write" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      // Close client side write
      tcpWriteProbe.close()
      serverConnection.expectClosed(PeerClosed)

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close server side write
      serverConnection.confirmedClose()
      tcpReadProbe.subscriberProbe.expectComplete()

      serverConnection.expectClosed(ConfirmedClosed)
      serverConnection.expectTerminated()
    }

    "deliver a reply when downstream first requests it after the peer has closed its write side" in {
      val binding = TestProbe()
      val peer = TestProbe()
      try {
        binding.send(pekko.io.IO(pekko.io.Tcp), Bind(peer.ref, new InetSocketAddress("127.0.0.1", 0)))
        val address = binding.expectMsgType[Bound].localAddress
        val listener = binding.lastSender
        try {
          val reply = ByteString("reply")
          val tcpWriteProbe = new TcpWriteProbe()
          val tcpReadProbe = new TcpReadProbe()
          Source
            .fromPublisher(tcpWriteProbe.publisherProbe)
            .via(Tcp().outgoingConnection(address, halfClose = true))
            .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
            .run()
          val readSubscription = tcpReadProbe.tcpReadSubscription
          try {
            peer.expectMsgType[Connected]
            val connection = peer.lastSender
            peer.send(connection, Register(peer.ref, keepOpenOnPeerClosed = true))
            tcpWriteProbe.close()
            peer.expectMsg(PeerClosed)

            peer.send(connection, Write(reply, TcpHelper.WriteAck))
            peer.expectMsg(TcpHelper.WriteAck)
            peer.send(connection, ConfirmedClose)
            peer.expectMsg(ConfirmedClosed)

            // This is the first downstream request, after the peer's write-side closure was confirmed.
            tcpReadProbe.read(reply.size) shouldBe reply
            tcpReadProbe.subscriberProbe.expectComplete()
          } finally readSubscription.cancel()
        } finally {
          binding.send(listener, Unbind)
          binding.expectMsg(Unbound)
        }
      } finally system.stop(peer.ref)
    }

    "work when remote closes write, then client closes write" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close server side write
      serverConnection.confirmedClose()
      tcpReadProbe.subscriberProbe.expectComplete()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      // Close client side write
      tcpWriteProbe.close()
      serverConnection.expectClosed(ConfirmedClosed)
      serverConnection.expectTerminated()
    }

    "work when client closes read, then client closes write" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close client side read
      tcpReadProbe.tcpReadSubscription.cancel()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      // Close client side write
      tcpWriteProbe.close()

      // Need a write on the server side to detect the close event
      awaitAssert({
          serverConnection.write(testData)
          serverConnection.expectClosed(_.isErrorClosed, 500.millis)
        }, max = 5.seconds)
      serverConnection.expectTerminated()
    }

    "work when client closes write, then client closes read" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      // Close client side write
      tcpWriteProbe.close()
      serverConnection.expectClosed(PeerClosed)

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close client side read
      tcpReadProbe.tcpReadSubscription.cancel()

      // Need a write on the server side to detect the close event
      awaitAssert({
          serverConnection.write(testData)
          serverConnection.expectClosed(_.isErrorClosed, 500.millis)
        }, max = 5.seconds)
      serverConnection.expectTerminated()
    }

    "work when client closes read, then server closes write, then client closes write" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()
      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close client side read
      tcpReadProbe.tcpReadSubscription.cancel()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      serverConnection.confirmedClose()

      // Close client side write
      tcpWriteProbe.close()
      serverConnection.expectClosed(ConfirmedClosed)
      serverConnection.expectTerminated()
    }

    "shut everything down if client signals error" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()

      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      // Cause error
      tcpWriteProbe.tcpWriteSubscription.sendError(new IllegalStateException("test"))

      tcpReadProbe.subscriberProbe.expectError()
      serverConnection.expectClosed(_.isErrorClosed)
      serverConnection.expectTerminated()
    }

    "shut everything down if client signals error after remote has closed write" in {
      val testData = ByteString(1, 2, 3, 4, 5)
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()

      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      // Server can still write
      serverConnection.write(testData)
      tcpReadProbe.read(5) should be(testData)

      // Close remote side write
      serverConnection.confirmedClose()
      tcpReadProbe.subscriberProbe.expectComplete()

      // Client can still write
      tcpWriteProbe.write(testData)
      serverConnection.read(5)
      serverConnection.waitRead() should be(testData)

      tcpWriteProbe.tcpWriteSubscription.sendError(new IllegalStateException("test"))
      serverConnection.expectClosed(_.isErrorClosed)
      serverConnection.expectTerminated()
    }

    "shut down both streams when connection is aborted remotely" in {
      // Client gets a PeerClosed event and does not know that the write side is also closed
      val server = new Server()

      val tcpWriteProbe = new TcpWriteProbe()
      val tcpReadProbe = new TcpReadProbe()

      Source
        .fromPublisher(tcpWriteProbe.publisherProbe)
        .via(Tcp().outgoingConnection(server.address))
        .to(Sink.fromSubscriber(tcpReadProbe.subscriberProbe))
        .run()
      val serverConnection = server.waitAccept()

      serverConnection.abort()
      tcpReadProbe.subscriberProbe.expectSubscriptionAndError()
      tcpWriteProbe.tcpWriteSubscription.expectCancellation()

      serverConnection.expectTerminated()
    }

    "materialize correctly when used in multiple flows" in {
      val testData = ByteString(1, 2, 3, 4, 5)

      val server = new Server()

      val tcpReadProbe1 = new TcpReadProbe()
      val tcpWriteProbe1 = new TcpWriteProbe()
      val tcpReadProbe2 = new TcpReadProbe()
      val tcpWriteProbe2 = new TcpWriteProbe()
      val outgoingConnection = Tcp().outgoingConnection(server.address)

      val conn1F =
        Source
          .fromPublisher(tcpWriteProbe1.publisherProbe)
          .viaMat(outgoingConnection)(Keep.right)
          .to(Sink.fromSubscriber(tcpReadProbe1.subscriberProbe))
          .run()
      val serverConnection1 = server.waitAccept()
      val conn2F =
        Source
          .fromPublisher(tcpWriteProbe2.publisherProbe)
          .viaMat(outgoingConnection)(Keep.right)
          .to(Sink.fromSubscriber(tcpReadProbe2.subscriberProbe))
          .run()
      val serverConnection2 = server.waitAccept()

      validateServerClientCommunication(testData, serverConnection1, tcpReadProbe1, tcpWriteProbe1)
      validateServerClientCommunication(testData, serverConnection2, tcpReadProbe2, tcpWriteProbe2)

      val conn1 = conn1F.futureValue
      val conn2 = conn2F.futureValue

      // Since we have already communicated over the connections we can have short timeouts for the futures
      conn1.remoteAddress.getPort should be(server.address.getPort)
      conn2.remoteAddress.getPort should be(server.address.getPort)
      conn1.localAddress.getPort should not be conn2.localAddress.getPort

      tcpWriteProbe1.close()
      tcpReadProbe1.close()

      server.close()
    }

    "properly half-close by default" in {
      val writeButDontRead: Flow[ByteString, ByteString, NotUsed] =
        Flow.fromSinkAndSource(Sink.cancelled, Source.single(ByteString("Early response")))

      val binding =
        Tcp()
          .bind("127.0.0.1", 0, halfClose = true)
          .toMat(Sink.foreach { conn =>
            conn.flow.join(writeButDontRead).run()
          })(Keep.left)
          .run()
          .futureValue

      val result = Source.empty
        .via(Tcp().outgoingConnection(binding.localAddress))
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.right)
        .run()

      result.futureValue should ===(ByteString("Early response"))

      binding.unbind()
    }

    "properly full-close if requested" in {
      val writeButIgnoreRead: Flow[ByteString, ByteString, NotUsed] =
        Flow.fromSinkAndSourceMat(Sink.ignore, Source.single(ByteString("Early response")))(Keep.right)

      val binding =
        Tcp()
          .bind("127.0.0.1", 0, halfClose = false)
          .toMat(Sink.foreach { conn =>
            conn.flow.join(writeButIgnoreRead).run()
          })(Keep.left)
          .run()
          .futureValue

      val (promise, result) = Source
        .maybe[ByteString]
        .via(Tcp().outgoingConnection(binding.localAddress))
        .toMat(Sink.fold(ByteString.empty)(_ ++ _))(Keep.both)
        .run()

      result.futureValue should ===(ByteString("Early response"))

      promise.success(None) // close client upstream, no more data
      binding.unbind()
    }

    "not throw a NullPointerException when full-close is requested and upstream finishes before the connection is established (#3255)" in {
      val binding =
        Tcp()
          .bind("127.0.0.1", 0)
          .toMat(Sink.foreach { conn =>
            conn.flow.join(Flow[ByteString]).run()
          })(Keep.left)
          .run()
          .futureValue

      // `Source.empty` completes synchronously during materialization, i.e. before the outbound
      // connection is established (the connection ActorRef is still null at that point). With
      // half-close disabled the upstream-finished handler used to dereference that null connection
      // (`connection ! Close`) and fail the stage with a NullPointerException. The fix defers the
      // close until the connection is established, so the stream must complete normally here.
      val result = Source
        .empty[ByteString]
        .via(Tcp().outgoingConnection(binding.localAddress, halfClose = false))
        .runWith(Sink.ignore)

      result.futureValue should ===(Done)

      binding.unbind()
    }

    "Echo should work even if server is in full close mode" in {
      val serverAddress = temporaryServerAddress()

      val binding =
        Tcp()
          .bind(serverAddress.getHostString, serverAddress.getPort, halfClose = false)
          .toMat(Sink.foreach { conn =>
            conn.flow.join(Flow[ByteString]).run()
          })(Keep.left)
          .run()
          .futureValue

      val result = Source(immutable.Iterable.fill(1000)(ByteString(0)))
        .via(Tcp().outgoingConnection(serverAddress, halfClose = true))
        .runFold(0)(_ + _.size)

      result.futureValue should ===(1000)

      binding.unbind()
    }

    "handle when connection actor terminates unexpectedly" in {
      val system2 = ActorSystem(
        "TcpSpec-unexpected-system2",
        ConfigFactory.parseString("""
          pekko.loglevel = DEBUG # issue #21660
        """).withFallback(system.settings.config))

      try {
        implicit val materializer = SystemMaterializer(system2).materializer

        val serverAddress = temporaryServerAddress()
        val binding =
          Tcp(system2).bindAndHandle(Flow[ByteString], serverAddress.getHostString, serverAddress.getPort).futureValue

        val probe = TestProbe()
        val testMsg = ByteString(0)
        val result =
          Source
            .single(testMsg)
            .concat(Source.maybe[ByteString])
            .via(Tcp(system2).outgoingConnection(serverAddress))
            .runForeach { msg =>
              probe.ref ! msg
            }

        // Ensure first that the actor is there
        probe.expectMsg(testMsg)

        // Getting rid of existing connection actors by using a blunt instrument
        val path = pekko.io.Tcp(system2).getManager.path / "selectors" / s"$$a" / "*"

        // Some more verbose info when #21839 happens again
        system2.actorSelection(path).tell(Identify(()), probe.ref)
        try {
          probe.expectMsgType[ActorIdentity].ref.get
        } catch {
          case _: AssertionError | _: NoSuchElementException =>
            val tree = system2.asInstanceOf[ExtendedActorSystem].printTree
            fail(s"No TCP selector actor running at [$path], actor tree: $tree")
        }
        system2.actorSelection(path) ! Kill

        result.failed.futureValue shouldBe a[StreamTcpException]

        binding.unbind()
      } finally {
        TestKit.shutdownActorSystem(system2)
      }
    }

    "provide full exceptions when connection attempt fails because name cannot be resolved" in {
      val systemWithBrokenDns = ActorSystem(
        "TcpSpec-resolution-failure",
        ConfigFactory.parseString("""
          pekko.io.dns.inet-address.provider-object = org.apache.pekko.stream.io.FailingDnsResolver
          """).withFallback(system.settings.config))
      try {
        val unknownHostName = "abcdefghijklmnopkuh"

        val test =
          Source.maybe
            .viaMat(Tcp(systemWithBrokenDns).outgoingConnection(unknownHostName, 12345))(Keep.right)
            .to(Sink.ignore)
            .run()(SystemMaterializer(systemWithBrokenDns).materializer)
            .failed
            .futureValue

        test.getCause shouldBe a[UnknownHostException]

      } finally {
        TestKit.shutdownActorSystem(systemWithBrokenDns)
      }
    }
  }

  "A connected TCP stage" must {
    case object Accepted

    final class WriteInput(ref: ActorRef, producer: TestProbe, val completion: Future[Done]) {
      def send(bytes: ByteString): Unit = {
        producer.send(ref, bytes)
        producer.expectMsg(Accepted)
      }
      def complete(): Unit = producer.send(ref, Done)
      def fail(cause: Throwable): Unit = producer.send(ref, Status.Failure(cause))
    }

    def writeSource = Source
      .actorRefWithBackpressure[ByteString](
        Accepted,
        { case Done => CompletionStrategy.draining },
        { case Status.Failure(cause) => cause })
      .watchTermination(Keep.both)

    def withConnection(halfClose: Boolean, attributes: Attributes = Attributes.none)(
        test: (TestProbe, ActorRef, WriteInput, Future[ByteString]) => Unit): Unit = {
      val connection = TestProbe()
      val producer = TestProbe()
      try {
        val stage = new IncomingConnectionStage(connection.ref, new InetSocketAddress(0), halfClose, () => ())
        val ((ref, completion), read) = writeSource
          .via(stage.addAttributes(attributes))
          .toMat(Sink.head)(Keep.both)
          .run()
        val handler = connection.expectMsgType[Register].handler
        connection.expectMsg(ResumeReading)
        test(connection, handler, new WriteInput(ref, producer, completion), read)
      } finally {
        system.stop(producer.ref)
        system.stop(connection.ref)
      }
    }

    def nextWrite(connection: TestProbe, handler: ActorRef): Write = {
      val write = connection.expectMsgType[Write]
      if (write.data.nonEmpty) write
      else {
        // Acknowledge the empty message used by the TCP stage to coalesce writes.
        connection.send(handler, write.ack)
        connection.expectMsgType[Write]
      }
    }

    for ((halfClose, behavior) <- List(
        false -> "drain accepted writes before a full close on read cancellation",
        true -> "keep accepting writes after read cancellation in half-close mode")) {
      behavior in withConnection(halfClose) { (connection, handler, input, read) =>
        val first = ByteString("first")
        val second = ByteString("second")
        val late = ByteString("late")
        input.send(first)
        val pending = nextWrite(connection, handler)
        pending.data shouldBe first
        input.send(second)
        // With this non-prefetching source, demand for one more element proves that the TCP
        // write handler consumed the second. A source ACK for the second alone would not.
        input.send(ByteString.empty)

        connection.send(handler, Received(ByteString("reply")))
        read.futureValue shouldBe ByteString("reply") // Sink.head cancels the read side.
        if (halfClose) connection.expectMsg(ResumeReading)
        // The stage drains an already outstanding read only after the outlet has closed.
        connection.send(handler, Received(ByteString("remainder")))
        connection.expectMsg(ResumeReading)
        if (halfClose) input.send(late)
        else input.completion.futureValue shouldBe Done // The writer is cancelled before any write ACK.

        connection.send(handler, pending.ack)
        val buffered = if (halfClose) nextWrite(connection, handler) else connection.expectMsgType[Write]
        buffered.data shouldBe (if (halfClose) second ++ late else second)
        if (halfClose) input.complete()
        connection.send(handler, buffered.ack)
        connection.expectMsg(Close)
        connection.send(handler, Closed)
        input.completion.futureValue shouldBe Done
      }
    }

    "pass the original non-failure cancellation cause to the writer before the write ACK" in {
      val connection = TestProbe()
      val input = TestPublisher.probe[ByteString]()
      val output = TestSubscriber.probe[ByteString]()
      try {
        val stage = new IncomingConnectionStage(connection.ref, new InetSocketAddress(0), false, () => ())
        Source.fromPublisher(input).via(stage).runWith(Sink.fromSubscriber(output))
        val handler = connection.expectMsgType[Register].handler
        input.sendNext(ByteString("pending"))
        val pending = nextWrite(connection, handler)
        pending.data shouldBe ByteString("pending")

        val cause = SubscriptionWithCancelException.StageWasCompleted
        output.cancel(cause)
        input.expectCancellationWithCause(cause)
        connection.send(handler, pending.ack)
        connection.expectMsg(Close)
        connection.send(handler, Closed)
      } finally system.stop(connection.ref)
    }

    "flush a growing buffer on the outstanding coalescing ACK when the writer is finished" in
    withConnection(halfClose = false) { (connection, handler, input, _) =>
      val first = ByteString("first")
      val second = ByteString("second")
      input.send(first)
      val delay = connection.expectMsgType[Write]
      delay.data shouldBe empty
      input.send(second)
      input.complete()
      input.completion.futureValue shouldBe Done

      connection.send(handler, delay.ack)
      val buffered = connection.expectMsgType[Write]
      buffered.data shouldBe first ++ second
      connection.send(handler, buffered.ack)
      connection.expectMsg(Close)
      connection.send(handler, Closed)
    }

    for ((fail, behavior) <- List(
        false -> "drain the write when upstream finishes during delayed cancellation",
        true -> "abort on upstream failure during delayed write cancellation")) {
      behavior in {
        val delayed = Attributes(Attributes.CancellationStrategy(
          Attributes.CancellationStrategy.AfterDelay(30.seconds, Attributes.CancellationStrategy.PropagateFailure)))
        withConnection(halfClose = false, attributes = delayed) { (connection, handler, input, read) =>
          input.send(ByteString("pending"))
          val pending = nextWrite(connection, handler)
          pending.data shouldBe ByteString("pending")
          connection.send(handler, Received(ByteString("reply")))
          read.futureValue shouldBe ByteString("reply")
          connection.send(handler, Received(ByteString("remainder")))
          connection.expectMsg(ResumeReading)
          if (fail) {
            input.fail(new IllegalStateException("write side failed"))
            connection.expectMsg(Abort)
            connection.send(handler, Aborted)
          } else {
            input.complete()
            input.completion.futureValue shouldBe Done
            connection.send(handler, pending.ack)
            connection.expectMsg(Close)
            connection.send(handler, Closed)
          }
        }
      }
    }

    "deliver the accepted bytes before EOF on a full-close loopback connection" in {
      val listener = new ServerSocket()
      val producer = TestProbe()
      try {
        listener.bind(new InetSocketAddress("127.0.0.1", 0))
        val timeout = remainingOrDefault.toMillis.toInt
        listener.setSoTimeout(timeout)
        val ((ref, completion), read) = writeSource
          .via(Tcp().outgoingConnection(new InetSocketAddress(listener.getInetAddress, listener.getLocalPort),
            halfClose = false))
          .toMat(Sink.head)(Keep.both)
          .run()
        val peer = listener.accept()
        try {
          peer.setSoTimeout(timeout)
          val input = new WriteInput(ref, producer, completion)
          input.send(ByteString("first"))
          input.send(ByteString("second"))
          input.send(ByteString.empty) // Demand for this marker follows consumption of the second element.
          peer.getOutputStream.write(1) // Sink.head on the client cancels its read side.
          read.futureValue shouldBe ByteString(1)
          ByteString(peer.getInputStream.readAllBytes()) shouldBe ByteString("firstsecond")
          completion.futureValue shouldBe Done
        } finally peer.close()
      } finally {
        listener.close()
        system.stop(producer.ref)
      }
    }
  }

  "TCP listen stream" must {

    // Reusing handler
    val echoHandler = Sink.foreach[Tcp.IncomingConnection] { _.flow.join(Flow[ByteString]).run() }

    "be able to implement echo" in {
      val serverAddress = temporaryServerAddress()
      val (bindingFuture, echoServerFinish) =
        Tcp().bind(serverAddress.getHostString, serverAddress.getPort).toMat(echoHandler)(Keep.both).run()

      // make sure that the server has bound to the socket
      val binding = bindingFuture.futureValue

      val testInput = (0 to 255).map(ByteString(_))
      val expectedOutput = ByteString(Array.tabulate(256)(_.asInstanceOf[Byte]))
      val resultFuture =
        Source(testInput).via(Tcp().outgoingConnection(serverAddress)).runFold(ByteString.empty)((acc, in) => acc ++ in)

      binding.whenUnbound.value should be(None)
      resultFuture.futureValue should be(expectedOutput)
      binding.unbind().futureValue
      echoServerFinish.futureValue
      binding.whenUnbound.futureValue should be(Done)
    }

    "work with a chain of echoes" in {
      val serverAddress = temporaryServerAddress()
      val (bindingFuture, echoServerFinish) =
        Tcp().bind(serverAddress.getHostString, serverAddress.getPort).toMat(echoHandler)(Keep.both).run()

      // make sure that the server has bound to the socket
      val binding = bindingFuture.futureValue
      binding.whenUnbound.value should be(None)

      val echoConnection = Tcp().outgoingConnection(serverAddress)

      val testInput = (0 to 255).map(ByteString(_))
      val expectedOutput = ByteString(Array.tabulate(256)(_.asInstanceOf[Byte]))

      val resultFuture =
        Source(testInput)
          .via(echoConnection) // The echoConnection is reusable
          .via(echoConnection)
          .via(echoConnection)
          .via(echoConnection)
          .runFold(ByteString.empty)((acc, in) => acc ++ in)

      resultFuture.futureValue should be(expectedOutput)
      binding.unbind().futureValue
      echoServerFinish.futureValue
      binding.whenUnbound.futureValue should be(Done)
    }

    "bind and unbind correctly" in EventFilter[BindException](occurrences = 2).intercept {
      val address = temporaryServerAddress()
      val probe1 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      val bind = Tcp().bind(address.getHostString, address.getPort)
      // Bind succeeded, we have a local address
      val binding1 = bind.to(Sink.fromSubscriber(probe1)).run().futureValue

      probe1.expectSubscription()

      val probe2 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      val binding2F = bind.to(Sink.fromSubscriber(probe2)).run()
      probe2.expectSubscriptionAndError(signalDemand = true) shouldBe a[BindFailedException]

      val probe3 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      val binding3F = bind.to(Sink.fromSubscriber(probe3)).run()
      probe3.expectSubscriptionAndError()

      binding2F.failed.futureValue shouldBe a[BindFailedException]
      binding3F.failed.futureValue shouldBe a[BindFailedException]

      // Now unbind first
      binding1.unbind().futureValue
      probe1.expectComplete()

      val probe4 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      // Bind succeeded, we have a local address
      val binding4 = bind.to(Sink.fromSubscriber(probe4)).run().futureValue
      probe4.expectSubscription()

      // clean up
      binding4.unbind().futureValue
    }

    "not shut down connections after the connection stream cancelled" in {

      // configure a few timeouts we do not want to hit
      val config = ConfigFactory.parseString("""
        pekko.actor.serializer-messages = off
        pekko.io.tcp.register-timeout = 42s
        pekko.stream.materializer.subscription-timeout.mode = cancel
        pekko.stream.materializer.subscription-timeout.timeout = 42s
      """)
      val serverSystem = ActorSystem("server", config)
      val clientSystem = ActorSystem("client", config)

      try {

        val address = temporaryServerAddress()
        val completeRequest = TestLatch()(serverSystem)
        val serverGotRequest = Promise[Done]()

        def portClosed(): Boolean =
          try {
            val socket = new Socket()
            socket.connect(address, 250)
            socket.close()
            serverSystem.log.info("port open")
            false
          } catch {
            case _: SocketTimeoutException => true
            case _: SocketException        => true
          }

        import serverSystem.dispatcher
        val futureBinding: Future[ServerBinding] =
          Tcp(serverSystem)
            .bind(address.getHostString, address.getPort)
            // accept one connection, then cancel
            .take(1)
            // keep the accepted request hanging
            .map { connection =>
              serverGotRequest.success(Done)
              Future {
                Await.ready(completeRequest, remainingOrDefault) // wait for the port close below
                // when the server has closed the port and stopped accepting incoming
                // connections, complete the one accepted connection
                connection.flow.join(Flow[ByteString]).run()
              }
            }
            .to(Sink.ignore)
            .run()(SystemMaterializer(serverSystem).materializer)

        // make sure server is running first
        futureBinding.futureValue

        // then connect once, which should lead to the server cancelling
        val total = Source(immutable.Iterable.fill(100)(ByteString(0)))
          .via(Tcp(clientSystem).outgoingConnection(address))
          .runFold(0)(_ + _.size)(SystemMaterializer(clientSystem).materializer)

        serverGotRequest.future.futureValue
        // this can take a bit of time worst case but is often swift
        awaitCond(portClosed())
        completeRequest.open()

        total.futureValue should ===(100) // connection

      } finally {
        TestKit.shutdownActorSystem(serverSystem)
        TestKit.shutdownActorSystem(clientSystem)
      }
    }

    "handle single connection when connection flow is immediately cancelled" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val (bindingFuture, connection) = Tcp().bind("localhost", 0).toMat(Sink.head)(Keep.both).run()

      connection.map { c =>
        c.handleWith(Flow[ByteString])
      }

      val binding = bindingFuture.futureValue

      val expected = ByteString("test")
      val msg = Source.single(expected).via(Tcp().outgoingConnection(binding.localAddress)).runWith(Sink.head)
      msg.futureValue shouldBe expected

      binding.unbind()
    }

    "shut down properly even if some accepted connection Flows have not been subscribed to" in {
      val address = temporaryServerAddress()
      val firstClientConnected = Promise[Unit]()
      val secondClientIgnored = Promise[Unit]()
      val connectionCounter = new AtomicInteger(0)

      val accept2ConnectionSink: Sink[IncomingConnection, NotUsed] =
        Flow[IncomingConnection]
          .take(2)
          .mapAsync(2) { incoming =>
            val connectionNr = connectionCounter.incrementAndGet()
            if (connectionNr == 1) {
              // echo
              incoming.flow
                .joinMat(Flow[ByteString]
                  .mapMaterializedValue { mat =>
                    firstClientConnected.trySuccess(())
                    mat
                  }
                  .watchTermination(Keep.right))(Keep.right)
                .run()
            } else {
              // just ignore it
              secondClientIgnored.trySuccess(())
              Future.successful(Done)
            }
          }
          .to(Sink.ignore)

      val serverBound =
        Tcp().bind(address.getHostString, address.getPort).toMat(accept2ConnectionSink)(Keep.left).run()

      // make sure server has started
      serverBound.futureValue

      val firstProbe = TestPublisher.probe[ByteString]()
      val firstResult = Source.fromPublisher(firstProbe).via(Tcp().outgoingConnection(address)).runWith(Sink.seq)

      // create the first connection and wait until the flow is running server side
      firstClientConnected.future.futureValue(Timeout(5.seconds))
      firstProbe.expectRequest()
      firstProbe.sendNext(ByteString(23))

      // then connect the second one, which will be ignored
      val rejected = Source(List(ByteString(67))).via(Tcp().outgoingConnection(address)).runWith(Sink.seq)
      secondClientIgnored.future.futureValue

      // first connection should be fine
      firstProbe.sendComplete()
      firstResult.futureValue(Timeout(10.seconds)) should ===(Seq(ByteString(23)))

      // as the second server connection was never connected to it will be failed
      rejected.failed.futureValue(Timeout(5.seconds)) shouldBe a[StreamTcpException]
    }

    "not thrown on unbind after system has been shut down" in {
      val sys2 = ActorSystem("shutdown-test-system")
      implicit val materializer = SystemMaterializer(sys2).materializer
      try {
        val address = temporaryServerAddress()

        val bindingFuture = Tcp().bindAndHandle(Flow[ByteString], address.getHostString, address.getPort)

        // Ensure server is running
        bindingFuture.futureValue
        // and is possible to communicate with
        Source.single(ByteString(0)).via(Tcp().outgoingConnection(address)).runWith(Sink.ignore).futureValue

        sys2.terminate().futureValue

        val binding = bindingFuture.futureValue
        binding.unbind().futureValue
      } finally sys2.terminate()
    }

    "show host and port in bind exception message" in EventFilter[BindException](occurrences = 1).intercept {
      val (host, port) = temporaryServerHostnameAndPort()
      val bind = Tcp().bind(host, port)

      val probe1 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      val binding1 = bind.to(Sink.fromSubscriber(probe1)).run().futureValue

      probe1.expectSubscription()

      val probe2 = TestSubscriber.manualProbe[Tcp.IncomingConnection]()
      val binding2 = bind.to(Sink.fromSubscriber(probe2)).run()

      val thrown = the[BindFailedException] thrownBy Await.result(binding2, 3.seconds)
      thrown.getMessage should include(host)
      thrown.getMessage should include(port.toString)

      // clean up
      binding1.unbind().futureValue
    }
  }

  "TLS client and server convenience methods with SSLEngine setup" should {

    "allow for TLS" in {
      // cert is valid until 2025, so if this tests starts failing after that you need to create a new one
      val address = temporaryServerAddress()

      Tcp()
        .bindAndHandleWithTls(
          // just echo characters until we reach '\n', then complete stream
          // also - byte is our framing
          Flow[ByteString].mapConcat(_.utf8String.toList).takeWhile(_ != '\n').map(c => ByteString(c)),
          address.getHostName,
          address.getPort,
          () => createSSLEngine(TLSRole.server))
        .futureValue
      system.log.info(s"Server bound to ${address.getHostString}:${address.getPort}")

      val connectionFlow =
        Tcp().outgoingConnectionWithTls(address, () => createSSLEngine(TLSRole.client))

      val chars = "hello\n".toList.map(_.toString)
      val (connectionF, result) =
        Source(chars)
          .map(c => ByteString(c))
          .concat(Source.maybe) // do not complete it from our side
          .viaMat(connectionFlow)(Keep.right)
          .map(_.utf8String)
          .toMat(Sink.fold("")(_ + _))(Keep.both)
          .run()

      connectionF.futureValue
      system.log.info(s"Client connected to ${address.getHostString}:${address.getPort}")

      result.futureValue(PatienceConfiguration.Timeout(10.seconds)) should ===("hello")
    }

    // #setting-up-ssl-engine
    import java.security.KeyStore
    import javax.net.ssl.KeyManagerFactory
    import javax.net.ssl.SSLContext
    import javax.net.ssl.SSLEngine
    import javax.net.ssl.TrustManagerFactory

    import org.apache.pekko.stream.TLSRole

    // initialize SSLContext once
    lazy val sslContext: SSLContext = {
      // Don't hardcode your password in actual code
      val password = "abcdef".toCharArray

      // trust store and keys in one keystore
      val keyStore = KeyStore.getInstance("PKCS12")
      // KeyStore.load does not close the stream it is given
      val keyStoreStream = getClass.getResourceAsStream("/tcp-spec-keystore.p12")
      try keyStore.load(keyStoreStream, password)
      finally if (keyStoreStream ne null) keyStoreStream.close()

      val trustManagerFactory = TrustManagerFactory.getInstance("SunX509")
      trustManagerFactory.init(keyStore)

      val keyManagerFactory = KeyManagerFactory.getInstance("SunX509")
      keyManagerFactory.init(keyStore, password)

      // init ssl context
      val context = SSLContext.getInstance("TLSv1.3")
      context.init(keyManagerFactory.getKeyManagers, trustManagerFactory.getTrustManagers, new SecureRandom)
      context
    }

    // create new SSLEngine from the SSLContext, which was initialized once
    def createSSLEngine(role: TLSRole): SSLEngine = {
      val engine = sslContext.createSSLEngine()

      engine.setUseClientMode(role == pekko.stream.Client)
      engine.setEnabledCipherSuites(Array("TLS_AES_256_GCM_SHA384"))
      engine.setEnabledProtocols(Array("TLSv1.3"))

      engine
    }
    // #setting-up-ssl-engine

  }

  def validateServerClientCommunication(
      testData: ByteString,
      serverConnection: ServerConnection,
      readProbe: TcpReadProbe,
      writeProbe: TcpWriteProbe): Unit = {
    serverConnection.write(testData)
    serverConnection.read(5)
    readProbe.read(5) should be(testData)
    writeProbe.write(testData)
    serverConnection.waitRead() should be(testData)
  }
}
