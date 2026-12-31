/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl.io

import java.nio.ByteBuffer
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.HandshakeStatus._
import javax.net.ssl.SSLEngineResult.Status._
import javax.net.ssl._

import scala.annotation.tailrec
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor._
import pekko.annotation.InternalApi
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.FanIn.InputBunch
import pekko.stream.impl.FanOut.OutputBunch
import pekko.stream.impl._
import pekko.stream.impl.fusing.ActorGraphInterpreter
import pekko.stream.snapshot.StreamSnapshotImpl
import pekko.util.ByteString

/**
 * INTERNAL API.
 */
@InternalApi private[stream] object TLSActor {

  def props(
      maxInputBufferSize: Int,
      createSSLEngine: () => SSLEngine,
      verifySession: SSLSession => Try[Unit],
      closing: TLSClosing,
      tracing: Boolean = false): Props =
    Props(new TLSActor(maxInputBufferSize, createSSLEngine, verifySession, closing, tracing)).withDeploy(Deploy.local)

  final val TransportIn = 0
  final val TransportOut = 0

  final val UserOut = 1
  final val UserIn = 1
}

/**
 * INTERNAL API.
 */
@InternalApi private[stream] class TLSActor(
    maxInputBufferSize: Int,
    createSSLEngine: () => SSLEngine,
    verifySession: SSLSession => Try[Unit],
    closing: TLSClosing,
    tracing: Boolean)
    extends Actor
    with ActorLogging
    with Pump {

  import TLSActor._

  private var stopped = false
  private var terminationCompleted = false
  private var awaitingPeerClose = false
  private var inboundEofWithoutClose = false
  private var outboundCloseStarted = false

  private val maxTLSIterations = 1000
  private var unwrapPutBackCounter: Int = 0
  // Bounds the provider work that runs while handling one message. Reset in aroundReceive.
  private val maxDelegatedTasks = 1024
  private var delegatedTasks = 0
  protected val outputBunch: OutputBunch = new OutputBunch(outputCount = 2, self, this) {
    override def onCancel(output: Int): Unit =
      if (output == TransportOut) {
        inputBunch.cancel(UserIn)
        // Once close_notify has been sent, only the peer's reply is needed for a clean shutdown.
        if (!awaitingPeerClose || userOutDemand.isCompleted) nextPhase(transportOutputCancelled)
      } else if (output == UserOut && outputBunch.isCancelled(TransportOut)) {
        nextPhase(completedPhase)
      }
  }
  outputBunch.markAllOutputs()

  protected val inputBunch = new InputBunch(inputCount = 2, maxInputBufferSize, this) {
    override def onError(input: Int, e: Throwable): Unit = fail(e)
  }

  /**
   * The SSLEngine needs bite-sized chunks of data but we get arbitrary ByteString
   * from both the UserIn and the TransportIn ports. This is used to chop up such
   * a ByteString by filling the respective ByteBuffer and taking care to dequeue
   * a new element when data are demanded and none are left lying on the chopping
   * block.
   */
  class ChoppingBlock(idx: Int, name: String) extends TransferState {
    override def isReady: Boolean = buffer.nonEmpty || inputBunch.isPending(idx) || inputBunch.isDepleted(idx)
    override def isCompleted: Boolean = inputBunch.isCancelled(idx)

    private var buffer = ByteString.empty

    /**
     * Whether there are no bytes lying on this chopping block.
     */
    def isEmpty: Boolean = buffer.isEmpty

    /**
     * Pour as many bytes as are available either on the chopping block or in
     * the inputBunch’s next ByteString into the supplied ByteBuffer, which is
     * expected to be in “read left-overs” mode, i.e. everything between its
     * position and limit is retained. In order to allocate a fresh ByteBuffer
     * with these characteristics, use `prepare()`.
     */
    def chopInto(b: ByteBuffer): Unit = {
      TlsEngineHelpers.prepareForAppend(b)
      if (buffer.isEmpty) {
        buffer = inputBunch.dequeue(idx) match {
          // this class handles both UserIn and TransportIn
          case bs: ByteString         => bs
          case SendBytes(bs)          => bs
          case n: NegotiateNewSession =>
            setNewSessionParameters(n)
            ByteString.empty
          case _ => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
        }
        if (tracing) log.debug("chopping from new chunk of {} into {} ({})", buffer.size, name, b.position())
      } else {
        if (tracing) log.debug("chopping from old chunk of {} into {} ({})", buffer.size, name, b.position())
      }
      val copied = buffer.copyToBuffer(b)
      buffer = buffer.drop(copied)
      b.flip()
    }

    /**
     * When potentially complete packet data are left after unwrap() we must
     * put them back onto the chopping block because otherwise the pump will
     * not know that we are runnable.
     */
    def putBack(b: ByteBuffer): Unit =
      if (b.hasRemaining) {
        if (tracing) log.debug("putting back {} bytes into {}", b.remaining, name)
        val bs = ByteString(b)
        if (bs.nonEmpty) buffer = bs ++ buffer
        prepare(b)
      }

    /**
     * Prepare a fresh ByteBuffer for receiving a chop of data.
     */
    def prepare(b: ByteBuffer): Unit = TlsEngineHelpers.emptyReadBuffer(b)
  }

  // These are Netty's default values
  // 16665 + 1024 (room for compressed data) + 1024 (for OpenJDK compatibility)
  private val transportOutBuffer = ByteBuffer.allocate(16665 + 2048)
  /*
   * deviating here: chopping multiple input packets into this buffer can lead to
   * an OVERFLOW signal that also is an UNDERFLOW; avoid unnecessary copying by
   * increasing this buffer size to host up to two packets
   */
  private val userOutBuffer = ByteBuffer.allocate(16665 * 2 + 2048)
  private val transportInBuffer = ByteBuffer.allocate(16665 + 2048)
  private val userInBuffer = ByteBuffer.allocate(16665 + 2048)

  private val userInChoppingBlock = new ChoppingBlock(UserIn, "UserIn")
  userInChoppingBlock.prepare(userInBuffer)
  private val transportInChoppingBlock = new ChoppingBlock(TransportIn, "TransportIn")
  transportInChoppingBlock.prepare(transportInBuffer)

  var lastHandshakeStatus: HandshakeStatus = null
  var corkUser = true
  private var sessionEstablished = false

  // The engine could also be instantiated in ActorMaterializerImpl but if creation fails
  // during materialization it would be worse than failing later on.
  val engine =
    try createSSLEngine()
    catch { case NonFatal(ex) => fail(ex, closeTransport = true); throw ex }

  engine.beginHandshake()
  lastHandshakeStatus = engine.getHandshakeStatus

  var currentSession = engine.getSession

  def setNewSessionParameters(params: NegotiateNewSession): Unit = {
    if (tracing) log.debug("applying {}", params)
    currentSession.invalidate()
    TlsUtils.applySessionParameters(engine, params)
    engine.beginHandshake()
    lastHandshakeStatus = engine.getHandshakeStatus
    corkUser = true
  }

  /*
   * So here’s the big picture summary: the SSLEngine is the boss, and it can
   * be in several states. Depending on this state, we may want to react to
   * different input and output conditions.
   *
   *  - normal bidirectional operation (does both outbound and inbound)
   *  - outbound close initiated, inbound still open
   *  - inbound close initiated, outbound still open
   *  - fully closed
   *
   * Upon reaching the last state we just shut down. In addition to
   * these user-data states, the engine may at any point in time also be
   * handshaking. This is mostly transparent, but it has an influence on the
   * outbound direction:
   *
   *  - if the local user triggered a re-negotiation, cork all user data until
   *    that is finished
   *  - if the outbound direction has been closed, trigger outbound readiness
   *    based upon HandshakeStatus.NEED_WRAP
   *
   * These conditions lead to the introduction of a synthetic TransferState
   * representing the Engine.
   */

  val engineNeedsWrap = new TransferState {
    def isReady = lastHandshakeStatus == NEED_WRAP
    def isCompleted = engine.isOutboundDone
  }

  // While the engine needs to wrap, unwrap returns the record unread, so wait for transport demand.
  val engineNotBlockedOnWrap = new TransferState {
    def isReady =
      lastHandshakeStatus != NEED_WRAP || outputBunch.isPending(TransportOut) || outputBunch.isCancelled(TransportOut)
    def isCompleted = false
  }

  val engineInboundOpen = new TransferState {
    def isReady = true
    def isCompleted = engine.isInboundDone
  }

  val userHasData = new TransferState {
    def isReady = !corkUser && userInChoppingBlock.isReady && lastHandshakeStatus != NEED_UNWRAP
    def isCompleted = inputBunch.isCancelled(UserIn) || inputBunch.isDepleted(UserIn)
  }

  val userOutCancelled = new TransferState {
    def isReady = outputBunch.isCancelled(UserOut)
    def isCompleted = engine.isInboundDone || outputBunch.isErrored(UserOut)
  }

  // bidirectional case
  private val userOutDemand = outputBunch.demandAvailableFor(UserOut)
  val outbound = (userHasData || engineNeedsWrap) && outputBunch.demandAvailableFor(TransportOut)
  val inbound = (transportInChoppingBlock && userOutDemand && engineNotBlockedOnWrap) || userOutCancelled

  // half-closed
  val outboundHalfClosed = engineNeedsWrap && outputBunch.demandAvailableFor(TransportOut)
  val inboundHalfClosed = transportInChoppingBlock && engineInboundOpen && engineNotBlockedOnWrap

  val bidirectional = TransferPhase(outbound || inbound) { () =>
    if (tracing) log.debug("bidirectional")
    val continue = doInbound(isOutboundClosed = false, inbound)
    if (continue) {
      if (tracing) log.debug("bidirectional continue")
      doOutbound(isInboundClosed = false)
    }
  }

  val flushingOutbound = TransferPhase(new TransferState {
    def isReady = outboundHalfClosed.isReady
    // The engine reports what it still has to write as NEED_WRAP, and in this phase only a wrap changes that.
    def isCompleted = outboundHalfClosed.isCompleted || !engineNeedsWrap.isReady
  }) { () =>
    if (tracing) log.debug("flushingOutbound")
    try doWrap()
    catch {
      case ex: SSLException => closingFailed(ex, closeTransport = true)
      // The engine can also stop making progress, because a renegotiation needs the peer that is gone.
      case ex: IllegalStateException if inboundEofWithoutClose =>
        if (tracing) log.debug("could not flush after the transport EOF: {}", ex)
        nextPhase(completedPhase)
    }
  }

  val awaitingClose = TransferPhase(inputBunch.inputsAvailableFor(TransportIn) && engineInboundOpen) { () =>
    if (tracing) log.debug("awaitingClose")
    transportInChoppingBlock.chopInto(transportInBuffer)
    try doUnwrap(ignoreOutput = true)
    catch { case ex: SSLException => closingFailed(ex, closeTransport = false) }
  }

  val outboundClosed = TransferPhase(outboundHalfClosed || inbound) { () =>
    if (tracing) log.debug("outboundClosed")
    val continue = doInbound(isOutboundClosed = true, inbound)
    if (continue && outboundHalfClosed.isReady) {
      if (tracing) log.debug("outboundClosed continue")
      try doWrap()
      catch { case ex: SSLException => closingFailed(ex, closeTransport = true) }
    }
  }

  val inboundClosed = TransferPhase(outbound || inboundHalfClosed) { () =>
    if (tracing) log.debug("inboundClosed")
    val continue = doInbound(isOutboundClosed = false, inboundHalfClosed)
    if (continue) {
      if (tracing) log.debug("inboundClosed continue")
      doOutbound(isInboundClosed = true)
    }
  }

  private val signallingInboundTruncation = TransferPhase(userOutDemand) { () =>
    if (tracing) log.debug("signalling SessionTruncated after TransportOut cancellation")
    outputBunch.enqueue(UserOut, SessionTruncated)
    nextPhase(completedPhase)
  }

  private def transportInDepleted: Boolean =
    inputBunch.isDepleted(TransportIn) && transportInChoppingBlock.isEmpty

  // Cancellation must also wake an idle pump, unless it is already waiting for a peer close_notify.
  private val transportOutputCancelled = TransferPhase(new TransferState {
    def isReady = TlsEngineHelpers.transportOutputCancellationReady(
      userOutputDemand = userOutDemand.isReady,
      transportInputPending = transportInChoppingBlock.isReady && !transportInDepleted,
      sessionEstablished = sessionEstablished,
      inboundClosed = engine.isInboundDone,
      userOutputClosed = userOutDemand.isCompleted)
    // fail() can re-enter the pump; do not execute another cancellation round after failure.
    def isCompleted = stopped
  }) { () =>
    // Depletion is also ready, but cancellation must not run doInbound's closeInbound path.
    if (inbound.isReady && !userOutDemand.isCompleted && !transportInDepleted)
      doInbound(isOutboundClosed = true, inbound)
    if (!stopped) {
      // Do not closeInbound here: some providers invalidate a session missing close_notify.
      val reportTruncation = TlsEngineHelpers.shouldReportInboundTruncation(
        sessionEstablished, engine.isInboundDone, userOutDemand.isCompleted)
      inputBunch.cancel()
      if (reportTruncation) nextPhase(signallingInboundTruncation)
      else nextPhase(completedPhase)
    }
  }

  private def closingFailed(ex: SSLException, closeTransport: Boolean): Unit = {
    if (tracing) log.debug("SSLException while closing: {}", ex)
    // After a transport EOF without close_notify the session is truncated anyway, and writing to the
    // peer is best effort.
    if (inboundEofWithoutClose) nextPhase(completedPhase)
    else sessionFailed(ex, closeTransport && outboundCloseStarted)
  }

  private def sessionFailed(ex: SSLException, closeTransport: Boolean): Unit = {
    // Tell the peer with the alert that the provider has prepared, unless the output fails as well.
    if (!closeTransport) writePendingAlert()
    // The engine is unusable now, so leave the current phase before `fail` pumps again.
    nextPhase(completedPhase)
    fail(ex, closeTransport)
  }

  /** Best effort: it takes no application data, and a problem here must not replace the original failure. */
  private def writePendingAlert(): Unit =
    if (outputBunch.demandAvailableFor(TransportOut).isExecutable)
      try {
        transportOutBuffer.clear() // the failed wrap may have left something behind
        // The provider can have other records to send before the alert.
        var progress = true
        while (progress) {
          runDelegatedTasks()
          progress = outboundHalfClosed.isExecutable && {
            val result = engine.wrap(ByteBuffer.allocate(0), transportOutBuffer)
            flushToTransport()
            result.bytesProduced > 0 || result.getHandshakeStatus == NEED_TASK
          }
        }
      } catch { case NonFatal(ex) => if (tracing) log.debug("could not write the alert: {}", ex) }

  private def closeEngineOutbound(): Unit = {
    outboundCloseStarted = true
    engine.closeOutbound()
    lastHandshakeStatus = engine.getHandshakeStatus
  }

  def completeOrFlush(): Unit =
    if (engine.isOutboundDone || (engine.isInboundDone && userInChoppingBlock.isEmpty && !userInBuffer.hasRemaining))
      nextPhase(completedPhase)
    else nextPhase(flushingOutbound)

  private def doInbound(isOutboundClosed: Boolean, inboundState: TransferState): Boolean =
    if (transportInDepleted) {
      if (tracing) log.debug("closing inbound")
      inboundEofWithoutClose = !engine.isInboundDone
      try engine.closeInbound()
      catch { case _: SSLException => outputBunch.enqueue(UserOut, SessionTruncated) }
      lastHandshakeStatus = engine.getHandshakeStatus
      completeOrFlush()
      false
    } else if (inboundState != inboundHalfClosed && outputBunch.isCancelled(UserOut)) {
      if (!isOutboundClosed && closing.ignoreCancel) {
        if (tracing) log.debug("ignoring UserIn cancellation")
        nextPhase(inboundClosed)
        true
      } else {
        if (tracing) log.debug("closing inbound due to UserOut cancellation")
        closeEngineOutbound() // this is the correct way of shutting down the engine
        nextPhase(flushingOutbound)
        // The next phase writes the close_notify, and reports a failure to do so.
        false
      }
    } else if (inboundState.isReady) {
      transportInChoppingBlock.chopInto(transportInBuffer)
      try {
        doUnwrap(ignoreOutput = (inboundState eq inboundHalfClosed) || outputBunch.isCancelled(UserOut))
        true
      } catch {
        case ex: SSLException =>
          if (tracing) log.debug("SSLException during doUnwrap: {}", ex)
          sessionFailed(ex, closeTransport = false)
          false
      }
    } else true

  private def doOutbound(isInboundClosed: Boolean): Unit =
    if (inputBunch.isDepleted(UserIn) && userInChoppingBlock.isEmpty && !userInBuffer.hasRemaining &&
      mayCloseOutbound) {
      if (!isInboundClosed && closing.ignoreComplete) {
        if (tracing) log.debug("ignoring closeOutbound")
      } else {
        if (tracing) log.debug("closing outbound directly")
        closeEngineOutbound()
      }
      nextPhase(outboundClosed)
    } else if (outputBunch.isCancelled(TransportOut)) {
      if (tracing) log.debug("shutting down because TransportOut is cancelled")
      nextPhase(completedPhase)
    } else if (outbound.isReady) {
      if (userHasData.isReady) userInChoppingBlock.chopInto(userInBuffer)
      try doWrap()
      catch {
        case ex: SSLException =>
          if (tracing) log.debug("SSLException during doWrap: {}", ex)
          sessionFailed(ex, closeTransport = false)
      }
    }

  /**
   * In JDK 8 it is not allowed to call `closeOutbound` before the handshake is done or otherwise
   * an IllegalStateException might be thrown when the next handshake packet arrives.
   */
  private def mayCloseOutbound: Boolean =
    lastHandshakeStatus match {
      case HandshakeStatus.NOT_HANDSHAKING | HandshakeStatus.FINISHED => true
      case _                                                          => false
    }

  def flushToTransport(): Unit = {
    if (tracing) log.debug("flushToTransport")
    transportOutBuffer.flip()
    if (transportOutBuffer.hasRemaining) {
      val bs = ByteString(transportOutBuffer)
      outputBunch.enqueue(TransportOut, bs)
      if (tracing) log.debug("sending {} bytes", bs.size)
    }
    transportOutBuffer.clear()
  }

  def flushToUser(): Unit = {
    if (tracing) log.debug("flushToUser")
    if (unwrapPutBackCounter > 0) unwrapPutBackCounter = 0
    userOutBuffer.flip()
    if (userOutBuffer.hasRemaining) {
      val bs = ByteString(userOutBuffer)
      outputBunch.enqueue(UserOut, SessionBytes(currentSession, bs))
    }
    userOutBuffer.clear()
  }

  private def doWrap(): Unit = {
    val result = engine.wrap(userInBuffer, transportOutBuffer)
    lastHandshakeStatus = result.getHandshakeStatus
    if (tracing)
      log.debug(
        s"wrap: status=${result.getStatus} handshake=$lastHandshakeStatus remaining=${userInBuffer.remaining} out=${transportOutBuffer
            .position()}")

    if (lastHandshakeStatus == FINISHED) handshakeFinished()
    runDelegatedTasks()
    result.getStatus match {
      case OK =>
        // https://github.com/akka/akka/issues/29922
        // It seems to be possible to get the SSLEngine into a state where
        // result.getStatus == OK && getHandshakeStatus == NEED_WRAP but
        // it doesn't make any progress any more.
        //
        // We guard against this JDK bug by checking for reasonable invariants after the call to engine.wrap
        if (transportOutBuffer.position() == 0 && lastHandshakeStatus == NEED_WRAP)
          throw new IllegalStateException("SSLEngine trying to loop NEED_WRAP without producing output")

        flushToTransport()
        userInChoppingBlock.putBack(userInBuffer)
      case CLOSED =>
        flushToTransport()
        if (engine.isInboundDone) nextPhase(completedPhase)
        else {
          awaitingPeerClose = true
          nextPhase(awaitingClose)
        }
      case s => fail(new IllegalStateException(s"unexpected status $s in doWrap()"))
    }
  }

  @tailrec
  private def doUnwrap(ignoreOutput: Boolean): Unit = {
    val oldInPosition = transportInBuffer.position()
    val result = engine.unwrap(transportInBuffer, userOutBuffer)
    if (ignoreOutput) userOutBuffer.clear()
    lastHandshakeStatus = result.getHandshakeStatus
    if (tracing)
      log.debug(
        s"unwrap: status=${result.getStatus} handshake=$lastHandshakeStatus remaining=${transportInBuffer.remaining} out=${userOutBuffer
            .position()}")
    runDelegatedTasks()
    result.getStatus match {
      case OK =>
        result.getHandshakeStatus match {
          case NEED_WRAP =>
            // https://github.com/apache/pekko/issues/442
            // Guards against an infinite loop. Peer data arriving while the engine needs to wrap without
            // transport demand used to hit this; engineNotBlockedOnWrap now waits for demand instead (#3732).
            unwrapPutBackCounter += 1
            if (unwrapPutBackCounter > maxTLSIterations) {
              throw new IllegalStateException(
                s"Stuck in unwrap loop, bailing out, last handshake status [$lastHandshakeStatus], " +
                s"remaining=${transportInBuffer.remaining}, out=${userOutBuffer.position()}, " +
                "(https://github.com/apache/pekko/issues/442)")
            }
            // The wrap can complete a renegotiation, so emit plaintext of the current session before it.
            if (sessionEstablished && userOutBuffer.position() > 0) flushToUser()
            transportInChoppingBlock.putBack(transportInBuffer)
          case FINISHED =>
            flushToUser()
            handshakeFinished()
            transportInChoppingBlock.putBack(transportInBuffer)
          case NEED_UNWRAP
              if transportInBuffer.hasRemaining &&
              userOutBuffer.position() == 0 &&
              transportInBuffer.position() == oldInPosition =>
            throw new IllegalStateException("SSLEngine trying to loop NEED_UNWRAP without producing output")
          case _ =>
            if (transportInBuffer.hasRemaining) doUnwrap(ignoreOutput)
            else flushToUser()
        }
      case CLOSED =>
        flushToUser()
        completeOrFlush()
      case BUFFER_UNDERFLOW =>
        flushToUser()
      case BUFFER_OVERFLOW =>
        flushToUser()
        transportInChoppingBlock.putBack(transportInBuffer)
      case null => fail(new IllegalStateException(s"unexpected status 'null' in doUnwrap()"))
    }
  }

  private def runDelegatedTasks(): Unit = {
    val st = lastHandshakeStatus
    val taskCount = TlsEngineHelpers.runDelegatedTasks(engine, maxDelegatedTasks - delegatedTasks)
    delegatedTasks += taskCount
    lastHandshakeStatus = engine.getHandshakeStatus
    if (tracing && taskCount > 0) log.debug("ran {} delegated TLS task(s)", taskCount)
    if (tracing && st != lastHandshakeStatus) log.debug("handshake status after tasks: {}", lastHandshakeStatus)
  }

  private def handshakeFinished(): Unit = {
    if (tracing) log.debug("handshake finished")
    val session = engine.getSession

    verifySession(session) match {
      case Success(()) =>
        currentSession = session
        corkUser = false
        sessionEstablished = true
        flushToUser()
      case Failure(ex) =>
        fail(ex, closeTransport = true)
    }
  }

  override protected[pekko] def aroundReceive(receive: Actor.Receive, msg: Any): Unit = {
    delegatedTasks = 0
    super.aroundReceive(receive, msg)
  }

  override def receive = inputBunch.subreceive.orElse[Any, Unit](outputBunch.subreceive).orElse {
    case ActorGraphInterpreter.Snapshot =>
      sender() ! StreamSnapshotImpl(self.path, Seq.empty, Seq.empty)
  }

  initialPhase(2, bidirectional)

  protected def fail(e: Throwable, closeTransport: Boolean = true): Unit = {
    if (tracing) log.debug("fail {} due to: {}", self, e.getMessage)
    // Publish the failure before cancelling the peer's output: its prompt cancellation handling
    // can otherwise cancel our transport output before the error reaches its subscriber.
    if (closeTransport) {
      log.debug("closing output")
      outputBunch.error(TransportOut, e)
    }
    outputBunch.error(UserOut, e)
    inputBunch.cancel()
    stopped = true
    pump()
  }

  override def postStop(): Unit = {
    if (!stopped) {
      val e = new RuntimeException(
        s"Unexpected termination of TLS actor for connection to ${engine.getPeerHost}:${engine.getPeerPort}")
      log.warning(e.getMessage)
      outputBunch.error(TransportOut, e)
      outputBunch.error(UserOut, e)
      inputBunch.cancel()
    } else if (tracing) {
      log.debug("postStop")
    }
    super.postStop()
  }

  override protected def pumpFailed(e: Throwable): Unit = fail(e)

  override protected def pumpFinished(): Unit =
    if (!terminationCompleted) {
      terminationCompleted = true
      inputBunch.cancel()
      outputBunch.complete()
      if (tracing) log.debug("STOP Outbound Closed: {} Inbound closed: {}", engine.isOutboundDone, engine.isInboundDone)
      stopped = true
      context.stop(self)
    }
}
