/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.util

import scala.collection.immutable.HashMap

private[pekko] final case class WildcardIndex[T](
    wildcardTree: WildcardTree[T] = WildcardTree[T](),
    doubleWildcardTree: WildcardTree[T] = WildcardTree[T]()) {

  def insert(elems: Array[String], d: T): WildcardIndex[T] = elems.lastOption match {
    case Some("**") => copy(doubleWildcardTree = doubleWildcardTree.insert(elems.iterator, d))
    case Some(_)    => copy(wildcardTree = wildcardTree.insert(elems.iterator, d))
    case _          => this
  }

  def find(elems: Iterable[String]): Option[T] =
    (if (wildcardTree.isEmpty) {
       if (doubleWildcardTree.isEmpty) {
         WildcardTree[T]() // empty
       } else {
         doubleWildcardTree.findWithTerminalDoubleWildcard(elems.iterator)
       }
     } else {
       val withSingleWildcard = wildcardTree.findWithSingleWildcard(elems.iterator)
       if (withSingleWildcard.data.isEmpty) {
         doubleWildcardTree.findWithTerminalDoubleWildcard(elems.iterator)
       } else {
         withSingleWildcard
       }
     }).data

  def isEmpty: Boolean = wildcardTree.isEmpty && doubleWildcardTree.isEmpty

}

private[pekko] object WildcardTree {
  private val empty = new WildcardTree[Nothing]()
  def apply[T](): WildcardTree[T] = empty.asInstanceOf[WildcardTree[T]]
}

private[pekko] final case class WildcardTree[T](
    data: Option[T] = None,
    children: Map[String, WildcardTree[T]] = HashMap[String, WildcardTree[T]](),
    wildcardSuffixChildren: Map[String, WildcardTree[T]] = HashMap[String, WildcardTree[T]]()) {

  def isEmpty: Boolean = data.isEmpty && children.isEmpty && wildcardSuffixChildren.isEmpty

  def insert(elems: Iterator[String], d: T): WildcardTree[T] =
    if (!elems.hasNext) {
      copy(data = Some(d))
    } else {
      val e = elems.next()
      if (e != "**" && e.endsWith("**"))
        throw new IllegalArgumentException(
          "double wildcard can't be used as a suffix (e.g. /user/actor**), only as a full subPath element (e.g. /user/actor/**)")
      else if (e != "*" && e != "**" && e.endsWith("*")) {
        val prefix = e.stripSuffix("*")
        copy(
          wildcardSuffixChildren = wildcardSuffixChildren
            .updated(prefix, wildcardSuffixChildren.getOrElse(prefix, WildcardTree[T]()).insert(elems, d)))
      } else
        copy(children = children.updated(e, children.getOrElse(e, WildcardTree[T]()).insert(elems, d)))
    }

  private def findMatchingSuffix(nextElement: String, elems: Iterator[String])(
      search: (WildcardTree[T], Iterator[String]) => WildcardTree[T]): WildcardTree[T] = {
    if (wildcardSuffixChildren.isEmpty) {
      WildcardTree[T]()
    } else {
      var singleKey: String = null
      var singleBranch: WildcardTree[T] = null
      var matches: List[(String, WildcardTree[T])] = Nil

      val it = wildcardSuffixChildren.iterator
      while (it.hasNext) {
        val (key, branch) = it.next()
        if (nextElement.startsWith(key)) {
          if (singleBranch eq null) {
            singleKey = key
            singleBranch = branch
          } else {
            if (matches.isEmpty) matches = (singleKey, singleBranch) :: Nil
            matches = (key, branch) :: matches
          }
        }
      }

      if (singleBranch eq null) {
        WildcardTree[T]()
      } else if (matches.isEmpty) {
        search(singleBranch, elems)
      } else {
        val rest = elems.toVector
        // Distinct prefixes of the same element always have distinct lengths.
        val ordered = matches.sortBy { case (key, _) => -key.length }
        val branchIt = ordered.iterator
        var found = WildcardTree[T]()
        while (found.data.isEmpty && branchIt.hasNext) {
          val (_, branch) = branchIt.next()
          found = search(branch, rest.iterator)
        }
        found
      }
    }
  }

  def findWithSingleWildcard(elems: Iterator[String]): WildcardTree[T] =
    if (!elems.hasNext) this
    else {
      val nextElement = elems.next()
      children.get(nextElement) match {
        case Some(branch) => branch.findWithSingleWildcard(elems)
        case None         =>
          children.get("*") match {
            case Some(branch) => branch.findWithSingleWildcard(elems)
            case None         =>
              findMatchingSuffix(nextElement, elems)((branch, rest) => branch.findWithSingleWildcard(rest))
          }
      }
    }

  def findWithTerminalDoubleWildcard(
      elems: Iterator[String],
      alt: WildcardTree[T] = WildcardTree[T]()): WildcardTree[T] = {
    if (!elems.hasNext) {
      if (data.isDefined) this else alt
    } else {
      val newAlt = children.getOrElse("**", alt)
      val nextElement = elems.next()
      children.get(nextElement) match {
        case Some(branch) => branch.findWithTerminalDoubleWildcard(elems, newAlt)
        case None         =>
          children.get("*") match {
            case Some(branch) => branch.findWithTerminalDoubleWildcard(elems, newAlt)
            case None         =>
              val suffixMatch = findMatchingSuffix(nextElement, elems)((branch, rest) =>
                branch.findWithTerminalDoubleWildcard(rest, WildcardTree[T]()))
              if (suffixMatch.data.isDefined) suffixMatch else newAlt
          }
      }
    }
  }
}
