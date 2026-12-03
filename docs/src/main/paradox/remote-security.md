---
project.description: Details about security aspects of the remoting module for Apache Pekko Cluster.
---
<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Remote Security

An @apidoc[actor.ActorSystem] should not be exposed via @ref:[Pekko Cluster](typed/cluster.md) or
@ref:[Pekko Remote](remoting-artery.md) over plain Aeron/UDP or TCP to an untrusted network, such as the Internet.
It should be protected by network security, such as a firewall. If that is not considered enough protection,
@ref:[TLS with mutual authentication](#remote-tls) should be enabled.

Best practice is that Pekko remoting nodes should only be accessible from the adjacent network. Note that if TLS is
enabled with mutual authentication there is still a risk that an attacker can gain access to a valid certificate by
compromising any node with certificates issued by the same internal PKI tree.

By default, @ref:[Java serialization](serialization.md#java-serialization) is disabled in Pekko. That is also a security
best practice because of its multiple
[known attack surfaces](https://docs.oracle.com/en/java/javase/25/core/addressing-serialization-vulnerabilities.html).

<a id="remote-tls"></a>
## Configuring SSL/TLS for Pekko Remoting

In addition to what is described here, see also @ref:[mTLS with rotated certificates in Kubernetes](#mtls-with-rotated-certificates-in-kubernetes).

SSL can be used as the remote transport by using the `tls-tcp` transport:

```
pekko.remote.artery {
  transport = tls-tcp
}
```

Next the actual SSL/TLS parameters have to be configured:

```
pekko.remote.artery {
  transport = tls-tcp

  ssl.config-ssl-engine {
    key-store = "/example/path/to/mykeystore.jks"
    trust-store = "/example/path/to/mytruststore.jks"

    key-store-password = ${SSL_KEY_STORE_PASSWORD}
    key-password = ${SSL_KEY_PASSWORD}
    trust-store-password = ${SSL_TRUST_STORE_PASSWORD}

    protocol = "TLSv1.3"

    enabled-algorithms = [TLS_AES_256_GCM_SHA384]
  }
}
```

Always use [substitution from environment variables](https://github.com/lightbend/config#optional-system-or-env-variable-overrides)
for passwords. Don't define real passwords in config files.

According to [RFC 9325](https://www.rfc-editor.org/rfc/rfc9325.html) (which obsoletes RFC 7525), the recommended
algorithms to use with TLS 1.2 are:

 * TLS_DHE_RSA_WITH_AES_128_GCM_SHA256
 * TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256
 * TLS_DHE_RSA_WITH_AES_256_GCM_SHA384
 * TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384

For TLS 1.3, these are good options:

 * TLS_AES_128_GCM_SHA256
 * TLS_AES_256_GCM_SHA384
 * TLS_CHACHA20_POLY1305_SHA256

You should always check the latest information about security and algorithm recommendations before configuring your
system.

Since Pekko remoting is inherently @ref:[peer-to-peer](general/remoting.md#symmetric-communication), both the key-store
and trust-store need to be configured on each remoting node participating in the cluster.

The official [Java Secure Socket Extension documentation](https://docs.oracle.com/en/java/javase/25/security/java-secure-socket-extension-jsse-reference-guide.html)
as well as the [Oracle documentation on creating KeyStore and TrustStores](https://docs.oracle.com/cd/E19509-01/820-3503/6nf1il6er/index.html)
are both great resources to research when setting up security on the JVM. Please consult those resources when
troubleshooting and configuring SSL.

Mutual authentication between TLS peers is enabled by default. Mutual authentication means that the passive side
(the TLS server side) of a connection will also request and verify a certificate from the connecting peer.
Without this mode only the client side is requesting and verifying certificates. While Pekko is a peer-to-peer
technology, each connection between nodes starts out from one side (the "client") towards the other (the "server").

Note that if TLS is enabled with mutual authentication there is still a risk that an attacker can gain access to a
valid certificate by compromising any node with certificates issued by the same internal PKI tree.

It's recommended that you enable hostname verification with
`pekko.remote.artery.ssl.config-ssl-engine.hostname-verification=on`.
When enabled it will verify that the destination hostname matches the hostname in the peer's certificate.

In deployments where hostnames are dynamic and not known up front it can make sense to leave the hostname verification
off.

You have a few choices how to set up certificates and hostname verification:

* Have a single set of keys and a single certificate for all nodes and *disable* hostname checking
    * The single set of keys and the single certificate is distributed to all nodes. The certificate can
      be self-signed as it is distributed both as a certificate for authentication but also as the trusted certificate.
    * If the keys/certificate are lost, someone else can connect to your cluster.
    * Adding nodes to the cluster is simple as the key material can be deployed / distributed to the new node.
* Have a single set of keys and a single certificate for all nodes that contains all of the host names and *enable*
  hostname checking.
    * This means that only the hosts mentioned in the certificate can connect to the cluster.
    * It cannot be checked, though, if the node you talk to is actually the node it is supposed to be (or if it is one
      of the other nodes). This seems like a minor restriction as you'll have to trust all cluster nodes the same in a
      Pekko cluster anyway.
    * The certificate can be self-signed in which case the same single certificate is distributed and trusted on all
      nodes (but see the next bullet).
    * Adding a new node means that its host name needs to conform to the trusted host names in the certificate.
      That either means to foresee new hosts, use a wildcard certificate, or use a full CA in the first place,
      so you can later issue more certificates if more nodes are to be added.
    * If a certificate is stolen, it can only be used to connect to the cluster from a node reachable via a hostname
      that is trusted in the certificate. It would require tampering with DNS to allow other nodes to get access to
      the cluster.
* Have a CA and then keys/certificates, one for each node, and *enable* host name checking.
    * Basically like internet HTTPS but that you only trust the internal CA and then issue certificates for each new node.
    * Needs a PKI, the CA certificate is trusted on all nodes, the individual certificates are used for authentication.
    * Only the CA certificate and the key/certificate for a node is distributed.
    * If keys/certificates are stolen, only the same node can access the cluster (unless DNS is tampered with as well).
      You can revoke single certificates.

### Custom post-handshake session verification

After every successful TLS handshake, Pekko calls back into the configured `SSLEngineProvider` to allow additional
verification of the session:

```
def verifyClientSession(hostname: String, session: SSLSession): Option[Throwable]
def verifyServerSession(hostname: String, session: SSLSession): Option[Throwable]
```

Returning `None` accepts the session. Returning `Some(cause)` rejects it and the connection is failed with that cause.
`verifyClientSession` is called on the side that initiated the connection, `verifyServerSession` on the side that
accepted it.

The default `ConfigSSLEngineProvider` accepts every session that completed the handshake, because the certificate chain
has already been validated against the configured trust-store, and `hostname-verification` covers the usual case of
checking that you reached the host you expected. Prefer `hostname-verification=on` over a custom verifier whenever the
peer hostnames are known up front.

A verifier is useful for authorization checks the trust-store cannot express. A common example is a shared internal CA:
every node in the organisation holds a certificate signed by the same CA, so the trust-store accepts all of them, but
only a subset should be allowed into this particular cluster. Subclass `ConfigSSLEngineProvider` and inspect the peer
certificate:

@@snip [SSLEngineProviderDocSpec.scala](/docs/src/test/scala/docs/remoting/SSLEngineProviderDocSpec.scala) { #ssl-engine-provider-session-verification }

The provider is selected by class name, and the constructor taking a single `ActorSystem` is the one Pekko uses:

```
pekko.remote.artery {
  transport = tls-tcp
  ssl.ssl-engine-provider = "docs.remoting.ClusterScopedSSLEngineProvider"
}
```

Requiring mutual authentication is what makes these checks meaningful on the accepting side. With
`require-mutual-authentication = on` (the default) the accepting side requests a certificate from the connecting peer,
so the peer certificates are available in `verifyServerSession`. If mutual authentication is disabled, the connecting
peer presents no certificate and `getPeerCertificates` throws `SSLPeerUnverifiedException`.

@@@ note

Both methods are invoked on every handshake, so keep them cheap and non-blocking. Inspect only the already-parsed
`SSLSession`; do not perform I/O such as CRL or OCSP lookups inline.

@@@

The built-in `RotatingKeysSSLEngineProvider` uses this same mechanism: it deliberately does not use
`hostname-verification`, and instead verifies after the handshake that the peer certificate shares at least one subject
name (CN or SAN) with its own certificate. See
@ref:[mTLS with rotated certificates in Kubernetes](#mtls-with-rotated-certificates-in-kubernetes).

See also a description of the settings in the @ref:[Remote Configuration](remoting-artery.md#remote-configuration-artery)
section.

@@@ note

`random-number-generator` defaults to the platform `SecureRandom`, which is the recommended
setting. `SHA1PRNG` is a legacy algorithm: it draws a single seed at startup and never reseeds,
where the platform default mixes fresh kernel randomness into every request.

On Linux the seed comes from `securerandom.source` (`file:/dev/random` by default), overridable
with `-Djava.security.egd`. On older kernels `/dev/random` could block on hosts with little
entropy, which is the origin of the frequently suggested
`-Djava.security.egd=file:/dev/urandom`; current kernels do not block once the pool is seeded
at boot.

@@@

<a id="ml-kem"></a>
## ML-KEM key exchange

A hybrid ML-KEM key exchange for TLS 1.3 ([RFC 10024](https://www.rfc-editor.org/rfc/rfc10024.html)), such as
`X25519MLKEM768`, protects recorded traffic between nodes against being decrypted later by a quantum computer.
It applies to the `tls-tcp` transport. Only the key exchange changes: certificates and their signatures are the ones
in your key store.

Whether you need to do anything depends on the TLS implementation (the JSSE provider) of your Java runtime, not only
on its major version. JDK 27 supports the hybrid groups and prefers `X25519MLKEM768` by default
([JEP 527](https://openjdk.org/jeps/527)), and some vendors ship the same support in update releases of earlier JDKs.
On such a runtime, nodes already offer ML-KEM to each other, and still accept nodes that do not support it.

### Choosing the named groups

The `named-groups` setting of `pekko.remote.artery.ssl.config-ssl-engine` and of
`pekko.remote.artery.ssl.rotating-keys-engine` lists the groups of the key exchange, in order of preference.
It is passed to the TLS implementation with `SSLParameters.setNamedGroups`, and what it guarantees is what that
implementation does with it. The following describes the TLS implementation of the JDK (SunJSSE), which is the one
these two providers use unless another JSSE provider is registered ahead of it. It gives you two policies:

 * **Prefer ML-KEM.** List the ML-KEM group first and classical groups after it. This is a preference and not a
   guarantee: a peer without ML-KEM can still connect with a classical key exchange, and a peer with ML-KEM does not
   necessarily end up using it, see below.
 * **Require ML-KEM.** List only ML-KEM groups. The handshake with any peer that does not support one of them fails.
   Keep `protocol = "TLSv1.3"`, which is the default: the hybrid groups are not defined for TLS 1.2, and a TLS 1.2
   connection never uses them.

```
pekko.remote.artery {
  transport = tls-tcp

  ssl.config-ssl-engine {
    # prefer ML-KEM
    named-groups = ["X25519MLKEM768", "x25519", "secp256r1", "secp384r1"]

    # require ML-KEM
    # named-groups = ["X25519MLKEM768"]
  }
}
```

The default, an empty list, leaves the default groups of the Java runtime in place.

Things to be aware of:

 * Which group a connection uses depends on both nodes. The connecting node sends key shares for the first groups
   of its list, and the accepting node may use one of those shares even when both nodes support a group that it
   lists earlier ([RFC 9846, section 4.3.8](https://www.rfc-editor.org/rfc/rfc9846.html#section-4.3.8)). A node
   that prefers ML-KEM therefore uses it with a peer that also lists an ML-KEM group first, and may use a classical
   group with a peer that supports ML-KEM but lists it later. Only a list without classical groups rules them out.
 * Setting `named-groups` needs JDK 20 or later, because it uses `SSLParameters.setNamedGroups`. On earlier versions
   a node with the setting does not start, so that it cannot silently run with other groups than the configured ones.
   That check is only about the Java API. It does not tell whether the TLS implementation in use enforces the list.
 * A JSSE provider is allowed to ignore `SSLParameters.setNamedGroups`. If you register another JSSE provider
   ahead of the one of the JDK, check that it enforces the list before you rely on it to require ML-KEM, by
   connecting with a peer that only allows classical groups and seeing the handshake fail.
 * The Java runtime ignores names that its TLS implementation does not support. With a list that prefers ML-KEM,
   a runtime without ML-KEM support therefore uses the classical groups without any warning. With a list that only
   has unsupported names, every handshake fails.
 * The JDK does not report which group a connection negotiated. To check your deployment, look at the handshake with
   `-Djavax.net.debug=ssl:handshake`, or require ML-KEM on one node and see that the others still connect. That a
   node has the groups configured does not show what a connection negotiated.

### Rolling upgrades

Nodes can only connect when they have a group in common. To move a running cluster to requiring ML-KEM:

 1. Roll out a Java runtime, or one of the providers below, that supports ML-KEM, with a policy that prefers it.
    Old and new nodes keep connecting with a classical key exchange. New nodes that list an ML-KEM group first
    offer it to each other, which does not yet guarantee that every connection between them uses it.
 1. When every node supports ML-KEM, roll out the policy that requires it. From then on a connection is either
    made with ML-KEM or not at all.

<a id="ml-kem-bouncy-castle"></a>
### Bouncy Castle

If your Java runtime does not support the hybrid groups, which includes many builds of the JDK 17 baseline of
Apache Pekko, you can use another JSSE provider. An `SSLEngineProvider` can return the `SSLEngine` of any provider,
so this needs no additional Apache Pekko module. The examples below are complete and can be copied into your project.
They are run as tests in the Apache Pekko build, with the versions of the libraries named below.

[Bouncy Castle](https://www.bouncycastle.org/) has a TLS implementation (BCJSSE) that is written in Java and supports
the hybrid groups `X25519MLKEM768`, `SecP256r1MLKEM768` and `SecP384r1MLKEM1024`. Add its TLS and provider artifacts to
your project. The examples are tested with version $bouncycastle_version$:

@@dependency [sbt,Maven,Gradle] {
  group="org.bouncycastle"
  artifact="bctls-jdk18on"
  version="$bouncycastle_version$"
  group2="org.bouncycastle"
  artifact2="bcprov-jdk18on"
  version2="$bouncycastle_version$"
}

Copy this class into your project. It creates the engines from the same settings as the `ConfigSSLEngineProvider`:

Scala
:  @@snip [BouncyCastleEngines.scala](/docs/src/test/scala/docs/remoting/BouncyCastleEngines.scala) { #bouncy-castle }

Java
:  @@snip [BouncyCastleEngines.java](/docs/src/test/java/jdocs/remoting/BouncyCastleEngines.java) { #bouncy-castle }

and an `SSLEngineProvider` that uses it:

Scala
:  @@snip [BouncyCastleSSLEngineProvider.scala](/docs/src/test/scala/docs/remoting/BouncyCastleSSLEngineProvider.scala) { #bouncy-castle-artery }

Java
:  @@snip [BouncyCastleSSLEngineProvider.java](/docs/src/test/java/jdocs/remoting/BouncyCastleSSLEngineProvider.java) { #bouncy-castle-artery }

The provider is selected by class name, and reads the settings of `config-ssl-engine`:

```
pekko.remote.artery {
  transport = tls-tcp

  ssl.ssl-engine-provider = "docs.remoting.BouncyCastleSSLEngineProvider"

  ssl.config-ssl-engine {
    key-store = "/example/path/to/mykeystore.p12"
    trust-store = "/example/path/to/mytruststore.p12"

    key-store-password = ${SSL_KEY_STORE_PASSWORD}
    key-password = ${SSL_KEY_PASSWORD}
    trust-store-password = ${SSL_TRUST_STORE_PASSWORD}

    # require ML-KEM
    named-groups = ["X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024"]
  }
}
```

It can also be passed in when the `ActorSystem` is created:

Scala
:  @@snip [MlKemTlsDocSpec.scala](/docs/src/test/scala/docs/remoting/MlKemTlsDocSpec.scala) { #bouncy-castle-setup }

Java
:  @@snip [MlKemTlsDocTest.java](/docs/src/test/java/jdocs/remoting/MlKemTlsDocTest.java) { #bouncy-castle-setup }

Things to be aware of:

 * With this example `named-groups` works on JDK 17 as well, because the groups are set with the API of Bouncy Castle.
 * The node that accepts a connection decides which group is used. By default, Bouncy Castle selects the first group
   of the *connecting* peer's list that it also accepts, so a node that merely lists the ML-KEM groups first does not
   prefer them. The example calls `setUseNamedGroupsOrder(true)` for the accepting side, which makes it select the
   first group of *its own* list that the peer supports. Keep this call if the order of your list is meant as a
   preference. This behaviour and the call are specific to Bouncy Castle.
 * Create the key managers with the `KeyManagerFactory` of Bouncy Castle, as the example does. With an `SSLContext`
   of Bouncy Castle and key managers of the JDK's own TLS provider, handshakes work for RSA keys and fail for EC keys.
 * The example only allows TLS 1.3, and does not read the `protocol`, `enabled-algorithms` and
   `random-number-generator` settings.
 * By default, Bouncy Castle only matches a host name against the subject alternative names of a certificate, in line
   with [RFC 9525](https://www.rfc-editor.org/rfc/rfc9525.html). This matters when `hostname-verification` is on.
 * The example does not register the Bouncy Castle providers with `java.security.Security`, so the rest of the
   process keeps using the providers of the JDK. The Bouncy Castle providers still read the system and security
   properties that Bouncy Castle documents, such as `jdk.tls.namedGroups`.
 * Bouncy Castle does not report which group a connection negotiated.
 * The example reads the key store once. It does not reload rotated certificates and does not verify the session after
   the handshake as the `RotatingKeysSSLEngineProvider` does. On a Java runtime that supports ML-KEM, the
   `RotatingKeysSSLEngineProvider` can be used as it is, with its own `named-groups` setting.

<a id="ml-kem-conscrypt"></a>
### Conscrypt

[Conscrypt](https://github.com/google/conscrypt) is a JSSE provider backed by the native BoringSSL library, and an
alternative when performance matters. Recent versions offer `X25519MLKEM768` and prefer it by default, when
connecting and when accepting a connection. The examples are tested with version $conscrypt_version$:

@@dependency [sbt,Maven,Gradle] {
  group="org.conscrypt"
  artifact="conscrypt-openjdk-uber"
  version="$conscrypt_version$"
}

Copy this class into your project:

Scala
:  @@snip [ConscryptEngines.scala](/docs/src/test/scala/docs/remoting/ConscryptEngines.scala) { #conscrypt }

Java
:  @@snip [ConscryptEngines.java](/docs/src/test/java/jdocs/remoting/ConscryptEngines.java) { #conscrypt }

and an `SSLEngineProvider` that uses it:

Scala
:  @@snip [ConscryptSSLEngineProvider.scala](/docs/src/test/scala/docs/remoting/ConscryptSSLEngineProvider.scala) { #conscrypt-artery }

Java
:  @@snip [ConscryptSSLEngineProvider.java](/docs/src/test/java/jdocs/remoting/ConscryptSSLEngineProvider.java) { #conscrypt-artery }

It is selected and configured in the same way as the Bouncy Castle provider above.

Things to be aware of:

 * Create the trust managers with the `TrustManagerFactory` of Conscrypt, as the example does. With the trust
   managers of the JDK's own provider, TLS 1.3 handshakes fail.
 * The example uses the default groups of Conscrypt, which prefer ML-KEM and do not require it: a peer that only
   offers classical groups still connects. It does not read the `named-groups` setting.
 * Conscrypt reads the `jdk.tls.namedGroups` system property when an engine has no groups of its own. That is a
   setting for the whole process, which the other JSSE providers in it read as well.
 * Like Bouncy Castle, Conscrypt only matches a host name against the subject alternative names of a certificate.
 * `conscrypt-openjdk-uber` contains native code for several platforms. See the Conscrypt documentation for the
   artifacts of single platforms and for the JVM options that native code needs on recent JDKs.

For classic remoting see @ref:[ML-KEM key exchange](remoting.md#ml-kem-classic).

## mTLS with rotated certificates in Kubernetes

Pekko remoting has support for using mTLS certificates that are frequently rotated. This support is designed
to work with cert-manager and other Kubernetes-based secret providers with a minimum of configuration.
This feature is important for secure Pekko deployments because it helps prevent malicious hosts from joining the
Pekko Cluster or eavesdropping on cluster communication.

@@@ note { title="Service mesh" }

Encryption and authentication via a service mesh is not a replacement for Pekko Cluster remoting security. Pekko
Cluster communication has peer-to-peer addressing requirements as described in
@ref:[Service mesh](general/remoting.md#service-mesh).

@@@

The examples below use [cert-manager](https://cert-manager.io/) to provision the certificates needed by Pekko. The
Kubernetes cluster should have a standard [cert-manager installation](https://cert-manager.io/docs/installation/).

### Understanding the certificates

First, a few concepts: cert-manager has a concept of `Certificates` and `Issuers`. A Certificate is a Custom Resource
Definition (CRD) that cert-manager reconciles into a Kubernetes `Secret` containing a TLS certificate. The `Certificate`
references an `Issuer`, and the `Issuer` describes how Certificates that reference it should be issued.

In order to support frequently rotated certificates, Pekko can't just use a self-signed certificate. Self-signed
certificates need to be the same at both ends to authenticate each other properly, and during the time when the
certificate is being rotated, two different Pekko nodes may have different certificates. Instead, Pekko needs
certificates issued by a certificate authority (CA). The CA verifies whether a certificate should be trusted, so during
rotation both the old and the new certificate can work together because both are signed by the same CA.

The CA Issuer itself needs a certificate to do its signing, and this certificate can also be provisioned by
cert-manager. That certificate is not rotated in this example. Its private key never gets shared with anything outside
of cert-manager, and so rotating it is not as necessary. Because of this, it will use a self-signed certificate, and
provisioning that certificate can be done by using a cert-manager self-signed `Issuer` type.

In total, we'll have two issuers: a self-signed issuer that issues certificates for the CA issuer, and then that CA
issuer will issue frequently rotated certificates for the Pekko service to use. The self-signed issuer, certificate,
and CA issuer can be reused across different Pekko deployments.

### Kubernetes resources

First we deploy the self-signed issuer:

```
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: self-signed-issuer
spec:
  selfSigned: {}
```

We're creating this for the whole cluster. Self-signed issuers don't have any state or configuration, so there is no
reason to have more than one for your entire cluster.

Next we create a self-signed certificate for our CA issuer to use that references this issuer:

```
apiVersion: cert-manager.io/v1
kind: Certificate
metadata:
  name: pekko-tls-ca-certificate
  namespace: default
spec:
  issuerRef:
    name: self-signed-issuer
    kind: ClusterIssuer
  secretName: pekko-tls-ca-certificate
  commonName: default.pekko.cluster.local
  # 100 years
  duration: 876000h
  # 99 years
  renewBefore: 867240h
  isCA: true
  privateKey:
    rotationPolicy: Always
```

We've created this in the default namespace, which will be the same namespace that our Pekko service is deployed to.
If you're using a different namespace, you'll need to update accordingly.

The `commonName` isn't very important; it's not actually used anywhere, though may be useful for debugging why a
particular certificate isn't trusted by a service. We use a naming convention for common names and DNS names that
follows the pattern `<service-name>.<namespace>.pekko.cluster.local`. The CA uses the same convention without the
service name. This convention doesn't need to be followed, but it makes it easy to reason about the purpose of any
given certificate.

Now we create the CA issuer:

```
apiVersion: cert-manager.io/v1
kind: Issuer
metadata:
  name: pekko-tls-ca-issuer
  namespace: default
spec:
  ca:
    secretName: pekko-tls-ca-certificate
```

This uses the secret that we configured to be provisioned in the certificate above. Finally, we provision the
certificate that our Pekko service is going to use. We're assuming that the name of the service in this case is
`my-service`:

```
apiVersion: cert-manager.io/v1
kind: Certificate
metadata:
  name: my-service-pekko-tls-certificate
  namespace: default
spec:
  issuerRef:
    name: pekko-tls-ca-issuer
  secretName: my-service-pekko-tls-certificate
  dnsNames:
  - my-service.default.pekko.cluster.local
  duration: 24h
  renewBefore: 16h
  privateKey:
    rotationPolicy: Always
```

The actual `dnsName` configured isn't important for Kubernetes service discovery, since Pekko Cluster does not use
these names for looking up the service, as long as it's unique to the service within the issuer.
`RotatingKeysSSLEngineProvider` applies an authorization check after the TLS handshake and verifies that the peer
certificate shares at least one common subject name (CN or SAN) with its own certificate. Again, we're using the
naming convention for the `dnsName` mentioned above.

This certificate is configured to last for 24 hours, and rotate every 16 hours.

If you have more Pekko services that you wish to deploy in the same namespace, you can reuse the same CA Issuer. You
only need to deploy an additional Certificate for each service.

### Enable TLS with RotatingKeysSSLEngineProvider

Add the following Pekko configuration:

```
pekko.remote.artery {
  transport = tls-tcp
  ssl.ssl-engine-provider = "org.apache.pekko.remote.artery.tcp.ssl.RotatingKeysSSLEngineProvider"
}
```

This instructs Pekko to use TLS with the `RotatingKeysSSLEngineProvider`, an SSL engine provider that is designed to
pick up Kubernetes TLS secrets and poll the file system for when they get rotated. It also applies authorization by
matching subject names from the incoming certificate with the subject names of its own certificate.

`RotatingKeysSSLEngineProvider` does not use the `ssl.config-ssl-engine.hostname-verification` setting. It scopes peers
with the post-handshake subject-name authorization described above, so all nodes that should join the same cluster must
have at least one common subject name (CN or SAN), and unrelated services should use different subject identities or
issuers.

### Configuring the Kubernetes deployment

In the Kubernetes `Deployment` for the Pekko application you need to mount the certificate at the path
`/var/run/secrets/pekko-tls/rotating-keys-engine`. This is the default path that the `RotatingKeysSSLEngineProvider`
uses to pick up its certificates. Add the following volume to your pod:

```
      volumes:
      - name: pekko-tls
        secret:
          secretName: my-service-pekko-tls-certificate
```

And then you can mount that in your container:

```
        volumeMounts:
        - name: pekko-tls
          mountPath: /var/run/secrets/pekko-tls/rotating-keys-engine
```

The complete deployment YAML when adding those to the Deployment Spec from
@extref:[Deploying a Pekko Cluster to Kubernetes](pekko-management:kubernetes-deployment/preparing-for-production.html#deployment-spec):

```
apiVersion: apps/v1
kind: Deployment
metadata:
  labels:
    app: my-service
  name: my-service
  namespace: default
spec:
  replicas: 2
  selector:
    matchLabels:
      app: my-service
  template:
    metadata:
      labels:
        app: my-service
    spec:
      containers:
      - name: my-service
        image: my-service:latest
        readinessProbe:
          httpGet:
            path: /ready
            port: management
        livenessProbe:
          httpGet:
            path: /alive
            port: management
        ports:
        - name: management
          containerPort: 8558
          protocol: TCP
        - name: http
          containerPort: 8080
          protocol: TCP
        resources:
          limits:
            memory: 1024Mi
          requests:
            cpu: 2
            memory: 1024Mi
        volumeMounts:
        - name: pekko-tls
          mountPath: /var/run/secrets/pekko-tls/rotating-keys-engine
      volumes:
      - name: pekko-tls
        secret:
          secretName: my-service-pekko-tls-certificate
```

## Untrusted Mode

As soon as an actor system can connect to another remotely, it may in principle
send any possible message to any actor contained within that remote system. One
example may be sending a @apidoc[actor.PoisonPill] to the system guardian, shutting
that system down. This is not always desired, and it can be disabled with the
following setting:

```
pekko.remote.artery.untrusted-mode = on
```

This disallows sending of system messages (actor life-cycle commands,
DeathWatch, etc.) and any message extending @apidoc[actor.PossiblyHarmful] to the
system on which this flag is set. Should a client send them nonetheless they
are dropped and logged (at DEBUG level in order to reduce the possibilities for
a denial of service attack). `PossiblyHarmful` covers the predefined
messages like @apidoc[actor.PoisonPill] and @apidoc[actor.Kill], but it can also be added
as a marker trait to user-defined messages.

@@@ warning

Untrusted mode does not give full protection against attacks by itself.
It makes it slightly harder to perform malicious or unintended actions but
it should be noted that @ref:[Java serialization](serialization.md#java-serialization)
should still not be enabled.
Additional protection can be achieved when running in an untrusted network by
network security (e.g. firewalls) and/or enabling @ref:[TLS with mutual authentication](#remote-tls).

@@@

Messages sent with actor selection are by default discarded in untrusted mode, but
permission to receive actor selection messages can be granted to specific actors
defined in configuration:

```
pekko.remote.artery.trusted-selection-paths = ["/user/receptionist", "/user/namingService"]
```

The actual message must still not be of type `PossiblyHarmful`.

In summary, the following operations are ignored by a system configured in
untrusted mode when incoming via the remoting layer:

 * remote deployment (which also means no remote supervision)
 * remote DeathWatch
 * @apidoc[system.stop()](actor.ActorRefFactory) {scala="#stop(actor:org.apache.pekko.actor.ActorRef):Unit" java="#stop(org.apache.pekko.actor.ActorRef)"}, @apidoc[actor.PoisonPill], @apidoc[actor.Kill]
 * sending any message which extends from the @apidoc[actor.PossiblyHarmful] marker
   interface, which includes @apidoc[actor.Terminated]
 * messages sent with actor selection, unless destination defined in `trusted-selection-paths`.

@@@ note

Enabling the untrusted mode does not remove the capability of the client to
freely choose the target of its message sends, which means that messages not
prohibited by the above rules can be sent to any actor in the remote system.
It is good practice for a client-facing system to only contain a well-defined
set of entry point actors, which then forward requests (possibly after
performing validation) to another actor system containing the actual worker
actors. If messaging between these two server-side systems is done using
local @apidoc[actor.ActorRef] (they can be exchanged safely between actor systems
within the same JVM), you can restrict the messages on this interface by
marking them @apidoc[actor.PossiblyHarmful] so that a client cannot forge them.

@@@
