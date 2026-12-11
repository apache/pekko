<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Compression.deflate

Creates a flow that deflate-compresses a stream of ByteStrings. 

@ref[Compression operators](../index.md#compression-operators)

## Signature

@apidoc[Compression.deflate](stream.*.Compression$) { scala="#deflate:org.apache.pekko.stream.scaladsl.Flow[org.apache.pekko.util.ByteString,org.apache.pekko.util.ByteString,org.apache.pekko.NotUsed]" java="#deflate()" }
@apidoc[Compression.deflate](stream.*.Compression$) { scala="#deflate(level:Int,nowrap:Boolean):org.apache.pekko.stream.scaladsl.Flow[org.apache.pekko.util.ByteString,org.apache.pekko.util.ByteString,org.apache.pekko.NotUsed]" java="#deflate(int,boolean)" }
@apidoc[Compression.deflate](stream.*.Compression$) { scala="#deflate(level:Int,nowrap:Boolean,autoFlush:Boolean):org.apache.pekko.stream.scaladsl.Flow[org.apache.pekko.util.ByteString,org.apache.pekko.util.ByteString,org.apache.pekko.NotUsed]" java="#deflate(int,boolean,boolean)" }

## Description

Creates a flow that deflate-compresses a stream of ByteStrings. Note that the compressor
will SYNC_FLUSH after every @apidoc[util.ByteString] so that it is guaranteed that every @apidoc[util.ByteString]
coming out of the flow can be fully decompressed without waiting for additional data. This may
come at a compression performance cost for very small chunks.

Use the overloads to set the compression level and framing. By default (`nowrap = false`), the flow emits a
[zlib stream](https://www.rfc-editor.org/rfc/rfc1950.html). Set `nowrap = true` to emit
[raw DEFLATE](https://www.rfc-editor.org/rfc/rfc1951.html), without the zlib header or checksum.
Use @ref:[Compression.gzip](gzip.md) for the [gzip format](https://www.rfc-editor.org/rfc/rfc1952.html).

Since 1.3.0, an overload with an additional `autoFlush` parameter is also available. If `autoFlush` is `true` (the default
for the other overloads), the compressor flushes after every single element in the stream. If it is `false`, the
compressor only emits output when the compression algorithm produces it, which can improve the compression ratio for
small chunks, but an emitted `ByteString` may not be fully decompressible until more data arrives.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the compression algorithm produces output for the received `ByteString`

**backpressures** when downstream backpressures

**completes** when upstream completes (may emit finishing bytes in an extra `ByteString` )

@@@
