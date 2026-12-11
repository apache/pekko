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

package org.apache.pekko.remote.artery
package tcp

import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLException
import javax.net.ssl.SSLParameters

import scala.annotation.nowarn

import org.apache.pekko
import pekko.ConfigurationException
import pekko.actor.{ ActorIdentity, ActorSystem, ExtendedActorSystem, Identify, RootActorPath }
import pekko.event.Logging
import pekko.remote.artery.tcp.ssl.NamedGroupsSupport
import pekko.remote.artery.tcp.ssl.RotatingKeysSSLEngineProvider
import pekko.remote.transport.netty.{ ConfigSSLEngineProvider => ClassicConfigSSLEngineProvider }
import pekko.remote.transport.netty.SSLSettings
import pekko.testkit.ImplicitSender
import pekko.testkit.PekkoSpec
import pekko.testkit.PekkoSpec._
import pekko.testkit.TestActors

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object NamedGroupsSpec {
  val MlKemGroup = "X25519MLKEM768"

  /** The client and the server engine of a provider. */
  final case class Engines(client: () => SSLEngine, server: () => SSLEngine)

  private def quoted(value: String): String = s""""$value""""

  /** The `named-groups` setting with the given groups, as HOCON. */
  def namedGroupsSetting(namedGroups: Seq[String]): String =
    namedGroups.map(quoted).mkString("named-groups = [", ", ", "]")

  /**
   * Groups for tests that start a node. `SSLParameters.setNamedGroups` needs JDK 20 or later,
   * a node with named-groups set does not start before that.
   */
  def namedGroupsForRuntime: Seq[String] =
    if (NamedGroupsSupport.isSupported) Seq("secp384r1") else Nil

  // SSLParameters.getNamedGroups was added in JDK 20, like setNamedGroups. It returns null when
  // the provider does not tell its groups, which is not the same as the Java API being absent.
  def namedGroupsOf(params: SSLParameters): List[String] =
    Option(classOf[SSLParameters].getMethod("getNamedGroups").invoke(params).asInstanceOf[Array[String]])
      .fold(List.empty[String])(_.toList)

  /** Whether the TLS implementation of the Java runtime supports the hybrid ML-KEM group. */
  def runtimeSupportsMlKem: Boolean =
    NamedGroupsSupport.isSupported &&
    namedGroupsOf(SSLContext.getDefault.getSupportedSSLParameters).contains(MlKemGroup)

  /**
   * Runs the TLS handshake of the two engines in memory. Throws the `SSLException` of the
   * engine that refuses the handshake.
   */
  def handshake(client: SSLEngine, server: SSLEngine): Unit = {
    val empty = ByteBuffer.allocate(0)
    val clientToServer = ByteBuffer.allocate(256 * 1024)
    val serverToClient = ByteBuffer.allocate(256 * 1024)
    val discarded = ByteBuffer.allocate(256 * 1024)

    def isDone(engine: SSLEngine): Boolean = engine.getHandshakeStatus match {
      case HandshakeStatus.NOT_HANDSHAKING | HandshakeStatus.FINISHED => true
      case _                                                          => false
    }

    def step(engine: SSLEngine, out: ByteBuffer, in: ByteBuffer): Unit = engine.getHandshakeStatus match {
      case HandshakeStatus.NEED_WRAP =>
        engine.wrap(empty, out)
      case HandshakeStatus.NEED_UNWRAP =>
        in.flip()
        if (in.hasRemaining) engine.unwrap(in, discarded)
        in.compact()
        discarded.clear()
      case HandshakeStatus.NEED_TASK =>
        var task = engine.getDelegatedTask
        while (task ne null) {
          task.run()
          task = engine.getDelegatedTask
        }
      case _ =>
    }

    client.beginHandshake()
    server.beginHandshake()
    var steps = 0
    while (!(isDone(client) && isDone(server))) {
      steps += 1
      if (steps > 1000) throw new IllegalStateException("TLS handshake did not complete")
      step(client, clientToServer, serverToClient)
      step(server, serverToClient, clientToServer)
    }
  }
}

@nowarn("msg=deprecated")
class NamedGroupsSpec extends PekkoSpec(ArterySpecSupport.tlsConfig) {
  import NamedGroupsSpec._

  private val markerLog = Logging.withMarker(system, classOf[NamedGroupsSpec].getName)

  private val host = "localhost"
  private val port = 17355

  private def groupsConfig(namedGroups: Seq[String]): Config =
    ConfigFactory.parseString(namedGroupsSetting(namedGroups))

  private def configProvider(namedGroups: Seq[String]): Engines = {
    val provider = new ConfigSSLEngineProvider(
      groupsConfig(namedGroups).withFallback(
        system.settings.config.getConfig("pekko.remote.artery.ssl.config-ssl-engine")),
      markerLog)
    Engines(() => provider.createClientSSLEngine(host, port), () => provider.createServerSSLEngine(host, port))
  }

  private def rotatingProvider(namedGroups: Seq[String]): Engines = {
    val provider = new RotatingKeysSSLEngineProvider(
      groupsConfig(namedGroups)
        .withFallback(ConfigFactory.parseString(s"""
          key-file = "${resourcePath("ssl/node.example.com.pem")}"
          cert-file = "${resourcePath("ssl/node.example.com.crt")}"
          ca-cert-file = "${resourcePath("ssl/exampleca.crt")}"
          """))
        .withFallback(system.settings.config.getConfig("pekko.remote.artery.ssl.rotating-keys-engine")),
      markerLog)
    Engines(() => provider.createClientSSLEngine(host, port), () => provider.createServerSSLEngine(host, port))
  }

  private def classicProvider(namedGroups: Seq[String]): Engines = {
    val provider = new ClassicConfigSSLEngineProvider(
      markerLog,
      new SSLSettings(
        groupsConfig(namedGroups)
          .withFallback(ConfigFactory.parseString(s"""
            key-store = "${resourcePath("keystore")}"
            trust-store = "${resourcePath("truststore")}"
            """))
          .withFallback(system.settings.config.getConfig("pekko.remote.classic.netty.ssl.security"))))
    Engines(() => provider.createClientSSLEngine(host, port), () => provider.createServerSSLEngine())
  }

  private val providers: Seq[(String, Seq[String] => Engines)] = Seq(
    "the Artery ConfigSSLEngineProvider" -> configProvider,
    "the Artery RotatingKeysSSLEngineProvider" -> rotatingProvider,
    "the classic ConfigSSLEngineProvider" -> classicProvider)

  private def handshakeBetween(client: Engines, server: Engines): SSLEngine = {
    val clientEngine = client.client()
    handshake(clientEngine, server.server())
    clientEngine.getSession.getProtocol should ===("TLSv1.3")
    clientEngine
  }

  providers.foreach {
    case (name, provider) =>
      s"The named-groups setting of $name" must {

        "leave the default groups of the Java runtime in place when empty" in {
          handshakeBetween(provider(Nil), provider(Nil))
        }

        "fail when set on a Java runtime without SSLParameters.setNamedGroups" in {
          if (NamedGroupsSupport.isSupported) pending

          val e = intercept[ConfigurationException] {
            provider(List("x25519"))
          }
          e.getMessage should include("named-groups")
          e.getMessage should include("JDK 20")
        }

        "be applied to the engines in the configured order" in {
          if (!NamedGroupsSupport.isSupported) pending

          val groups = List("secp384r1", "x25519")
          namedGroupsOf(provider(groups).client().getSSLParameters) should ===(groups)
          namedGroupsOf(provider(groups).server().getSSLParameters) should ===(groups)
        }

        "complete the handshake when the peers have a group in common" in {
          if (!NamedGroupsSupport.isSupported) pending

          handshakeBetween(provider(List("secp384r1")), provider(List("x25519", "secp384r1")))
        }

        "fail the handshake when the peers have no group in common" in {
          if (!NamedGroupsSupport.isSupported) pending

          intercept[SSLException] {
            handshakeBetween(provider(List("secp384r1")), provider(List("x25519")))
          }
        }

        "fail the handshake when none of the groups is supported by the Java runtime" in {
          if (!NamedGroupsSupport.isSupported) pending

          intercept[SSLException] {
            handshakeBetween(provider(List("not-a-named-group")), provider(Nil))
          }
        }

        "complete the handshake when both peers only allow an ML-KEM group" in {
          if (!runtimeSupportsMlKem) pending

          handshakeBetween(provider(List(MlKemGroup)), provider(List(MlKemGroup)))
        }

        "let a peer that prefers ML-KEM connect to a peer without it" in {
          if (!runtimeSupportsMlKem) pending

          handshakeBetween(provider(List(MlKemGroup, "x25519")), provider(List("x25519")))
          handshakeBetween(provider(List("x25519")), provider(List(MlKemGroup, "x25519")))
        }

        "fail the handshake when only one peer requires an ML-KEM group" in {
          if (!runtimeSupportsMlKem) pending

          intercept[SSLException] {
            handshakeBetween(provider(List(MlKemGroup)), provider(List("x25519", "secp256r1")))
          }
          intercept[SSLException] {
            handshakeBetween(provider(List("x25519", "secp256r1")), provider(List(MlKemGroup)))
          }
        }
      }
  }
}

/**
 * Classic remoting over TLS with named groups.
 */
class ClassicRemotingWithNamedGroupsSpec extends PekkoSpec(ConfigFactory.parseString(s"""
    pekko {
      actor.provider = remote
      remote.artery.enabled = off
      remote.warn-about-direct-use = off
      remote.classic.enabled-transports = ["pekko.remote.classic.netty.ssl"]
      remote.classic.netty.ssl {
        hostname = localhost
        port = 0
        security {
          key-store = "${resourcePath("keystore")}"
          trust-store = "${resourcePath("truststore")}"
          ${NamedGroupsSpec.namedGroupsSetting(NamedGroupsSpec.namedGroupsForRuntime)}
        }
      }
    }
    """)) with ImplicitSender {

  private val systemB = ActorSystem("systemB", system.settings.config)

  override def afterTermination(): Unit = shutdown(systemB)

  "Classic remoting with TLS and named-groups" must {
    "deliver messages" in {
      systemB.actorOf(TestActors.echoActorProps, "echo")
      val addressB = systemB.asInstanceOf[ExtendedActorSystem].provider.getDefaultAddress
      system.actorSelection(RootActorPath(addressB) / "user" / "echo") ! Identify("echo")
      val echoRef = expectMsgType[ActorIdentity].ref.get
      echoRef ! "ping"
      expectMsg("ping")
    }
  }
}
