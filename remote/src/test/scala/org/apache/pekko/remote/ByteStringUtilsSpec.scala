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

package org.apache.pekko.remote

import org.apache.pekko
import pekko.protobufv3.internal.{ ByteString => ProtoByteString }
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ByteStringUtilsSpec extends AnyWordSpec with Matchers {

  private def bytes(from: Int, until: Int): Array[Byte] = (from until until).map(_.toByte).toArray

  private def verify(bs: ByteString): Unit = {
    val proto = ByteStringUtils.toProtoByteStringUnsafe(bs)
    proto.size should ===(bs.length)
    proto.toByteArray.toSeq should ===(bs.toArray.toSeq)
  }

  "ByteStringUtils.toProtoByteStringUnsafe" must {

    "convert an empty ByteString" in {
      (ByteStringUtils.toProtoByteStringUnsafe(ByteString.empty) should be).theSameInstanceAs(ProtoByteString.EMPTY)
      (ByteStringUtils.toProtoByteStringUnsafe(Array.emptyByteArray) should be).theSameInstanceAs(ProtoByteString.EMPTY)
    }

    "convert a compact ByteString" in {
      verify(ByteString.fromArrayUnsafe(bytes(0, 300)))
      // a ByteString1 that covers its whole backing array
      verify(ByteString.fromArrayUnsafe(bytes(0, 300), 0, 300))
    }

    "convert a slice of a larger ByteString" in {
      val whole = ByteString.fromArrayUnsafe(bytes(0, 1000))
      verify(whole.slice(100, 400))
      verify(whole.drop(999))
      whole.grouped(300).foreach(verify)
    }

    "convert a ByteString made of several fragments" in {
      // small fragments, which protobuf concatenates by copying
      verify(ByteString.fromArrayUnsafe(bytes(0, 10)).drop(2) ++ ByteString.fromArrayUnsafe(bytes(10, 20)).take(5))
      // large fragments, which protobuf keeps as a rope
      verify(
        ByteString.fromArrayUnsafe(bytes(0, 500)).drop(20) ++
        ByteString.fromArrayUnsafe(bytes(500, 1000)) ++
        ByteString.fromArrayUnsafe(bytes(1000, 1500)).take(300))
    }

    "not copy the bytes of a slice until the protobuf ByteString is written" in {
      val array = bytes(0, 1000)
      val proto = ByteStringUtils.toProtoByteStringUnsafe(ByteString.fromArrayUnsafe(array).slice(100, 400))
      array(100) = 42
      proto.byteAt(0) should ===(42.toByte)
    }
  }
}
