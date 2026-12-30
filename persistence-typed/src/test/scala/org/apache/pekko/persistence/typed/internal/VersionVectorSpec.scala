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

package org.apache.pekko.persistence.typed.internal

import scala.collection.immutable.TreeMap

import org.apache.pekko
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.crdt.ORSet

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class VersionVectorSpec extends AnyWordSpec with Matchers {

  "VersionVector" must {

    "increment an existing key on OneVersionVector" in {
      val vv = VersionVector("DC-A", 3L).increment("DC-A")
      vv shouldBe a[OneVersionVector]
      vv.versionAt("DC-A") should ===(4L)
    }

    "increment an absent key on OneVersionVector to 1, matching ManyVersionVector" in {
      val one = VersionVector("DC-B", 5L)
      one shouldBe a[OneVersionVector]

      val incrementedOne = one.increment("DC-A")
      incrementedOne.versionAt("DC-B") should ===(5L)
      incrementedOne.versionAt("DC-A") should ===(1L)

      val many = ManyVersionVector(TreeMap("DC-B" -> 5L))
      val incrementedMany = many.increment("DC-A")
      incrementedOne should ===(incrementedMany)

      val chain = VersionVector.empty + "DC-B" + "DC-A"
      chain.versionAt("DC-B") should ===(1L)
      chain.versionAt("DC-A") should ===(1L)
    }

    "assign version 1 on first local ORSet add after merging a single remote replica's updates" in {
      val rA = ReplicaId("DC-A")
      val rB = ReplicaId("DC-B")

      val setA0 = ORSet.empty[String](rA)
      val op1 = setA0.add("e1")
      val setA1 = setA0.applyOperation(op1)
      val op2 = setA1.add("e2")
      val setA2 = setA1.applyOperation(op2)
      val op3 = setA2.add("e3")

      val setB = ORSet.empty[String](rB).applyOperation(op1).applyOperation(op2).applyOperation(op3)
      setB.vvector shouldBe a[OneVersionVector]
      setB.vvector.versionAt(rA.id) should ===(3L)

      val opB = setB.add("b1")
      val setB2 = setB.applyOperation(opB)
      setB2.vvector.versionAt(rA.id) should ===(3L)
      setB2.vvector.versionAt(rB.id) should ===(1L)
      setB2.elements should ===(Set("e1", "e2", "e3", "b1"))
    }
  }
}
