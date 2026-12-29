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

import java.security.KeyStore
import java.security.Provider
import javax.net.ssl.{ KeyManagerFactory, SSLContext, SSLEngine, SSLException, TrustManagerFactory }

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Success

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.io.TlsGraphStage
import pekko.stream.scaladsl._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit.TestDuration
import pekko.util.ByteString

import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider

/**
 * [[TlsGraphStage]] with the `SSLEngine` of Bouncy Castle (BCJSSE), which reports some local
 * handshake failures from `wrap` after a `CLOSED` result from `unwrap` instead of from `unwrap`.
 */
class TlsGraphStageBouncyCastleSpec extends StreamSpec(TlsSpec.configOverrides) {

  // The providers are passed to the factories below, they are not registered with java.security.Security.
  private val provider: Provider = new BouncyCastleJsseProvider(new BouncyCastleProvider)

  private def loadKeyStore(resource: String): KeyStore = {
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType)
    val in = getClass.getResourceAsStream(resource)
    try keyStore.load(in, "changeme".toCharArray)
    finally if (in ne null) in.close()
    keyStore
  }

  private lazy val sslContext: SSLContext = {
    val keyManagerFactory = KeyManagerFactory.getInstance("PKIX", provider)
    keyManagerFactory.init(loadKeyStore("/keystore"), "changeme".toCharArray)
    val trustManagerFactory = TrustManagerFactory.getInstance("PKIX", provider)
    trustManagerFactory.init(loadKeyStore("/truststore"))
    val context = SSLContext.getInstance("TLSv1.3", provider)
    context.init(keyManagerFactory.getKeyManagers, trustManagerFactory.getTrustManagers, null)
    context
  }

  private def clientEngine(verifyHostName: Boolean): SSLEngine = {
    val engine = sslContext.createSSLEngine("pekko-remote", 443)
    engine.setUseClientMode(true)
    engine.setEnabledProtocols(Array("TLSv1.3"))
    if (verifyHostName) {
      val params = engine.getSSLParameters
      params.setEndpointIdentificationAlgorithm("HTTPS")
      engine.setSSLParameters(params)
    }
    engine
  }

  private def serverEngine(): SSLEngine = {
    val engine = sslContext.createSSLEngine()
    engine.setUseClientMode(false)
    engine.setEnabledProtocols(Array("TLSv1.3"))
    engine
  }

  private def tls(
      createSSLEngine: () => SSLEngine): BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] =
    BidiFlow
      .fromGraph(new TlsGraphStage(createSSLEngine, _ => Success(()), EagerClose))
      .addAttributes(TlsGraphStage.StreamTlsAttributes)

  private def run(verifyHostName: Boolean): Future[Done] = {
    val echo = Flow[SslTlsInbound].map {
      case SessionTruncated   => SendBytes(ByteString.empty)
      case SessionBytes(_, b) => SendBytes(b)
    }
    Source
      .single(SendBytes(ByteString("hello")))
      .via(tls(() => clientEngine(verifyHostName)).atop(tls(() => serverEngine()).reversed).join(echo))
      .runWith(Sink.ignore)
  }

  "TlsGraphStage with the Bouncy Castle SSLEngine" must {

    "complete when it accepts the certificate" in assertAllStagesStopped {
      Await.result(run(verifyHostName = false), 10.seconds.dilated)
    }

    "fail the plaintext output when it rejects the certificate" in assertAllStagesStopped {
      // The test certificate has no subject alternative name, and Bouncy Castle does not fall back to
      // its common name. Bouncy Castle returns CLOSED from the unwrap that rejects the certificate and
      // throws from the next wrap.
      val failure = intercept[SSLException] {
        Await.result(run(verifyHostName = true), 10.seconds.dilated)
      }
      Iterator.iterate[Throwable](failure)(_.getCause).takeWhile(_ ne null).map(_.toString).mkString(" / ") should
      include("certificate_unknown")
    }
  }
}
