<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Compression.inflate

Creates a flow that deflate-decompresses a stream of ByteStrings. 

@ref[Compression operators](../index.md#compression-operators)

## Signature

@apidoc[Compression.inflate](stream.*.Compression$) { scala="#inflate(maxBytesPerChunk:Int):org.apache.pekko.stream.scaladsl.Flow[org.apache.pekko.util.ByteString,org.apache.pekko.util.ByteString,org.apache.pekko.NotUsed]" java="#inflate(int)" }
@apidoc[Compression.inflate](stream.*.Compression$) { scala="#inflate(maxBytesPerChunk:Int,nowrap:Boolean):org.apache.pekko.stream.scaladsl.Flow[org.apache.pekko.util.ByteString,org.apache.pekko.util.ByteString,org.apache.pekko.NotUsed]" java="#inflate(int,boolean)" }

## Description

By default (`nowrap = false`), the flow expects a [zlib stream](https://www.rfc-editor.org/rfc/rfc1950.html).
Set `nowrap = true` for [raw DEFLATE](https://www.rfc-editor.org/rfc/rfc1951.html), without the zlib header or
checksum. Use @ref:[Compression.gzipDecompress](gzipDecompress.md) for the
[gzip format](https://www.rfc-editor.org/rfc/rfc1952.html).

In Scala, `Compression.inflate()` uses a maximum output chunk size of 64 KiB.
In Java, `Compression.inflate(64 * 1024)` uses the same size. Both calls read zlib-wrapped DEFLATE data.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the decompression algorithm produces output for the received `ByteString` (the emitted `ByteString` is of `maxBytesPerChunk` maximum length)

**backpressures** when downstream backpressures

**completes** when upstream completes (may emit finishing bytes in an extra `ByteString` )

@@@
