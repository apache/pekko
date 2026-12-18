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

package org.apache.pekko.persistence.typed.state.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.pekko.Done;
import org.apache.pekko.actor.testkit.typed.annotations.JUnitJupiterTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.JUnitJupiterTestKitBuilder;
import org.apache.pekko.actor.testkit.typed.javadsl.LogCapturingExtension;
import org.apache.pekko.actor.testkit.typed.javadsl.TestKitJUnitJupiterExtension;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.persistence.query.Offset;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.persistence.query.typed.javadsl.CurrentEventsBySliceQuery;
import org.apache.pekko.persistence.state.DurableStateStoreRegistry;
import org.apache.pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin;
import org.apache.pekko.persistence.testkit.state.javadsl.PersistenceTestKitDurableStateStore;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.stream.javadsl.Sink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(TestKitJUnitJupiterExtension.class)
@ExtendWith(LogCapturingExtension.class)
public class DurableStateChangeEventTest {

  @JUnitJupiterTestKit
  public ActorTestKit testKit =
      new JUnitJupiterTestKitBuilder()
          .withCustomConfig(PersistenceTestKitDurableStateStorePlugin.config())
          .build();

  interface Command {}

  static final class Update implements Command {
    final String value;
    final ActorRef<Done> replyTo;

    Update(String value, ActorRef<Done> replyTo) {
      this.value = value;
      this.replyTo = replyTo;
    }
  }

  static final class Delete implements Command {
    final ActorRef<Done> replyTo;

    Delete(ActorRef<Done> replyTo) {
      this.replyTo = replyTo;
    }
  }

  abstract static class Entity extends DurableStateBehavior<Command, String> {

    Entity(PersistenceId persistenceId) {
      super(persistenceId);
    }

    @Override
    public String emptyState() {
      return "";
    }

    @Override
    public CommandHandler<Command, String> commandHandler() {
      return newCommandHandlerBuilder()
          .forAnyState()
          .onCommand(
              Update.class,
              (state, cmd) ->
                  Effect()
                      .persist(state + cmd.value)
                      .thenRun(() -> cmd.replyTo.tell(Done.getInstance())))
          .onCommand(
              Delete.class,
              (state, cmd) -> Effect().delete().thenRun(() -> cmd.replyTo.tell(Done.getInstance())))
          .build();
    }
  }

  /** Handler typed exactly as the behavior's `Command` and `State`. */
  static final class EntityWithExactHandler extends Entity {

    static Behavior<Command> create(PersistenceId persistenceId) {
      return new EntityWithExactHandler(persistenceId);
    }

    private EntityWithExactHandler(PersistenceId persistenceId) {
      super(persistenceId);
    }

    @Override
    public ChangeEventHandler<Command, String, String> changeEventHandler() {
      return new ChangeEventHandler<Command, String, String>() {
        @Override
        public String updateHandler(String previousState, String newState, Command command) {
          return newState.substring(previousState.length());
        }

        @Override
        public String deleteHandler(String previousState, Command command) {
          return "DEL";
        }
      };
    }
  }

  /** A handler pretyped with supertypes of the behavior's `Command` and `State`. */
  static final ChangeEventHandler<Object, CharSequence, String> PRETYPED_HANDLER =
      new ChangeEventHandler<Object, CharSequence, String>() {
        @Override
        public String updateHandler(
            CharSequence previousState, CharSequence newState, Object command) {
          return "len:" + newState.length();
        }

        @Override
        public String deleteHandler(CharSequence previousState, Object command) {
          return "len:0";
        }
      };

  static final class EntityWithPretypedHandler extends Entity {

    static Behavior<Command> create(PersistenceId persistenceId) {
      return new EntityWithPretypedHandler(persistenceId);
    }

    private EntityWithPretypedHandler(PersistenceId persistenceId) {
      super(persistenceId);
    }

    @Override
    public ChangeEventHandler<Object, CharSequence, String> changeEventHandler() {
      return PRETYPED_HANDLER;
    }
  }

  private List<String> changeEvents(PersistenceId pid) throws Exception {
    CurrentEventsBySliceQuery query =
        DurableStateStoreRegistry.get(testKit.system())
            .getDurableStateStoreFor(
                PersistenceTestKitDurableStateStore.class,
                PersistenceTestKitDurableStateStorePlugin.PluginId());
    Pair<Integer, Integer> sliceRange = query.sliceRanges(1).get(0);
    List<EventEnvelope<String>> envelopes =
        query
            .<String>currentEventsBySlices(
                pid.entityTypeHint(), sliceRange.first(), sliceRange.second(), Offset.noOffset())
            .filter(env -> env.persistenceId().equals(pid.id()))
            .runWith(Sink.seq(), testKit.system())
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
    return envelopes.stream().map(EventEnvelope::event).collect(Collectors.toList());
  }

  @Test
  public void storeChangeEventsForUpdatesAndDeletes() throws Exception {
    TestProbe<Done> probe = testKit.createTestProbe();
    PersistenceId pid = PersistenceId.of("JavaChangeEvent", "p1");
    ActorRef<Command> ref = testKit.spawn(EntityWithExactHandler.create(pid));

    ref.tell(new Update("a", probe.getRef()));
    probe.expectMessage(Done.getInstance());
    ref.tell(new Update("b", probe.getRef()));
    probe.expectMessage(Done.getInstance());
    ref.tell(new Delete(probe.getRef()));
    probe.expectMessage(Done.getInstance());

    assertEquals(List.of("a", "b", "DEL"), changeEvents(pid));
  }

  @Test
  public void acceptChangeEventHandlerTypedWithSupertypes() throws Exception {
    TestProbe<Done> probe = testKit.createTestProbe();
    PersistenceId pid = PersistenceId.of("JavaChangeEvent", "p2");
    ActorRef<Command> ref = testKit.spawn(EntityWithPretypedHandler.create(pid));

    ref.tell(new Update("ab", probe.getRef()));
    probe.expectMessage(Done.getInstance());
    ref.tell(new Delete(probe.getRef()));
    probe.expectMessage(Done.getInstance());

    assertEquals(List.of("len:2", "len:0"), changeEvents(pid));
  }
}
