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

package org.apache.pekko.remote.artery.tcp.ssl

import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters

import org.apache.pekko
import pekko.ConfigurationException
import pekko.annotation.InternalApi

/**
 * INTERNAL API
 *
 * Sets the named groups of the TLS key exchange with `SSLParameters.setNamedGroups`. That method
 * was added in JDK 20, so it is looked up with a `MethodHandle` to keep the JDK 17 baseline.
 *
 * `isSupported` only tells that the Java runtime has the method. Enforcing the groups is up to
 * the JSSE provider of the engine, which the JSSE API allows to ignore them.
 */
@InternalApi
private[remote] object NamedGroupsSupport {

  private val setNamedGroups: Option[MethodHandle] =
    try
      Some(
        MethodHandles
          .publicLookup()
          .findVirtual(
            classOf[SSLParameters],
            "setNamedGroups",
            MethodType.methodType(Void.TYPE, classOf[Array[String]])))
    catch {
      case _: NoSuchMethodException | _: IllegalAccessException => None
    }

  /**
   * Whether the Java runtime has `SSLParameters.setNamedGroups` (JDK 20 or later).
   */
  def isSupported: Boolean = setNamedGroups.isDefined

  /**
   * Fails when named groups are configured and the Java runtime cannot set them, so that a
   * node does not silently fall back to the default groups of the runtime.
   */
  def validate(namedGroups: Seq[String], configPath: String): Unit =
    if (namedGroups.nonEmpty && !isSupported)
      throw new ConfigurationException(
        s"[$configPath.named-groups] is set to [${namedGroups.mkString(", ")}] but this Java runtime " +
        "does not support javax.net.ssl.SSLParameters.setNamedGroups, which needs JDK 20 or later. " +
        "Remove the setting, upgrade the Java runtime or use a custom SSLEngineProvider.")

  /**
   * Applies the named groups to the engine, in the given order. An empty list leaves the
   * default groups of the JSSE provider in place.
   */
  def configure(engine: SSLEngine, namedGroups: Seq[String]): Unit =
    if (namedGroups.nonEmpty) setNamedGroups match {
      case Some(handle) =>
        val params = engine.getSSLParameters
        handle.invokeWithArguments(params, namedGroups.toArray)
        engine.setSSLParameters(params)
      case None =>
        throw new UnsupportedOperationException(
          "javax.net.ssl.SSLParameters.setNamedGroups needs JDK 20 or later")
    }
}
