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

package org.apache.pekko.actor.typed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.time.Duration;
import org.apache.pekko.actor.ClassicActorSystemProvider;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.pattern.CircuitBreaker;
import org.junit.jupiter.api.Test;
import scala.jdk.javaapi.DurationConverters;

public class CircuitBreakerLookupTest {

  @Test
  public void lookupNamedCircuitBreakerWithTypedActorSystem() throws Exception {
    final Config config =
        ConfigFactory.parseString(
            "pekko.circuit-breaker.identified {\n"
                + "  max-failures = 1\n"
                + "  call-timeout = 100 ms\n"
                + "  reset-timeout = 200 ms\n"
                + "}\n");
    try (ActorSystem<Void> typedSystem =
        ActorSystem.create(Behaviors.empty(), "CircuitBreakerLookupTest", config)) {
      final ClassicActorSystemProvider provider = typedSystem;

      final CircuitBreaker fromTyped = CircuitBreaker.lookup("identified", typedSystem);
      final CircuitBreaker fromProvider = CircuitBreaker.lookup("identified", provider);
      final CircuitBreaker fromClassic =
          CircuitBreaker.lookup("identified", typedSystem.classicSystem());
      final CircuitBreaker other = CircuitBreaker.lookup("other", typedSystem);

      assertSame(fromTyped, fromProvider);
      assertSame(fromTyped, fromClassic);
      assertNotSame(fromTyped, other);
      assertEquals(Duration.ofMillis(200), DurationConverters.toJava(fromTyped.resetTimeout()));
      assertEquals("ok", fromTyped.callWithSyncCircuitBreaker(() -> "ok"));
      assertEquals(Duration.ofSeconds(15), DurationConverters.toJava(other.resetTimeout()));
    }
  }
}
