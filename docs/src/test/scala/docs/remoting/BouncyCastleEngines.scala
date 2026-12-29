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

package docs.remoting

// #bouncy-castle
import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyStore
import java.security.Provider
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory

import scala.jdk.CollectionConverters._

import com.typesafe.config.Config
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.BCSSLEngine
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider

/**
 * TLS 1.3 engines of the Bouncy Castle provider (BCJSSE), for a hybrid ML-KEM key exchange.
 *
 * Reads `key-store`, `key-store-password`, `key-password`, `trust-store`, `trust-store-password`,
 * `named-groups`, `require-mutual-authentication` and `hostname-verification` from the given
 * config, with the meaning they have for the `ConfigSSLEngineProvider` of Pekko.
 */
final class BouncyCastleEngines(config: Config) {
  // The providers are passed to the factories below, they are not registered with
  // java.security.Security.
  private val provider: Provider = new BouncyCastleJsseProvider(new BouncyCastleProvider)

  private val namedGroups: Array[String] = config.getStringList("named-groups").asScala.toArray
  private val requireMutualAuthentication = config.getBoolean("require-mutual-authentication")
  private val hostnameVerification = config.getBoolean("hostname-verification")

  private val sslContext: SSLContext = {
    // Use the key managers of Bouncy Castle: with those of the JDK's provider, handshakes fail
    // for EC keys.
    val keyManagerFactory = KeyManagerFactory.getInstance("PKIX", provider)
    keyManagerFactory.init(
      loadKeyStore(config.getString("key-store"), config.getString("key-store-password")),
      config.getString("key-password").toCharArray)
    val trustManagerFactory = TrustManagerFactory.getInstance("PKIX", provider)
    trustManagerFactory.init(loadKeyStore(config.getString("trust-store"), config.getString("trust-store-password")))

    val context = SSLContext.getInstance("TLSv1.3", provider)
    context.init(keyManagerFactory.getKeyManagers, trustManagerFactory.getTrustManagers, null)
    context
  }

  private def loadKeyStore(file: String, password: String): KeyStore = {
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType)
    val in = Files.newInputStream(Paths.get(file))
    try keyStore.load(in, password.toCharArray)
    finally in.close()
    keyStore
  }

  def serverEngine(): SSLEngine = {
    val engine = sslContext.createSSLEngine()
    engine.setUseClientMode(false)
    // the peer has to present a certificate that the trust store accepts, do not leave this out
    engine.setNeedClientAuth(requireMutualAuthentication)
    // select the group by the order of named-groups, by default Bouncy Castle follows the
    // order of the peer
    configure(engine, useNamedGroupsOrder = true)
  }

  def clientEngine(hostname: String, port: Int): SSLEngine = {
    val engine = sslContext.createSSLEngine(hostname, port)
    engine.setUseClientMode(true)
    if (hostnameVerification) {
      val params = engine.getSSLParameters
      params.setEndpointIdentificationAlgorithm("HTTPS")
      engine.setSSLParameters(params)
    }
    configure(engine, useNamedGroupsOrder = false)
  }

  /** A client engine that does not know the host name of the peer, and so cannot verify it. */
  def clientEngine(): SSLEngine = {
    val engine = sslContext.createSSLEngine()
    engine.setUseClientMode(true)
    configure(engine, useNamedGroupsOrder = false)
  }

  private def configure(engine: SSLEngine, useNamedGroupsOrder: Boolean): SSLEngine = {
    // the hybrid ML-KEM groups are only defined for TLS 1.3
    engine.setEnabledProtocols(Array("TLSv1.3"))
    // an empty list keeps the default groups of Bouncy Castle
    if (namedGroups.nonEmpty) {
      val bcEngine = engine.asInstanceOf[BCSSLEngine]
      val params = bcEngine.getParameters
      params.setNamedGroups(namedGroups)
      params.setUseNamedGroupsOrder(useNamedGroupsOrder)
      bcEngine.setParameters(params)
    }
    engine
  }
}
// #bouncy-castle
