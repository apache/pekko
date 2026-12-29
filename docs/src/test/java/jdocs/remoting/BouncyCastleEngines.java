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

package jdocs.remoting;

// #bouncy-castle
import com.typesafe.config.Config;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Provider;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.BCSSLEngine;
import org.bouncycastle.jsse.BCSSLParameters;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

/**
 * TLS 1.3 engines of the Bouncy Castle provider (BCJSSE), for a hybrid ML-KEM key exchange.
 *
 * <p>Reads key-store, key-store-password, key-password, trust-store, trust-store-password,
 * named-groups, require-mutual-authentication and hostname-verification from the given config, with
 * the meaning they have for the ConfigSSLEngineProvider of Pekko.
 */
public final class BouncyCastleEngines {
  // The providers are passed to the factories below, they are not registered with
  // java.security.Security.
  private final Provider provider = new BouncyCastleJsseProvider(new BouncyCastleProvider());

  private final String[] namedGroups;
  private final boolean requireMutualAuthentication;
  private final boolean hostnameVerification;
  private final SSLContext sslContext;

  public BouncyCastleEngines(Config config) {
    namedGroups = config.getStringList("named-groups").toArray(new String[0]);
    requireMutualAuthentication = config.getBoolean("require-mutual-authentication");
    hostnameVerification = config.getBoolean("hostname-verification");
    try {
      sslContext = createSslContext(config);
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalArgumentException("TLS could not be set up: " + e.getMessage(), e);
    }
  }

  private SSLContext createSslContext(Config config) throws GeneralSecurityException, IOException {
    // Use the key managers of Bouncy Castle: with those of the JDK's provider, handshakes
    // fail for EC keys.
    KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance("PKIX", provider);
    keyManagerFactory.init(
        loadKeyStore(config.getString("key-store"), config.getString("key-store-password")),
        config.getString("key-password").toCharArray());
    TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance("PKIX", provider);
    trustManagerFactory.init(
        loadKeyStore(config.getString("trust-store"), config.getString("trust-store-password")));

    SSLContext context = SSLContext.getInstance("TLSv1.3", provider);
    context.init(keyManagerFactory.getKeyManagers(), trustManagerFactory.getTrustManagers(), null);
    return context;
  }

  private static KeyStore loadKeyStore(String file, String password)
      throws GeneralSecurityException, IOException {
    KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
    try (InputStream in = Files.newInputStream(Paths.get(file))) {
      keyStore.load(in, password.toCharArray());
    }
    return keyStore;
  }

  public SSLEngine serverEngine() {
    SSLEngine engine = sslContext.createSSLEngine();
    engine.setUseClientMode(false);
    // the peer has to present a certificate that the trust store accepts, do not leave this out
    engine.setNeedClientAuth(requireMutualAuthentication);
    // select the group by the order of named-groups, by default Bouncy Castle follows the
    // order of the peer
    return configure(engine, true);
  }

  public SSLEngine clientEngine(String hostname, int port) {
    SSLEngine engine = sslContext.createSSLEngine(hostname, port);
    engine.setUseClientMode(true);
    if (hostnameVerification) {
      SSLParameters params = engine.getSSLParameters();
      params.setEndpointIdentificationAlgorithm("HTTPS");
      engine.setSSLParameters(params);
    }
    return configure(engine, false);
  }

  /** A client engine that does not know the host name of the peer, and so cannot verify it. */
  public SSLEngine clientEngine() {
    SSLEngine engine = sslContext.createSSLEngine();
    engine.setUseClientMode(true);
    return configure(engine, false);
  }

  private SSLEngine configure(SSLEngine engine, boolean useNamedGroupsOrder) {
    // the hybrid ML-KEM groups are only defined for TLS 1.3
    engine.setEnabledProtocols(new String[] {"TLSv1.3"});
    // an empty list keeps the default groups of Bouncy Castle
    if (namedGroups.length > 0) {
      BCSSLEngine bcEngine = (BCSSLEngine) engine;
      BCSSLParameters params = bcEngine.getParameters();
      params.setNamedGroups(namedGroups);
      params.setUseNamedGroupsOrder(useNamedGroupsOrder);
      bcEngine.setParameters(params);
    }
    return engine;
  }
}
// #bouncy-castle
