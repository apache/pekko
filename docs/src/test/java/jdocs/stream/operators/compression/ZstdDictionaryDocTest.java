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

package jdocs.stream.operators.compression;

// #zstd-dictionary-imports
import org.apache.pekko.stream.ZstdCompressionSettings;
import org.apache.pekko.stream.ZstdDecompressionSettings;
import org.apache.pekko.stream.javadsl.compression.ZstdDictionary;
import org.apache.pekko.util.ByteString;

// #zstd-dictionary-imports

public class ZstdDictionaryDocTest {
  @org.junit.jupiter.api.Test
  public void copiesOnlyTheSelectedDictionaryBytes() {
    byte[] bytes = {11, 22, 33, 44};
    int offset = 1;
    int length = 2;

    // #zstd-dictionary-slice
    var dictionary = new ZstdDictionary(ByteString.fromArray(bytes, offset, length));
    var compressionSettings = ZstdCompressionSettings.create().withDictionary(dictionary);
    var decompressionSettings = ZstdDecompressionSettings.create().withDictionary(dictionary);
    // #zstd-dictionary-slice

    bytes[offset] = 99;
    org.junit.jupiter.api.Assertions.assertEquals(
        ByteString.fromInts(22, 33), dictionary.getDictionary());
    org.junit.jupiter.api.Assertions.assertTrue(
        dictionary.getLevel().isEmpty()
            && dictionary.getOffset().isEmpty()
            && dictionary.getLength().isEmpty());
    org.junit.jupiter.api.Assertions.assertEquals(
        ZstdCompressionSettings.create().level(), compressionSettings.level());
    org.junit.jupiter.api.Assertions.assertEquals(
        ZstdDecompressionSettings.create().maxBytesPerChunk(),
        decompressionSettings.maxBytesPerChunk());
  }
}
