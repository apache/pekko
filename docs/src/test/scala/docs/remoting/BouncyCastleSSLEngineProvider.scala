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

package docs.remoting

// #bouncy-castle-artery
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.remote.artery.tcp.SSLEngineProvider

/**
 * For Artery, selected with
 * `pekko.remote.artery.ssl.ssl-engine-provider = "docs.remoting.BouncyCastleSSLEngineProvider"`
 */
class BouncyCastleSSLEngineProvider(system: ActorSystem)
    extends SSLEngineProvider {

  private val engines = new BouncyCastleEngines(
    system.settings.config.getConfig("pekko.remote.artery.ssl.config-ssl-engine"))

  override def createServerSSLEngine(hostname: String, port: Int): SSLEngine =
    engines.serverEngine()

  override def createClientSSLEngine(hostname: String, port: Int): SSLEngine =
    engines.clientEngine(hostname, port)

  override def verifyClientSession(hostname: String, session: SSLSession): Option[Throwable] =
    None

  override def verifyServerSession(hostname: String, session: SSLSession): Option[Throwable] =
    None
}
// #bouncy-castle-artery
