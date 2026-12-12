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

package org.apache.pekko.remote.artery

import org.apache.pekko
import pekko.actor.Actor
import pekko.remote.RARP
import pekko.remote.artery.aeron.ArteryAeronUdpTransport
import pekko.remote.testkit.MultiNodeSpec
import pekko.serialization.jackson.CborSerializable
import pekko.testkit.SocketUtil

object UdpPortActor {
  case object GetUdpPort extends CborSerializable
}

/**
 * Used for exchanging free udp port between multi-jvm nodes
 */
class UdpPortActor extends Actor {
  import UdpPortActor._

  val port = {
    val provider = RARP(context.system).provider
    // The test stream uses its own media driver. It cannot share Artery's UDP socket.
    val remotingPort = provider.transport match {
      case aeron: ArteryAeronUdpTransport => aeron.bindAddress.address.port
      case _                              => None
    }
    MultiNodeSpec.udpPort.filter(p => p != 0 && !remotingPort.contains(p)).getOrElse {
      SocketUtil.temporaryServerAddress(provider.getDefaultAddress.host.get, udp = true).getPort
    }
  }

  def receive = {
    case GetUdpPort => sender() ! port
  }
}
