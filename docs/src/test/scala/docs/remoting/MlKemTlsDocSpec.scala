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

import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException

import org.apache.pekko
import pekko.actor.ActorIdentity
import pekko.actor.ActorSystem
import pekko.actor.BootstrapSetup
import pekko.actor.ExtendedActorSystem
import pekko.actor.Identify
import pekko.actor.RootActorPath
import pekko.actor.setup.ActorSystemSetup
import pekko.event.Logging
import pekko.remote.artery.tcp.ConfigSSLEngineProvider
import pekko.remote.artery.tcp.NamedGroupsSpec
import pekko.remote.artery.tcp.NamedGroupsSpec.Engines
import pekko.remote.artery.tcp.SSLEngineProviderSetup
import pekko.testkit.PekkoSpec
import pekko.testkit.PekkoSpec.resourcePath
import pekko.testkit.TestActors
import pekko.testkit.TestProbe

import org.conscrypt.Conscrypt

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object MlKemTlsDocSpec {
  val MlKemGroups: Seq[String] = Seq("X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024")
  val ClassicalGroups: Seq[String] = Seq("x25519", "secp256r1", "secp384r1")
  val PreferMlKemGroups: Seq[String] = MlKemGroups ++ ClassicalGroups

  private val password = "kLnCu3rboe"

  /** Whether conscrypt-openjdk-uber has a native library for the platform of this test run. */
  def conscryptHasNativeLibrary: Boolean = {
    val os = System.getProperty("os.name").toLowerCase
    val arch = System.getProperty("os.arch").toLowerCase
    val x86_64 = arch == "amd64" || arch == "x86_64"
    val aarch64 = arch == "aarch64"
    if (os.contains("linux") || os.contains("mac")) x86_64 || aarch64
    else if (os.contains("windows")) x86_64
    else false
  }

  private def path(file: String): String = file.replace('\\', '/')

  // a trust store with the CA of the node certificate, the examples read key stores from files
  private lazy val trustStore: String = {
    val in = Files.newInputStream(Paths.get(resourcePath("ssl/exampleca.crt")))
    val certificate =
      try CertificateFactory.getInstance("X.509").generateCertificate(in)
      finally in.close()
    val keyStore = KeyStore.getInstance("PKCS12")
    keyStore.load(null, null)
    keyStore.setCertificateEntry("exampleca", certificate)
    val file = Files.createTempFile("MlKemTlsDocSpec-truststore", ".p12")
    file.toFile.deleteOnExit()
    val out = Files.newOutputStream(file)
    try keyStore.store(out, password.toCharArray)
    finally out.close()
    path(file.toString)
  }

  /** The settings that the examples read, for a node with the given named groups. */
  def tlsSettings(namedGroups: Seq[String]): String =
    s"""
      key-store = "${path(resourcePath("ssl/node.example.com.p12"))}"
      key-store-password = "$password"
      key-password = "$password"
      trust-store = "$trustStore"
      trust-store-password = "$password"
      ${NamedGroupsSpec.namedGroupsSetting(namedGroups)}
    """

  def arteryConfig(sslEngineProvider: String, namedGroups: Seq[String]): Config =
    ConfigFactory.parseString(s"""
      pekko.actor.provider = remote
      pekko.remote.warn-about-direct-use = off
      pekko.remote.artery {
        transport = tls-tcp
        canonical.hostname = localhost
        canonical.port = 0
        ssl.ssl-engine-provider = "$sslEngineProvider"
        ssl.config-ssl-engine {
          ${tlsSettings(namedGroups)}
        }
      }
      """)

  def classicConfig(sslEngineProvider: String, namedGroups: Seq[String]): Config =
    ConfigFactory.parseString(s"""
      pekko.actor.provider = remote
      pekko.remote.warn-about-direct-use = off
      pekko.remote.artery.enabled = off
      pekko.remote.classic.enabled-transports = ["pekko.remote.classic.netty.ssl"]
      pekko.remote.classic.netty.ssl {
        hostname = localhost
        port = 0
        ssl-engine-provider = "$sslEngineProvider"
        security {
          ${tlsSettings(namedGroups)}
        }
      }
      """)

  /** For the Java test: an Artery node that only allows the ML-KEM groups. */
  def arteryConfigRequiringMlKem: Config =
    arteryConfig(classOf[ConfigSSLEngineProvider].getName, MlKemGroups)

  /** Sends a message from a node with the first config to a node with the second one, and back. */
  def roundTrip(nodeA: ActorSystem, nodeB: ActorSystem): Unit = {
    nodeB.actorOf(TestActors.echoActorProps, "echo")
    val addressB = nodeB.asInstanceOf[ExtendedActorSystem].provider.getDefaultAddress
    val probe = TestProbe()(nodeA)
    nodeA.actorSelection(RootActorPath(addressB) / "user" / "echo").tell(Identify("echo"), probe.ref)
    val echo = probe.expectMsgType[ActorIdentity].ref.get
    echo.tell("ping", probe.ref)
    probe.expectMsg("ping")
  }
}

class MlKemTlsDocSpec extends PekkoSpec {
  import MlKemTlsDocSpec._

  private def enginesConfig(namedGroups: Seq[String]): Config =
    ConfigFactory
      .parseString(tlsSettings(namedGroups))
      .withFallback(system.settings.config.getConfig("pekko.remote.artery.ssl.config-ssl-engine"))

  private def engines(client: () => SSLEngine, server: () => SSLEngine): Engines = Engines(client, server)

  /** The Scala and the Java variant of the examples. */
  private final class Examples(
      val language: String,
      val bouncyCastle: Seq[String] => Engines,
      val conscrypt: () => Engines,
      val bouncyCastleArtery: String,
      val bouncyCastleClassic: String,
      val conscryptArtery: String,
      val conscryptClassic: String)

  private val scalaExamples = new Examples(
    "Scala",
    groups => {
      val example = new BouncyCastleEngines(enginesConfig(groups))
      engines(() => example.clientEngine("localhost", 17355), () => example.serverEngine())
    },
    () => {
      val example = new ConscryptEngines(enginesConfig(Nil))
      engines(() => example.clientEngine("localhost", 17355), () => example.serverEngine())
    },
    classOf[BouncyCastleSSLEngineProvider].getName,
    classOf[BouncyCastleClassicSSLEngineProvider].getName,
    classOf[ConscryptSSLEngineProvider].getName,
    classOf[ConscryptClassicSSLEngineProvider].getName)

  private val javaExamples = new Examples(
    "Java",
    groups => {
      val example = new jdocs.remoting.BouncyCastleEngines(enginesConfig(groups))
      engines(() => example.clientEngine("localhost", 17355), () => example.serverEngine())
    },
    () => {
      val example = new jdocs.remoting.ConscryptEngines(enginesConfig(Nil))
      engines(() => example.clientEngine("localhost", 17355), () => example.serverEngine())
    },
    classOf[jdocs.remoting.BouncyCastleSSLEngineProvider].getName,
    classOf[jdocs.remoting.BouncyCastleClassicSSLEngineProvider].getName,
    classOf[jdocs.remoting.ConscryptSSLEngineProvider].getName,
    classOf[jdocs.remoting.ConscryptClassicSSLEngineProvider].getName)

  /** The provider of the JDK with the same certificates, as a node that was not changed. */
  private def jdkProvider(): Engines = {
    val provider = new ConfigSSLEngineProvider(
      enginesConfig(Nil),
      Logging.withMarker(system, classOf[MlKemTlsDocSpec].getName))
    engines(
      () => provider.createClientSSLEngine("localhost", 17355),
      () => provider.createServerSSLEngine("localhost", 17355))
  }

  /** Completes the handshake and returns the client engine. */
  private def handshake(client: Engines, server: Engines): SSLEngine = {
    val clientEngine = client.client()
    NamedGroupsSpec.handshake(clientEngine, server.server())
    clientEngine.getSession.getProtocol should ===("TLSv1.3")
    clientEngine
  }

  // Conscrypt reports the group of a connection, Bouncy Castle and the JDK do not
  private def negotiatedGroup(conscryptClient: Engines, server: Engines): String =
    Conscrypt.getGroupName(handshake(conscryptClient, server)).toLowerCase

  /**
   * For the cases that need Conscrypt, also as the peer that reports the negotiated group.
   * Conscrypt is native code: where its artifact has no library for the platform these cases
   * are cancelled, on the platforms that it has one for they must run.
   */
  private def requireConscrypt(): Unit =
    if (!Conscrypt.isAvailable) {
      if (conscryptHasNativeLibrary)
        fail("Conscrypt could not load its native library on a platform that its artifact supports")
      else
        cancel("Conscrypt has no native library for this platform")
    }

  private def withNodes(configA: Config, configB: Config)(test: (ActorSystem, ActorSystem) => Unit): Unit = {
    val nodeA = ActorSystem("nodeA", configA)
    val nodeB = ActorSystem("nodeB", configB)
    try test(nodeA, nodeB)
    finally {
      shutdown(nodeA)
      shutdown(nodeB)
    }
  }

  Seq(scalaExamples, javaExamples).foreach { examples =>
    import examples._

    s"The Bouncy Castle example ($language)" must {

      MlKemGroups.foreach { group =>
        s"complete a TLS 1.3 handshake with $group" in {
          handshake(bouncyCastle(Seq(group)), bouncyCastle(Seq(group)))
        }
      }

      "refuse a peer without ML-KEM groups when it only allows ML-KEM groups" in {
        intercept[SSLException] {
          handshake(bouncyCastle(MlKemGroups), bouncyCastle(ClassicalGroups))
        }
        intercept[SSLException] {
          handshake(bouncyCastle(ClassicalGroups), bouncyCastle(MlKemGroups))
        }
      }

      "accept a peer without ML-KEM groups when it prefers ML-KEM groups" in {
        handshake(bouncyCastle(PreferMlKemGroups), bouncyCastle(ClassicalGroups))
        handshake(bouncyCastle(ClassicalGroups), bouncyCastle(PreferMlKemGroups))
      }

      "interoperate with a node that uses the provider of the JDK when it prefers ML-KEM groups" in {
        handshake(bouncyCastle(PreferMlKemGroups), jdkProvider())
        handshake(jdkProvider(), bouncyCastle(PreferMlKemGroups))
      }

      "negotiate X25519MLKEM768 with a peer that supports it" in {
        requireConscrypt()
        negotiatedGroup(conscrypt(), bouncyCastle(PreferMlKemGroups)) should ===("x25519mlkem768")
      }

      "select the group by its own order when it accepts a connection" in {
        requireConscrypt()
        // the Conscrypt client prefers X25519MLKEM768
        negotiatedGroup(conscrypt(), bouncyCastle(Seq("x25519", "X25519MLKEM768"))) should ===("x25519")
      }

      "require a certificate from the connecting peer" in {
        bouncyCastle(MlKemGroups).server().getNeedClientAuth should ===(true)
      }

      "deliver messages with Artery" in {
        val config = arteryConfig(bouncyCastleArtery, MlKemGroups)
        withNodes(config, config)(roundTrip)
      }

      "deliver messages with classic remoting" in {
        val config = classicConfig(bouncyCastleClassic, MlKemGroups)
        withNodes(config, config)(roundTrip)
      }
    }

    s"The Conscrypt example ($language)" must {

      "negotiate X25519MLKEM768 by default" in {
        requireConscrypt()
        negotiatedGroup(conscrypt(), conscrypt()) should ===("x25519mlkem768")
      }

      "interoperate with a Bouncy Castle peer that only allows ML-KEM groups" in {
        requireConscrypt()
        handshake(conscrypt(), bouncyCastle(MlKemGroups))
        handshake(bouncyCastle(MlKemGroups), conscrypt())
      }

      "interoperate with a node that uses the provider of the JDK" in {
        requireConscrypt()
        handshake(conscrypt(), jdkProvider())
        handshake(jdkProvider(), conscrypt())
      }

      "require a certificate from the connecting peer" in {
        requireConscrypt()
        conscrypt().server().getNeedClientAuth should ===(true)
      }

      "deliver messages with Artery" in {
        requireConscrypt()
        val config = arteryConfig(conscryptArtery, Nil)
        withNodes(config, config)(roundTrip)
      }

      "deliver messages with Artery to a Bouncy Castle node that only allows ML-KEM groups" in {
        requireConscrypt()
        withNodes(arteryConfig(conscryptArtery, Nil), arteryConfig(bouncyCastleArtery, MlKemGroups))(roundTrip)
      }

      "deliver messages with classic remoting" in {
        requireConscrypt()
        val config = classicConfig(conscryptClassic, Nil)
        withNodes(config, config)(roundTrip)
      }

      "deliver messages with classic remoting to a Bouncy Castle node that only allows ML-KEM groups" in {
        requireConscrypt()
        withNodes(classicConfig(conscryptClassic, Nil), classicConfig(bouncyCastleClassic, MlKemGroups))(roundTrip)
      }
    }
  }

  "The examples" must {

    "be usable with SSLEngineProviderSetup" in {
      val config = arteryConfigRequiringMlKem
      // #bouncy-castle-setup
      val setup = ActorSystemSetup(
        BootstrapSetup(config),
        SSLEngineProviderSetup(system => new BouncyCastleSSLEngineProvider(system)))
      val nodeA = ActorSystem("nodeA", setup)
      // #bouncy-castle-setup
      val nodeB = ActorSystem("nodeB", arteryConfig(classOf[BouncyCastleSSLEngineProvider].getName, MlKemGroups))
      try roundTrip(nodeA, nodeB)
      finally {
        shutdown(nodeA)
        shutdown(nodeB)
      }
    }

    "not register a provider with java.security.Security" in {
      Security.getProvider("BC") should ===(null)
      Security.getProvider("BCJSSE") should ===(null)
      Security.getProvider("Conscrypt") should ===(null)
    }
  }
}
