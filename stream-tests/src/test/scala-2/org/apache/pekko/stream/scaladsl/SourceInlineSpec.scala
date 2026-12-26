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

package org.apache.pekko.stream.scaladsl

import scala.reflect.runtime.{ universe => ru }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SourceInlineSpec extends AnyWordSpec with Matchers {

  private val LambdaSignatures = List(
    "$anonfun$cycle$1(scala.Function0): scala.collection.Iterator",
    "$anonfun$cycle$2(scala.collection.Iterator): scala.collection.Iterator",
    "$anonfun$cycle$3(scala.Function0, scala.Function1): scala.collection.Iterator",
    "$anonfun$futureSource$1(java.lang.NullPointerException, org.apache.pekko.NotUsed): scala.concurrent.Future",
    "$anonfun$futureSource$2(java.lang.Object): scala.concurrent.Future",
    "$anonfun$futureSource$3(java.lang.Throwable, org.apache.pekko.NotUsed): scala.concurrent.Future")

  private def alternatives(name: String): List[ru.MethodSymbol] =
    ru.typeOf[Source.type].member(ru.TermName(name)).alternatives.map(_.asMethod)

  private def isInline(method: ru.MethodSymbol): Boolean =
    method.annotations.exists(_.tree.tpe =:= ru.typeOf[inline])

  "The Source factories" must {
    // Scala 2 callers built with the inliner copy these bodies, so a fix would not reach them without recompiling.
    List("apply", "cycle", "future", "futureSource").foreach { name =>
      s"not ask callers to inline $name" in {
        val methods = alternatives(name)
        methods should not be empty
        methods.filter(isInline) shouldBe empty
      }
    }

    // The inliner also copies methods that take a function literal, even without `@inline`.
    "keep callers from inlining cycle" in {
      val annotations = alternatives("cycle").flatMap(_.annotations.map(_.tree.tpe))
      annotations.exists(_ =:= ru.typeOf[noinline]) shouldBe true
    }

    "keep the lambdas that inlined callers built against 2.0.0 or 2.1.0 link to" in {
      val lambdas = Source.getClass.getMethods.filter(_.getName.startsWith("$anonfun$")).map { method =>
        s"${method.getName}(${method.getParameterTypes.map(_.getName).mkString(", ")}): ${method.getReturnType.getName}"
      }
      lambdas should contain allElementsOf LambdaSignatures
    }
  }
}
