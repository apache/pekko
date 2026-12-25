<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# DNS Extension

@@@ warning

`async-dns` does not support:

* Local hosts file e.g. `/etc/hosts` on Unix systems
* The [nsswitch.conf](https://linux.die.net/man/5/nsswitch.conf) file (no plan to support)

Additionally, while search domains are supported through configuration, detection of the system configured
search domains is only supported on systems that provide this 
configuration through a `/etc/resolv.conf` file, i.e. it isn't supported on Windows or OSX, and none of the 
environment variables that are usually supported on most \*nix OSes are supported.

@@@

@@@ note

The `async-dns` API is marked as `ApiMayChange` as more information is expected to be added to the protocol.

@@@

@@@ warning

The ability to plug in a custom DNS implementation is expected to be removed in future versions of Pekko.
Users should pick one of the built in extensions.

@@@

Pekko DNS is a pluggable way to interact with DNS. Implementations must implement `org.apache.pekko.io.DnsProvider` and provide a configuration
block that specifies the implementation via `provider-object`.

@@@ note { title="DNS via Pekko Discovery" }

@ref[Pekko Discovery](discovery/index.md) can be backed by the Pekko DNS implementation and provides a more general API for service lookups which is not limited to domain name lookup.

@@@

To select which `DnsProvider` to use set `pekko.io.dns.resolver` to the location of the configuration.

There are currently two implementations:

* `inet-address` - Based on the JDK's `InetAddress`. Using this will be subject to both the JVM's DNS cache and its built in one.
* `async-dns` - A native implementation of the DNS protocol that does not use any JDK classes or caches.

`inet-address` is the default implementation as it pre-dates `async-dns`, `async-dns` may become the default in a future release.

For both `/etc/resolv.conf` and `pekko.io.dns.async-dns.search-domains`, `async-dns` removes a single
leading dot from search suffixes: `.example.org` is treated as `example.org`. The root marker `.`
is ignored both before and after removing a leading dot. Identical entries after normalization
are used once, in first-occurrence order. Explicitly empty entries and trailing dots in the
remaining suffixes are preserved. The `ndots` setting is unchanged.

DNS lookups can be done via the `DNS` extension:

Scala
:  @@snip [DnsCompileOnlyDocSpec.scala](/docs/src/test/scala/docs/actor/io/dns/DnsCompileOnlyDocSpec.scala) { #resolve }

Java
:  @@snip [DnsCompileOnlyDocTest.java](/docs/src/test/java/jdocs/actor/io/dns/DnsCompileOnlyDocTest.java) { #resolve }

Alternatively the `IO(Dns)` actor can be interacted with directly. `async-dns` protocol uses `DnsProtocol.Resolve` and `DnsProtocol.Resolved`. 

Async-DNS API:

Scala
:  @@snip [IODocSpec.scala](/docs/src/test/scala/docs/actor/io/dns/DnsCompileOnlyDocSpec.scala) { #actor-api-async }

Java
:  @@snip [DnsCompileOnlyDocTest.java](/docs/src/test/java/jdocs/actor/io/dns/DnsCompileOnlyDocTest.java) { #actor-api-async }

The Async DNS provider has the following advantages:

* No JVM DNS caching. It is expected that future versions will expose more caching related information.
* No blocking. `InetAddress` resolving is a blocking operation.
* Exposes `SRV`, `A` and `AAAA` records.

Async DNS starts each lookup over UDP and falls back to TCP when a matching response is truncated.
A matching non-truncated UDP response can still complete the lookup and drop the pending TCP request.
If the TCP connection closes or fails before answering, that lookup fails immediately instead of waiting
for the resolve timeout. Switching to TCP does not reset the original timeout for that name server.


## SRV Records

To get DNS SRV records `pekko.io.dns.resolver` must be set to `async-dns` and `DnsProtocol.Resolve`'s requestType
must be set to `DnsProtocol.Srv` 

Scala
:  @@snip [IODocSpec.scala](/docs/src/test/scala/docs/actor/io/dns/DnsCompileOnlyDocSpec.scala) { #srv }

Java
:  @@snip [DnsCompileOnlyDocTest.java](/docs/src/test/java/jdocs/actor/io/dns/DnsCompileOnlyDocTest.java) { #srv }

The `DnsProtocol.Resolved` will contain `org.apache.pekko.io.dns.SRVRecord`s.






