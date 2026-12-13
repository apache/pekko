/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package jdocs.stream.operators.source;

import java.time.Duration;
import java.util.Arrays;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.actor.Cancellable;
import org.apache.pekko.japi.function.Creator;
import org.apache.pekko.stream.KillSwitches;
import org.apache.pekko.stream.RestartSettings;
import org.apache.pekko.stream.UniqueKillSwitch;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.RestartSource;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

public class Restart {
  // #restart-failure-inner-failure
  public static Source<Integer, NotUsed> restartingSource(
      RestartSettings settings, Creator<Source<Creator<Integer>, NotUsed>> newAttempt) {
    return RestartSource.onFailuresWithBackoff(
        settings, () -> newAttempt.create().map(read -> read.create()));
  }

  private static Source<Integer, NotUsed> exampleSource() {
    Source<Creator<Integer>, NotUsed> flakySource =
        Source.from(
            Arrays.<Creator<Integer>>asList(
                () -> 1,
                () -> 2,
                () -> 3,
                () -> {
                  throw new RuntimeException("Read failed");
                }));
    return restartingSource(
        RestartSettings.create(Duration.ofSeconds(1), Duration.ofSeconds(10), 0.1),
        () -> flakySource);
  }

  public static void runExample(ActorSystem system) {
    exampleSource().runWith(Sink.foreach(n -> system.log().info("{}", n)), system);
  }

  // #restart-failure-inner-failure

  public static void onRestartWithBackoffInnerComplete(ActorSystem system) {
    // #restart-failure-inner-complete
    Source<String, Cancellable> finiteSource =
        Source.tick(Duration.ofSeconds(1), Duration.ofSeconds(1), "tick").take(3);
    Source<String, NotUsed> forever =
        RestartSource.onFailuresWithBackoff(
            RestartSettings.create(Duration.ofSeconds(1), Duration.ofSeconds(10), 0.1),
            () -> finiteSource);
    forever.runWith(Sink.foreach(System.out::println), system);
    // prints
    // tick
    // tick
    // tick
    // #restart-failure-inner-complete
  }

  // #restart-failure-inner-complete-kill-switch
  public static UniqueKillSwitch runWithKillSwitch(ActorSystem system) {
    return exampleSource()
        .viaMat(KillSwitches.single(), Keep.right())
        .toMat(Sink.foreach(System.out::println), Keep.left())
        .run(system);
  }
  // #restart-failure-inner-complete-kill-switch
}
