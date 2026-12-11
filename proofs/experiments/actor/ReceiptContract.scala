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

import stainless.lang._

/** A pure version of the receipt example, not an implementation of ActorCell. */
object ReceiptContract {
  final case class State(prepared: Boolean, checked: Boolean, ready: Boolean)

  sealed abstract class Event
  case object Prepare extends Event
  case object Check extends Event
  case object Publish extends Event

  def step(s: State, event: Event): State = {
    require(!s.ready || (s.prepared && s.checked))
    event match {
      case Prepare => State(true, s.checked, s.ready)
      case Check   => State(s.prepared, true, s.ready)
      case Publish =>
        if (s.prepared && s.checked) State(s.prepared, s.checked, true) else s
    }
  } ensuring { next =>
    (!next.ready || (next.prepared && next.checked)) &&
    (next.ready == (s.ready || (event == Publish && s.prepared && s.checked)))
  }
}
