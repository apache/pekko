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

package org.apache.pekko.stream.scaladsl

import javax.net.ssl.{ SSLContext, SSLEngine, SSLSession }

import scala.util.{ Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.io.{ TlsGraphStage, TlsModule }
import pekko.util.ByteString

import com.typesafe.config.{ ConfigException, ConfigFactory }

/**
 * Stream cipher support based upon JSSE.
 *
 * The underlying SSLEngine has four ports: plaintext input/output and
 * ciphertext input/output. These are modeled as a [[pekko.stream.BidiShape]]
 * element for use in stream topologies, where the plaintext ports are on the
 * left hand side of the shape and the ciphertext ports on the right hand side.
 *
 * Configuring JSSE is a rather complex topic, please refer to the JDK platform
 * documentation or the excellent user guide that is part of the Play Framework
 * documentation. The philosophy of this integration into Pekko Streams is to
 * expose all knobs and dials to client code and therefore not limit the
 * configuration possibilities. In particular the client code will have to
 * provide the SSLEngine, which is typically created from a SSLContext. Handshake
 * parameters and other parameters are defined when creating the SSLEngine.
 *
 * '''IMPORTANT NOTE'''
 *
 * The TLS specification until version 1.2 did not permit half-closing of the user data session
 * that it transports—to be precise a half-close will always promptly lead to a
 * full close. This means that canceling the plaintext output or completing the
 * plaintext input of the SslTls operator will lead to full termination of the
 * secure connection, subject to the closing policy described below. Bytes not yet
 * accepted by the operator may be discarded. When cancellation closes the
 * connection, the `legacy-actor` engine also discards accepted plaintext. The
 * `graph-stage` engine stops accepting plaintext and attempts to send data already
 * accepted for the established session, subject to transport availability. The
 * effective `Attributes.InputBuffer` maximum limits how many messages can be queued;
 * the drain also includes any plaintext already buffered for wrapping. Message sizes
 * are unbounded, so cancellation can delay termination until that data is sent.
 * Data queued after a renegotiation request is discarded, and draining stops if
 * a new handshake is required. A TLS 1.3 post-handshake
 * message such as a KeyUpdate is not a new handshake and does not stop the drain;
 * in TLS 1.2 any further handshake stops it. The drain continues after a
 * TLS 1.3 peer sends `close_notify`, but a TLS 1.2 `close_notify` ends it. The engine
 * is selected with `pekko.stream.materializer.tls.engine`, which defaults to
 * `legacy-actor`.
 *
 * Especially for a client the common idiom of attaching
 * a finite Source to the plaintext input and transforming the plaintext response
 * bytes coming out will not work out of the box due to early termination of the
 * connection. For this reason there is a parameter that determines whether the
 * SslTls operator shall ignore completion and/or cancellation events, and the
 * default is to ignore completion (in view of the client–server scenario). In
 * order to terminate the connection the client will then need to cancel the
 * plaintext output as soon as all expected bytes have been received. When
 * ignoring both types of events the operator will shut down once both events have
 * been received. See also [[TLSClosing]]. For now, half-closing is also not
 * supported with TLS 1.3 where the spec allows it.
 */
object TLS {

  /**
   * INTERNAL API.
   *
   * Selects the Stream TLS engine. This is read once when [[TLS]] is initialized;
   * the non-blank system property form of the key wins over configuration.
   */
  private sealed trait StreamTlsEngine
  private case object LegacyActorEngine extends StreamTlsEngine
  private case object GraphStageEngine extends StreamTlsEngine

  private[scaladsl] final val LegacyActorEngineName = "legacy-actor"
  private[scaladsl] final val GraphStageEngineName = "graph-stage"
  private val TlsEngineKey = "pekko.stream.materializer.tls.engine"

  private[scaladsl] def configuredEngineName(systemProperty: Option[String], configValue: => String): String =
    systemProperty.map(_.trim).filter(_.nonEmpty).getOrElse(configValue.trim)

  private def configuredEngineNameFromConfig: String =
    try {
      // System properties are handled separately below. ConfigFactory.load()
      // would reintroduce a blank engine property and hide the configured value.
      val systemProperties = ConfigFactory.systemProperties().withoutPath(TlsEngineKey)
      val overrides =
        if (java.lang.Boolean.getBoolean("config.override_with_env_vars"))
          ConfigFactory.systemEnvironmentOverrides().withFallback(systemProperties)
        else systemProperties
      overrides.withFallback(ConfigFactory.defaultApplication())
        .withFallback(ConfigFactory.defaultReferenceUnresolved())
        .resolve()
        .getString(TlsEngineKey)
    } catch { case _: ConfigException.Missing => LegacyActorEngineName }

  private val selectedEngine: StreamTlsEngine = {
    val configured = configuredEngineName(Option(System.getProperty(TlsEngineKey)), configuredEngineNameFromConfig)

    configured match {
      case LegacyActorEngineName => LegacyActorEngine
      case GraphStageEngineName  => GraphStageEngine
      case other                 =>
        throw new IllegalArgumentException(
          s"Unsupported TLS engine [$other]. Expected one of [$LegacyActorEngineName, $GraphStageEngineName] " +
          s"for [$TlsEngineKey].")
    }
  }

  /**
   * Create a StreamTls [[pekko.stream.scaladsl.BidiFlow]].
   *
   * You specify a factory to create an SSLEngine that must already be configured for
   * client and server mode and with all the parameters for the first session.
   *
   * You can specify a verification function that will be called after every successful handshake
   * to verify additional session information.
   *
   * For a description of the `closing` parameter please refer to [[TLSClosing]].
   */
  def apply(
      createSSLEngine: () => SSLEngine,
      verifySession: SSLSession => Try[Unit],
      closing: TLSClosing): scaladsl.BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] =
    selectedEngine match {
      case LegacyActorEngine =>
        scaladsl.BidiFlow.fromGraph(
          TlsModule(Attributes.none, () => createSSLEngine(), session => verifySession(session), closing))

      case GraphStageEngine =>
        val stage = new TlsGraphStage(createSSLEngine, verifySession, closing)
        // Keep the ordering requirement inside the island even when callers replace the flow's attributes.
        scaladsl.BidiFlow
          .fromGraph(stage.withAttributes(TlsGraphStage.InputOrdering))
          .withAttributes(stage.initialAttributes and TlsGraphStage.BoundaryAttributes)
    }

  /**
   * Create a StreamTls [[pekko.stream.scaladsl.BidiFlow]].
   *
   * You specify a factory to create an SSLEngine that must already be configured for
   * client and server mode and with all the parameters for the first session.
   *
   * For a description of the `closing` parameter please refer to [[TLSClosing]].
   */
  def apply(
      createSSLEngine: () => SSLEngine,
      closing: TLSClosing): scaladsl.BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] =
    apply(createSSLEngine, _ => Success(()), closing)
}

/**
 * This object holds simple wrapping [[pekko.stream.scaladsl.BidiFlow]] implementations that can
 * be used instead of [[TLS]] when no encryption is desired. The flows will
 * just adapt the message protocol by wrapping into `SessionBytes` and
 * unwrapping [[SendBytes]].
 */
object TLSPlacebo {
  // this constructs a session for (invalid) protocol SSL_NULL_WITH_NULL_NULL
  private[pekko] val dummySession = SSLContext.getDefault.createSSLEngine.getSession

  def apply(): scaladsl.BidiFlow[SslTlsOutbound, ByteString, ByteString, SessionBytes, NotUsed] = instance

  private val instance: scaladsl.BidiFlow[SslTlsOutbound, ByteString, ByteString, SessionBytes, NotUsed] =
    scaladsl.BidiFlow.fromGraph(scaladsl.GraphDSL.create() { implicit b =>
      val top = b.add(scaladsl.Flow[SslTlsOutbound].collect { case SendBytes(bytes) => bytes })
      val bottom = b.add(scaladsl.Flow[ByteString].map(SessionBytes(dummySession, _)))
      BidiShape.fromFlows(top, bottom)
    })
}

import java.security.Principal
import java.security.cert.Certificate
import javax.net.ssl.{ SSLPeerUnverifiedException, SSLSession }

/** Allows access to an SSLSession with Scala types */
trait ScalaSessionAPI {

  /**
   * The underlying [[javax.net.ssl.SSLSession]].
   */
  def session: SSLSession

  /**
   * Scala API: Extract the certificates that were actually used by this
   * engine during this session’s negotiation. The list is empty if no
   * certificates were used.
   */
  def localCertificates: List[Certificate] = Option(session.getLocalCertificates).map(_.toList).getOrElse(Nil)

  /**
   * Scala API: Extract the Principal that was actually used by this engine
   * during this session’s negotiation.
   */
  def localPrincipal: Option[Principal] = Option(session.getLocalPrincipal)

  /**
   * Scala API: Extract the certificates that were used by the peer engine
   * during this session’s negotiation. The list is empty if no certificates
   * were used.
   */
  def peerCertificates: List[Certificate] =
    try Option(session.getPeerCertificates).map(_.toList).getOrElse(Nil)
    catch { case _: SSLPeerUnverifiedException => Nil }

  /**
   * Scala API: Extract the Principal that the peer engine presented during
   * this session’s negotiation.
   */
  def peerPrincipal: Option[Principal] =
    try Option(session.getPeerPrincipal)
    catch { case _: SSLPeerUnverifiedException => None }
}

object ScalaSessionAPI {

  /** Constructs a ScalaSessionAPI instance from an SSLSession */
  def apply(_session: SSLSession): ScalaSessionAPI =
    new ScalaSessionAPI {
      def session: SSLSession = _session
    }
}
