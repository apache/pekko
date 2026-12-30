/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl.streamref

import java.util.concurrent.atomic.AtomicBoolean

import scala.annotation.nowarn
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.{ ActorRef, Terminated }
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.stream._
import pekko.stream.scaladsl.Sink
import pekko.stream.stage._
import pekko.util.{ OptionVal, PrettyDuration }

/** INTERNAL API: Implementation class, not intended to be touched directly by end-users */
@InternalApi
private[stream] final case class SinkRefImpl[In](initialPartnerRef: ActorRef) extends SinkRef[In] {
  private val materialized = new AtomicBoolean(false)

  private[stream] def tryClaimMaterialization(): Boolean =
    materialized.compareAndSet(false, true)

  override def sink(): Sink[In, NotUsed] =
    Sink.fromGraph(new SinkRefStageImpl[In](OptionVal.Some(initialPartnerRef), this))
      .mapMaterializedValue(_ => NotUsed)
}

/**
 * INTERNAL API
 */
@InternalApi private[stream] object SinkRefStageImpl {
  private sealed trait ActorRefStage { def ref: ActorRef }
}

/**
 * INTERNAL API: Actual operator implementation backing [[SinkRef]]s.
 *
 * If initialPartnerRef is set, then the remote side is already set up. If it is none, then we are the side creating
 * the ref.
 */
@InternalApi
private[stream] final class SinkRefStageImpl[In] private[pekko] (
    val initialPartnerRef: OptionVal[ActorRef],
    private val owner: SinkRefImpl[?] = null)
    extends GraphStageWithMaterializedValue[SinkShape[In], SourceRef[In]] {
  import SinkRefStageImpl.ActorRefStage

  val in: Inlet[In] = Inlet[In](s"${Logging.simpleName(getClass)}($initialRefName).in")
  override def shape: SinkShape[In] = SinkShape.of(in)

  private def initialRefName: String =
    initialPartnerRef match {
      case OptionVal.Some(ref) => ref.toString
      case _                   => "<no-initial-ref>"
    }

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, SourceRef[In]) =
    throw new IllegalStateException("Not supported")

  private[pekko] override def createLogicAndMaterializedValue(
      inheritedAttributes: Attributes,
      eagerMaterializer: Materializer): (GraphStageLogic, SourceRef[In]) = {
    if (owner != null && !owner.tryClaimMaterialization())
      throw new IllegalStateException(
        "This SinkRef has already been materialized. " +
        "SinkRef is single-use: calling .sink() and materializing it more than once is not supported.")

    val logic = new TimerGraphStageLogic(shape) with StageLogging with ActorRefStage with InHandler {
      override protected def logSource: Class[?] = classOf[SinkRefStageImpl[?]]

      private val streamRefsMaster = StreamRefsMaster(eagerMaterializer.system)

      // settings ---
      private val subscriptionTimeout = {
        import StreamRefAttributes._
        @nowarn("cat=deprecation") // Materializer.settings is needed for stream-ref default settings.
        val settings = eagerMaterializer.settings.streamRefDefaultSettings
        inheritedAttributes.get[StreamRefAttributes.SubscriptionTimeout](
          SubscriptionTimeout(settings.subscriptionTimeout))
      }

      private val finalTerminationSignalDeadline = {
        import StreamRefAttributes._
        @nowarn("cat=deprecation") // Materializer.settings is needed for stream-ref default settings.
        val settings = eagerMaterializer.settings.streamRefDefaultSettings
        inheritedAttributes
          .get[StreamRefAttributes.FinalTerminationSignalDeadline](
            FinalTerminationSignalDeadline(settings.finalTerminationSignalDeadline))
          .timeout
      }
      // end of settings ---

      override protected val stageActorName: String = streamRefsMaster.nextSinkRefStageName()
      private val self: GraphStageLogic.StageActor =
        getEagerStageActor(eagerMaterializer)(initialReceive)
      override val ref: ActorRef = self.ref
      implicit def selfSender: ActorRef = ref

      private var partnerRef: OptionVal[ActorRef] = OptionVal.None
      private def getPartnerRef: ActorRef =
        partnerRef match {
          case OptionVal.Some(ref) => ref
          case _                   => throw TargetRefNotInitializedYetException()
        }

      val SubscriptionTimeoutTimerKey = "SubscriptionTimeoutKey"
      val TerminationDeadlineTimerKey = "TerminationDeadlineKey"

      // demand management ---
      private var remoteCumulativeDemandReceived: Long = 0L
      private var remoteCumulativeDemandConsumed: Long = 0L
      // end of demand management ---

      private var completedBeforeRemoteConnected: OptionVal[Try[Done]] = OptionVal.None

      // When this side of the stream has completed/failed, and we await the Terminated() signal back from the partner
      // so we can safely shut down completely; This is to avoid *our* Terminated() signal to reach the partner before the
      // Complete/Fail message does, which can happen on transports such as Artery which use a dedicated lane for system messages (Terminated)
      private var finishedWithAwaitingPartnerTermination: OptionVal[Try[Done]] = OptionVal.None

      override def preStart(): Unit = {
        initialPartnerRef match {
          case OptionVal.Some(ref) =>
            log.debug(
              "[{}] Created SinkRef, pointing to remote Sink receiver: {}, local worker: {}",
              stageActorName,
              initialPartnerRef,
              self.ref)
            // this will set the `partnerRef`
            observeAndValidateSender(
              ref,
              "Illegal initialPartnerRef! This may be a bug, please report your " +
              "usage and complete stack trace on the issue tracker: https://github.com/apache/pekko")
            tryPull()
          case _ =>
            log.debug(
              "[{}] Created SinkRef with initial partner, local worker: {}, subscription timeout: {}",
              stageActorName,
              self.ref,
              PrettyDuration.format(subscriptionTimeout.timeout))
            // only schedule timeout timer if partnerRef has not been resolved yet (i.e. if this instance of the Actor
            // has not been provided with a valid initialPartnerRef)
            scheduleOnce(SubscriptionTimeoutTimerKey, subscriptionTimeout.timeout)
        }

      }

      def initialReceive: ((ActorRef, Any)) => Unit = {
        case (_, Terminated(ref)) =>
          log.debug(
            "[{}] remote terminated [{}], partnerRef: [{}], finishedWithAwaitingPartnerTermination: [{}]",
            stageActorName,
            ref,
            partnerRef,
            finishedWithAwaitingPartnerTermination)
          if (partnerRef.isDefined && ref == getPartnerRef)
            finishedWithAwaitingPartnerTermination match {
              case OptionVal.Some(Failure(ex)) =>
                failStage(ex)
              case OptionVal.Some(_ /* known to be Success*/ ) =>
                completeStage() // other side has terminated (in response to a completion message) so we can safely terminate
              case _ =>
                // The partner may have cancelled or completed gracefully and a RemoteStreamCompleted
                // or RemoteStreamFailure can still be in flight on the ordinary message lane while the
                // Terminated (system message lane) overtakes it on transports such as Artery. Wait for
                // that final signal up to finalTerminationSignalDeadline before assuming message loss,
                // mirroring the SourceRef side. See https://github.com/akka/akka/issues/30844
                log.debug(
                  "[{}] Partner [{}] terminated before final signal, waiting [{}] for an in-flight completion",
                  stageActorName,
                  partnerRef,
                  PrettyDuration.format(finalTerminationSignalDeadline))
                scheduleOnce(TerminationDeadlineTimerKey, finalTerminationSignalDeadline)
                setKeepGoing(true)
            }

        case (sender, StreamRefsProtocol.CumulativeDemand(d)) =>
          // the other side may attempt to "double subscribe", which we reject eagerly since we're 1:1 pairings
          if (observeAndValidateSender(sender, "Illegal sender for CumulativeDemand")) {
            if (remoteCumulativeDemandReceived < d) {
              remoteCumulativeDemandReceived = d
              log.debug(
                "[{}] Received cumulative demand [{}], consumable demand: [{}]",
                stageActorName,
                StreamRefsProtocol.CumulativeDemand(d),
                remoteCumulativeDemandReceived - remoteCumulativeDemandConsumed)
            }

            tryPull()
          }

        case (sender, StreamRefsProtocol.RemoteStreamCompleted(_)) =>
          if (isValidPartnerOrUnbound(sender, "Illegal sender for RemoteStreamCompleted")) {
            // unless we already sent a completed/failed downstream and are awaiting Terminated as ack for that
            if (finishedWithAwaitingPartnerTermination.isEmpty) {
              log.debug("[{}] Remote downstream cancelled", stageActorName)
              self.unwatch(sender)
              // remote only sent this after unwatching so cancelling is ok
              cancelStage(SubscriptionWithCancelException.NoMoreElementsNeeded)
              sender ! StreamRefsProtocol.Ack
            }
          }

        case (sender, StreamRefsProtocol.RemoteStreamFailure(msg)) =>
          if (isValidPartnerOrUnbound(sender, "Illegal sender for RemoteStreamFailure")) {
            // unless we already sent a completed/failed downstream and are awaiting Terminated as ack for that
            if (finishedWithAwaitingPartnerTermination.isEmpty) {
              log.debug("[{}] Remote downstream failed: {}", stageActorName, msg)
              self.unwatch(sender)
              // remote only sent this after unwatching so cancelling is ok
              cancelStage(RemoteStreamRefActorTerminatedException(s"Remote downstream failed: $msg"))
              sender ! StreamRefsProtocol.Ack
            }
          }

        case (sender, msg) => // keep the compiler happy (stage actor receive is total)
          log.debug("[{}] Unexpected message {} from {}", stageActorName, msg, sender)
      }

      override def onPush(): Unit = {
        val elem = grabSequenced(in)
        getPartnerRef ! elem
        log.debug("[{}] Sending sequenced: {} to {}", stageActorName, elem, getPartnerRef)
        tryPull()
      }

      private def tryPull(): Unit =
        if (remoteCumulativeDemandConsumed < remoteCumulativeDemandReceived && !hasBeenPulled(in) && !isClosed(in)) {
          pull(in)
        }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case SubscriptionTimeoutTimerKey =>
          log.debug("[{}] Subscription timed out", stageActorName)
          val ex = StreamRefSubscriptionTimeoutException(
            // we know the future has been competed by now, since it is in preStart
            s"[$stageActorName] Remote side did not subscribe (materialize) handed out Source reference [$ref], " +
            s"within subscription timeout: ${PrettyDuration.format(subscriptionTimeout.timeout)}!")

          throw ex

        case TerminationDeadlineTimerKey =>
          log.debug(
            "[{}] No final completion signal arrived from terminated partner [{}] within deadline, " +
            "assuming message loss",
            stageActorName,
            partnerRef)
          failStage(
            RemoteStreamRefActorTerminatedException(
              s"Remote target receiver of data $partnerRef terminated. " +
              s"Local stream terminating, message loss (on remote side) may have happened."))

        case other => throw new IllegalArgumentException(s"Unknown timer key: $other")
      }

      private def grabSequenced[T](in: Inlet[T]): StreamRefsProtocol.SequencedOnNext[T] = {
        val onNext = StreamRefsProtocol.SequencedOnNext(remoteCumulativeDemandConsumed, grab(in))
        remoteCumulativeDemandConsumed += 1
        onNext
      }

      override def onUpstreamFailure(ex: Throwable): Unit = {
        log.debug("[{}] Upstream failure, partnerRef [{}]", stageActorName, partnerRef)
        partnerRef match {
          case OptionVal.Some(ref) =>
            ref ! StreamRefsProtocol.RemoteStreamFailure(ex.getMessage)
            finishedWithAwaitingPartnerTermination = OptionVal(Failure(ex))
            setKeepGoing(true) // we will terminate once partner ref has Terminated (to avoid racing Terminated with completion message)

          case _ =>
            completedBeforeRemoteConnected = OptionVal(scala.util.Failure(ex))
            // not terminating on purpose, since other side may subscribe still and then we want to fail it
            // the stage will be terminated either by timeout, or by the handling in `observeAndValidateSender`
            setKeepGoing(true)
        }
      }

      override def onUpstreamFinish(): Unit = {
        log.debug("[{}] Upstream finish, partnerRef [{}]", stageActorName, partnerRef)
        partnerRef match {
          case OptionVal.Some(ref) =>
            ref ! StreamRefsProtocol.RemoteStreamCompleted(remoteCumulativeDemandConsumed)
            finishedWithAwaitingPartnerTermination = OptionVal(Success(Done))
            setKeepGoing(true) // we will terminate once partner ref has Terminated (to avoid racing Terminated with completion message)
          case _ =>
            completedBeforeRemoteConnected = OptionVal(scala.util.Success(Done))
            // not terminating on purpose, since other side may subscribe still and then we want to complete it
            setKeepGoing(true)
        }
      }

      private def rejectUnexpectedPartner(
          expectedPartner: ActorRef,
          unexpectedSender: ActorRef,
          failureMsg: String): Unit = {
        val ex = InvalidPartnerActorException(expectedPartner, unexpectedSender, failureMsg)
        log.warning("[{}] Rejecting unexpected sender: {}", stageActorName, ex.getMessage)
        if (unexpectedSender != ActorRef.noSender) {
          unexpectedSender ! StreamRefsProtocol.RemoteStreamFailure(ex.getMessage)
        }
      }

      private def observeAndValidateSender(partner: ActorRef, failureMsg: String): Boolean = {
        partnerRef match {
          case OptionVal.Some(establishedPartner) =>
            if (partner != establishedPartner) {
              rejectUnexpectedPartner(establishedPartner, partner, failureMsg)
              false
            } else {
              true
            }

          case _ =>
            partnerRef = OptionVal.Some(partner)
            partner ! StreamRefsProtocol.OnSubscribeHandshake(self.ref)
            cancelTimer(SubscriptionTimeoutTimerKey)
            self.watch(partner)

            completedBeforeRemoteConnected match {
              case OptionVal.Some(scala.util.Failure(ex)) =>
                log.warning(
                  "[{}] Stream already terminated with exception before remote side materialized, sending failure: {}",
                  stageActorName,
                  ex)
                partner ! StreamRefsProtocol.RemoteStreamFailure(ex.getMessage)
                finishedWithAwaitingPartnerTermination = OptionVal.Some(Failure(ex))
                setKeepGoing(true) // we will terminate once partner ref has Terminated (to avoid racing Terminated with completion message)

              case OptionVal.Some(scala.util.Success(Done)) =>
                log.warning("[{}] Stream already completed before remote side materialized, failing now.",
                  stageActorName)
                partner ! StreamRefsProtocol.RemoteStreamCompleted(remoteCumulativeDemandConsumed)
                finishedWithAwaitingPartnerTermination = OptionVal.Some(Success(Done))
                setKeepGoing(true) // we will terminate once partner ref has Terminated (to avoid racing Terminated with completion message)

              case _ =>
            }
            true
        }
      }

      private def isValidPartnerOrUnbound(sender: ActorRef, failureMsg: String): Boolean =
        partnerRef match {
          case OptionVal.Some(establishedPartner) if sender != establishedPartner =>
            rejectUnexpectedPartner(establishedPartner, sender, failureMsg)
            false
          case _ =>
            true
        }

      setHandler(in, this)
    }

    (logic, SourceRefImpl(logic.ref))
  }

  override def toString = s"${Logging.simpleName(getClass)}($initialRefName)"
}
