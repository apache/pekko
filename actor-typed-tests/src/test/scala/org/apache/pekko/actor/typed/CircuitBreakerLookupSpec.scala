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

package org.apache.pekko.actor.typed

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ ClassicActorSystemProvider, ExtendedActorSystem }
import pekko.actor.testkit.typed.scaladsl.{ LogCapturing, ScalaTestWithActorTestKit }
import pekko.pattern.CircuitBreaker

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object CircuitBreakerLookupSpec {
  def lookupWithImplicitTyped(id: String)(implicit typedSystem: ActorSystem[?]): CircuitBreaker =
    CircuitBreaker(id)
}

class CircuitBreakerLookupSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.parseString("""
      pekko.circuit-breaker {
        identified {
          max-failures = 1
          call-timeout = 100 ms
          reset-timeout = 200 ms
        }
      }
    """))
    with AnyWordSpecLike
    with LogCapturing {

  "Named CircuitBreaker lookup with a typed ActorSystem" must {

    "work with implicit and explicit typed ActorSystem without casting" in {
      val typedSystem: ActorSystem[?] = system
      val provider: ClassicActorSystemProvider = typedSystem

      val fromImplicitSystem = CircuitBreaker("identified")
      val fromImplicitTyped = CircuitBreakerLookupSpec.lookupWithImplicitTyped("identified")(typedSystem)
      val fromExplicitTyped = CircuitBreaker("identified")(typedSystem)
      val fromExplicitProvider = CircuitBreaker("identified")(provider)
      val fromClassic = CircuitBreaker("identified")(typedSystem.classicSystem)
      val fromJavaTyped = CircuitBreaker.lookup("identified", typedSystem)
      val fromJavaClassic = CircuitBreaker.lookup("identified", typedSystem.classicSystem)
      val other = CircuitBreaker("other")

      fromImplicitSystem.resetTimeout should ===(200.millis)
      fromImplicitSystem.withSyncCircuitBreaker("ok") should ===("ok")
      fromImplicitTyped shouldBe theSameInstanceAs(fromImplicitSystem)
      fromExplicitTyped shouldBe theSameInstanceAs(fromImplicitSystem)
      fromExplicitProvider shouldBe theSameInstanceAs(fromImplicitSystem)
      fromClassic shouldBe theSameInstanceAs(fromImplicitSystem)
      fromJavaTyped shouldBe theSameInstanceAs(fromImplicitSystem)
      fromJavaClassic shouldBe theSameInstanceAs(fromImplicitSystem)
      other should not be theSameInstanceAs(fromImplicitSystem)
      other.resetTimeout should ===(15.seconds)
    }

    "require explicit system when both implicit ExtendedActorSystem and typed ActorSystem are in scope" in {
      val expected = CircuitBreaker("identified")
      val (fromTyped, fromExtended) = {
        implicit val typedSystem: ActorSystem[?] = system
        implicit val extendedSystem: ExtendedActorSystem = system.classicSystem.asInstanceOf[ExtendedActorSystem]

        "CircuitBreaker(\"identified\")" shouldNot compile
        (CircuitBreaker("identified")(typedSystem), CircuitBreaker("identified")(extendedSystem))
      }

      fromTyped shouldBe theSameInstanceAs(expected)
      fromExtended shouldBe theSameInstanceAs(expected)
    }
  }
}
