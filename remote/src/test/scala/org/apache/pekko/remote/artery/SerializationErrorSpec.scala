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

package org.apache.pekko.remote.artery

import java.nio.{ ByteBuffer, ByteOrder }
import java.nio.charset.StandardCharsets

import org.apache.pekko
import pekko.actor.{ ActorIdentity, ExtendedActorSystem, Identify, RootActorPath }
import pekko.event.Logging
import pekko.remote.{ MessageSerializer, UniqueAddress }
import pekko.remote.artery.compress.NoInboundCompressions
import pekko.serialization.SerializationExtension
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.EventFilter
import pekko.testkit.ImplicitSender
import pekko.testkit.TestActors
import pekko.util.OptionVal

object SerializationErrorSpec {

  class NotSerializableMsg

}

class SerializationErrorSpec extends ArteryMultiNodeSpec(ArterySpecSupport.defaultConfig) with ImplicitSender {
  import SerializationErrorSpec._

  val systemB = newRemoteSystem(
    name = Some("systemB"),
    extraConfig = Some("""
       pekko.actor.serialization-identifiers {
         # this will cause deserialization error
         "org.apache.pekko.serialization.ByteArraySerializer" = -4
       }
       """))
  systemB.actorOf(TestActors.echoActorProps, "echo")
  val addressB = address(systemB)
  val rootB = RootActorPath(addressB)

  "Serialization error" must {

    "be logged when serialize fails" in {
      val remoteRef = {
        system.actorSelection(rootB / "user" / "echo") ! Identify(None)
        expectMsgType[ActorIdentity].ref.get
      }

      remoteRef ! "ping"
      expectMsg("ping")

      EventFilter[java.io.NotSerializableException](start = "Failed to serialize message", occurrences = 1).intercept {
        remoteRef ! new NotSerializableMsg()
      }

      remoteRef ! "ping2"
      expectMsg("ping2")
    }

    "preserve the decoder failure in the warning and process the next envelope" in {
      val failure = new IllegalStateException("association lookup failed")
      val local = UniqueAddress(address(system), 42L)
      val context = new TestInboundContext(local) {
        override def association(uid: Long): OptionVal[OutboundContext] =
          if (uid == 1L) throw failure else OptionVal.None
      }

      def envelope(uid: Long): EnvelopeBuffer = {
        val header = HeaderBuilder.out()
        header.setUid(uid)
        header.setVersion(ArteryTransport.HighestVersion)
        val buffer = new EnvelopeBuffer(ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN))
        val message = OutboundEnvelope(OptionVal.None, "ping", OptionVal.None)
        MessageSerializer.serializeForArtery(SerializationExtension(system), message, header, buffer)
        buffer.byteBuffer.flip()
        buffer
      }

      val decoder = new Decoder(
        context,
        system.asInstanceOf[ExtendedActorSystem],
        local,
        context.settings,
        NoInboundCompressions,
        ReusableInboundEnvelope.createObjectPool(8))

      EventFilter.custom({
          case warning @ Logging.Warning(_, _, text: String) if text.contains(failure.toString) =>
            warning match {
              case event: Logging.LogEventWithCause => event.cause eq failure
              case _                                => false
            }
        }, occurrences = 1).intercept {
        val decoded = Source(List(envelope(1L), envelope(2L))).via(decoder).map(_.originUid)
        decoded.runWith(Sink.seq).futureValue should ===(Seq(2L))
      }
    }

    "be logged when deserialize fails" in {
      val remoteRef = {
        system.actorSelection(rootB / "user" / "echo") ! Identify(None)
        expectMsgType[ActorIdentity].ref.get
      }

      remoteRef ! "ping"
      expectMsg("ping")

      EventFilter
        .error(pattern = """Failed to deserialize message from \[.*\] with serializer id \[4\]""", occurrences = 1)
        .intercept {
          remoteRef ! "boom".getBytes(StandardCharsets.UTF_8)
        }(systemB)

      remoteRef ! "ping2"
      expectMsg("ping2")
    }

  }

}
