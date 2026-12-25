/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.testkit

import java.util.concurrent.TimeUnit

import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.stream.SystemMaterializer
import pekko.stream.impl.PhasedFusingActorMaterializer
import pekko.stream.testkit.scaladsl.StreamTestKit.{ assertNoChildren, printDebugDump, stopAllChildren }
import pekko.testkit.PekkoSpec
import pekko.testkit.TestKitUtils

import org.scalatest.{ Failed, Outcome }

import com.typesafe.config.{ Config, ConfigFactory }

abstract class StreamSpec(_system: ActorSystem) extends PekkoSpec(_system) with StreamConfiguration {

  def this(config: Config) =
    this(
      ActorSystem(
        TestKitUtils.testNameFromCallStack(classOf[StreamSpec], "".r),
        ConfigFactory.load(config.withFallback(PekkoSpec.testConf))))

  def this(s: String) = this(ConfigFactory.parseString(s))

  def this(configMap: Map[String, ?]) = this(PekkoSpec.mapToConfig(configMap))

  def this() = this(ActorSystem(TestKitUtils.testNameFromCallStack(classOf[StreamSpec], "".r), PekkoSpec.testConf))

  /**
   * Opt in for suites whose tests close all their streams on the system materializer.
   * Some suites deliberately leave probes running until suite teardown.
   */
  protected def checkAllStagesStoppedAfterTest: Boolean = false

  override def withFixture(test: NoArgTest): Outcome = {
    val outcome = super.withFixture(test)
    // Pending and canceled tests must not stop streams owned by the suite.
    val checkStages = outcome.isSucceeded && checkAllStagesStoppedAfterTest
    if (!outcome.isFailed && !checkStages) outcome
    else Try(SystemMaterializer(_system).materializer) match {
      case Success(impl: PhasedFusingActorMaterializer) =>
        // Never replace a test failure (or a failed stage check) with a failure in diagnostics or cleanup.
        def bestEffort(action: => Unit): Unit =
          try action
          catch {
            case NonFatal(ex) => log.warning("Stream fixture cleanup failed: {}", ex.toString)
          }

        if (checkStages) {
          // Check for natural termination first. Stopping the children here would hide a leaked stage.
          try {
            assertNoChildren(impl.system, impl.supervisor,
              Some(FiniteDuration(streamConfig.allStagesStoppedTimeout.millisPart, TimeUnit.MILLISECONDS)))
            outcome
          } catch {
            case NonFatal(ex) =>
              bestEffort(stopAllChildren(impl.system, impl.supervisor))
              Failed(ex)
          }
        } else {
          bestEffort {
            implicit val ec = impl.system.dispatcher
            println("--- Stream actors debug dump (only works for tests using system materializer) ---")
            printDebugDump(impl.supervisor)
            println("--- Stream actors debug dump end ---")
          }
          bestEffort(stopAllChildren(impl.system, impl.supervisor))
          outcome
        }
      case Failure(ex) if checkStages => Failed(ex)
      case _                          => outcome
    }
  }
}
