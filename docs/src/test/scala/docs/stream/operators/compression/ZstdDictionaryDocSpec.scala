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

package docs.stream.operators.compression

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ZstdDictionaryDocSpec extends AnyWordSpec with Matchers {
  "Zstd dictionary settings" must {
    "copy only the selected bytes without a dictionary-specific level" in {
      val bytes = Array[Byte](11, 22, 33, 44)
      val offset = 1
      val length = 2

      // #zstd-dictionary-slice
      import org.apache.pekko.stream.{ ZstdCompressionSettings, ZstdDecompressionSettings }
      import org.apache.pekko.stream.scaladsl.compression.ZstdDictionary
      import org.apache.pekko.util.ByteString

      val dictionary = ZstdDictionary(ByteString.fromArray(bytes, offset, length))
      val compressionSettings = ZstdCompressionSettings().withDictionary(dictionary)
      val decompressionSettings = ZstdDecompressionSettings().withDictionary(dictionary)
      // #zstd-dictionary-slice

      bytes(offset) = 99
      dictionary.dictionary shouldBe ByteString(22, 33)
      dictionary.level shouldBe None
      dictionary.offset shouldBe None
      dictionary.length shouldBe None
      compressionSettings.level shouldBe ZstdCompressionSettings().level
      decompressionSettings.maxBytesPerChunk shouldBe ZstdDecompressionSettings().maxBytesPerChunk
    }
  }
}
