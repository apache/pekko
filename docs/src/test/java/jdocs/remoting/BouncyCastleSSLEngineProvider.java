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

// #bouncy-castle-artery
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.remote.artery.tcp.SSLEngineProvider;
import scala.Option;

/**
 * For Artery, selected with pekko.remote.artery.ssl.ssl-engine-provider =
 * "jdocs.remoting.BouncyCastleSSLEngineProvider"
 */
public class BouncyCastleSSLEngineProvider implements SSLEngineProvider {
  private final BouncyCastleEngines engines;

  public BouncyCastleSSLEngineProvider(ActorSystem system) {
    engines =
        new BouncyCastleEngines(
            system.settings().config().getConfig("pekko.remote.artery.ssl.config-ssl-engine"));
  }

  @Override
  public SSLEngine createServerSSLEngine(String hostname, int port) {
    return engines.serverEngine();
  }

  @Override
  public SSLEngine createClientSSLEngine(String hostname, int port) {
    return engines.clientEngine(hostname, port);
  }

  @Override
  public Option<Throwable> verifyClientSession(String hostname, SSLSession session) {
    return Option.empty();
  }

  @Override
  public Option<Throwable> verifyServerSession(String hostname, SSLSession session) {
    return Option.empty();
  }
}
// #bouncy-castle-artery
