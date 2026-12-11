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

import com.typesafe.config.ConfigFactory;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BiFunction;
import org.apache.pekko.actor.Dropped;
import org.apache.pekko.actor.testkit.typed.annotations.JUnitJupiterTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.FishingOutcomes;
import org.apache.pekko.actor.testkit.typed.javadsl.JUnitJupiterTestKitBuilder;
import org.apache.pekko.actor.testkit.typed.javadsl.LogCapturingExtension;
import org.apache.pekko.actor.testkit.typed.javadsl.TestKitJUnitJupiterExtension;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.BackoffSupervisorStrategy;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Adapter;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(TestKitJUnitJupiterExtension.class)
@ExtendWith(LogCapturingExtension.class)
public class DurableStateReplyEffectTest {
  @JUnitJupiterTestKit
  public ActorTestKit testKit =
      new JUnitJupiterTestKitBuilder()
          .withCustomConfig(
              ConfigFactory.parseString(
                      """
                      pekko.persistence.typed {
                        stash-capacity = 3
                        stash-overflow-strategy = drop
                      }
                      """)
                  .withFallback(PersistenceTestKitDurableStateStorePlugin.getInstance().config()))
          .build();

  private static <Self extends ReplyEffectOps<Integer, Self>> Self unstash(
      ReplyEffectOps<Integer, Self> effect) {
    return effect.thenUnstashAll();
  }

  private ActorRef<ActorRef<Integer>> spawnStoppingBehavior(
      String persistenceId,
      BiFunction<EffectFactories<Integer>, ActorRef<Integer>, ReplyEffectWithStop<Integer>>
          effect) {
    return testKit.spawn(
        new DurableStateBehaviorWithEnforcedReplies<ActorRef<Integer>, Integer>(
            PersistenceId.ofUniqueId(persistenceId)) {
          @Override
          public Integer emptyState() {
            return 0;
          }

          @Override
          public CommandHandlerWithReply<ActorRef<Integer>, Integer> commandHandler() {
            return (state, replyTo) -> effect.apply(Effect(), replyTo).thenStop();
          }
        });
  }

  @Test
  public void persistThenReplyThenStop() {
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior(
            "persist-then-reply-then-stop",
            (effect, replyTo) -> effect.persist(1).thenReply(replyTo, state -> state));
    actor.tell(probe.ref());
    probe.expectMessage(1);
    probe.expectTerminated(actor);
  }

  @Test
  public void persistThenReplyWithFunctionOverSupertypeOfState() {
    // a reply function typed over a supertype of the state can be passed as is
    final Function<Number, Integer> doubled = n -> n.intValue() * 2;
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior(
            "persist-then-reply-with-function-over-supertype",
            (effect, replyTo) -> effect.persist(21).thenReply(replyTo, doubled));
    actor.tell(probe.ref());
    probe.expectMessage(42);
    probe.expectTerminated(actor);
  }

  @Test
  public void replyThenStop() {
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior("reply-then-stop", (effect, replyTo) -> effect.reply(replyTo, 42));
    actor.tell(probe.ref());
    probe.expectMessage(42);
    probe.expectTerminated(actor);
  }

  @Test
  public void replyThenUnstashAllThenStop() {
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior(
            "reply-then-unstash-then-stop",
            (effect, replyTo) -> effect.reply(replyTo, 42).thenUnstashAll());
    actor.tell(probe.ref());
    probe.expectMessage(42);
    probe.expectTerminated(actor);
  }

  @Test
  public void replyThenGenericUnstashThenStop() {
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior(
            "reply-then-generic-unstash-then-stop",
            (effect, replyTo) -> unstash(effect.reply(replyTo, 42)));
    actor.tell(probe.ref());
    probe.expectMessage(42);
    probe.expectTerminated(actor);
  }

  private static final int BARRIER = -1;
  private static final int OPEN = 0;
  private static final int STASH_COMMAND_COUNT = 4;

  private record StashCommand(int index, ActorRef<Integer> replyTo) {}

  private static ReplyEffect<Boolean> handleStashCommand(
      EffectFactories<Boolean> effect, boolean open, StashCommand command) {
    if (command.index() == BARRIER) {
      return effect.reply(command.replyTo(), BARRIER);
    } else if (command.index() == OPEN) {
      return effect.persist(true).thenReply(command.replyTo(), state -> OPEN).thenUnstashAll();
    } else if (open) {
      return effect.reply(command.replyTo(), command.index());
    } else {
      return effect.stash();
    }
  }

  private void expectStashCapacity(Behavior<StashCommand> behavior, int accepted) {
    var replies = testKit.createTestProbe(Integer.class);
    var dropped = testKit.createDroppedMessageProbe();
    var actor = testKit.spawn(behavior);

    try {
      // The reply confirms recovery is complete. Only then fill the user stash.
      actor.tell(new StashCommand(BARRIER, replies.ref()));
      replies.expectMessage(BARRIER);
      for (int i = 1; i <= STASH_COMMAND_COUNT; i++) {
        actor.tell(new StashCommand(i, replies.ref()));
      }

      actor.tell(new StashCommand(OPEN, replies.ref()));
      // This command follows the pending persist and the already-stashed commands.
      actor.tell(new StashCommand(BARRIER, replies.ref()));
      replies.expectMessage(OPEN);
      for (int i = 1; i <= accepted; i++) {
        replies.expectMessage(i);
      }
      replies.expectMessage(BARRIER);

      var recipient = Adapter.toClassic(actor);
      for (int i = accepted; i < STASH_COMMAND_COUNT; i++) {
        Dropped overflow =
            dropped
                .fishForMessage(
                    Duration.ofSeconds(3),
                    event ->
                        event.recipient().equals(recipient)
                            ? FishingOutcomes.complete()
                            : FishingOutcomes.continueAndIgnore())
                .get(0);
        assertEquals("Stash buffer is full", overflow.reason());
      }
    } finally {
      try {
        testKit.stop(actor);
      } finally {
        dropped.stop();
        replies.stop();
      }
    }
  }

  private static final class StashingBehavior extends DurableStateBehavior<StashCommand, Boolean> {
    private StashingBehavior(String id, int capacity) {
      super(PersistenceId.ofUniqueId(id), capacity);
    }

    private StashingBehavior(String id, BackoffSupervisorStrategy backoff, int capacity) {
      super(PersistenceId.ofUniqueId(id), backoff, capacity);
    }

    @Override
    public Boolean emptyState() {
      return false;
    }

    @Override
    public CommandHandler<StashCommand, Boolean> commandHandler() {
      return (state, command) -> handleStashCommand(Effect(), state, command);
    }
  }

  private static final class StashingBehaviorWithReplies
      extends DurableStateBehaviorWithEnforcedReplies<StashCommand, Boolean> {
    private StashingBehaviorWithReplies(String id, int capacity) {
      super(PersistenceId.ofUniqueId(id), capacity);
    }

    private StashingBehaviorWithReplies(
        String id, BackoffSupervisorStrategy backoff, int capacity) {
      super(PersistenceId.ofUniqueId(id), backoff, capacity);
    }

    @Override
    public Boolean emptyState() {
      return false;
    }

    @Override
    public CommandHandlerWithReply<StashCommand, Boolean> commandHandler() {
      return (state, command) -> handleStashCommand(Effect(), state, command);
    }
  }

  @Test
  public void overrideStashCapacityOnBothJavaBehaviorClasses() {
    expectStashCapacity(new StashingBehavior("custom-stash", 2), 2);
    expectStashCapacity(new StashingBehaviorWithReplies("custom-stash-replies", 2), 2);
    expectStashCapacity(new StashingBehavior("custom-stash-explicit-backoff", null, 2), 2);
    expectStashCapacity(
        new StashingBehaviorWithReplies("custom-stash-replies-explicit-backoff", null, 2), 2);
  }

  @Test
  public void preserveDefaultCapacityEvenIfSubclassDefinesAnUnrelatedHelper() {
    expectStashCapacity(
        new DurableStateBehaviorWithEnforcedReplies<StashCommand, Boolean>(
            PersistenceId.ofUniqueId("default-stash-replies"), Optional.empty()) {
          // An existing Java subclass may already have a same-named method.
          public Optional<Integer> stashCapacity() {
            return Optional.of(1);
          }

          @Override
          public Boolean emptyState() {
            return false;
          }

          @Override
          public CommandHandlerWithReply<StashCommand, Boolean> commandHandler() {
            return (state, command) -> handleStashCommand(Effect(), state, command);
          }
        },
        3);
  }

  @Test
  public void noReplyThenStop() {
    TestProbe<Integer> probe = testKit.createTestProbe();
    ActorRef<ActorRef<Integer>> actor =
        spawnStoppingBehavior("no-reply-then-stop", (effect, replyTo) -> effect.noReply());
    actor.tell(probe.ref());
    probe.expectTerminated(actor);
  }
}
