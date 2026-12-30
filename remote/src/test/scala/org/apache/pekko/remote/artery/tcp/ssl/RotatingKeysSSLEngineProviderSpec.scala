/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.remote.artery.tcp.ssl

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession

import scala.concurrent.blocking
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.actor.ActorIdentity
import pekko.actor.ActorPath
import pekko.actor.ActorRef
import pekko.actor.ActorSystem
import pekko.actor.Address
import pekko.actor.ExtendedActorSystem
import pekko.actor.Identify
import pekko.actor.RootActorPath
import pekko.actor.setup.ActorSystemSetup
import pekko.remote.artery.ArteryMultiNodeSpec
import pekko.remote.artery.tcp.SSLEngineProvider
import pekko.remote.artery.tcp.SSLEngineProviderSetup
import pekko.remote.artery.tcp.TlsTcpSpec
import pekko.testkit.EventFilter
import pekko.testkit.ImplicitSender
import pekko.testkit.TestActors
import pekko.testkit.TestDuration
import pekko.testkit.TestProbe

import org.scalatest.Outcome

import com.typesafe.config.ConfigFactory

// This is a simplification Spec. It doesn't rely on changing files.
class RotatingProviderWithStaticKeysSpec
    extends RotatingKeysSSLEngineProviderSpec(RotatingKeysSSLEngineProviderSpec.resourcesConfig) {
  // FIXME this is a flaky test and don't want the noise on the repeat branch
  "Artery with TLS/TCP with RotatingKeysSSLEngine" ignore {

    "rebuild the SSLContext" in {
      if (!arteryTcpTlsEnabled())
        pending

      val (remoteSysA, _) = buildRemoteWithEchoActor("A-rebuild")
      // an initial connection between sysA (from the testkit) and sysB
      // to get sysB up and running
      val (remoteSysB, pathEchoB) = buildRemoteWithEchoActor("B-rebuild")
      contact(remoteSysA.actorSystem, pathEchoB)
      assertEnginesCreated(remoteSysB)
      val before = remoteSysB.sslContextRef.get()

      awaitCacheExpiration()

      // Send message to system C from system B.
      // Not using system A because we can't get a reference to the SSLContext in system A
      val (remoteSysC, pathEchoC) = buildRemoteWithEchoActor("C-rebuild")
      contact(remoteSysB.actorSystem, pathEchoC)
      assertEnginesCreated(remoteSysC)
      assertEnginesCreated(remoteSysB)

      // the SSLContext references on sysB should differ
      val after = remoteSysB.sslContextRef.get()
      before shouldNot be(after)
    }

    "keep existing connections alive (no new SSLEngine's created after cache expiration)" in {
      if (!arteryTcpTlsEnabled())
        pending

      val (remoteSysA, _) = buildRemoteWithEchoActor("A-reuse-alive")
      // an initial connection between sysA (from the testkit) and sysB
      // to get sysB up and running
      val (remoteSysB, pathEchoB) = buildRemoteWithEchoActor("B-reuse-alive")
      contact(remoteSysA.actorSystem, pathEchoB)
      assertThreeChannelsAreCreated(remoteSysB)
      // once the three channels are created, no new engines are required... (cont'd)
      contact(remoteSysA.actorSystem, pathEchoB)
      contact(remoteSysA.actorSystem, pathEchoB)
      assertNoEnginesCreated(remoteSysB)

      awaitCacheExpiration()

      // ... (cont) even when the cache has expired.
      // Send message to system B from system A should not require a new SSLEngine
      // be created.
      contact(remoteSysA.actorSystem, pathEchoB)
      assertNoEnginesCreated(remoteSysB)
    }

  }
}

// This is a the real deal Spec. It relies on changing files on a particular folder.
class RotatingProviderWithChangingKeysSpec
    extends RotatingKeysSSLEngineProviderSpec(RotatingKeysSSLEngineProviderSpec.tempFileConfig) {
  import RotatingKeysSSLEngineProviderSpec._

  // Retry the test once on failure, cleaning up actor systems from the failed attempt first
  override def withFixture(test: NoArgTest): Outcome = {
    val systemsBefore = systemsToTerminate
    val outcome = super.withFixture(test)
    if (outcome.isFailed) {
      // Terminate actor systems that were created during the failed attempt.
      // Non-blocking: systems are still tracked in ArteryMultiNodeSpec.remoteSystems and
      // will be awaited in afterTermination(), so there is no resource leak.
      val newSystems = systemsToTerminate.drop(systemsBefore.length)
      systemsToTerminate = systemsBefore
      newSystems.foreach(_.terminate())
      super.withFixture(test)
    } else {
      outcome
    }
  }

  protected override def atStartup(): Unit = {
    super.atStartup()
    deployCaCert()
    deployKeySet("ssl/artery-nodes/artery-node001.example.com")
  }

  "Artery with TLS/TCP with RotatingKeysSSLEngine" must {
    "rebuild the SSLContext using new keys" in {
      if (!arteryTcpTlsEnabled())
        pending

      // withFixture retries a failed attempt, which may have left another key set deployed.
      // The systems below are new, so they read the key set without a cached SSLContext.
      deployKeySet("ssl/artery-nodes/artery-node001.example.com")

      val (remoteSysA, _) = buildRemoteWithEchoActor("A-reread")

      // an initial connection between sysA and sysB
      // to get sysB up and running
      val (remoteSysB, pathEchoB) = buildRemoteWithEchoActor("B-reread")
      contact(remoteSysA.actorSystem, pathEchoB)
      assertEnginesCreated(remoteSysB)
      val before = remoteSysB.sslContextRef.get()

      // setup new (invalid) keys
      // The `ssl/rsa-client.example.com` keyset can't be used in peer-to-peer connections
      // it's only valid for `clientAuth`

      deployKeySet("ssl/rsa-client.example.com")
      awaitCacheExpiration()
      val (remoteSysC, pathEchoC) = buildRemoteWithEchoActor("C-reread")

      verifyTlsHandshakeFails(remoteSysB.actorSystem, pathEchoC)
      // sysB rebuilt its SSLContext from the invalid keys
      val invalid = remoteSysB.sslContextRef.get()
      invalid shouldNot be(before)

      // Stop sysC so that sysB's retries can't complete a handshake with it in the background
      // once the next key set is deployed.
      shutdown(remoteSysC.actorSystem)

      // deploy a new key set
      deployKeySet("ssl/artery-nodes/artery-node003.example.com")
      // the check above ends early, before sysB's cached SSLContext with the invalid keys expires
      awaitCacheExpiration()

      // Send message to system D from system B.
      // Using the new valid keys, this should succeed
      val (remoteSysD, pathEchoD) = buildRemoteWithEchoActor("D-reread")
      contact(remoteSysB.actorSystem, pathEchoD)
      assertEnginesCreated(remoteSysB)
      assertEnginesCreated(remoteSysD)
      // the SSLContext references on sysB should differ
      val after = remoteSysB.sslContextRef.get()
      before shouldNot be(after)
      after shouldNot be(invalid)
    }

  }
}

object RotatingKeysSSLEngineProviderSpec {
  val cacheTtlInSeconds = 1

  private val arteryNode001Id = "ssl/artery-nodes/artery-node001.example.com"

  private val baseConfig = """
      pekko.loglevel = debug

      pekko.remote.artery {
        ## the large-messages channel in artery is not used for this tests
        ## but we're enabling it to test it also creates its own SSLEngine
        large-message-destinations = [ "/user/large" ]
      }
      pekko.remote.artery.ssl {
        ssl-engine-provider = org.apache.pekko.remote.artery.tcp.ssl.RotatingKeysSSLEngineProvider
      }
    """

  import org.apache.pekko.testkit.PekkoSpec._
  val resourcesConfig: String = baseConfig +
    s"""
      pekko.remote.artery.ssl.rotating-keys-engine {
        key-file = "${resourcePath(s"$arteryNode001Id.pem")}"
        cert-file = "${resourcePath(s"$arteryNode001Id.crt")}"
        ca-cert-file = "${resourcePath("ssl/exampleca.crt")}"
        ssl-context-cache-ttl = ${cacheTtlInSeconds}s
      }
    """

  val temporaryDirectory: Path = Files.createTempDirectory("pekko-remote-rotating-keys-spec")
  val keyLocation = new File(temporaryDirectory.toFile, "tls.key")
  val certLocation = new File(temporaryDirectory.toFile, "tls.crt")
  val cacertLocation = new File(temporaryDirectory.toFile, "ca.crt")
  val tempFileConfig: String = baseConfig +
    s"""
      pekko.remote.artery.ssl.rotating-keys-engine {
        key-file = "${normalizedPath(temporaryDirectory.toAbsolutePath.resolve("tls.key"))}"
        cert-file = "${normalizedPath(temporaryDirectory.toAbsolutePath.resolve("tls.crt"))}"
        ca-cert-file = "${normalizedPath(temporaryDirectory.toAbsolutePath.resolve("ca.crt"))}"
        ssl-context-cache-ttl = ${cacheTtlInSeconds}s
      }
    """

  private def deployResource(resourceName: String, to: Path): Unit = blocking {
    // manually ensuring files are deleted and copied to prevent races.
    try {
      val from = new File(resourcePath(resourceName)).toPath
      to.toFile.getParentFile.mkdirs()
      Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING)
    } catch {
      case NonFatal(t) => throw new RuntimeException(s"Can't copy resource [$resourceName] to [$to].", t)
    }
  }
  def deployCaCert(): Unit = {
    deployResource("ssl/exampleca.crt", cacertLocation.toPath)
  }
  def deployKeySet(setName: String): Unit = {
    deployResource(setName + ".crt", certLocation.toPath)
    deployResource(setName + ".pem", keyLocation.toPath)
  }
  def cleanupTemporaryDirectory(): Unit = {
    temporaryDirectory.toFile.listFiles().foreach { _.delete() }
    temporaryDirectory.toFile.delete()
  }
}

// Superclass to integration tests to test key rotation. Basic happy-path
// integration tests of `RotatingKeysSSLEngineProvider` as an SSLEngineProvider for Pekko Remote
// are in `TlsTcpWithRotatingKeysSSLEngineSpec`
abstract class RotatingKeysSSLEngineProviderSpec(extraConfig: String)
    extends ArteryMultiNodeSpec(ConfigFactory.parseString(extraConfig).withFallback(TlsTcpSpec.config))
    with ImplicitSender {
  import RotatingKeysSSLEngineProviderSpec._

  var systemsToTerminate: Seq[ActorSystem] = Nil

  // Assert the RemoteSystem created three pairs of SSLEngines (main channel,
  // large messages channel and control channel)
  // NOTE: the large message channel is not enabled but default. In this test suite
  // it's enabled via adding a value to the `large-message-destinations` setting
  def assertThreeChannelsAreCreated(remoteSystem: RemoteSystem) = {
    assertEnginesCreated(remoteSystem)
    assertEnginesCreated(remoteSystem)
    assertEnginesCreated(remoteSystem)
  }
  def assertEnginesCreated(remoteSystem: RemoteSystem) = {
    remoteSystem.sslProviderServerProbe.expectMsg("createServerSSLEngine")
    remoteSystem.sslProviderClientProbe.expectMsg("createClientSSLEngine")
  }
  def assertNoEnginesCreated(remoteSystem: RemoteSystem) = {
    remoteSystem.sslProviderServerProbe.expectNoMessage()
    remoteSystem.sslProviderClientProbe.expectNoMessage()
  }

  // sleep to force the cache in sysB's instance to expire
  def awaitCacheExpiration(): Unit = {
    Thread.sleep((RotatingKeysSSLEngineProviderSpec.cacheTtlInSeconds + 1) * 1000)
  }

  def contact(fromSystem: ActorSystem, toPath: ActorPath): Unit = {
    val senderOnSource = TestProbe()(fromSystem)
    val maxAttempts = 3
    // Per-attempt timeout; allows TLS connection establishment to complete before giving up
    val identifyTimeout = 3.seconds
    var attempts = 0
    var targetRef: Option[ActorRef] = None
    while (targetRef.isEmpty && attempts < maxAttempts) {
      attempts += 1
      fromSystem.actorSelection(toPath).tell(Identify(toPath.name), senderOnSource.ref)
      senderOnSource.receiveOne(identifyTimeout) match {
        case ActorIdentity(_, ref) => targetRef = ref
        case _                     => // timeout or unexpected message; retry
      }
    }
    val ref = targetRef.getOrElse(
      fail(s"Timed out waiting for ActorIdentity from $toPath after $maxAttempts attempts"))
    ref.tell("ping-1", senderOnSource.ref)
    senderOnSource.fishForMessage(identifyTimeout, hint = "waiting for ping-1") {
      case "ping-1"            => true
      case ActorIdentity(_, _) => false
    }
  }

  /**
   * Verifies that `toPath` can't be reached from `fromSystem` because the TLS handshake fails.
   *
   * Waits until the first handshake attempt of each of the three outbound streams (control,
   * ordinary and large messages) has failed with an SSL exception. The key set is read when
   * the streams start, so the caller can deploy another key set once this returns.
   *
   * The `Identify` stays queued while the outbound streams are restarted with a backoff, until
   * the handshake times out and it is dropped, which a dead letter answers with an
   * `ActorIdentity` without a ref. Either that or no reply is accepted.
   * An `ActorIdentity` with a ref would mean that the handshake succeeded.
   */
  protected def verifyTlsHandshakeFails(fromSystem: ActorSystem, toPath: ActorPath): Unit = {
    val probe = TestProbe()(fromSystem)
    val addressPattern = Pattern.quote(toPath.address.toString)
    EventFilter
      .warning(
        pattern = s"outbound connection to \\[$addressPattern\\].*Upstream failed, cause: SSL\\w*Exception: .*",
        occurrences = 3)
      .intercept {
        fromSystem.actorSelection(toPath).tell(Identify(toPath.name), probe.ref)
      }(fromSystem)
    probe.receiveOne(testKitSettings.ExpectNoMessageDefaultTimeout.dilated) match {
      case null                   => // no reply: the Identify is still waiting for a handshake
      case ActorIdentity(_, None) => // the Identify was dropped
      case other                  => fail(s"Expected the TLS handshake to fail, but received [$other]")
    }
  }

  def buildRemoteWithEchoActor(id: String): (RemoteSystem, ActorPath) = {
    val remoteSys = new RemoteSystem(s"system$id", extraConfig, newRemoteSystem, address)
    systemsToTerminate :+= remoteSys.actorSystem
    val actorName = s"echo$id"
    remoteSys.actorSystem.actorOf(TestActors.echoActorProps, actorName)
    val pathEcho = remoteSys.rootActorPath / "user" / actorName
    (remoteSys, pathEcho)
  }

  override def beforeTermination(): Unit = {
    systemsToTerminate.foreach { systemToTerminate =>
      system.log.info(s"Terminating $systemToTerminate...")
      systemToTerminate.terminate()
    }
    systemsToTerminate.foreach(shutdown(_, verifySystemShutdown = true))
    super.beforeTermination()
  }

  override def afterTermination(): Unit = {
    // Don't cleanup folder until all systems have terminated
    cleanupTemporaryDirectory()
    super.afterTermination()
  }
}

class RemoteSystem(
    name: String,
    configString: String,
    newRemoteSystem: (Option[String], Option[String], Option[ActorSystemSetup]) => ActorSystem,
    address: (ActorSystem) => Address)(implicit system: ActorSystem) {

  val sslProviderServerProbe: TestProbe = TestProbe()
  val sslProviderClientProbe: TestProbe = TestProbe()
  val sslContextRef = new AtomicReference[SSLContext]()

  val sslProviderSetup =
    SSLEngineProviderSetup(sys =>
      new ProbedSSLEngineProvider(sys, sslContextRef, sslProviderServerProbe, sslProviderClientProbe))

  val actorSystem =
    newRemoteSystem(Some(configString), Some(name), Some(ActorSystemSetup(sslProviderSetup)))
  val remoteAddress = address(actorSystem)
  val rootActorPath = RootActorPath(remoteAddress)

}

class ProbedSSLEngineProvider(
    sys: ExtendedActorSystem,
    sslContextRef: AtomicReference[SSLContext],
    sslProviderServerProbe: TestProbe,
    sslProviderClientProbe: TestProbe)
    extends SSLEngineProvider {
  val delegate = new RotatingKeysSSLEngineProvider(sys)

  override def createServerSSLEngine(hostname: String, port: Int): SSLEngine = {
    val engine = delegate.createServerSSLEngine(hostname, port)
    // only report the invocation on the probe when the invocation succeeds
    sslProviderServerProbe.ref ! "createServerSSLEngine"
    // invoked last to let `createEngine` be the trigger of the SSL context reconstruction
    sslContextRef.set(delegate.getSSLContext())
    engine
  }

  override def createClientSSLEngine(hostname: String, port: Int): SSLEngine = {
    val engine = delegate.createClientSSLEngine(hostname, port)
    // only report the invocation on the probe when the invocation succeeds
    sslProviderClientProbe.ref ! "createClientSSLEngine"
    // invoked last to let `createEngine` be the trigger of the SSL context reconstruction
    sslContextRef.set(delegate.getSSLContext())
    engine
  }

  override def verifyClientSession(hostname: String, session: SSLSession): Option[Throwable] =
    delegate.verifyClientSession(hostname, session)
  override def verifyServerSession(hostname: String, session: SSLSession): Option[Throwable] =
    delegate.verifyServerSession(hostname, session)
}
