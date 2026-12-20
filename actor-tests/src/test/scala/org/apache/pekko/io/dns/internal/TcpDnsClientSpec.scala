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

package org.apache.pekko.io.dns.internal

import java.net.InetSocketAddress
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration._

import org.apache.pekko
import pekko.PekkoException
import pekko.actor.{ Actor, ActorKilledException, ActorRef, Kill, OneForOneStrategy, Props, SupervisorStrategy }
import pekko.io.Tcp
import pekko.io.Tcp.{ Connected, PeerClosed, Register }
import pekko.io.dns.internal.DnsClient.{ DropTcpRequest, TcpDnsAnswer, TcpRequest, TcpRequestFailed }
import pekko.io.dns.{ RecordClass, RecordType }
import pekko.testkit.{ EventFilter, ImplicitSender, PekkoSpec, TestProbe }
import pekko.util.ByteString

class TcpDnsClientSpec extends PekkoSpec with ImplicitSender {
  import TcpDnsClient._

  "The TCP DNS length prefix" should {
    // RFC 1035 section 4.2.2: each message is prefixed by its length as two big endian bytes.

    "round trip every representable length" in {
      for (length <- 0 to 65535) withClue(s"length $length: ") {
        val encoded = encodeLength(length)
        encoded.length should ===(2)
        decodeLength(encoded) should ===(length)
      }
    }

    "encode the length as two big endian bytes" in {
      encodeLength(0) should ===(pekko.util.ByteString(0, 0))
      encodeLength(1) should ===(pekko.util.ByteString(0, 1))
      encodeLength(255) should ===(pekko.util.ByteString(0, 255.toByte))
      encodeLength(256) should ===(pekko.util.ByteString(1, 0))
      encodeLength(65535) should ===(pekko.util.ByteString(255.toByte, 255.toByte))
    }

    "decode lengths whose bytes have the high bit set" in {
      // the bytes are unsigned on the wire; a naive signed conversion gets these wrong
      decodeLength(pekko.util.ByteString(0, 255.toByte)) should ===(255)
      decodeLength(pekko.util.ByteString(255.toByte, 0)) should ===(65280)
      decodeLength(pekko.util.ByteString(255.toByte, 255.toByte)) should ===(65535)
      decodeLength(pekko.util.ByteString(128.toByte, 128.toByte)) should ===(32896)
    }

    "ignore any bytes after the two byte prefix" in {
      decodeLength(pekko.util.ByteString(1, 2, 3, 4, 5)) should ===(258)
    }
  }

  "The async TCP DNS client" should {
    val exampleRequestMessage =
      Message(42, MessageFlags(), questions = Seq(Question("pekko.io", RecordType.A, RecordClass.IN)))
    val exampleRequest = TcpRequest(1, exampleRequestMessage)
    val exampleResponseMessage = Message(42, MessageFlags(answer = true))
    val dnsServerAddress = InetSocketAddress.createUnresolved("foo", 53)
    val localAddress = InetSocketAddress.createUnresolved("localhost", 13441)

    def frame(message: Message): ByteString = {
      val bytes = message.write()
      encodeLength(bytes.length) ++ bytes
    }

    "reconnect when the server closes the connection" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      expectMsgType[Tcp.Write]
      registered ! Tcp.Received(encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write())

      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))

      // When a new request arrived after the connection is closed
      registered ! PeerClosed
      client ! exampleRequest

      // Expect a reconnect
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
    }

    "report the requests that were not answered when the server closes the connection" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val unansweredRequest = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      val laterRequest = TcpRequest(3, exampleRequestMessage.copy(id = 44))

      client ! exampleRequest
      client ! unansweredRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack
      registered ! Tcp.Received(encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write())
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))

      registered ! PeerClosed
      // only the request that was not answered, and only once
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe unansweredRequest

      // a new request reconnects, and the failed request is not reported again when that connection is closed
      client ! laterRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      expectMsgType[Tcp.Write]
      tcpExtensionProbe.lastSender ! PeerClosed
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe laterRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "dispatch the responses that were received together before it handles the close of the connection" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val handlingResponses = new CountDownLatch(1)
      val closeIsQueued = new CountDownLatch(1)
      val firstReceived = new AtomicBoolean(true)

      // Holds the client while it handles the responses, until the close of the connection is in its mailbox.
      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref) {
        override protected[pekko] def aroundReceive(receive: Receive, msg: Any): Unit = {
          msg match {
            case _: Tcp.Received if firstReceived.compareAndSet(true, false) =>
              handlingResponses.countDown()
              closeIsQueued.await()
            case _ =>
          }
          super.aroundReceive(receive, msg)
        }
      }))
      val secondRequest = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      val unansweredRequest = TcpRequest(3, exampleRequestMessage.copy(id = 44))

      client ! exampleRequest
      client ! secondRequest
      client ! unansweredRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack

      // the server answers two of the pipelined requests and closes the connection (RFC 7766 section 6.2.1.1)
      val secondResponse = exampleResponseMessage.copy(id = 43).write()
      registered ! Tcp.Received(
        encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write() ++
        encodeLength(secondResponse.length) ++ secondResponse)
      try {
        handlingResponses.await(remainingOrDefault.toMillis, TimeUnit.MILLISECONDS) shouldBe true
        registered ! PeerClosed
      } finally closeIsQueued.countDown()

      // both responses are complete, so neither of their requests is failed by the close
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
      answerProbe.expectMsg(TcpDnsAnswer(43, Nil))
      // only the request that was really not answered is (RFC 7766 section 6.2.4)
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe unansweredRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "not fail any request when the server closes the connection after it answered all of them" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest
      client ! TcpRequest(2, exampleRequestMessage.copy(id = 43))

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack

      // the second response is split over two segments, and the close follows the last one
      val secondResponse = exampleResponseMessage.copy(id = 43).write()
      val responses =
        encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write() ++
        encodeLength(secondResponse.length) ++ secondResponse
      registered ! Tcp.Received(responses.dropRight(3))
      registered ! Tcp.Received(responses.takeRight(3))
      registered ! PeerClosed

      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
      answerProbe.expectMsg(TcpDnsAnswer(43, Nil))
      answerProbe.expectNoMessage(100.millis)
    }

    "keep a replacement pending request when a late TCP response for a dropped request with the same id arrives" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val oldQuestion = Question("old.pekko.io", RecordType.A, RecordClass.IN)
      val newQuestion = Question("new.pekko.io", RecordType.A, RecordClass.IN)
      val firstRequest = TcpRequest(1, Message(42, MessageFlags(), questions = Seq(oldQuestion)))
      val replacementRequest = TcpRequest(2, Message(42, MessageFlags(), questions = Seq(newQuestion)))

      client ! firstRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender
      registered ! expectMsgType[Tcp.Write].ack

      client ! DropTcpRequest(firstRequest)
      client ! replacementRequest
      expectMsgType[Tcp.Write]

      val staleResponse = Message(42, MessageFlags(answer = true), questions = Seq(oldQuestion)).write()
      registered ! Tcp.Received(encodeLength(staleResponse.length) ++ staleResponse)
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil, Nil, List(oldQuestion)))

      // The replacement request was not answered by the stale reply and must still fail on PeerClosed.
      registered ! PeerClosed
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe replacementRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "drop a newer same-question request when a late answer arrived first, and ignore extra drops after dispatch" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val question = Question("pekko.io", RecordType.A, RecordClass.IN)
      val firstRequest = TcpRequest(1, Message(42, MessageFlags(), questions = Seq(question)))
      val secondRequest = TcpRequest(2, Message(42, MessageFlags(), questions = Seq(question)))
      val thirdRequest = TcpRequest(3, Message(42, MessageFlags(), questions = Seq(question)))
      val fourthRequest = TcpRequest(4, Message(42, MessageFlags(), questions = Seq(question)))
      val responseBytes = Message(42, MessageFlags(answer = true), questions = Seq(question)).write()
      val framedResponse = encodeLength(responseBytes.length) ++ responseBytes
      val expectedAnswer = TcpDnsAnswer(42, Nil, Nil, List(question))

      client ! firstRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender
      registered ! expectMsgType[Tcp.Write].ack

      // Race order: late answer reaches TcpDnsClient after firstRequest is dropped, before secondRequest arrives.
      client ! DropTcpRequest(firstRequest)
      registered ! Tcp.Received(framedResponse)
      answerProbe.expectMsg(expectedAnswer)

      client ! secondRequest
      expectMsgType[Tcp.Write]
      // DnsClient completes secondRequest with the late answer and sends DropTcpRequest(secondRequest).
      client ! DropTcpRequest(secondRequest)

      registered ! PeerClosed
      answerProbe.expectNoMessage(100.millis)

      // Normal order: thirdRequest is already pending when a matching answer with echoed questions arrives,
      // so dispatchResponses removes it without waiting for DropTcpRequest.
      client ! thirdRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val secondConnection = tcpExtensionProbe.lastSender
      expectMsgType[Tcp.Write]

      secondConnection ! Tcp.Received(framedResponse)
      answerProbe.expectMsg(expectedAnswer)

      secondConnection ! PeerClosed
      answerProbe.expectNoMessage(100.millis)

      // Extra DropTcpRequest(thirdRequest) from DnsClient.answerInflightRequest is a no-op
      // and must not drop fourthRequest.
      client ! fourthRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val thirdConnection = tcpExtensionProbe.lastSender
      expectMsgType[Tcp.Write]

      client ! DropTcpRequest(thirdRequest)
      thirdConnection ! PeerClosed
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe fourthRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "not report a request whose lookup has ended when the server closes the connection" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val droppedRequest = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      // a later attempt with the same id and question as the first one
      val laterRequest = exampleRequest.copy(attempt = 3)

      client ! exampleRequest
      client ! droppedRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender
      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack

      registered ! DropTcpRequest(droppedRequest)
      // the drop of an attempt doesn't drop the request of a later one that uses the same id
      client ! laterRequest
      expectMsgType[Tcp.Write]
      client ! DropTcpRequest(exampleRequest)

      registered ! PeerClosed
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe laterRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "not send or report a request whose lookup has ended while connecting" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val secondRequest = TcpRequest(2, exampleRequestMessage.copy(id = 43))

      client ! exampleRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      client ! secondRequest
      client ! DropTcpRequest(exampleRequest)

      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val bytes = secondRequest.message.write()
      expectMsg(Tcp.Write(encodeLength(bytes.length) ++ bytes, WriteAck))

      tcpExtensionProbe.lastSender ! PeerClosed
      // only the request that is sent is waiting for an answer
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe secondRequest
      answerProbe.expectNoMessage(100.millis)
    }

    "report the pending requests when connecting to the server fails" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val secondRequest = TcpRequest(2, exampleRequestMessage.copy(id = 43))

      client ! exampleRequest
      client ! secondRequest

      val connect = tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      EventFilter[PekkoException](start = "Failed to connect to TCP DNS server", occurrences = 1).intercept {
        tcpExtensionProbe.lastSender ! Tcp.CommandFailed(connect)
      }

      val failed = Set(answerProbe.expectMsgType[TcpRequestFailed], answerProbe.expectMsgType[TcpRequestFailed])
      failed.map(_.request) shouldBe Set(exampleRequest, secondRequest)
    }

    "report the pending requests when the connection just terminates" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(tcpExtensionProbe.lastSender, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]
      connectionProbe.expectMsgType[Tcp.Write]

      EventFilter[PekkoException](start = "TCP connection terminated", occurrences = 1).intercept {
        system.stop(connectionProbe.ref)
      }
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe exampleRequest
    }

    "accept a fragmented TCP response" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      expectMsgType[Tcp.Write]
      val fullResponse = encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write()
      registered ! Tcp.Received(fullResponse.take(8))
      registered ! Tcp.Received(fullResponse.drop(8))

      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
    }

    "accept merged TCP responses" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest
      client ! TcpRequest(2, exampleRequestMessage.copy(id = 43))

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender

      registered ! expectMsgType[Tcp.Write].ack
      registered ! expectMsgType[Tcp.Write].ack
      val fullResponse =
        encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.write() ++
        encodeLength(exampleResponseMessage.write().length) ++ exampleResponseMessage.copy(id = 43).write()
      registered ! Tcp.Received(fullResponse.take(8))
      registered ! Tcp.Received(fullResponse.drop(8))

      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
      answerProbe.expectMsg(TcpDnsAnswer(43, Nil))
    }

    "fail when the connection just terminates" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      client ! exampleRequest

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(tcpExtensionProbe.lastSender, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]

      EventFilter[ActorKilledException](occurrences = 1).intercept {
        // simulate connection stopping due to register timeout => client must fail
        connectionProbe.ref ! Kill
      }
    }

    "queue concurrent requests under write backpressure and drain them in order as WriteAck arrives" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val req1 = TcpRequest(1, exampleRequestMessage.copy(id = 42))
      val req2 = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      val req3 = TcpRequest(3, exampleRequestMessage.copy(id = 44))
      val req4 = TcpRequest(4, exampleRequestMessage.copy(id = 45))
      val req5 = TcpRequest(5, exampleRequestMessage.copy(id = 46))

      // Queue 3 requests before TCP connection completes
      client ! req1
      client ! req2
      client ! req3

      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(client, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsg(Register(client, keepOpenOnPeerClosed = false, useResumeWriting = false))

      // Only req1 may be written before WriteAck arrives
      connectionProbe.expectMsg(Tcp.Write(frame(req1.message), WriteAck))
      connectionProbe.expectNoMessage(25.millis)

      // Responses arriving while subsequent writes are still backpressured must complete normally
      connectionProbe.send(client, Tcp.Received(frame(exampleResponseMessage.copy(id = 42))))
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))

      // Ack req1 -> req2 is sent next, req3 remains buffered
      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req2.message), WriteAck))

      // Send req4 and req5 in ready state while req2's WriteAck is still pending
      client ! req4
      client ! req5
      connectionProbe.expectNoMessage(25.millis)

      // Drain remaining writes strictly one-by-one in FIFO order as each WriteAck arrives
      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req3.message), WriteAck))

      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req4.message), WriteAck))

      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req5.message), WriteAck))

      connectionProbe.send(client, WriteAck)

      for (id <- Seq[Short](43, 44, 45, 46)) {
        connectionProbe.send(client, Tcp.Received(frame(exampleResponseMessage.copy(id = id))))
        answerProbe.expectMsg(TcpDnsAnswer(id, Nil))
      }

      connectionProbe.send(client, PeerClosed)
    }

    "remove a dropped request from the write buffer while backpressured without sending it to TCP" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val req1 = TcpRequest(1, exampleRequestMessage.copy(id = 42))
      val req2 = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      val req3 = TcpRequest(3, exampleRequestMessage.copy(id = 44))

      client ! req1
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(client, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]

      // req1 is now in-flight awaiting WriteAck; req2 and req3 enter the write buffer, then req2 is cancelled
      connectionProbe.expectMsg(Tcp.Write(frame(req1.message), WriteAck))
      client ! req2
      client ! req3
      client ! DropTcpRequest(req2)

      // Releasing WriteAck skips req2 and writes req3 directly
      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req3.message), WriteAck))
      connectionProbe.send(client, WriteAck)

      // Answer req1 and close connection: only req3 (never cancelled req2) is reported failed
      connectionProbe.send(client, Tcp.Received(frame(exampleResponseMessage.copy(id = 42))))
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))

      connectionProbe.send(client, PeerClosed)
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe req3
      answerProbe.expectNoMessage(25.millis)
    }

    "reject a new request with a warning and TcpRequestFailed when the write buffer is full" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(
        Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref, maxPendingWrites = 2)))
      val req1 = TcpRequest(1, exampleRequestMessage.copy(id = 42))
      val req2 = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      val req3 = TcpRequest(3, exampleRequestMessage.copy(id = 44))
      val req4 = TcpRequest(4, exampleRequestMessage.copy(id = 45))

      client ! req1
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(client, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]

      // req1 is in-flight awaiting WriteAck; req2 and req3 fill the 2-slot write buffer
      connectionProbe.expectMsg(Tcp.Write(frame(req1.message), WriteAck))
      client ! req2
      client ! req3

      // req4 overflows the write buffer: req4 is rejected immediately with WARN and TcpRequestFailed,
      // while already-accepted req2 and req3 remain queued in FIFO order
      EventFilter.warning(start = "TCP DNS write buffer full", occurrences = 1).intercept {
        client ! req4
      }
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe req4

      // Connection stays alive; resuming WriteAck drains req2 and req3 and completes all accepted requests
      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req2.message), WriteAck))
      connectionProbe.send(client, WriteAck)
      connectionProbe.expectMsg(Tcp.Write(frame(req3.message), WriteAck))
      connectionProbe.send(client, WriteAck)

      for (id <- Seq[Short](42, 43, 44)) {
        connectionProbe.send(client, Tcp.Received(frame(exampleResponseMessage.copy(id = id))))
        answerProbe.expectMsg(TcpDnsAnswer(id, Nil))
      }

      connectionProbe.send(client, PeerClosed)
      answerProbe.expectNoMessage(25.millis)
    }

    "fail an oversized DNS message exceeding 65535 bytes with TcpRequestFailed without writing or opening a connection" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val longQuestion = Question("oversized-label-0123456789abcdef.pekko.apache.org", RecordType.A, RecordClass.IN)
      val oversizedMessage = Message(99, MessageFlags(), questions = Vector.fill(1400)(longQuestion))
      oversizedMessage.write().length should be > MaxFramePayloadLength
      val oversizedIdleReq = TcpRequest(1, oversizedMessage)

      // 1. In idle: fails immediately without initiating Tcp.Connect
      client ! oversizedIdleReq
      val idleFailed = answerProbe.expectMsgType[TcpRequestFailed]
      idleFailed.request shouldBe oversizedIdleReq
      idleFailed.cause.getMessage should include("exceeds maximum TCP DNS frame size")
      tcpExtensionProbe.expectNoMessage(25.millis)

      // 2. In ready while an in-flight request with the same id (42) is awaiting an answer:
      // fails the oversized request without clobbering the pending request or breaking the connection
      val inflightReq = TcpRequest(2, exampleRequestMessage.copy(id = 42))
      val oversizedSameIdReq = TcpRequest(3, oversizedMessage.copy(id = 42))
      val followUpReq = TcpRequest(4, exampleRequestMessage.copy(id = 43))

      client ! inflightReq
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(client, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]
      connectionProbe.expectMsg(Tcp.Write(frame(inflightReq.message), WriteAck))
      connectionProbe.send(client, WriteAck)

      client ! oversizedSameIdReq
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe oversizedSameIdReq

      client ! followUpReq
      connectionProbe.expectMsg(Tcp.Write(frame(followUpReq.message), WriteAck))
      connectionProbe.send(client, WriteAck)

      connectionProbe.send(client, PeerClosed)
      val closedFailures = Set(answerProbe.expectMsgType[TcpRequestFailed], answerProbe.expectMsgType[TcpRequestFailed])
      closedFailures.map(_.request) shouldBe Set(inflightReq, followUpReq)
    }

    "actively abort the TCP connection and fail pending requests once on failure under a Restart supervisor" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val conn1Probe = TestProbe()
      val conn2Probe = TestProbe()

      val supervisor = system.actorOf(Props(new Actor {
        override val supervisorStrategy: SupervisorStrategy =
          OneForOneStrategy(loggingEnabled = true) {
            case _: Exception => SupervisorStrategy.Restart
          }
        private val child: ActorRef =
          context.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
        override def receive: Receive = {
          case "get-child" => sender() ! child
        }
      }))

      supervisor ! "get-child"
      val client = expectMsgType[ActorRef]

      // 1. CommandFailed(Write) while req1 is in-flight and req2 is buffered
      val req1 = TcpRequest(1, exampleRequestMessage.copy(id = 42))
      val req2 = TcpRequest(2, exampleRequestMessage.copy(id = 43))
      client ! req1
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      conn1Probe.send(client, Connected(dnsServerAddress, localAddress))
      conn1Probe.expectMsgType[Register]
      val write1 = conn1Probe.expectMsgType[Tcp.Write]
      client ! req2

      EventFilter[PekkoException](start = "Write failed", occurrences = 1).intercept {
        conn1Probe.send(client, Tcp.CommandFailed(write1))
      }

      // Old connection receives explicit Tcp.Abort even though client restarted in-place (self did not terminate)
      conn1Probe.expectMsg(Tcp.Abort)
      val failedOnWrite = Set(answerProbe.expectMsgType[TcpRequestFailed], answerProbe.expectMsgType[TcpRequestFailed])
      failedOnWrite.map(_.request) shouldBe Set(req1, req2)
      answerProbe.expectNoMessage(25.millis)

      // Late close/ack events from the aborted previous connection are ignored
      conn1Probe.send(client, Tcp.Aborted)
      conn1Probe.send(client, WriteAck)

      // 2. Malformed DNS packet after a valid frame in the same Received chunk
      val req3 = TcpRequest(3, exampleRequestMessage.copy(id = 44))
      val req4 = TcpRequest(4, exampleRequestMessage.copy(id = 45))
      client ! req3
      client ! req4
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      conn2Probe.send(client, Connected(dnsServerAddress, localAddress))
      conn2Probe.expectMsgType[Register]
      conn2Probe.expectMsg(Tcp.Write(frame(req3.message), WriteAck))
      conn2Probe.send(client, WriteAck)
      conn2Probe.expectMsg(Tcp.Write(frame(req4.message), WriteAck))

      val malformedFrame = encodeLength(2) ++ ByteString(0x00, 0x01)
      EventFilter[PekkoException](start = "Failed to parse TCP DNS response", occurrences = 1).intercept {
        conn2Probe.send(client, Tcp.Received(frame(exampleResponseMessage.copy(id = 44)) ++ malformedFrame))
      }

      conn2Probe.expectMsg(Tcp.Abort)
      answerProbe.expectMsg(TcpDnsAnswer(44, Nil))
      answerProbe.expectMsgType[TcpRequestFailed].request shouldBe req4
    }

    "actively close the TCP connection and fail pending requests once when stopped externally" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val connectionProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val req1 = TcpRequest(1, exampleRequestMessage.copy(id = 42))
      val req2 = TcpRequest(2, exampleRequestMessage.copy(id = 43))

      // Enqueue both req1 and req2 before Connected so observing req1's Write causally guarantees
      // req2 is already in the write buffer before system.stop sends its system Terminate signal.
      client ! req1
      client ! req2
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      connectionProbe.send(client, Connected(dnsServerAddress, localAddress))
      connectionProbe.expectMsgType[Register]
      connectionProbe.expectMsg(Tcp.Write(frame(req1.message), WriteAck))

      system.stop(client)

      connectionProbe.expectMsg(Tcp.Close)
      val failed = Set(answerProbe.expectMsgType[TcpRequestFailed], answerProbe.expectMsgType[TcpRequestFailed])
      failed.map(_.request) shouldBe Set(req1, req2)
    }

    "immediately abort unexpected Tcp.Connected received in idle or while already connected" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()
      val strayIdleConnProbe = TestProbe()
      val activeConnProbe = TestProbe()
      val strayReadyConnProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))

      // Unexpected Connected while idle
      strayIdleConnProbe.send(client, Connected(dnsServerAddress, localAddress))
      strayIdleConnProbe.expectMsg(Tcp.Abort)

      // Establish active connection
      client ! exampleRequest
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      activeConnProbe.send(client, Connected(dnsServerAddress, localAddress))
      activeConnProbe.expectMsgType[Register]
      activeConnProbe.expectMsg(Tcp.Write(frame(exampleRequest.message), WriteAck))

      // Unexpected extra Connected while already in ready state
      strayReadyConnProbe.send(client, Connected(dnsServerAddress, localAddress))
      strayReadyConnProbe.expectMsg(Tcp.Abort)

      // Active connection remains unaffected
      activeConnProbe.send(client, Tcp.Received(frame(exampleResponseMessage)))
      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
    }

    "reassemble 3 coalesced responses plus a 1-byte length prefix followed by 1-byte chunks" in {
      val tcpExtensionProbe = TestProbe()
      val answerProbe = TestProbe()

      val client = system.actorOf(Props(new TcpDnsClient(tcpExtensionProbe.ref, dnsServerAddress, answerProbe.ref)))
      val requests = (1 to 4).map(i => TcpRequest(i.toLong, exampleRequestMessage.copy(id = (41 + i).toShort)))

      requests.foreach(client ! _)
      tcpExtensionProbe.expectMsg(Tcp.Connect(dnsServerAddress))
      tcpExtensionProbe.lastSender ! Connected(dnsServerAddress, localAddress)
      expectMsgType[Register]
      val registered = tcpExtensionProbe.lastSender
      requests.foreach(_ => registered ! expectMsgType[Tcp.Write].ack)

      val framedResponses = (42 to 45).map(id => frame(exampleResponseMessage.copy(id = id.toShort)))
      val firstChunk = framedResponses(0) ++ framedResponses(1) ++ framedResponses(2) ++ framedResponses(3).take(1)
      registered ! Tcp.Received(firstChunk)

      answerProbe.expectMsg(TcpDnsAnswer(42, Nil))
      answerProbe.expectMsg(TcpDnsAnswer(43, Nil))
      answerProbe.expectMsg(TcpDnsAnswer(44, Nil))
      answerProbe.expectNoMessage(25.millis)

      for (b <- framedResponses(3).drop(1)) {
        registered ! Tcp.Received(ByteString(b))
      }
      answerProbe.expectMsg(TcpDnsAnswer(45, Nil))

      registered ! PeerClosed
    }
  }
}
