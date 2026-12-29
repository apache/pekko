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

package org.apache.pekko.stream.serialization

import org.apache.pekko
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.stream.impl.streamref.StreamRefsProtocol
import pekko.stream.impl.streamref.StreamRefsProtocol.{ Ack, CumulativeDemand, RemoteStreamCompleted }
import pekko.testkit.PekkoSpec

class StreamRefSerializerSpec extends PekkoSpec {

  "The stream ref serializer" must {
    val serialization = SerializationExtension(system)
    val serializerId = 30

    // Captured with Pekko 2.0.0. Demand and completion have the same payload;
    // only the manifest tells the receiver which message to deliver.
    val fixtures = List[(StreamRefsProtocol, String, Array[Byte])](
      (CumulativeDemand(150), "B", Array[Byte](0x08, 0x96.toByte, 0x01)),
      (RemoteStreamCompleted(150), "D", Array[Byte](0x08, 0x96.toByte, 0x01)),
      (Ack, "H", Array.emptyByteArray))

    fixtures.foreach { case (message, manifest, bytes) =>
      s"encode $message as in Pekko 2.0.0" in {
        val serializer = serialization.findSerializerFor(message)
        serializer.identifier shouldBe serializerId
        Serializers.manifestFor(serializer, message) shouldBe manifest
        serialization.serialize(message).get shouldBe bytes
      }

      s"decode $message from the Pekko 2.0.0 fixture" in {
        serialization.deserialize(bytes, serializerId, manifest).get shouldBe message
      }
    }
  }
}
