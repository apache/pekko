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

import java.net.{ InetAddress, InetSocketAddress }
import java.util.concurrent.{ CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean

import scala.collection.{ immutable => im }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.Props
import pekko.actor.Status.Failure
import pekko.io.Udp
import pekko.io.dns.internal.DnsClient.{
  DropRequest,
  DropTcpRequest,
  Dropped,
  DuplicateId,
  Question4,
  Question6,
  TcpDnsAnswer,
  TcpRequest,
  TcpRequestFailed,
  UdpDnsAnswer
}
import pekko.io.dns.{ ARecord, CachePolicy, RecordClass, RecordType }
import pekko.testkit.{ EventFilter, ImplicitSender, PekkoSpec, TestProbe }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DnsClientQuestionMatchingSpec extends AnyWordSpec with Matchers {
  "The DNS fallback question comparison" should {
    val expected = Question("pekko.io", RecordType.A, RecordClass.IN)

    "accept an empty question section from servers that omit it in truncated or error replies" in {
      DnsClient.isFallbackQuestion(im.Seq.empty, im.Seq(expected)) shouldBe true
      DnsClient.isFallbackQuestion(im.Seq(expected), im.Seq.empty) shouldBe false
    }

    "match the same name with different ASCII case and a trailing dot" in {
      val actual = expected.copy(name = "PeKkO.iO.")
      DnsClient.isFallbackQuestion(im.Seq(actual), im.Seq(expected)) shouldBe true
    }

    "still require the original record type and class" in {
      DnsClient.isFallbackQuestion(im.Seq(expected.copy(qType = RecordType.AAAA)), im.Seq(expected)) shouldBe false
      DnsClient.isFallbackQuestion(im.Seq(expected.copy(qClass = RecordClass.CH)), im.Seq(expected)) shouldBe false
    }

    "not change label boundaries, root/double-dot endings, or fold letters outside ASCII" in {
      DnsClient.isFallbackQuestion(im.Seq(expected.copy(name = "pe.kko.io")), im.Seq(expected)) shouldBe false
      DnsClient.isFallbackQuestion(im.Seq(expected.copy(name = ".")), im.Seq(expected.copy(name = ""))) shouldBe false
      DnsClient.isFallbackQuestion(
        im.Seq(expected.copy(name = "pekko.io..")),
        im.Seq(expected.copy(name = "pekko.io."))) shouldBe false
      val accented = expected.copy(name = "pékko.io")
      DnsClient.isFallbackQuestion(im.Seq(accented.copy(name = "pÉkko.io")), im.Seq(accented)) shouldBe false
    }

    "match multi-question lists regardless of trailing dots, ASCII case, or record type ordering" in {
      val wireNames = im.Seq(
        Question("PEKKO.IO.", RecordType.A, RecordClass.IN),
        Question("pekko.io-sub.", RecordType.A, RecordClass.IN))
      val queryNames = im.Seq(
        Question("pekko.io-sub", RecordType.A, RecordClass.IN),
        Question("pekko.io", RecordType.A, RecordClass.IN))
      DnsClient.isFallbackQuestion(wireNames, queryNames) shouldBe true

      val wireTypes = im.Seq(
        Question("PEKKO.IO.", RecordType.AAAA, RecordClass.IN),
        Question("pekko.io.", RecordType.A, RecordClass.IN))
      val queryTypes = im.Seq(
        Question("pekko.io", RecordType.A, RecordClass.IN),
        Question("pekko.io", RecordType.AAAA, RecordClass.IN))
      DnsClient.isFallbackQuestion(wireTypes, queryTypes) shouldBe true
    }
  }
}

class DnsClientSpec extends PekkoSpec with ImplicitSender {
  "The async DNS client" should {
    val exampleRequest = Question4(42, "pekko.io")
    val exampleQuestion = Question("pekko.io", RecordType.A, RecordClass.IN)
    val exampleRequestMessage = Message(42, MessageFlags(), questions = im.Seq(exampleQuestion))
    val exampleResponseMessage = Message(42, MessageFlags(answer = true), questions = im.Seq(exampleQuestion))
    val exampleResponse = UdpDnsAnswer(42, Nil)
    val exampleTcpResponse = TcpDnsAnswer(42, Nil, Nil, im.Seq(exampleQuestion))
    val dnsServerAddress = InetSocketAddress.createUnresolved("foo", 53)

    "not connect to the DNS server over TCP eagerly" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientCreated = new AtomicBoolean(false)

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = {
          tcpClientCreated.set(true)
          TestProbe().ref
        }
      }))

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)

      expectMsg(exampleResponse)

      tcpClientCreated.get() should be(false)
    }

    "Fall back to TCP when the UDP response is truncated" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(), dnsServerAddress)

      tcpClientProbe.expectMsgType[TcpRequest].message shouldBe exampleRequestMessage
      tcpClientProbe.reply(exampleTcpResponse)

      expectMsg(exampleTcpResponse)
    }

    "fail a lookup that fell back to TCP when its TCP request fails" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(), dnsServerAddress)
      val tcpRequest = tcpClientProbe.expectMsgType[TcpRequest]
      tcpRequest.message shouldBe exampleRequestMessage

      tcpClientProbe.reply(TcpRequestFailed(tcpRequest, new RuntimeException("connection closed")))
      expectMsgType[Failure].cause.getMessage should include("connection closed")

      // the request is no longer pending, so its id can be used again
      client ! exampleRequest
      expectMsgType[Udp.Send]
    }

    "only fail the lookup attempt that a failed TCP request was sent for" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))
      val truncatedResponse = Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(),
        dnsServerAddress)

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! truncatedResponse
      val firstAttempt = tcpClientProbe.expectMsgType[TcpRequest]

      // the lookup is given up, and a later one asks the same question with the same id
      client ! DropRequest(exampleRequest)
      expectMsg(Dropped(exampleRequest.id))
      tcpClientProbe.expectMsg(DropTcpRequest(firstAttempt))
      client ! exampleRequest
      expectMsgType[Udp.Send]

      // The later lookup is still waiting for its UDP response. Its message is equal to the one of the
      // first attempt, but the failure of that one is not about it.
      tcpClientProbe.reply(TcpRequestFailed(firstAttempt, new RuntimeException("first attempt")))
      expectNoMessage(100.millis)

      // nor when the later lookup has been handed over to the TCP client as well
      client ! truncatedResponse
      val secondAttempt = tcpClientProbe.expectMsgType[TcpRequest]
      secondAttempt.message shouldBe firstAttempt.message
      secondAttempt.attempt should not be firstAttempt.attempt
      tcpClientProbe.reply(TcpRequestFailed(firstAttempt, new RuntimeException("first attempt")))
      // and neither when the supervisor of the TCP client returns the request of the first attempt
      tcpClientProbe.reply(firstAttempt)
      expectNoMessage(100.millis)

      // the failure of its own request does fail it
      tcpClientProbe.reply(TcpRequestFailed(secondAttempt, new RuntimeException("second attempt")))
      expectMsgType[Failure].cause.getMessage should include("second attempt")

      // and a failure that is reported again finds nothing to fail
      tcpClientProbe.reply(TcpRequestFailed(secondAttempt, new RuntimeException("second attempt")))
      expectNoMessage(100.millis)
    }

    "drop the TCP request of a lookup that is given up" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))
      val truncatedResponse = Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(),
        dnsServerAddress)

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! truncatedResponse
      val tcpRequest = tcpClientProbe.expectMsgType[TcpRequest]

      client ! DropRequest(exampleRequest)
      expectMsg(Dropped(exampleRequest.id))
      tcpClientProbe.expectMsg(DropTcpRequest(tcpRequest))

      // returned by the supervisor of the TCP client while the client is stopped, this doesn't affect a later lookup
      client ! exampleRequest
      expectMsgType[Udp.Send]
      tcpClientProbe.reply(DropTcpRequest(tcpRequest))
      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)
      expectMsg(exampleResponse)
      // which has not been handed over to the TCP client
      tcpClientProbe.expectNoMessage(100.millis)
    }

    "drop the TCP request of a lookup that is answered over UDP after all" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))
      val truncatedResponse = Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(),
        dnsServerAddress)

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! truncatedResponse
      val tcpRequest = tcpClientProbe.expectMsgType[TcpRequest]

      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)
      expectMsg(exampleResponse)
      tcpClientProbe.expectMsg(DropTcpRequest(tcpRequest))
    }

    "answer a lookup over UDP when the failure of its TCP request is already in the mailbox" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val holdMailbox = "hold mailbox"
      val release = new CountDownLatch(1)

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref

        override protected[pekko] def aroundReceive(receive: Receive, msg: Any): Unit =
          if (msg == holdMailbox) release.await(10, TimeUnit.SECONDS)
          else super.aroundReceive(receive, msg)
      }))
      val truncatedResponse = Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(),
        dnsServerAddress)

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! truncatedResponse
      val tcpRequest = tcpClientProbe.expectMsgType[TcpRequest]

      // the client is held, so that the failure of the TCP request is in its mailbox when it handles the
      // UDP response
      client ! holdMailbox
      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)
      client.tell(TcpRequestFailed(tcpRequest, new RuntimeException("connection closed")), tcpClientProbe.ref)
      release.countDown()

      expectMsg(exampleResponse)
      tcpClientProbe.expectMsg(DropTcpRequest(tcpRequest))
      // the failure finds no lookup to fail
      expectNoMessage(100.millis)

      // and the id can be used again
      client ! exampleRequest
      expectMsgType[Udp.Send]
    }

    "hand over a lookup to the TCP client only once" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))
      val truncatedResponse = Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(),
        dnsServerAddress)

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! truncatedResponse
      client ! truncatedResponse
      tcpClientProbe.expectMsgType[TcpRequest]
      tcpClientProbe.expectNoMessage(100.millis)
    }

    "fail a lookup whose TCP request is returned because the TCP client is stopped" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      client ! exampleRequest

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))

      expectMsgType[Udp.Send]
      client ! Udp.Received(Message(exampleRequest.id, MessageFlags(truncated = true)).write(), dnsServerAddress)
      // the supervisor of the TCP client returns the request while the client is stopped after a failure
      tcpClientProbe.reply(tcpClientProbe.expectMsgType[TcpRequest])
      expectMsgType[Failure]
    }

    "Do not accept duplicate transaction ids" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val goodSenderProbe = TestProbe()
      val badSenderProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))
      val badRequest = Question4(exampleRequest.id, "not." + exampleRequest.name)

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(
        udpExtensionProbe.lastSender,
        Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325)))

      goodSenderProbe.send(client, exampleRequest)

      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]
      udpSend.payload shouldBe exampleRequestMessage.write()

      badSenderProbe.send(client, badRequest)
      badSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      val answer = UdpDnsAnswer(exampleRequest.id, im.Seq(), im.Seq())
      udpSocketProbe.reply(Udp.Received(exampleResponseMessage.write(), dnsServerAddress))
      goodSenderProbe.expectMsg(answer)

      udpSocketProbe.expectNoMessage()
    }

    "Verify original question when processing UDP replies (DNS poisoning)" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val goodSenderProbe = TestProbe()

      val socket = InetSocketAddress.createUnresolved("localhost", 41325)
      val goodRecord = ARecord(exampleRequest.name, CachePolicy.Ttl.never, InetAddress.getLocalHost())

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(udpExtensionProbe.lastSender, Udp.Bound(socket))

      goodSenderProbe.send(client, exampleRequest)

      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]
      udpSend.payload shouldBe exampleRequestMessage.write()

      val flags = MessageFlags(true, authoritativeAnswer = true)
      val badId = exampleRequestMessage.copy(id = 999, flags = flags, answerRecs = im.Seq(goodRecord))
      val badQuestion = exampleRequestMessage.copy(
        flags = flags,
        questions = im.Seq(exampleQuestion.copy(name = "not.com")),
        answerRecs = im.Seq(goodRecord))
      val goodAnswer = exampleRequestMessage.copy(flags = flags, answerRecs = im.Seq(goodRecord))

      udpSocketProbe.reply(Udp.Received(internal.ByteResponse(badId), dnsServerAddress))
      udpSocketProbe.reply(Udp.Received(internal.ByteResponse(badQuestion), dnsServerAddress))
      udpSocketProbe.reply(Udp.Received(internal.ByteResponse(goodAnswer), dnsServerAddress))

      val answer = UdpDnsAnswer(exampleRequest.id, im.Seq(goodRecord), im.Seq())
      goodSenderProbe.expectMsg(answer)

      udpSocketProbe.expectNoMessage()
    }

    "Verify original question when processing DropRequest" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val goodSenderProbe = TestProbe()

      val socket = InetSocketAddress.createUnresolved("localhost", 41325)
      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(udpExtensionProbe.lastSender, Udp.Bound(socket))

      goodSenderProbe.send(client, exampleRequest)

      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]
      udpSend.payload shouldBe exampleRequestMessage.write()

      goodSenderProbe.send(client, DropRequest(exampleRequest.copy(id = 999)))
      goodSenderProbe.expectMsg(Dropped(999))

      // duplicate shows inflight message not deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      goodSenderProbe.send(client, DropRequest(exampleRequest.copy(name = "not.com")))

      // duplicate shows inflight message not deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      goodSenderProbe.send(client, DropRequest(Question6(exampleRequest.id, exampleRequest.name)))

      // duplicate shows inflight message not deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      goodSenderProbe.send(client, DropRequest(exampleRequest))
      goodSenderProbe.expectMsg(Dropped(exampleRequest.id))

      // no duplicate shows inflight message was deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectNoMessage()
    }

    "Ignore DNS responses from unexpected remotes" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val goodSenderProbe = TestProbe()

      val socket = InetSocketAddress.createUnresolved("localhost", 41325)
      val unexpectedAddress = InetSocketAddress.createUnresolved("bar", 53)
      val goodRecord = ARecord(exampleRequest.name, CachePolicy.Ttl.never, InetAddress.getLocalHost())

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(udpExtensionProbe.lastSender, Udp.Bound(socket))

      goodSenderProbe.send(client, exampleRequest)

      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]
      udpSend.payload shouldBe exampleRequestMessage.write()

      val flags = MessageFlags(true, authoritativeAnswer = true)
      val goodAnswer = exampleRequestMessage.copy(flags = flags, answerRecs = im.Seq(goodRecord))

      udpSocketProbe.reply(Udp.Received(internal.ByteResponse(goodAnswer), unexpectedAddress))

      // duplicate shows unexpected remote did not complete or delete the inflight request
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      udpSocketProbe.reply(Udp.Received(internal.ByteResponse(goodAnswer), dnsServerAddress))

      val answer = UdpDnsAnswer(exampleRequest.id, im.Seq(goodRecord), im.Seq())
      goodSenderProbe.expectMsg(answer)
    }

    "Verify original question when processing UDP Failures" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val goodSenderProbe = TestProbe()

      val socket = InetSocketAddress.createUnresolved("localhost", 41325)
      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref

        override def createTcpClient() = tcpClientProbe.ref
      }))

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(udpExtensionProbe.lastSender, Udp.Bound(socket))

      goodSenderProbe.send(client, exampleRequest)

      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]
      udpSend.payload shouldBe exampleRequestMessage.write()

      val badId = exampleRequestMessage.copy(id = 999)
      val badQuestion = exampleRequestMessage.copy(
        questions = im.Seq(exampleQuestion.copy(name = "not.com")))
      val goodQuestion = exampleRequestMessage

      udpSocketProbe.reply(Udp.CommandFailed(Udp.Send(internal.ByteResponse(badId), socket)))

      // duplicate shows inflight message not deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      udpSocketProbe.reply(Udp.CommandFailed(Udp.Send(internal.ByteResponse(badQuestion), socket)))

      // duplicate shows inflight message not deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectMsg(DuplicateId(exampleRequest.id))

      udpSocketProbe.reply(Udp.CommandFailed(Udp.Send(internal.ByteResponse(goodQuestion), socket)))
      goodSenderProbe.expectMsgType[Failure]

      // no duplicate shows inflight message was deleted
      goodSenderProbe.send(client, exampleRequest)
      goodSenderProbe.expectNoMessage()
    }

    "ignore a truncated UDP reply with a mismatched question and still complete via UDP" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref
        override def createTcpClient() = tcpClientProbe.ref
      }))

      client ! exampleRequest
      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))
      expectMsgType[Udp.Send]

      val wrongTruncated = Message(
        exampleRequest.id,
        MessageFlags(answer = true, truncated = true),
        questions = im.Seq(Question("not.pekko.io", RecordType.A, RecordClass.IN)))
      EventFilter.warning(pattern = "Unexpected truncated DNS response id 42.*", occurrences = 1).intercept {
        client ! Udp.Received(wrongTruncated.write(), dnsServerAddress)
      }
      tcpClientProbe.expectNoMessage(100.millis)

      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)
      expectMsg(exampleResponse)
    }

    "ignore late UDP send failure, duplicate truncation, and mismatched TCP answer while TCP fallback is pending" in {
      val udpExtensionProbe = TestProbe()
      val udpSocketProbe = TestProbe()
      val tcpClientProbe = TestProbe()
      val senderProbe = TestProbe()
      val socket = InetSocketAddress.createUnresolved("localhost", 41325)

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref
        override def createTcpClient() = tcpClientProbe.ref
      }))

      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpSocketProbe.send(udpExtensionProbe.lastSender, Udp.Bound(socket))

      senderProbe.send(client, exampleRequest)
      val udpSend = udpSocketProbe.expectMsgType[Udp.Send]

      val truncated = Message(
        exampleRequest.id,
        MessageFlags(answer = true, truncated = true),
        questions = im.Seq(Question("PEKKO.IO", RecordType.A, RecordClass.IN)))
      client ! Udp.Received(truncated.write(), dnsServerAddress)
      tcpClientProbe.expectMsgType[TcpRequest].message shouldBe exampleRequestMessage

      // Repeated truncated reply must not dispatch a second TCP query.
      client ! Udp.Received(truncated.write(), dnsServerAddress)
      // Late UDP send failure must not fail the pending TCP fallback lookup.
      udpSocketProbe.reply(Udp.CommandFailed(udpSend))
      // Mismatched TCP answer must warn and be ignored without failing the requester.
      val wrongTcpAnswer = TcpDnsAnswer(
        exampleRequest.id,
        Nil,
        Nil,
        im.Seq(Question("other.pekko.io", RecordType.A, RecordClass.IN)))
      EventFilter.warning(pattern = "Unexpected TCP DNS response id 42.*", occurrences = 1).intercept {
        tcpClientProbe.send(client, wrongTcpAnswer)
      }

      tcpClientProbe.expectNoMessage(100.millis)
      senderProbe.expectNoMessage(100.millis)

      // Matching TCP answer (case-insensitive ASCII) completes the lookup.
      val matchingTcpAnswer = TcpDnsAnswer(
        exampleRequest.id,
        Nil,
        Nil,
        im.Seq(Question("PeKkO.iO", RecordType.A, RecordClass.IN)))
      tcpClientProbe.send(client, matchingTcpAnswer)
      senderProbe.expectMsg(matchingTcpAnswer)
    }

    "complete a re-issued same-question TCP lookup with a late TCP answer and drop the newer request" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref
        override def createTcpClient() = tcpClientProbe.ref
      }))
      val truncatedResponse = Udp.Received(
        Message(exampleRequest.id, MessageFlags(truncated = true), questions = im.Seq(exampleQuestion)).write(),
        dnsServerAddress)

      client ! exampleRequest
      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))
      expectMsgType[Udp.Send]

      client ! truncatedResponse
      val firstAttempt = tcpClientProbe.expectMsgType[TcpRequest]

      // First lookup times out and is dropped while its TCP answer is already in flight.
      client ! DropRequest(exampleRequest)
      expectMsg(Dropped(exampleRequest.id))
      tcpClientProbe.expectMsg(DropTcpRequest(firstAttempt))

      // A later lookup reuses the same id for the same question and also falls back to TCP.
      client ! exampleRequest
      expectMsgType[Udp.Send]
      client ! truncatedResponse
      val secondAttempt = tcpClientProbe.expectMsgType[TcpRequest]
      secondAttempt.attempt should not be firstAttempt.attempt

      // If the late TCP answer reached `TcpDnsClient` before `secondAttempt` did, completing the
      // newer lookup must still send `DropTcpRequest(secondAttempt)` so it is not left pending.
      tcpClientProbe.send(client, exampleTcpResponse)
      expectMsg(exampleTcpResponse)
      tcpClientProbe.expectMsg(DropTcpRequest(secondAttempt))

      tcpClientProbe.reply(TcpRequestFailed(secondAttempt, new RuntimeException("late close")))
      expectNoMessage(100.millis)
    }

    "discard an unsolicited TCP answer for a lookup that has not fallen back to TCP" in {
      val udpExtensionProbe = TestProbe()
      val tcpClientProbe = TestProbe()

      val client = system.actorOf(Props(new DnsClient(dnsServerAddress) {
        override val udp = udpExtensionProbe.ref
        override def createTcpClient() = tcpClientProbe.ref
      }))

      client ! exampleRequest
      udpExtensionProbe.expectMsgType[Udp.Bind]
      udpExtensionProbe.lastSender ! Udp.Bound(InetSocketAddress.createUnresolved("localhost", 41325))
      expectMsgType[Udp.Send]

      tcpClientProbe.send(client, exampleTcpResponse)
      expectNoMessage(100.millis)

      client ! Udp.Received(exampleResponseMessage.write(), dnsServerAddress)
      expectMsg(exampleResponse)
    }
  }
}

/**
 * The main code only knows how to write the questions not the responses, ByteResponse
 * implements just enough of the writing logic that the main code can parse the answers
 * messages used in tests.
 *
 * Message is only available to the internal package.
 */
package internal {

  import org.apache.pekko.io.dns.ResourceRecord
  import org.apache.pekko.util.{ ByteString, ByteStringBuilder }

  object ByteResponse {

    def apply(msg: Message): ByteString = {
      val ret = ByteString.newBuilder
      write(msg, ret)
      ret.result()
    }

    def write(msg: Message, ret: ByteStringBuilder): Unit = {
      ret
        .putShort(msg.id)
        .putShort(msg.flags.flags)
        .putShort(msg.questions.size)
        .putShort(msg.answerRecs.size)
        .putShort(0)
        .putShort(0)

      msg.questions.foreach(_.write(ret))
      msg.answerRecs.foreach(write(_, ret))
    }

    def write(msg: ResourceRecord, ret: ByteStringBuilder): Unit = {
      msg match {
        case ARecord(name, ttl, ip) =>
          DomainName.write(ret, name)
          ret.putShort(RecordType.A.code)
          ret.putShort(RecordClass.IN.code)
          ret.putInt(ttl.value.toSeconds.toInt)
          ret.putShort(4)
          ret.putBytes(ip.getAddress, 0, 4)
        case _ =>
          throw new IllegalStateException(s"Tests cannot write messages of type ${msg.getClass}")
      }
    }
  }
}
