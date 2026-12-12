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

import org.reactivestreams.Subscription
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class InputBunchSpec extends AnyWordSpec with Matchers {
  "FanIn.InputBunch" must {
    "render each input state at that inlet's position" in {
      // All five state rows are compared on an ordinary set of 17 inlets.
      val inputCount = 17
      val pump = new Pump {
        override protected def pumpFailed(cause: Throwable): Unit = throw cause
        override protected def pumpFinished(): Unit = ()
      }
      val inputs = new FanIn.InputBunch(inputCount, 1, pump) {
        override def onError(input: Int, cause: Throwable): Unit = throw cause
      }
      val receive = inputs.subreceive
      for (index <- 0 until inputCount) {
        receive(FanIn.OnSubscribe(index,
          new Subscription {
            override def request(demand: Long): Unit = ()
            override def cancel(): Unit = ()
          }))
      }

      inputs.markInput(0)
      inputs.markInput(2)
      receive(FanIn.OnNext(2, "queued"))
      // Completion does not deplete an inlet until its queued element is consumed.
      receive(FanIn.OnComplete(2))
      receive(FanIn.OnComplete(3))
      inputs.cancel(4)

      def flags(active: Int*): String =
        List.tabulate(inputCount)(active.contains).mkString(", ")

      val expected = s"""|InputBunch
          |  marked:    ${flags(0, 2)}
          |  pending:   ${flags(2)}
          |  depleted:  ${flags(3)}
          |  completed: ${flags(2, 3)}
          |  cancelled: ${flags(4)}
          |
          |    mark=2 pend=1 depl=0 pref=0""".stripMargin
      inputs.toString shouldBe expected
    }
  }
}
