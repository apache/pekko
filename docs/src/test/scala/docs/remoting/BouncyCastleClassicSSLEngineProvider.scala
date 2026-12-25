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

// #bouncy-castle-classic
import javax.net.ssl.SSLEngine

import scala.annotation.nowarn

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.remote.transport.netty.SSLEngineProvider

/**
 * For classic remoting, selected with
 * `pekko.remote.classic.netty.ssl.ssl-engine-provider = "docs.remoting.BouncyCastleClassicSSLEngineProvider"`
 */
@nowarn("msg=deprecated")
class BouncyCastleClassicSSLEngineProvider(system: ActorSystem)
    extends SSLEngineProvider {

  private val engines = new BouncyCastleEngines(
    system.settings.config.getConfig("pekko.remote.classic.netty.ssl.security"))

  override def createServerSSLEngine(): SSLEngine =
    engines.serverEngine()

  override def createClientSSLEngine(): SSLEngine =
    engines.clientEngine()

  override def createClientSSLEngine(hostname: String, port: Int): SSLEngine =
    engines.clientEngine(hostname, port)
}
// #bouncy-castle-classic
