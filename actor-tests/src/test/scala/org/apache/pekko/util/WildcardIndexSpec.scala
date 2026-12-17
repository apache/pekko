/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.util

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class WildcardIndexSpec extends AnyWordSpec with Matchers {

  "wildcard index" must {
    "allow to insert elements using Arrays of strings" in {
      emptyIndex.insert(Array("a", "b"), 1) shouldBe a[WildcardIndex[?]]
      emptyIndex.insert(Array("a"), 1) shouldBe a[WildcardIndex[?]]
      emptyIndex.insert(Array.empty[String], 1) shouldBe a[WildcardIndex[?]]
    }

    "allow to find inserted elements" in {
      val tree = emptyIndex.insert(Array("a"), 1).insert(Array("a", "b"), 2).insert(Array("a", "c"), 3)
      tree.find(Array("a", "b")).get shouldBe 2
      tree.find(Array("a")).get shouldBe 1
      tree.find(Array("x")) shouldBe None
      tree.find(Array.empty[String]) shouldBe None
    }

    "match all elements in the subArray when it contains a wildcard" in {
      val tree1 = emptyIndex.insert(Array("a"), 1).insert(Array("a", "*"), 1)
      tree1.find(Array("z")) shouldBe None
      tree1.find(Array("a")).get shouldBe 1
      tree1.find(Array("a", "b")).get shouldBe 1
      tree1.find(Array("a", "x")).get shouldBe 1

      val tree2 = emptyIndex.insert(Array("a", "*"), 1).insert(Array("a", "*", "c"), 2)
      tree2.find(Array("z")) shouldBe None
      tree2.find(Array("a", "b")).get shouldBe 1
      tree2.find(Array("a", "x")).get shouldBe 1
      tree2.find(Array("a", "x", "c")).get shouldBe 2
      tree2.find(Array("a", "x", "y")) shouldBe None
    }

    "match all elements in the subArray when it contains a wildcard suffix" in {
      val tree1 = emptyIndex.insert(Array("a*"), 1).insert(Array("b", "c*"), 2)
      tree1.find(Array("z")) shouldBe None
      tree1.find(Array("a")).get shouldBe 1
      tree1.find(Array("aa")).get shouldBe 1
      tree1.find(Array("aa", "b")) shouldBe None
      tree1.find(Array("b", "c")).get shouldBe 2
      tree1.find(Array("b", "cc")).get shouldBe 2
      tree1.find(Array("b", "x")) shouldBe None

      val tree2 = emptyIndex.insert(Array("a", "b*"), 1).insert(Array("b", "c*", "d"), 2)
      tree2.find(Array("z")) shouldBe None
      tree2.find(Array("a", "b")).get shouldBe 1
      tree2.find(Array("a", "bb")).get shouldBe 1
      tree2.find(Array("a", "c")) shouldBe None
      tree2.find(Array("b", "c", "d")).get shouldBe 2
      tree2.find(Array("b", "cc", "d")).get shouldBe 2
      tree2.find(Array("b", "c", "x")) shouldBe None
      tree2.find(Array("b", "cc", "x")) shouldBe None
    }

    "fail when a double wildcard is used as a suffix" in {
      an[IllegalArgumentException] should be thrownBy emptyIndex.insert(Array("a**"), 1)
    }

    "never find anything when emptyIndex" in {
      emptyIndex.find(Array("a")) shouldBe None
      emptyIndex.find(Array("a", "b")) shouldBe None
      emptyIndex.find(Array.empty[String]) shouldBe None
    }

    "match all remaining elements when it contains a terminal double wildcard" in {
      val tree1 = emptyIndex.insert(Array("a", "**"), 1)
      tree1.find(Array("z")) shouldBe None
      tree1.find(Array("a", "b")).get shouldBe 1
      tree1.find(Array("a", "x")).get shouldBe 1
      tree1.find(Array("a", "x", "y")).get shouldBe 1

      val tree2 = emptyIndex.insert(Array("**"), 1)
      tree2.find(Array("anything", "I", "want")).get shouldBe 1
      tree2.find(Array("anything")).get shouldBe 1
    }

    "ignore non-terminal double wildcards" in {
      val tree = emptyIndex.insert(Array("a", "**", "c"), 1)
      tree.find(Array("a", "x", "y", "c")) shouldBe None
      tree.find(Array("a", "x", "y")) shouldBe None
    }

    "not report empty when containing only root wildcard suffix patterns" in {
      val tree = emptyIndex.insert(Array("a*"), 1)
      tree.isEmpty shouldBe false
      tree.find(Array("a")) shouldBe Some(1)
      tree.find(Array("abc")) shouldBe Some(1)
      tree.find(Array("b")) shouldBe None
    }

    "preserve existing suffix subtree when inserting another pattern with the same suffix" in {
      val tree = emptyIndex
        .insert(Array("a*", "x"), 1)
        .insert(Array("a*", "y"), 2)
      tree.find(Array("aa", "x")) shouldBe Some(1)
      tree.find(Array("aa", "y")) shouldBe Some(2)
      tree.find(Array("aa", "z")) shouldBe None
    }

    "backtrack across overlapping wildcard suffix branches and prefer longest prefix" in {
      val tree = emptyIndex
        .insert(Array("a*", "x"), 1)
        .insert(Array("ab*", "y"), 2)
      tree.find(Array("abc", "x")) shouldBe Some(1)
      tree.find(Array("abc", "y")) shouldBe Some(2)
      tree.find(Array("abc", "z")) shouldBe None

      val singleSeg = emptyIndex
        .insert(Array("a*"), 1)
        .insert(Array("ab*"), 2)
        .insert(Array("abc*"), 3)
      singleSeg.find(Array("abcd")) shouldBe Some(3)
      singleSeg.find(Array("abx")) shouldBe Some(2)
      singleSeg.find(Array("ax")) shouldBe Some(1)
    }

    "match wildcard suffix combined with terminal double wildcard" in {
      val tree = emptyIndex
        .insert(Array("**"), 9)
        .insert(Array("ab*", "b", "**"), 2)
        .insert(Array("a*", "x", "**"), 3)
      tree.isEmpty shouldBe false
      tree.find(Array("abc", "b", "c")) shouldBe Some(2)
      tree.find(Array("abc", "x", "y")) shouldBe Some(3)
      tree.find(Array("abc", "z", "y")) shouldBe Some(9)

      val nested = emptyIndex
        .insert(Array("**"), 9)
        .insert(Array("a*", "**"), 1)
        .insert(Array("a*", "b", "**"), 2)
      nested.find(Array("aa", "b")) shouldBe Some(1)
      nested.find(Array("aa", "b", "c")) shouldBe Some(2)
      nested.find(Array("aa")) shouldBe Some(9)

      val overlappingNested = emptyIndex
        .insert(Array("a*", "**"), 3)
        .insert(Array("ab*", "**"), 1)
        .insert(Array("ab*", "b", "**"), 2)
      overlappingNested.find(Array("abc", "b")) shouldBe Some(1)
      overlappingNested.find(Array("abc", "b", "c")) shouldBe Some(2)
    }

    "fall back to double wildcard when single wildcard reaches an intermediate node without data" in {
      val tree = emptyIndex
        .insert(Array("a*", "b"), 1)
        .insert(Array("**"), 2)
      tree.find(Array("aa", "b")) shouldBe Some(1)
      tree.find(Array("aa")) shouldBe Some(2)
    }
  }

  private val emptyIndex = WildcardIndex[Int]()
}
