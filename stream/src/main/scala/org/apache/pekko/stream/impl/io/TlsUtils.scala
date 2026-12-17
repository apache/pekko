/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl.io

import java.nio.ByteBuffer
import javax.net.ssl.{ SSLEngine, SSLParameters, SSLSession }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.stream.TLSClientAuth
import pekko.stream.TLSProtocol.NegotiateNewSession

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object TlsUtils {
  def nextTransportOutputCapacity(oldCapacity: Int, packetSize: => Int): Int = {
    if (oldCapacity > Int.MaxValue / 2)
      throw new IllegalStateException(s"Cannot grow TLS transport output buffer beyond $oldCapacity bytes")

    // Use larger JSSE estimates without losing geometric growth when an estimate only increases a little.
    math.max(oldCapacity * 2, packetSize)
  }

  private[stream] def inboundHandshakeCapacity(currentCapacity: Int, getHandshakeSession: => SSLSession)(
      onUnsupported: => Unit)(estimate: SSLSession => Int): Int = {
    // SSLEngine.getHandshakeSession is optional. A provisional session supplies sizing only;
    // the stage still attributes plaintext to the verified session.
    val session =
      try getHandshakeSession
      catch {
        case _: UnsupportedOperationException =>
          onUnsupported
          null
      }
    if (session eq null) currentCapacity
    else math.max(currentCapacity, estimate(session))
  }

  def expandWriteBuffer(oldBuffer: ByteBuffer, capacity: Int, allocate: Int => ByteBuffer): ByteBuffer = {
    val bigger = allocate(capacity)
    oldBuffer.flip()
    bigger.put(oldBuffer)
    bigger
  }

  def applySessionParameters(engine: SSLEngine, sessionParameters: NegotiateNewSession): Unit = {
    sessionParameters.enabledCipherSuites.foreach(cs => engine.setEnabledCipherSuites(cs.toArray))
    sessionParameters.enabledProtocols.foreach(p => engine.setEnabledProtocols(p.toArray))

    sessionParameters.sslParameters.foreach(engine.setSSLParameters)

    sessionParameters.clientAuth match {
      case Some(TLSClientAuth.None) => engine.setNeedClientAuth(false)
      case Some(TLSClientAuth.Want) => engine.setWantClientAuth(true)
      case Some(TLSClientAuth.Need) => engine.setNeedClientAuth(true)
      case _                        => // do nothing
    }
  }

  def cloneParameters(old: SSLParameters): SSLParameters = {
    val newParameters = new SSLParameters()
    newParameters.setAlgorithmConstraints(old.getAlgorithmConstraints)
    newParameters.setCipherSuites(old.getCipherSuites)
    newParameters.setEndpointIdentificationAlgorithm(old.getEndpointIdentificationAlgorithm)
    newParameters.setNeedClientAuth(old.getNeedClientAuth)
    newParameters.setProtocols(old.getProtocols)
    newParameters.setServerNames(old.getServerNames)
    newParameters.setSNIMatchers(old.getSNIMatchers)
    newParameters.setUseCipherSuitesOrder(old.getUseCipherSuitesOrder)
    newParameters.setWantClientAuth(old.getWantClientAuth)
    newParameters
  }
}
