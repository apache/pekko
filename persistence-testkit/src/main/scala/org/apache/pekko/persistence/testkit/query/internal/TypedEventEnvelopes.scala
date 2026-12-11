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

package org.apache.pekko.persistence.testkit.query.internal

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.FilteredPayload
import pekko.persistence.PersistentRepr
import pekko.persistence.journal.Tagged
import pekko.persistence.query.typed.EventEnvelope

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object TypedEventEnvelopes {

  /**
   * Builds the typed envelope for a stored event. A `Tagged` payload is unwrapped into the event and its tags.
   * A stored [[pekko.persistence.FilteredPayload]] placeholder is not exposed as an event: the envelope is
   * flagged as `filtered` and has no event, like the envelopes of other query plugins.
   */
  def envelopeFor[Event](pr: PersistentRepr, entityType: String, slice: Int): EventEnvelope[Event] = {
    val (payload, tags) = pr.payload match {
      case Tagged(p, t) => (p, t)
      case p            => (p, Set.empty[String])
    }
    // reference identity, so that an event's own `equals` is never called to detect the marker
    val filtered = FilteredPayload eq payload.asInstanceOf[AnyRef]
    val eventOption = if (filtered) None else Option(payload.asInstanceOf[Event])
    new EventEnvelope[Event](
      TimestampOffsets.offsetFor(pr),
      pr.persistenceId,
      pr.sequenceNr,
      eventOption,
      pr.timestamp,
      pr.metadata,
      entityType,
      slice,
      filtered,
      source = "",
      tags = tags)
  }
}
