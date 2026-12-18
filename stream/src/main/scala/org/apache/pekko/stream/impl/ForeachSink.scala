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

package org.apache.pekko.stream.impl

import scala.concurrent.{ Future, Promise }
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.Done
import pekko.annotation.InternalApi
import pekko.stream.Attributes.SourceLocation
import pekko.stream._
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.stage.{ GraphStageLogic, GraphStageWithMaterializedValue, InHandler }

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class ForeachSink[T](f: T => Unit)
    extends GraphStageWithMaterializedValue[SinkShape[T], Future[Done]] {
  val in = Inlet[T]("Foreach.in")
  override val shape = SinkShape(in)

  override def toString: String = "ForeachSink"

  override def initialAttributes: Attributes =
    DefaultAttributes.foreachSink and SourceLocation.forLambda(f)

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, Future[Done]) = {
    val promise = Promise[Done]()
    val logic = new GraphStageLogic(shape) with InHandler {
      override def preStart(): Unit = pull(in)

      override def onPush(): Unit = {
        val element = grab(in)
        try f(element)
        catch {
          case NonFatal(ex) => return supervise(ex)
        }
        pull(in)
      }

      private def supervise(ex: Throwable): Unit = {
        val decider = inheritedAttributes.mandatoryAttribute[ActorAttributes.SupervisionStrategy].decider
        val directive = try decider(ex)
        catch {
          case NonFatal(deciderFailure) => return fail(deciderFailure)
        }

        directive match {
          case Supervision.Stop => fail(ex)
          case _                => pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        promise.trySuccess(Done)
        completeStage()
      }

      override def onUpstreamFailure(ex: Throwable): Unit = fail(ex)

      private def fail(ex: Throwable): Unit = {
        promise.tryFailure(ex)
        failStage(ex)
      }

      override def postStop(): Unit = {
        if (!promise.isCompleted) promise.tryFailure(new AbruptStageTerminationException(this))
      }

      setHandler(in, this)
    }
    (logic, promise.future)
  }
}
