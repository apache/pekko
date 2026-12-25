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

package org.apache.pekko.persistence.journal

import scala.concurrent.duration._
import scala.concurrent.{ Await, Future, Promise }
import scala.util.Try

import org.apache.pekko
import pekko.actor.{
  Actor,
  ActorRef,
  ActorSystem,
  DeadLetterSuppression,
  NoSerializationVerificationNeeded,
  Terminated
}
import pekko.pattern.ask
import pekko.persistence.journal.inmem.InmemJournal
import pekko.persistence.{ AtomicWrite, PersistentRepr }
import pekko.testkit._
import pekko.util.Timeout

import com.typesafe.config.{ Config, ConfigFactory }

object SteppingInmemJournal {

  /** allow the journal to do one operation */
  case object Token
  case object TokenConsumed
  private[persistence] final case class TerminationProcessed(journal: ActorRef, subject: ActorRef)
  private final case class EnqueueOp(op: () => Future[Unit])
      extends NoSerializationVerificationNeeded
      with DeadLetterSuppression

  /**
   * Allow the journal to do one operation, will block until that completes
   */
  def step(journal: ActorRef)(implicit system: ActorSystem): Unit = {
    implicit val timeout: Timeout = 10.seconds.dilated
    Await.result(journal ? SteppingInmemJournal.Token, timeout.duration)
  }

  def config(instanceId: String): Config =
    ConfigFactory.parseString(s"""
        |pekko.persistence.journal.stepping-inmem.class=${classOf[SteppingInmemJournal].getName}
        |pekko.persistence.journal.plugin = "pekko.persistence.journal.stepping-inmem"
        |pekko.persistence.journal.stepping-inmem.instance-id = "$instanceId"
      """.stripMargin)

  // keep it in a thread safe:d global so that tests can get their
  // hand on the actor ref and send Steps to it
  private var _current: Map[String, ActorRef] = Map()

  // shhh don't tell anyone I sinn-croniz-ed
  /** get the actor ref to the journal for a given instance id, throws exception if not found */
  def getRef(instanceId: String): ActorRef = synchronized(_current(instanceId))

  private def putRef(instanceId: String, instance: ActorRef): Unit = synchronized {
    _current = _current + (instanceId -> instance)
  }
  private def remove(instanceId: String): Unit = synchronized(_current -= instanceId)
}

/**
 * An in memory journal that will not complete any persists or persistAsyncs until it gets tokens
 * to trigger those steps. Allows for tests that need to deterministically trigger the callbacks
 * intermixed with receiving messages.
 *
 * Configure your actor system using {{{SteppingInMemJournal.config}}} and then access
 * it using {{{SteppingInmemJournal.getRef(String)}}}, send it {{{SteppingInmemJournal.Token}}}s to
 * allow one journal operation to complete.
 */
final class SteppingInmemJournal(config: Config) extends InmemJournal {

  def this() = this(ConfigFactory.empty)

  import SteppingInmemJournal._
  import context.dispatcher

  val instanceId =
    if (config.hasPath("instance-id")) config.getString("instance-id")
    else context.system.settings.config.getString("pekko.persistence.journal.stepping-inmem.instance-id")

  var queuedOps: Seq[() => Future[Unit]] = Seq.empty
  var queuedTokenRecipients = List.empty[ActorRef]

  override protected[pekko] def aroundReceive(receive: Receive, msg: Any): Unit = {
    super.aroundReceive(receive, msg)
    msg match {
      case Terminated(subject) => context.system.eventStream.publish(TerminationProcessed(self, subject))
      case _                   =>
    }
  }

  override def receivePluginInternal = super.receivePluginInternal.orElse {
    case EnqueueOp(op)              => enqueueOrRun(op)
    case Token if queuedOps.isEmpty => queuedTokenRecipients = queuedTokenRecipients :+ sender()
    case Token                      =>
      val op = queuedOps.head
      queuedOps = queuedOps.tail
      val tokenConsumer = sender()
      op().onComplete(_ => tokenConsumer ! TokenConsumed)
  }

  override def preStart(): Unit = {
    SteppingInmemJournal.putRef(instanceId, self)
    super.preStart()
  }

  override def postStop(): Unit = {
    super.postStop()
    SteppingInmemJournal.remove(instanceId)
  }

  override def asyncWriteMessages(messages: Seq[AtomicWrite]): Future[Seq[Try[Unit]]] = {
    val futures = messages.map { message =>
      val promise = Promise[Try[Unit]]()
      val future = promise.future
      doOrEnqueue { () =>
        promise.completeWith(super.asyncWriteMessages(Seq(message)).map {
          case Nil      => AsyncWriteJournal.successUnit
          case nonEmpty => nonEmpty.head
        })
        future.map(_ => ())
      }
      future
    }

    Future.sequence(futures)
  }

  override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] = {
    val promise = Promise[Unit]()
    val future = promise.future
    doOrEnqueue { () =>
      promise.completeWith(super.asyncDeleteMessagesTo(persistenceId, toSequenceNr))
      future
    }
    future
  }

  override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] = {
    val promise = Promise[Long]()
    val future = promise.future
    doOrEnqueue { () =>
      promise.completeWith(super.asyncReadHighestSequenceNr(persistenceId, fromSequenceNr))
      future.map(_ => ())
    }
    future
  }

  override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: (PersistentRepr) => Unit): Future[Unit] = {
    val promise = Promise[Unit]()
    val future = promise.future
    doOrEnqueue { () =>
      promise.completeWith(
        super.asyncReplayMessages(persistenceId, fromSequenceNr, toSequenceNr, max)(recoveryCallback))
      future
    }

    future
  }

  // AsyncWriteJournal calls asyncReplayMessages from a Future.flatMap callback on context.dispatcher
  // for unbatched replays. Routing all operations through the actor mailbox keeps queuedOps,
  // queuedTokenRecipients, and InmemMessages confined to the journal actor thread.
  private def doOrEnqueue(op: () => Future[Unit]): Unit =
    self.tell(EnqueueOp(op), Actor.noSender)

  private def enqueueOrRun(op: () => Future[Unit]): Unit = {
    if (queuedTokenRecipients.nonEmpty) {
      val tokenRecipient = queuedTokenRecipients.head
      val rest = queuedTokenRecipients.tail
      queuedTokenRecipients = rest
      val completed = op()
      completed.onComplete(_ => tokenRecipient ! TokenConsumed)
    } else {
      queuedOps = queuedOps :+ op
    }
  }
}
