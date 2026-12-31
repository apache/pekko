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

package jdocs.stream.operators.flow;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import jdocs.AbstractJavaTest;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.javadsl.GatherCollector;
import org.apache.pekko.stream.javadsl.Gatherer;
import org.apache.pekko.stream.javadsl.Gatherers;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(PekkoJUnitJupiterActorSystemResource.class)
public class Gather extends AbstractJavaTest {
  @Test
  public void numberStopsOnEachTrip(ActorSystem system) throws Exception {
    // #zipWithIndex
    var trip =
        Source.from(List.of("Pier", "Market", "Pier"))
            .gather(
                () -> {
                  var positions = LongStream.iterate(0L, i -> i + 1).iterator();
                  return Gatherers.oneToOne(
                      (String stop) -> Pair.create(stop, positions.nextLong()));
                });

    var itinerary = trip.runWith(Sink.seq(), system);
    // (Pier, 0), (Market, 1), (Pier, 2)
    // #zipWithIndex

    var expected =
        List.of(Pair.create("Pier", 0L), Pair.create("Market", 1L), Pair.create("Pier", 2L));
    assertEquals(expected, itinerary.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(
        expected, trip.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void dispatchTheFinalBatchOfParcels(ActorSystem system) throws Exception {
    // #bufferUntilChanged
    var parcels = Source.from(List.of("west", "west", "east", "west"));
    var shipments =
        parcels.gather(
            () ->
                new Gatherer<String, List<String>>() {
                  private final ArrayDeque<String> batch = new ArrayDeque<>();

                  private void dispatch(GatherCollector<List<String>> out) {
                    if (!batch.isEmpty()) {
                      out.push(List.copyOf(batch));
                      batch.clear();
                    }
                  }

                  @Override
                  public void apply(String zone, GatherCollector<List<String>> out) {
                    if (!zone.equals(batch.peekFirst())) dispatch(out);
                    batch.addLast(zone);
                  }

                  @Override
                  public void onComplete(GatherCollector<List<String>> out) {
                    dispatch(out);
                  }
                });

    var batches = shipments.runWith(Sink.seq(), system);
    // [west, west], [east], [west]
    // #bufferUntilChanged

    assertEquals(
        List.of(List.of("west", "west"), List.of("east"), List.of("west")),
        batches.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void reportTransitionsBackToIdle(ActorSystem system) throws Exception {
    // #distinctUntilChanged
    var readings = Source.from(List.of("idle", "idle", "running", "running", "idle"));
    var transitions =
        readings.gather(
            () ->
                new Gatherer<String, String>() {
                  private String previous;

                  @Override
                  public void apply(String state, GatherCollector<String> out) {
                    if (!state.equals(previous)) {
                      out.push(state);
                      previous = state;
                    }
                  }
                });

    var changes = transitions.runWith(Sink.seq(), system);
    // idle, running, idle
    // #distinctUntilChanged

    assertEquals(
        List.of("idle", "running", "idle"), changes.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }
}
