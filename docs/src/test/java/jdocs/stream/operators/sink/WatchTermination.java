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

package jdocs.stream.operators.sink;

import java.util.Collections;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.stream.javadsl.Broadcast;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

public class WatchTermination {
  public CompletionStage<Done> example(ActorSystem system) {
    // #watchTermination
    final Sink<String, CompletionStage<Done>> print = Sink.foreach(System.out::println);
    final Sink<String, CompletionStage<Done>> log =
        Sink.foreach(message -> system.log().info(message));
    final Sink<String, NotUsed> combined =
        Sink.combine(print, log, Collections.emptyList(), Broadcast::create);

    final CompletionStage<Done> terminated =
        Source.single("Hello!").runWith(combined.watchTermination(Keep.right()), system);
    // #watchTermination
    return terminated;
  }
}
