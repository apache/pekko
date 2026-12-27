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

package org.apache.pekko.remote.transport

import java.net.{ InetAddress, InetSocketAddress }
import java.nio.channels.ServerSocketChannel

import scala.annotation.nowarn
import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ ActorSystem, Address, ExtendedActorSystem }
import pekko.remote.BoundAddressesExtension
import pekko.remote.transport.AssociationHandle.{ ActorHandleEventListener, InboundPayload }
import pekko.remote.transport.Transport.{ ActorAssociationEventListener, InboundAssociation }
import pekko.remote.transport.netty.NettyTransport
import pekko.remote.transport.netty.NettyTransport.deriveByteBufAllocator
import pekko.testkit.{ SocketUtil, TestKit, TestProbe }
import pekko.util.ByteString

import io.netty.buffer.{ AdaptiveByteBufAllocator, PooledByteBufAllocator, UnpooledByteBufAllocator }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

object NettyTransportSpec {
  val commonConfig = ConfigFactory.parseString("""
    pekko.actor.provider = remote
  """)

  def getInternal()(implicit sys: ActorSystem) =
    BoundAddressesExtension(sys).boundAddresses.values.flatten

  def getExternal()(implicit sys: ActorSystem) =
    sys.asInstanceOf[ExtendedActorSystem].provider.getDefaultAddress

  implicit class RichInetSocketAddress(address: InetSocketAddress) {
    def toAkkaAddress(protocol: String)(implicit system: ActorSystem) =
      Address(protocol, system.name, address.getAddress.getHostAddress, address.getPort)
  }

  implicit class RichPekkoAddress(address: Address) {
    def withProtocol(protocol: String) =
      address.copy(protocol = protocol)
  }
}

@nowarn("msg=deprecated")
class NettyTransportSpec extends AnyWordSpec with Matchers with BindBehavior {
  import NettyTransportSpec._

  // Associates two transports and hands over both ends before a listener is registered for the outbound one.
  private def withAssociation(transportName: String)(
      test: (AssociationHandle, AssociationHandle, TestProbe) => Unit): Unit = {
    val config = ConfigFactory.parseString(s"""
      pekko.remote.artery.enabled = false
      pekko.remote.classic {
        enabled-transports = ["pekko.remote.classic.netty.$transportName"]
        netty.$transportName {
          hostname = localhost
          port = 0
        }
      }
      pekko.remote.classic.netty.ssl.security {
        key-store = "${getClass.getClassLoader.getResource("keystore").getPath}"
        trust-store = "${getClass.getClassLoader.getResource("truststore").getPath}"
      }
      """)
    val sys = ActorSystem("sys", config.withFallback(commonConfig)).asInstanceOf[ExtendedActorSystem]
    def newTransport() =
      new NettyTransport(sys, sys.settings.config.getConfig(s"pekko.remote.classic.netty.$transportName"))
    val serverTransport = newTransport()
    val clientTransport = newTransport()
    try {
      val probe = TestProbe()(sys)
      val (serverAddress, serverListener) = Await.result(serverTransport.listen, 10.seconds)
      serverListener.success(ActorAssociationEventListener(probe.ref))
      Await.result(clientTransport.listen, 10.seconds)

      val outboundFuture = clientTransport.associate(serverAddress)
      val inbound = probe.expectMsgType[InboundAssociation](10.seconds).association
      // the TLS handshake needs the inbound side to read
      inbound.readHandlerPromise.success(ActorHandleEventListener(TestProbe()(sys).ref))
      test(Await.result(outboundFuture, 10.seconds), inbound, probe)
    } finally {
      Await.ready(clientTransport.shutdown(), 10.seconds)
      Await.ready(serverTransport.shutdown(), 10.seconds)
      TestKit.shutdownActorSystem(sys)
    }
  }

  "NettyTransport" should {
    behave.like(theOneWhoKnowsTheDifferenceBetweenBoundAndRemotingAddress())

    "bind to a random port" in {
      val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic.netty.tcp {
          port = 0
        }
        """)
      implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

      getInternal() should contain(getExternal().withProtocol("tcp"))

      Await.result(sys.terminate(), Duration.Inf)
    }

    "bind to a random port but remoting accepts from a specified port" in {
      // keep open to ensure it isn't used for the bind-port
      val (openSS, address) = randomOpenServerSocket()

      try {
        val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic.netty.tcp {
          port = ${address.getPort}
          bind-port = 0
        }
        """)
        implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

        getExternal() should ===(address.toAkkaAddress("pekko.tcp"))
        getInternal() should not contain address.toAkkaAddress("tcp")

        Await.result(sys.terminate(), Duration.Inf)
      } finally {
        openSS.close()
      }

    }

    def randomOpenServerSocket(address: String = InetAddress.getLocalHost.getHostAddress) = {
      val ss = ServerSocketChannel.open().socket()
      ss.bind(new InetSocketAddress(address, 0))
      (ss, new InetSocketAddress(address, ss.getLocalPort))
    }

    "bind to a specified port and remoting accepts from a bound port" in {
      val address = SocketUtil.temporaryServerAddress(InetAddress.getLocalHost.getHostAddress, udp = false)

      val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic.netty.tcp {
          port = 0
          bind-port = ${address.getPort}
        }
        """)
      implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

      getExternal() should ===(address.toAkkaAddress("pekko.tcp"))
      getInternal() should contain(address.toAkkaAddress("tcp"))

      Await.result(sys.terminate(), Duration.Inf)
    }

    "bind to all interfaces" in {
      val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic {
          netty.tcp.bind-hostname = "0.0.0.0"
        }
        """)
      implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

      getInternal().flatMap(_.port) should contain(getExternal().port.get)
      getInternal().map(x => (x.host.get should include).regex("0.0.0.0".r)) // regexp dot is intentional to match IPv4 and 6 addresses

      Await.result(sys.terminate(), Duration.Inf)
    }

    Seq("tcp", "ssl").foreach { transportName =>
      s"deliver what arrives before the listener is registered with $transportName" in {
        withAssociation(transportName) { (outbound, inbound, probe) =>
          inbound.write(ByteString("first")) should ===(true)
          inbound.write(ByteString("second")) should ===(true)
          // give the messages time to arrive
          probe.expectNoMessage(500.millis)

          outbound.readHandlerPromise.success(ActorHandleEventListener(probe.ref))
          probe.expectMsg(InboundPayload(ByteString("first")))
          probe.expectMsg(InboundPayload(ByteString("second")))

          inbound.write(ByteString("third")) should ===(true)
          probe.expectMsg(InboundPayload(ByteString("third")))
        }
      }
    }

    "be able to specify byte buffer allocator" in {
      deriveByteBufAllocator("pooled") should ===(PooledByteBufAllocator.DEFAULT)
      deriveByteBufAllocator("unpooled") should ===(UnpooledByteBufAllocator.DEFAULT)

      {
        val allocator = deriveByteBufAllocator("unpooled-heap")
        allocator shouldBe a[UnpooledByteBufAllocator]
        allocator.toString.contains("directByDefault: false") should ===(true)
      }

      {
        val allocator = deriveByteBufAllocator("adaptive")
        allocator shouldBe a[AdaptiveByteBufAllocator]
        allocator.toString.contains("directByDefault: true") should ===(true)
      }

      {
        val allocator = deriveByteBufAllocator("adaptive-heap")
        allocator shouldBe a[AdaptiveByteBufAllocator]
        allocator.toString.contains("directByDefault: false") should ===(true)
      }

    }
  }
}

trait BindBehavior {
  this: AnyWordSpec with Matchers =>

  import NettyTransportSpec._

  // TODO inline
  def theOneWhoKnowsTheDifferenceBetweenBoundAndRemotingAddress() = {
    s"bind to default tcp address" in {
      val address = SocketUtil.temporaryServerAddress()

      val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic {
          netty.tcp {
            hostname = ${address.getAddress.getHostAddress}
            port = ${address.getPort}
          }
          enabled-transports = ["pekko.remote.classic.netty.tcp"]
        }
        """)
      implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

      getExternal() should ===(address.toAkkaAddress(s"pekko.tcp"))
      getInternal() should contain(address.toAkkaAddress("tcp"))

      Await.result(sys.terminate(), Duration.Inf)
    }

    s"bind to specified tcp address" in {
      val address = SocketUtil.temporaryServerAddress(address = "127.0.0.1")
      val bindAddress: InetSocketAddress =
        try SocketUtil.temporaryServerAddress(address = "127.0.1.1")
        catch {
          case e: java.net.BindException =>
            info(s"skipping test due to [${e.getMessage}], you probably have to use `ifconfig lo0 alias 127.0.1.1`")
            pending
            null
        }

      val bindConfig = ConfigFactory.parseString(s"""
        pekko.remote.artery.enabled = false 
        pekko.remote.classic {
          netty.tcp {
            hostname = ${address.getAddress.getHostAddress}
            port = ${address.getPort}

            bind-hostname = ${bindAddress.getAddress.getHostAddress}
            bind-port = ${bindAddress.getPort}
          }
          enabled-transports = ["pekko.remote.classic.netty.tcp"]
        }
        """)
      implicit val sys = ActorSystem("sys", bindConfig.withFallback(commonConfig))

      getExternal() should ===(address.toAkkaAddress(s"pekko.tcp"))
      getInternal() should contain(bindAddress.toAkkaAddress("tcp"))

      Await.result(sys.terminate(), Duration.Inf)
    }
  }
}
