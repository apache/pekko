<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

With `StreamConverters.fromInputStream` and `fromOutputStream`, the stream stage calls the blocking
Java API. These stages use the dispatcher selected by
`pekko.stream.materializer.blocking-io-dispatcher` by default.

With `asInputStream` and `asOutputStream`, **your code calls the Java API**. The stages inherit the
stream dispatcher unless overridden. Changing the stage dispatcher does not move calls on the
materialized handle to another thread.

@@@ warning

A read can wait for initialization or data. A write can wait for buffer space and for the stage to
process the write. Closing the output can also wait for the stage. Do not make these calls inside
`mapMaterializedValue` or a callback the stream needs to make progress. Return from materialization
first, then use an application executor suitable for blocking work, independent of those callbacks.

@@@
