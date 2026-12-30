/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.io

import java.nio.ByteBuffer
import javax.net.ssl.{ SSLContext, SSLEngine, SSLEngineResult }
import javax.net.ssl.SSLEngineResult.HandshakeStatus._

import scala.annotation.tailrec
import scala.concurrent.duration._
import scala.util.Success

import org.apache.pekko
import pekko.stream.Attributes
import pekko.stream.IgnoreComplete
import pekko.stream.TLSProtocol._
import pekko.stream.impl.io.{ TlsGraphStage, TlsModule }
import pekko.stream.scaladsl._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.WithLogCapturing
import pekko.util.ByteString

class TlsSessionTransitionSpec extends StreamSpec(TlsSpec.configOverrides) with WithLogCapturing {

  private val FirstCipher = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
  private val SecondCipher = "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"

  private def clientEngine(context: SSLContext, ciphers: String*): SSLEngine = {
    // The peer address is the key of the client session cache. Nothing connects to it.
    val engine = context.createSSLEngine("session-transition.example", 443)
    engine.setUseClientMode(true)
    engine.setEnabledCipherSuites(ciphers.toArray)
    engine
  }

  private def serverEngine(context: SSLContext, cipher: String): SSLEngine = {
    val engine = context.createSSLEngine()
    engine.setUseClientMode(false)
    engine.setEnabledCipherSuites(Array(cipher))
    engine
  }

  /** Drives a plain `SSLEngine` by hand, so that the test decides how its records are grouped. */
  private final class Peer(val engine: SSLEngine) {
    private val appIn = ByteBuffer.allocate(engine.getSession.getApplicationBufferSize * 2)

    def wrap(plaintext: ByteString = ByteString.empty): ByteString = {
      val packet = ByteBuffer.allocate(engine.getSession.getPacketBufferSize)
      engine.wrap(plaintext.asByteBuffer, packet).getStatus shouldBe SSLEngineResult.Status.OK
      packet.flip()
      ByteString(packet)
    }

    /** Handshake output up to the point where the engine needs input or is done. */
    @tailrec def flight(acc: ByteString = ByteString.empty): ByteString =
      engine.getHandshakeStatus match {
        case NEED_WRAP => flight(acc ++ wrap())
        case NEED_TASK =>
          engine.getDelegatedTask match {
            case null =>
            case task => task.run()
          }
          flight(acc)
        case _ => acc
      }

    def unwrap(ciphertext: ByteString): ByteString = {
      val netIn = ByteBuffer.wrap(ciphertext.toArray)
      while (netIn.hasRemaining) {
        val result = engine.unwrap(netIn, appIn)
        result.getStatus shouldBe SSLEngineResult.Status.OK
        while (engine.getHandshakeStatus == NEED_TASK) engine.getDelegatedTask match {
          case null =>
          case task => task.run()
        }
      }
      appIn.flip()
      val plaintext = ByteString(appIn)
      appIn.clear()
      plaintext
    }
  }

  private def fullHandshake(client: Peer, server: Peer): Unit = {
    client.engine.beginHandshake()
    server.engine.beginHandshake()
    @tailrec def exchange(from: Peer, to: Peer): Unit = {
      val records = from.flight()
      if (records.nonEmpty) {
        to.unwrap(records) shouldBe ByteString.empty
        exchange(to, from)
      }
    }
    exchange(client, server)
    client.engine.getHandshakeStatus shouldBe NOT_HANDSHAKING
    server.engine.getHandshakeStatus shouldBe NOT_HANDSHAKING
  }

  for (useLegacyActor <- List(true, false)) {
    s"The TLS ${if (useLegacyActor) "actor" else "graph stage"}" must {

      "attach the previous session to data received with the handshake that replaces it" in {
        val context = TlsSpec.initSslContext("TLSv1.2")
        // `NegotiateNewSession` invalidates the current session, which would also forget the address it was cached
        // for. A single slot lets the other session below take over the address first.
        context.getClientSessionContext.setSessionCacheSize(1)
        val createEngine = () => clientEngine(context, FirstCipher, SecondCipher)
        val tls =
          if (useLegacyActor)
            BidiFlow.fromGraph(TlsModule(Attributes.none, createEngine, _ => Success(()), IgnoreComplete))
          else
            BidiFlow
              .fromGraph(new TlsGraphStage(createEngine, _ => Success(()), IgnoreComplete))
              .withAttributes(TlsGraphStage.StreamTlsAttributes)

        val (((plainIn, cipherIn), cipherOut), plainOut) =
          TestSource[SslTlsOutbound]()
            .viaMat(tls.joinMat(Flow.fromSinkAndSourceMat(TestSink[ByteString](), TestSource[ByteString]())(
              (sink, source) => (source, sink)))(Keep.right))(Keep.both)
            .toMat(TestSink[SslTlsInbound]())(Keep.both)
            .mapMaterializedValue { case ((in, (source, sink)), out) => (((in, source), sink), out) }
            .run()

        within(10.seconds) {
          val server = new Peer(serverEngine(context, FirstCipher))
          server.engine.beginHandshake()
          plainOut.request(1)

          @tailrec def handshake(): Unit = {
            server.unwrap(cipherOut.requestNext()) shouldBe ByteString.empty
            val records = server.flight()
            if (records.nonEmpty) cipherIn.sendNext(records)
            if (server.engine.getHandshakeStatus != NOT_HANDSHAKING) handshake()
          }
          handshake()
          server.engine.setEnabledCipherSuites(Array(SecondCipher))

          cipherIn.sendNext(server.wrap(ByteString("first")))
          val SessionBytes(first, bytes) = plainOut.expectNext(): @unchecked
          bytes shouldBe ByteString("first")
          first.getCipherSuite shouldBe FirstCipher

          // Cache a different session that the renegotiation can resume. An abbreviated handshake ends with a write
          // of the client, so the data in front of the server's records is still undelivered when it completes.
          fullHandshake(
            new Peer(clientEngine(context, SecondCipher)),
            new Peer(serverEngine(context, SecondCipher)))

          val inFlight = server.wrap(ByteString("previous"))
          plainIn.sendNext(NegotiateNewSession)
          server.unwrap(cipherOut.requestNext()) shouldBe ByteString.empty

          plainOut.request(1)
          cipherIn.sendNext(inFlight ++ server.flight())
          server.engine.getHandshakeStatus shouldBe NEED_UNWRAP
          handshake()
          cipherIn.sendNext(server.wrap(ByteString("next")))

          val SessionBytes(previous, previousBytes) = plainOut.expectNext(): @unchecked
          previousBytes shouldBe ByteString("previous")
          plainOut.expectNoMessage(100.millis)
          val SessionBytes(next, nextBytes) = plainOut.requestNext(): @unchecked
          nextBytes shouldBe ByteString("next")
          withClue("The peer must have resumed the other session: ") {
            next.getCipherSuite shouldBe SecondCipher
          }
          previous.getCipherSuite shouldBe FirstCipher
          (previous should be).theSameInstanceAs(first)
        }
        cipherIn.sendComplete()
        plainIn.sendComplete()
      }
    }
  }
}
