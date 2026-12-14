/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.typed.scaladsl

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.typed.ActorRef
import pekko.actor.typed.pubsub.Topic
import pekko.annotation.ApiMayChange
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

/**
 * Sources and sinks to integrate [[pekko.actor.typed.pubsub.Topic]] with streams allowing for local or distributed
 * publishing and subscribing of elements through a stream.
 */
object PubSub {

  /**
   * Create a source that subscribes to a topic and streams messages published to it. Each materialization starts a
   * new subscription. The materialized `NotUsed` value does not acknowledge that the topic has registered the
   * subscriber. The topic sends live publications to its currently known subscribers. New subscribers may also
   * receive messages retained in the topic's startup replay buffer.
   *
   * Note that it is not possible to propagate the backpressure from the running stream to the pub sub topic,
   * if the stream is backpressuring published messages are buffered up to a limit and if the limit is hit
   * the configurable `OverflowStrategy` decides what happens. It is not possible to use the `Backpressure`
   * strategy.
   *
   * @param topicActor The actor ref for an `org.apache.pekko.actor.typed.pubsub.Topic` actor representing a specific topic.
   * @param bufferSize The maximum number of messages to buffer if the stream applies backpressure
   * @param overflowStrategy Strategy to use once the buffer is full.
   * @tparam T The type of the published messages
   */
  @ApiMayChange
  def source[T](
      topicActor: ActorRef[Topic.Command[T]],
      bufferSize: Int,
      overflowStrategy: OverflowStrategy): Source[T, NotUsed] =
    ActorSource
      .actorRef[T](PartialFunction.empty, PartialFunction.empty, bufferSize, overflowStrategy)
      .mapMaterializedValue { ref =>
        topicActor ! Topic.Subscribe(ref)
        NotUsed
      }

  /**
   * Create a sink that will publish each message to the given topic. Note that there is no backpressure
   * from the topic, so care must be taken to not publish messages at a higher rate than that can be handled
   * by subscribers. If the topic does not have any subscribers when a message is published or the topic actor is stopped,
   * the message is sent to dead letters.
   *
   * @param topicActor The actor ref for an `org.apache.pekko.actor.typed.pubsub.Topic` actor representing a specific topic.
   * @tparam T the type of the messages that can be published
   */
  @ApiMayChange
  def sink[T](topicActor: ActorRef[Topic.Command[T]]): Sink[T, NotUsed] = {
    Sink
      .foreach[T] { message =>
        topicActor ! Topic.Publish(message)
      }
      .mapMaterializedValue(_ => NotUsed)
  }
}
