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

import com.typesafe.config.Config;
import docs.remoting.MlKemTlsDocSpec;
import jdocs.AbstractJavaTest;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.actor.BootstrapSetup;
import org.apache.pekko.actor.setup.ActorSystemSetup;
import org.apache.pekko.remote.artery.tcp.SSLEngineProviderSetup;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Test;

/** Runs the usage example of the ML-KEM documentation. MlKemTlsDocSpec has the full tests. */
public class MlKemTlsDocTest extends AbstractJavaTest {

  @Test
  public void useBouncyCastleWithSSLEngineProviderSetup() {
    Config config = MlKemTlsDocSpec.arteryConfigRequiringMlKem();
    // #bouncy-castle-setup
    ActorSystemSetup setup =
        ActorSystemSetup.create(
            BootstrapSetup.create(config),
            SSLEngineProviderSetup.create(system -> new BouncyCastleSSLEngineProvider(system)));
    ActorSystem nodeA = ActorSystem.create("nodeA", setup);
    // #bouncy-castle-setup
    ActorSystem nodeB = ActorSystem.create("nodeB", setup);
    try {
      MlKemTlsDocSpec.roundTrip(nodeA, nodeB);
    } finally {
      TestKit.shutdownActorSystem(nodeA);
      TestKit.shutdownActorSystem(nodeB);
    }
  }
}
