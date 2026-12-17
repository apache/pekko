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

package docs.stream.operators.sink

import scala.concurrent.Future

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.actor.ActorSystem
import pekko.stream.scaladsl.{ Broadcast, Keep, Sink, Source }

object WatchTermination {
  def watchTerminationExample()(implicit system: ActorSystem): Future[Done] = {
    // #watchTermination
    val print = Sink.foreach[String](println)
    val log = Sink.foreach[String](message => system.log.info(message))
    val combined: Sink[String, NotUsed] = Sink.combine(print, log)(Broadcast[String](_))

    val terminated: Future[Done] = Source.single("Hello!").runWith(combined.watchTermination(Keep.right))
    // #watchTermination
    terminated
  }
}
