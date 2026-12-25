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

package org.apache.pekko.stream.impl.io

import java.nio.ByteBuffer
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.HandshakeStatus._
import javax.net.ssl.SSLEngineResult.Status._
import javax.net.ssl._

import scala.annotation.{ switch, tailrec }
import scala.concurrent.duration.{ Duration, DurationInt }
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.io.{ BufferPool, TcpBufferPool }
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.SubscriptionWithCancelException.NoMoreElementsNeeded
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl.fusing.ActorGraphInterpreter
import pekko.stream.stage.{ GraphStage, InHandler, OutHandler, TimerGraphStageLogic }
import pekko.util.ByteString

/**
 * INTERNAL API.
 *
 * GraphStage adapter for Pekko's existing TLS pump state machine. The phases
 * intentionally mirror [[TLSActor]] so the new implementation keeps the legacy
 * close, renegotiation, and SSLEngine workaround semantics while avoiding the
 * actor/FanoutProcessor substrate.
 */
@InternalApi private[stream] final class TlsGraphStage(
    createSSLEngine: () => SSLEngine,
    verifySession: SSLSession => Try[Unit],
    closing: TLSClosing)
    extends GraphStage[BidiShape[SslTlsOutbound, ByteString, ByteString, SslTlsInbound]] {

  private val plainIn = Inlet[SslTlsOutbound]("TlsGraphStage.plainIn")
  private val plainOut = Outlet[SslTlsInbound]("TlsGraphStage.plainOut")
  private val cipherIn = Inlet[ByteString]("TlsGraphStage.cipherIn")
  private val cipherOut = Outlet[ByteString]("TlsGraphStage.cipherOut")

  override val shape: BidiShape[SslTlsOutbound, ByteString, ByteString, SslTlsInbound] =
    BidiShape(plainIn, cipherOut, cipherIn, plainOut)

  override def initialAttributes: Attributes = DefaultAttributes.tlsGraphStage

  override def createLogic(inheritedAttributes: Attributes): TimerGraphStageLogic =
    new TimerGraphStageLogic(shape) { logic =>
      import TlsGraphStage._

      private var engine: SSLEngine = _
      private var currentSession: SSLSession = _
      private var lastHandshakeStatus: HandshakeStatus = NOT_HANDSHAKING
      private var inlineHandshakeReentries = 0
      private var consecutiveEmptyEngineSteps = 0
      private var inlineDelegatedTasks = 0
      private var phase: Byte = BidirectionalPhase.toByte
      private var deferredTransportFlushes = 0
      private var stateBits = 0
      private var sessionEstablished = false
      private var outboundCloseStarted = false
      private var inboundTruncationPending = false
      private var terminalAlertPending = false

      private var transportOutBuffer: ByteBuffer = _
      private var userOutBuffer: ByteBuffer = _
      private var transportInBuffer: ByteBuffer = _
      private var transportUnreadBuffer: ByteBuffer = _
      private var userInBuffer: ByteBuffer = _
      private var bufferPool: BufferPool = _
      private var pooledBufferSize = 0
      private var transportPacketSize = 0
      private var minimumTransportOutBufferSize = 0
      private var applicationRecordSize = 0
      private var maxUserInBufferSize = 0
      private var maxUserOutBufferSize = 0

      private val userInput = new UserInputSlot(plainIn)
      private val transportInput = new TransportInputSlot(cipherIn)
      private val userOutput =
        new OutputSlot[SslTlsInbound](plainOut, UserOutputCancelledFlag, UserOutputCompletedFlag, UserOutputErroredFlag)
      private val transportOutput =
        new OutputSlot[ByteString](
          cipherOut,
          TransportOutputCancelledFlag,
          TransportOutputCompletedFlag,
          TransportOutputErroredFlag,
          deferInitialPumpOutput = true)

      setHandler(plainIn, userInput)
      setHandler(cipherIn, transportInput)
      setHandler(cipherOut, transportOutput)
      setHandler(plainOut, userOutput)

      override def preStart(): Unit =
        try {
          val transportPool = TcpBufferPool(materializer.system)
          bufferPool = transportPool.bufferPool
          pooledBufferSize = transportPool.bufferSize

          engine = createSSLEngine()
          currentSession = engine.getSession
          allocateBuffers(currentSession)
          engine.beginHandshake()
          lastHandshakeStatus = engine.getHandshakeStatus
          nextPhase(BidirectionalPhase)
          pullInputs()
        } catch {
          case NonFatal(ex) => failTls(ex)
        }

      override protected def onTimer(timerKey: Any): Unit =
        if (timerKey == InitialOutputFlushTimer && ((stateBits & StageClosedFlag) == 0 || terminalAlertPending)) {
          transportOutput.pushPending()
          completeStageIfReady()
          runPump()
        } else if (timerKey == TransportFlushTimer && (stateBits & TransportFlushPendingFlag) != 0) {
          stateBits &= ~TransportFlushPendingFlag
          flushToTransport()
          runPump()
        } else if (timerKey == TerminalAlertTimer && terminalAlertPending) {
          finishTerminalAlert()
        } else if (timerKey == PeerCloseTimer && phase == PeerClosePhase &&
          (stateBits & StageClosedFlag) == 0 && !transportOutput.hasPending) {
          nextPhase(CompletedPhase)
          pumpFinished()
        } else if (timerKey == UserInputBatchTimer && (stateBits & UserInputBatchPendingFlag) != 0) {
          stateBits &= ~UserInputBatchPendingFlag
          runPump()
        }

      private def allocateBuffers(session: SSLSession): Unit = {
        val packetSize = math.max(1, session.getPacketBufferSize)
        val applicationSize = math.max(1, session.getApplicationBufferSize)
        transportPacketSize = packetSize
        minimumTransportOutBufferSize = packetSize
        applicationRecordSize = applicationSize
        if (packetSize > pooledBufferSize && packetSize <= Int.MaxValue / 3) {
          // Keep the shared-allocation cutoff, but reserve space only for the two active buffers.
          val transportBuffers = ByteBuffer.allocate(packetSize * 2)
          transportOutBuffer = transportBuffers.slice(0, packetSize)
          transportInBuffer = transportBuffers.slice(packetSize, packetSize)
        } else {
          transportOutBuffer = acquireTransportBuffer(packetSize)
          transportInBuffer = acquireTransportBuffer(packetSize)
        }
        updateApplicationBufferSizes()
        userInBuffer = ByteBuffer.allocate(applicationSize)
        userOutBuffer = ByteBuffer.allocate(applicationSize)

        TlsEngineHelpers.emptyReadBuffer(userInBuffer)
        TlsEngineHelpers.emptyReadBuffer(transportInBuffer)
      }

      private def applicationBufferSize(applicationSize: Int, packetSize: Int): Int = {
        val recordsThatFitTransportBuffer = math.max(1, transportOutBuffer.capacity() / packetSize)
        val recordsPerEngineCall = math.min(MaxApplicationRecordsPerEngineCall, recordsThatFitTransportBuffer)
        applicationSize * recordsPerEngineCall
      }

      private def updateApplicationBufferSizes(): Unit = {
        val applicationBatchSize = applicationBufferSize(applicationRecordSize, transportPacketSize)
        maxUserInBufferSize = applicationBatchSize
        maxUserOutBufferSize = applicationBatchSize
      }

      private def runPump(): Unit =
        if ((stateBits & (StageClosedFlag | StageCompletionPendingFlag)) == 0 &&
          (stateBits & InitialPumpEnabledFlag) != 0) {
          pump()
          if ((stateBits & (StageClosedFlag | StageCompletionPendingFlag)) == 0) {
            pullInputs()
            schedulePendingTransportFlush()
            schedulePeerCloseTimerIfWaiting()
          }
        }

      private def pump(): Unit = {
        consecutiveEmptyEngineSteps = 0
        inlineDelegatedTasks = 0
        try {
          while ((stateBits & StageClosedFlag) == 0 && phaseExecutable)
            runPhase()
        } catch {
          case NonFatal(ex) => failTls(ex)
        }

        if (phaseCompleted)
          pumpFinished()
      }

      private def nextPhase(next: Int): Unit = {
        if (phase == PeerClosePhase && next != PeerClosePhase) cancelTimer(PeerCloseTimer)
        phase = next.toByte
        // These phases write only TLS protocol output, not application messages. A flush that was not
        // started by a local write close may still fail the handshake, so keep the plaintext input
        // until then for it to be cancelled with that failure.
        if (next == PeerClosePhase || (next == FlushingOutboundPhase && outboundCloseStarted))
          userInput.stopForProtocolClose()
      }

      private def phaseExecutable: Boolean =
        (phase.toInt: @switch) match {
          case BidirectionalPhase    => bidirectionalReady && !bidirectionalCompleted
          case FlushingOutboundPhase => outboundHalfClosedReady && !outboundHalfClosedCompleted
          case PeerClosePhase        => transportOutput.isDemandAvailable && !outboundHalfClosedCompleted
          case AwaitingClosePhase    => awaitingCloseReady && !awaitingCloseCompleted
          case OutboundClosedPhase   => (outboundHalfClosedReady || inboundReady) && !outboundClosedCompleted
          case InboundClosedPhase    =>
            (outboundReady || inboundHalfClosedReady || mustCloseOutboundOnCancel) && !inboundClosedCompleted
          case TransportOutputCancelledPhase =>
            TlsEngineHelpers.transportOutputCancellationReady(
              userOutputDemand = userOutput.isDemandAvailable,
              transportInputPending = transportInput.isReady && !transportInput.isDepleted,
              sessionEstablished = sessionEstablished,
              inboundClosed = engine.isInboundDone,
              userOutputClosed = userOutput.isClosed)
          case _ => false
        }

      private def phaseCompleted: Boolean =
        (phase.toInt: @switch) match {
          case BidirectionalPhase    => bidirectionalCompleted
          case FlushingOutboundPhase => outboundHalfClosedCompleted
          case PeerClosePhase        => outboundHalfClosedCompleted
          case AwaitingClosePhase    => awaitingCloseCompleted
          case OutboundClosedPhase   => outboundClosedCompleted
          case InboundClosedPhase    => inboundClosedCompleted
          case CompletedPhase        => true
          // Only runPhase completes cancellation, after the final inbound round and truncation decision.
          case TransportOutputCancelledPhase => false
          case _                             => false
        }

      private def runPhase(): Unit =
        (phase.toInt: @switch) match {
          case TransportOutputCancelledPhase =>
            // Depletion is also ready, but cancellation must not run doInbound's closeInbound path.
            if (inboundReady && !userOutput.isClosed && !transportInput.isDepleted)
              doInbound(isOutboundClosed = true, inboundHalfClosedMode = false)
            signalInboundTruncation()
            nextPhase(CompletedPhase)

          case BidirectionalPhase =>
            val continue = doInbound(isOutboundClosed = false, inboundHalfClosedMode = false)
            if (continue) doOutbound(isInboundClosed = false)

          case FlushingOutboundPhase =>
            if (!outboundCloseStarted) {
              // Entered from a CLOSED unwrap during a handshake, whether or not the plaintext output is
              // still open. A failure that the provider deferred to this wrap is an engine failure:
              // fail the plaintext output and hand off any terminal alert.
              try doWrap()
              catch {
                case ex: SSLException => failTlsFromEngine(ex)
              }
              // The engine may also have nothing more to write, which leaves an orderly peer close.
              if (phase == FlushingOutboundPhase && engine.isInboundDone &&
                lastHandshakeStatus != NEED_WRAP && !engine.isOutboundDone)
                finishLocalWriteClose()
            } else {
              // Do not turn a provider failure into successful completion while closing.
              // The pump reports the original failure without attempting another wrap.
              doWrap()
            }

          case PeerClosePhase =>
            if (inboundEofWithoutClose)
              try flushPeerClose()
              catch {
                case _: SSLException => nextPhase(CompletedPhase)
              }
            else flushPeerClose()

          case AwaitingClosePhase =>
            if (transportInput.isDepleted) {
              // RFC 9846 Section 6.1 permits a local full close without waiting for the peer's close_notify.
              // Only do so after our own write close has been handed to the transport.
              if (outboundCloseStarted && engine.isOutboundDone && !transportOutput.hasPending)
                nextPhase(CompletedPhase)
              else settleInboundEof()
            } else {
              transportInput.chopInto(transportInBuffer)
              if (TlsEngineHelpers.hasCompleteTlsRecord(transportInBuffer))
                try doUnwrap(ignoreOutput = true)
                catch {
                  case ex: SSLException => failTlsFromEngine(ex)
                }
            }

          case OutboundClosedPhase =>
            val continue = doInbound(isOutboundClosed = true, inboundHalfClosedMode = false)
            if (continue && outboundHalfClosedReady) {
              if (!outboundCloseStarted)
                try doWrap()
                catch {
                  case ex: SSLException => failTlsFromEngine(ex)
                }
              else doWrap()
            }

          case InboundClosedPhase =>
            val continue = doInbound(isOutboundClosed = false, inboundHalfClosedMode = true)
            if (continue) doOutbound(isInboundClosed = true)

          case _ =>
        }

      private def userHasDataReady: Boolean = (stateBits & PlainDataAllowedFlag) != 0 &&
        (userInBufferHasRemaining || userInput.isReady) &&
        lastHandshakeStatus != NEED_UNWRAP

      private def userHasDataCompleted: Boolean =
        userInput.isCancelled || userInput.isDepleted

      private def engineNeedsWrapReady: Boolean =
        lastHandshakeStatus == NEED_WRAP

      private def engineNeedsWrapCompleted: Boolean =
        engine.isOutboundDone

      private def userOrEngineOutboundReady: Boolean =
        userHasDataReady || engineNeedsWrapReady

      private def userOrEngineOutboundCompleted: Boolean =
        userHasDataCompleted && engineNeedsWrapCompleted

      private def bidirectionalReady: Boolean =
        outboundReady || inboundReady

      private def bidirectionalCompleted: Boolean =
        outboundCompleted && inboundCompleted

      private def outboundReady: Boolean =
        userOrEngineOutboundReady && transportOutput.isDemandAvailable

      private def outboundCompleted: Boolean =
        userOrEngineOutboundCompleted || transportOutput.isClosed

      private def inboundReady: Boolean =
        (transportInput.isReady && userOutput.isDemandAvailable && (!inboundBlockedOnWrap || inboundEofReady)) ||
        userOutput.isCancelled

      // While the engine needs to wrap, unwrap returns the record unread, so wait for ciphertext demand.
      private def inboundBlockedOnWrap: Boolean =
        lastHandshakeStatus == NEED_WRAP && !transportOutput.isDemandAvailable && !transportOutput.isClosed

      private def inboundCompleted: Boolean = (transportInput.isCompleted || userOutput.isClosed) &&
        (engine.isInboundDone || userOutput.isErrored)

      private def outboundHalfClosedReady: Boolean =
        engineNeedsWrapReady && transportOutput.isDemandAvailable

      private def outboundHalfClosedCompleted: Boolean =
        engineNeedsWrapCompleted || transportOutput.isClosed

      private def inboundHalfClosedReady: Boolean =
        (transportInput.isReady && !engine.isInboundDone && !drainBeforeInboundClose && !inboundBlockedOnWrap) ||
        inboundEofReady

      // An exhausted inlet needs no unwrap or ciphertext demand to settle its read side.
      private def inboundEofReady: Boolean =
        transportInput.isDepleted && !drainBeforeInboundClose

      private def inboundHalfClosedCompleted: Boolean =
        transportInput.isCompleted || engine.isInboundDone

      private def outboundClosedCompleted: Boolean =
        outboundHalfClosedCompleted && inboundCompleted

      private def inboundClosedCompleted: Boolean = transportOutput.isClosed ||
        (outboundCompleted && inboundHalfClosedCompleted)

      private def awaitingCloseReady: Boolean =
        (transportInput.isPending || transportInput.isDepleted) && !engine.isInboundDone

      private def awaitingCloseCompleted: Boolean =
        transportInput.isCancelled || engine.isInboundDone

      private def pullInputs(): Unit = {
        // No plaintext is wrapped while a close during a handshake is being settled.
        if (!(phase == FlushingOutboundPhase && engine.isInboundDone))
          userInput.pullIfNeeded(!userInBufferHasRemaining)
        // Cancelling a coupled TCP read side before close_notify is written can close both directions.
        if (!((phase == PeerClosePhase || phase == FlushingOutboundPhase) && engine.isInboundDone))
          transportInput.pullIfNeeded(transportInput.isEmpty)
      }

      private def inboundEofWithoutClose: Boolean =
        (stateBits & InboundEofWithoutCloseFlag) != 0

      private def hasRequestedOutboundClose: Boolean =
        outboundCloseStarted ||
        (userInput.isDepleted && !userInBufferHasRemaining && mayCloseOutbound &&
        (phase == InboundClosedPhase || (phase == BidirectionalPhase && !closing.ignoreComplete)))

      private def finishAfterInboundEof(): Unit = {
        if (transportOutBuffer.position() > 0) flushToTransport()
        if (hasRequestedOutboundClose && sessionEstablished && !engine.isOutboundDone && !transportOutput.isClosed) {
          // Finish a write close that the local side had already requested before the peer's EOF.
          if (!outboundCloseStarted) closeEngineOutbound()
          if (engine.isOutboundDone) nextPhase(CompletedPhase)
          else enterPeerClose()
        } else {
          // RFC 9846 Section 6.1: transport EOF without close_notify is not a graceful TLS shutdown.
          // Never initiate a write close here. If the provider already has terminal output and
          // the downstream can take it now, hand it off without waiting for any new demand.
          tryWriteTerminalOutput(allowDeferred = false)
          nextPhase(CompletedPhase)
        }
      }

      private def closeEngineOutbound(): Unit = {
        outboundCloseStarted = true
        engine.closeOutbound()
        lastHandshakeStatus = engine.getHandshakeStatus
      }

      private def closeOutboundOnCancel(): Unit = {
        // An engine can finish its write side without another wrap to flush pending ciphertext.
        if (transportOutBuffer.position() > 0) flushToTransport()
        closeEngineOutbound()
        nextPhase(FlushingOutboundPhase)
      }

      private def enterPeerClose(): Unit = {
        completeUserOutput()
        inlineHandshakeReentries = 0
        nextPhase(PeerClosePhase)
      }

      private def schedulePeerCloseTimerIfWaiting(): Unit =
        if (phase == PeerClosePhase &&
          !outboundHalfClosedCompleted &&
          !transportOutput.hasPending &&
          !transportOutput.isDemandAvailable &&
          !isTimerActive(PeerCloseTimer))
          scheduleOnce(PeerCloseTimer, 3.seconds)

      private def finishLocalWriteClose(): Unit = {
        if (transportOutBuffer.position() > 0) flushToTransport()
        if (engine.isOutboundDone || transportOutput.isClosed) nextPhase(CompletedPhase)
        else {
          // TLS 1.3 (RFC 9846 Section 6.1): closing our write side requires our own close_notify.
          // Complete plaintext output right away while the close reply waits separately for demand.
          closeEngineOutbound()
          enterPeerClose()
        }
      }

      private def flushPeerClose(): Unit = {
        val before = lastHandshakeStatus
        val result = engine.wrap(EmptyApplicationBuffer, transportOutBuffer)
        val ranTasks = runDelegatedTasks()
        lastHandshakeStatus = engine.getHandshakeStatus
        if (transportOutBuffer.position() > 0) {
          inlineHandshakeReentries = 0
          flushToTransport()
        } else if (result.getStatus == BUFFER_OVERFLOW) growTransportOutBuffer()
        else if (result.getStatus == CLOSED) nextPhase(CompletedPhase)
        else if (!engine.isOutboundDone) {
          inlineHandshakeReentries += 1
          if ((!ranTasks && before == lastHandshakeStatus) ||
            inlineHandshakeReentries > MaxInlineEngineProgressAttempts)
            throw new IllegalStateException("SSLEngine made no progress closing its write side")
        }
      }

      private def settleInboundEof(): Unit =
        if (inboundEofWithoutClose) finishAfterInboundEof()
        else if (engine.isInboundDone) finishLocalWriteClose()
        else {
          // TLS 1.3 (RFC 9846 Section 6.1): transport EOF without close_notify cannot establish
          // that all TLS data arrived. Report truncation when the engine rejects the inbound close.
          stateBits |= InboundEofWithoutCloseFlag
          // Decrypted data from a not-yet-verified first handshake is not deliverable.
          if (!sessionEstablished) userOutBuffer.clear()
          try engine.closeInbound()
          catch {
            case _: SSLException =>
              inboundTruncationPending = true
              enqueuePendingTruncation()
          }
          finishAfterInboundEof()
        }

      private def doInbound(isOutboundClosed: Boolean, inboundHalfClosedMode: Boolean): Boolean =
        if (inboundEofReady) {
          // The pump can enter through outbound readiness while plaintext has no demand.
          if (inboundHalfClosedMode || userOutput.isDemandAvailable || userOutput.isCancelled) {
            settleInboundEof()
            false
          } else true
        } else if (!inboundHalfClosedMode && userOutput.isCancelled) {
          if (!isOutboundClosed && closing.ignoreCancel) {
            nextPhase(InboundClosedPhase)
            true
          } else if (!isOutboundClosed && canDrainAcceptedUserInput &&
            (userInBufferHasRemaining || !userInput.isEmpty)) {
            userInput.finishAcceptedInput()
            nextPhase(InboundClosedPhase)
            false
          } else {
            closeOutboundOnCancel()
            false
          }
        } else if (inboundHalfClosedMode && mustCloseOutboundOnCancel) {
          // Cancellation must not wait for a new handshake in order to drain application data.
          closeOutboundOnCancel()
          false
        } else if (if (inboundHalfClosedMode) inboundHalfClosedReady else inboundReady) {
          transportInput.chopInto(transportInBuffer)
          if (TlsEngineHelpers.hasCompleteTlsRecord(transportInBuffer))
            try {
              val beforeUnwrap = phase
              doUnwrap(ignoreOutput = inboundHalfClosedMode || userOutput.isCancelled)
              phase == beforeUnwrap
            } catch {
              case ex: SSLException =>
                failTlsFromEngine(ex, allowPendingOutboundClose = true)
                false
            }
          else true
        } else true

      private def doOutbound(isInboundClosed: Boolean): Unit =
        if (userInput.isDepleted && userInput.isEmpty && !userInBufferHasRemaining && mayCloseOutbound) {
          if (transportOutBuffer.position() > 0)
            flushToTransport()
          if (!isInboundClosed && closing.ignoreComplete) {
            // keep the outbound TLS side open
          } else {
            closeEngineOutbound()
          }
          nextPhase(OutboundClosedPhase)
        } else if (transportOutput.isCancelled) {
          nextPhase(CompletedPhase)
        } else if (outboundReady) {
          val readyToWrap = !userHasDataReady || userInBufferHasRemaining || userInput.chopInto(userInBuffer)
          if (readyToWrap)
            try doWrap()
            catch {
              case ex: SSLException =>
                failTlsFromEngine(ex)
            }
        }

      private def mustCloseOutboundOnCancel: Boolean =
        !closing.ignoreCancel && !canDrainAcceptedUserInput

      private def drainBeforeInboundClose: Boolean =
        transportInput.isDepleted && transportInput.isEmpty && drainingAcceptedUserInput

      private def drainingAcceptedUserInput: Boolean =
        userOutput.isCancelled && !closing.ignoreCancel && canDrainAcceptedUserInput &&
        (userInBufferHasRemaining || !userInput.isEmpty)

      private def canDrainAcceptedUserInput: Boolean = (stateBits & PlainDataAllowedFlag) != 0 &&
        (mayCloseOutbound || needsPostHandshakeWrap)

      // TLS 1.3 has no renegotiation, so NEED_WRAP in an established session is a post-handshake
      // message such as a KeyUpdate response. Wrapping it does not start a new handshake.
      private def needsPostHandshakeWrap: Boolean =
        lastHandshakeStatus == NEED_WRAP && currentSession.getProtocol == "TLSv1.3"

      private def mayCloseOutbound: Boolean =
        lastHandshakeStatus match {
          case HandshakeStatus.NOT_HANDSHAKING | HandshakeStatus.FINISHED => true
          case _                                                          => false
        }

      private def doWrap(): Unit = {
        val result = wrapIntoTransportBuffer()
        val resultHandshakeStatus = result.getHandshakeStatus

        if (resultHandshakeStatus == FINISHED && !handshakeFinished()) {
          // stop processing after failed session verification
        } else {
          updateHandshakeStatus(resultHandshakeStatus)

          result.getStatus match {
            case OK =>
              if (transportOutBuffer.position() == 0 && resultHandshakeStatus == NEED_WRAP &&
                lastHandshakeStatus == NEED_WRAP)
                throw new IllegalStateException("SSLEngine trying to loop NEED_WRAP without producing output")

              flushToTransportIfNeeded(result)

            case CLOSED =>
              flushToTransport()
              if (engine.isInboundDone || inboundEofWithoutClose) nextPhase(CompletedPhase)
              else nextPhase(AwaitingClosePhase)

            case BUFFER_OVERFLOW =>
              if (transportOutBuffer.position() > 0) flushToTransport()
              else growTransportOutBuffer()

            case status =>
              failTls(new IllegalStateException(s"unexpected status $status in doWrap()"))
          }
        }
      }

      private def wrapIntoTransportBuffer(): SSLEngineResult = {
        var result = checkEngineProgress(engine.wrap(userInBuffer, transportOutBuffer))

        while (canContinueWrapping(result)) {
          val userPosition = userInBuffer.position()
          val transportPosition = transportOutBuffer.position()
          result = checkEngineProgress(engine.wrap(userInBuffer, transportOutBuffer))
          if (userInBuffer.position() == userPosition && transportOutBuffer.position() == transportPosition)
            return result
        }

        result
      }

      private def canContinueWrapping(result: SSLEngineResult): Boolean =
        result.getStatus == OK &&
        result.getHandshakeStatus == NOT_HANDSHAKING &&
        userInBuffer.hasRemaining &&
        transportOutBuffer.remaining >= transportPacketSize

      @tailrec
      private def doUnwrap(ignoreOutput: Boolean): Unit = {
        if (!ignoreOutput && transportInBuffer.remaining > transportPacketSize &&
          userOutBuffer.capacity < maxUserOutBufferSize)
          growUserOutBuffer()

        val oldInPosition = transportInBuffer.position()
        val previousUserBytes = userOutBuffer.position()
        val result = checkEngineProgress(engine.unwrap(transportInBuffer, userOutBuffer))
        if (ignoreOutput) userOutBuffer.clear()
        val resultHandshakeStatus = result.getHandshakeStatus
        updateHandshakeStatus(resultHandshakeStatus)

        result.getStatus match {
          case OK if resultHandshakeStatus == FINISHED =>
            if (!ignoreOutput && sessionEstablished && previousUserBytes > 0)
              flushPreviousSessionBytes(previousUserBytes)
            if (handshakeFinished())
              transportInput.putBackUnreadBuffer(transportInBuffer)

          case OK =>
            lastHandshakeStatus match {
              case NEED_WRAP =>
                // Do not let a handshake write delay plaintext that belongs to the current session.
                if (sessionEstablished && userOutBuffer.position() > 0) flushToUser()
                inlineHandshakeReentries += 1
                if (inlineHandshakeReentries > MaxInlineEngineProgressAttempts)
                  throw new IllegalStateException(
                    s"Stuck in unwrap loop, bailing out, last handshake status [$lastHandshakeStatus], " +
                    s"remaining=${transportInBuffer.remaining}, out=${userOutBuffer.position()}, " +
                    "(https://github.com/apache/pekko/issues/442)")

                transportInput.putBackUnreadBuffer(transportInBuffer)

              case NEED_UNWRAP
                  if resultHandshakeStatus == NEED_UNWRAP && transportInBuffer.hasRemaining &&
                  userOutBuffer.position() == 0 &&
                  transportInBuffer.position() == oldInPosition =>
                throw new IllegalStateException("SSLEngine trying to loop NEED_UNWRAP without producing output")

              case _ =>
                if (transportInBuffer.hasRemaining) doUnwrap(ignoreOutput)
                else flushEstablishedSession()
            }

          case CLOSED =>
            if (sessionEstablished) flushToUser() else userOutBuffer.clear()
            if ((stateBits & PlainDataAllowedFlag) == 0 && lastHandshakeStatus == NEED_WRAP &&
              !engine.isOutboundDone && !transportOutput.isClosed) {
              // A handshake ended without a new session and the engine has output of its own. A provider
              // can report a local handshake failure as CLOSED and throw it from the next wrap, so this is
              // not yet known to be an orderly close: wrap before settling the plaintext output.
              if (transportOutBuffer.position() > 0) flushToTransport()
              nextPhase(FlushingOutboundPhase)
            } else if (phase.toInt != InboundClosedPhase || engine.isOutboundDone || !drainingAcceptedUserInput)
              // A TLS 1.3 close_notify only closes the inbound direction, so keep draining accepted plaintext.
              finishLocalWriteClose()

          case BUFFER_UNDERFLOW =>
            flushEstablishedSession()
            if (transportInBuffer.remaining() == transportInBuffer.capacity()) {
              ensureInboundBufferSizes()
              // If the ordinary session estimate still leaves no room for queued data, a provider
              // may already expose its next estimate on the unfinished handshake session.
              if (transportInBuffer.remaining() == transportInBuffer.capacity() && transportInput.isPending) {
                val capacity = transportInBuffer.capacity()
                val required =
                  inboundHandshakeCapacity(capacity)(_.getPacketBufferSize)
                if (required > capacity) {
                  transportInBuffer = ensureReadBufferCapacity(transportInBuffer, required)
                  if (transportUnreadBuffer ne null)
                    transportUnreadBuffer =
                      ensureReadBufferCapacity(transportUnreadBuffer, transportInBuffer.capacity())
                } else throw new IllegalStateException(
                  s"SSLEngine needs more input but its TLS input buffer is full ($capacity bytes)")
              }
            }

          case BUFFER_OVERFLOW =>
            if (sessionEstablished) flushToUser()
            else inlineHandshakeReentries = 0
            if (userOutBuffer.position() > 0) {
              // Unverified plaintext cannot be flushed yet, so make room for another record instead.
              val oldCapacity = userOutBuffer.capacity()
              ensureInboundBufferSizes()
              val needed = math.max(1, inboundHandshakeCapacity(applicationRecordSize)(_.getApplicationBufferSize))
              if (userOutBuffer.remaining() < needed) {
                val target = userOutBuffer.position().toLong + needed.toLong
                if (target > Int.MaxValue)
                  throw new IllegalStateException(
                    s"Cannot grow TLS plaintext output buffer beyond ${userOutBuffer.capacity()} bytes")
                growUserOutBuffer(target.toInt)
              } else if (userOutBuffer.capacity() == oldCapacity && result.bytesConsumed() == 0 &&
                result.bytesProduced() == 0) {
                throw new IllegalStateException(
                  s"SSLEngine needs more plaintext output space beyond ${userOutBuffer.remaining()} remaining bytes")
              }
            } else if (previousUserBytes == 0) {
              val oldCapacity = userOutBuffer.capacity()
              ensureInboundBufferSizes()
              // If the output was empty, flushing alone didn't make room for the next unwrap.
              if (userOutBuffer.capacity() == oldCapacity && result.bytesConsumed() == 0 && result.bytesProduced() == 0) {
                val required =
                  inboundHandshakeCapacity(oldCapacity)(_.getApplicationBufferSize)
                if (required > oldCapacity) growUserOutBuffer(required)
                else throw new IllegalStateException(
                  s"SSLEngine needs more plaintext output space but its buffer is empty ($oldCapacity bytes)")
              }
            }
            transportInput.putBackUnreadBuffer(transportInBuffer)

          case null =>
            failTls(new IllegalStateException("unexpected status null in doUnwrap()"))
        }
      }

      private def ensureInboundBufferSizes(): Unit = ensureInboundBufferSizes(engine.getSession)

      private def inboundHandshakeCapacity(currentCapacity: Int)(estimate: SSLSession => Int): Int =
        if ((stateBits & HandshakeSessionUnsupportedFlag) != 0) currentCapacity
        else
          TlsUtils.inboundHandshakeCapacity(currentCapacity, engine.getHandshakeSession) {
            stateBits |= HandshakeSessionUnsupportedFlag
          }(estimate)

      private def ensureInboundBufferSizes(session: SSLSession): Unit = {
        // Session requirements can increase while an incoming record is being inspected.
        val packetSize = math.max(1, session.getPacketBufferSize)
        transportInBuffer = ensureReadBufferCapacity(transportInBuffer, packetSize)
        if (transportUnreadBuffer ne null)
          transportUnreadBuffer = ensureReadBufferCapacity(transportUnreadBuffer, packetSize)
        transportPacketSize = math.max(transportPacketSize, packetSize)
        minimumTransportOutBufferSize = math.max(minimumTransportOutBufferSize, transportPacketSize)
        ensureTransportOutBufferCapacity(transportPacketSize)

        val applicationSize = math.max(1, session.getApplicationBufferSize)
        applicationRecordSize = math.max(applicationRecordSize, applicationSize)
        updateApplicationBufferSizes()
        if (userOutBuffer.capacity() < applicationSize) growUserOutBuffer()
      }

      private def ensureReadBufferCapacity(buffer: ByteBuffer, requiredCapacity: Int): ByteBuffer =
        if (buffer.capacity() >= requiredCapacity) buffer
        else {
          val expanded = acquireTransportBuffer(requiredCapacity)
          expanded.put(buffer)
          expanded.flip()
          releaseTransportBuffer(buffer)
          expanded
        }

      @inline
      private def checkEngineProgress(result: SSLEngineResult): SSLEngineResult = {
        // A delegated operation can change the engine state without moving bytes. Allow that transition,
        // but do not treat repeated empty OK results as unbounded progress within a single pump.
        if (result.bytesConsumed() != 0 || result.bytesProduced() != 0) {
          if (consecutiveEmptyEngineSteps != 0) consecutiveEmptyEngineSteps = 0
        } else if (result.getStatus == OK) {
          countEngineStepWithoutProgress()
        }
        result
      }

      private def countEngineStepWithoutProgress(): Unit =
        consecutiveEmptyEngineSteps = nextEmptyEngineStep(consecutiveEmptyEngineSteps)

      private def runDelegatedTasks(): Boolean = {
        val before = inlineDelegatedTasks
        var task = engine.getDelegatedTask
        while (task ne null) {
          // Bound synchronous work from a provider that keeps returning tasks. Count across all drains in this pump.
          if (inlineDelegatedTasks == MaxInlineEngineProgressAttempts)
            throw new IllegalStateException("SSLEngine returned too many delegated tasks in one pump")
          inlineDelegatedTasks += 1
          task.run()
          task = engine.getDelegatedTask
        }
        inlineDelegatedTasks != before
      }

      private def updateHandshakeStatus(resultStatus: HandshakeStatus): Unit = {
        // FINISHED is a one-shot result of wrap/unwrap, never a state returned by the engine.
        val ranTasks = runDelegatedTasks()
        lastHandshakeStatus =
          if (ranTasks || resultStatus == NEED_TASK || resultStatus == FINISHED) engine.getHandshakeStatus
          else resultStatus
      }

      private def flushPreviousSessionBytes(previousBytes: Int): Unit = {
        // Only the prefix was produced before the completing unwrap. Leave its suffix for verification.
        val end = userOutBuffer.position()
        userOutBuffer.position(previousBytes)
        flushToUser()
        if (end > previousBytes) {
          userOutBuffer.position(previousBytes).limit(end)
          userOutBuffer.compact()
        }
      }

      private def handshakeFinished(): Boolean = {
        val session = engine.getSession
        verifySession(session) match {
          case Success(()) =>
            currentSession = session
            sessionEstablished = true
            stateBits |= PlainDataAllowedFlag
            transportPacketSize = math.max(1, session.getPacketBufferSize)
            applicationRecordSize = math.max(1, session.getApplicationBufferSize)
            // An empty-buffer overflow remains a lower bound until a new session is established.
            minimumTransportOutBufferSize = transportPacketSize
            ensureInboundBufferSizes(session)
            shrinkTransportOutBufferIfNeeded()
            flushToUser()
            true

          case Failure(ex) =>
            failTls(ex)
            false
        }
      }

      private def setNewSessionParameters(params: NegotiateNewSession): Unit = {
        if (transportOutBuffer.position() > 0)
          flushToTransport()
        currentSession.invalidate()
        TlsUtils.applySessionParameters(engine, params)
        engine.beginHandshake()
        lastHandshakeStatus = engine.getHandshakeStatus
        stateBits &= ~PlainDataAllowedFlag
      }

      private def flushToTransport(): Unit = {
        if ((stateBits & TransportFlushPendingFlag) != 0) {
          stateBits &= ~TransportFlushPendingFlag
          cancelTimer(TransportFlushTimer)
        }
        deferredTransportFlushes = 0
        transportOutBuffer.flip()
        if (transportOutBuffer.hasRemaining && !transportOutput.isClosed)
          transportOutput.enqueue(ByteString(transportOutBuffer))
        transportOutBuffer.clear()
        shrinkTransportOutBufferIfNeeded()
      }

      private def flushToTransportIfNeeded(result: SSLEngineResult): Unit =
        if (transportOutBuffer.position() == 0) {
          if ((stateBits & TransportFlushPendingFlag) != 0) {
            stateBits &= ~TransportFlushPendingFlag
            cancelTimer(TransportFlushTimer)
          }
          deferredTransportFlushes = 0
        } else if (shouldFlushTransportNow(result)) {
          flushToTransport()
        } else {
          deferredTransportFlushes += 1
          if (deferredTransportFlushes >= DeferredTransportFlushLimit) {
            flushToTransport()
          } else {
            stateBits |= TransportFlushPendingFlag
          }
        }

      private def schedulePendingTransportFlush(): Unit =
        if ((stateBits & TransportFlushPendingFlag) != 0) {
          if (transportOutput.isClosed) {
            stateBits &= ~TransportFlushPendingFlag
            deferredTransportFlushes = 0
            transportOutBuffer.clear()
          } else if (!isTimerActive(TransportFlushTimer)) {
            scheduleOnce(TransportFlushTimer, Duration.Zero)
          }
        }

      private def shouldFlushTransportNow(result: SSLEngineResult): Boolean =
        if (result.getHandshakeStatus != NOT_HANDSHAKING ||
          engine.isOutboundDone ||
          (stateBits & PlainDataAllowedFlag) == 0 ||
          transportOutput.isCancelled) {
          true
        } else if (transportOutBuffer.position() >= transportPacketSize) {
          true
        } else shouldFlushApplicationDataNow(result.bytesConsumed())

      private def shouldFlushApplicationDataNow(bytesConsumed: Int): Boolean =
        bytesConsumed <= 0 || bytesConsumed > MaxBatchedApplicationBytes ||
        bytesConsumed >= applicationRecordSize

      private def flushEstablishedSession(): Unit =
        if (sessionEstablished) flushToUser()
        else inlineHandshakeReentries = 0

      private def flushToUser(): Unit = {
        if (inlineHandshakeReentries > 0) inlineHandshakeReentries = 0
        userOutBuffer.flip()
        if (userOutBuffer.hasRemaining)
          userOutput.enqueue(SessionBytes(currentSession, ByteString(userOutBuffer)))
        userOutBuffer.clear()
      }

      private def growTransportOutBuffer(): Unit = {
        minimumTransportOutBufferSize =
          TlsUtils.nextTransportOutputCapacity(transportOutBuffer.capacity(), engine.getSession.getPacketBufferSize)
        ensureTransportOutBufferCapacity(minimumTransportOutBufferSize)
        updateApplicationBufferSizes()
      }

      private def shrinkTransportOutBufferIfNeeded(): Unit = {
        val requiredCapacity = math.max(pooledBufferSize, minimumTransportOutBufferSize)
        if (transportOutBuffer.position() == 0 && transportOutBuffer.capacity() > requiredCapacity) {
          val oldBuffer = transportOutBuffer
          transportOutBuffer = acquireTransportBuffer(requiredCapacity)
          releaseTransportBuffer(oldBuffer)
          updateApplicationBufferSizes()
        }
      }

      private def ensureTransportOutBufferCapacity(requiredCapacity: Int): Unit =
        if (transportOutBuffer.capacity() < requiredCapacity) {
          val oldBuffer = transportOutBuffer
          transportOutBuffer = TlsUtils.expandWriteBuffer(oldBuffer, requiredCapacity, acquireTransportBuffer)
          releaseTransportBuffer(oldBuffer)
        }

      private def cancelTlsInput[T](inlet: Inlet[T], cause: Throwable): Unit = {
        logic.cancel(inlet, cause)
        // AfterDelay leaves the inlet open. A late signal must not replace the first
        // failure or complete the stage before pending output has drained.
        if (!logic.isClosed(inlet)) setHandler(inlet, totallyIgnorantInput)
      }

      private def stopFailureTimers(): Unit = {
        stateBits &= ~(TransportFlushPendingFlag | UserInputBatchPendingFlag)
        terminalAlertPending = false
        cancelTimer(InitialOutputFlushTimer)
        cancelTimer(TransportFlushTimer)
        cancelTimer(UserInputBatchTimer)
        cancelTimer(TerminalAlertTimer)
        cancelTimer(PeerCloseTimer)
      }

      private def failTls(ex: Throwable): Unit =
        if ((stateBits & StageClosedFlag) == 0) {
          stateBits |= StageClosedFlag
          nextPhase(CompletedPhase)
          stopFailureTimers()
          transportOutput.discardPending()
          userOutput.discardPending()
          // Signal the failures before cancelling a coupled transport, and preserve the cancellation cause.
          fail(cipherOut, ex)
          fail(plainOut, ex)
          userInput.cancel(ex)
          transportInput.cancel(ex)
        }

      private val EmptyApplicationBuffer = ByteBuffer.allocate(0)

      private def failTlsFromEngine(ex: SSLException, allowPendingOutboundClose: Boolean = false): Unit =
        if ((stateBits & StageClosedFlag) == 0) {
          val closePendingOutbound =
            allowPendingOutboundClose &&
            !outboundCloseStarted &&
            hasRequestedOutboundClose &&
            sessionEstablished &&
            !engine.isOutboundDone &&
            !transportOutput.isClosed
          // RFC 9846 Section 6.2: an error alert is best effort; do not drain new application data.
          stateBits |= StageClosedFlag
          nextPhase(CompletedPhase)
          stopFailureTimers()
          userOutput.discardPending()
          userOutput.failOutput(ex)
          transportOutput.flushPendingIfReady()
          if (closePendingOutbound) {
            try {
              runDelegatedTasks()
              if (!engine.isOutboundDone && engine.getHandshakeStatus != NEED_WRAP)
                closeEngineOutbound()
            } catch {
              case NonFatal(_) => () // Keep the original application failure.
            }
          }
          val hasOutput = tryWriteTerminalOutput(allowDeferred = true) || transportOutput.hasPending
          if (hasOutput && !transportOutput.isClosed) {
            transportOutput.completeOutput()
            transportOutput.flushPendingIfReady()
            if (transportOutput.hasPending) {
              terminalAlertPending = true
              scheduleOnce(TerminalAlertTimer, 3.seconds)
            } else cancelTransportAfterAlertHandoff()
          } else {
            transportOutput.discardPending()
            if (!logic.isClosed(cipherOut)) complete(cipherOut)
            cancelTransportAfterAlertHandoff()
          }
          userInput.cancel(ex)
        }

      private def finishTerminalAlert(): Unit = {
        terminalAlertPending = false
        cancelTimer(TerminalAlertTimer)
        transportOutput.discardPending()
        if (!logic.isClosed(cipherOut)) complete(cipherOut)
        cancelTransportAfterAlertHandoff()
      }

      private def cancelTransportAfterAlertHandoff(): Unit =
        // Managed TLS uses half-closing Pekko TCP, which drains accepted writes on non-failure
        // cancellation. Other transports may close on cancellation; handoff is not peer receipt.
        transportInput.cancel(NoMoreElementsNeeded)

      private def tryWriteTerminalOutput(allowDeferred: Boolean): Boolean =
        if (transportOutput.isClosed || (!allowDeferred && !transportOutput.isDemandAvailable)) false
        else {
          val prefixLen = transportOutBuffer.position()
          val alertWrapped =
            try {
              // Append terminal output after any already-wrapped record so sequence numbers stay contiguous.
              runDelegatedTasks()
              if (engine.isOutboundDone || engine.getHandshakeStatus != NEED_WRAP) false
              else {
                @tailrec def wrapTerminal(attemptsLeft: Int, canGrow: Boolean): Boolean = {
                  val result = engine.wrap(EmptyApplicationBuffer, transportOutBuffer)
                  val ranTasks = runDelegatedTasks()
                  if (result.getStatus == CLOSED && engine.isOutboundDone &&
                    transportOutBuffer.position() > prefixLen) true
                  else if (attemptsLeft <= 1 || transportOutBuffer.position() != prefixLen) false
                  else if (result.getStatus == BUFFER_OVERFLOW && canGrow) {
                    val capacity = transportOutBuffer.capacity()
                    val next = math.min(MaxTerminalOutputCapacity,
                      TlsUtils.nextTransportOutputCapacity(capacity, engine.getSession.getPacketBufferSize))
                    if (next <= capacity) false
                    else {
                      ensureTransportOutBufferCapacity(next)
                      wrapTerminal(attemptsLeft - 1, canGrow = false)
                    }
                  } else if (ranTasks && !engine.isOutboundDone && engine.getHandshakeStatus == NEED_WRAP)
                    wrapTerminal(attemptsLeft - 1, canGrow)
                  else false
                }

                wrapTerminal(attemptsLeft = 3, canGrow = true)
              }
            } catch {
              case NonFatal(_) => false // Keep the original application failure.
            }

          try {
            if (alertWrapped) {
              transportOutBuffer.flip()
              transportOutput.enqueueOrAppend(ByteString(transportOutBuffer), _ ++ _)
              true
            } else if (prefixLen > 0) {
              transportOutBuffer.position(0)
              transportOutBuffer.limit(prefixLen)
              transportOutput.enqueueOrAppend(ByteString(transportOutBuffer), _ ++ _)
              true
            } else false
          } finally {
            deferredTransportFlushes = 0
            transportOutBuffer.clear()
          }
        }

      // Do not closeInbound here: a missing
      // close_notify can invalidate the SSLSession. Record the signal separately so an already
      // pending plaintext element is delivered first, including during renegotiation.
      private def signalInboundTruncation(): Unit =
        if (!inboundEofWithoutClose &&
          TlsEngineHelpers.shouldReportInboundTruncation(
            sessionEstablished, engine.isInboundDone, userOutput.isClosed))
          inboundTruncationPending = true

      private def enqueuePendingTruncation(): Unit =
        if (inboundTruncationPending && (userOutput.isClosed || !userOutput.hasPending)) {
          inboundTruncationPending = false
          userOutput.enqueue(SessionTruncated)
        }

      private def completeUserOutput(): Unit = {
        enqueuePendingTruncation()
        if (!inboundTruncationPending) userOutput.completeOutput()
      }

      private def pumpFinished(): Unit =
        if ((stateBits & StageClosedFlag) == 0) {
          cancelTimer(PeerCloseTimer)
          userInput.cancel()
          transportInput.cancel()
          transportOutput.completeOutput()
          completeUserOutput()
          stateBits |= StageCompletionPendingFlag
          completeStageIfReady()
        }

      private def completeStageIfReady(): Unit =
        if ((stateBits & StageCompletionPendingFlag) != 0 &&
          (stateBits & StageClosedFlag) == 0 &&
          !inboundTruncationPending &&
          !userOutput.hasPending &&
          !transportOutput.hasPending) {
          stateBits |= StageClosedFlag
          completeStage()
        }

      override def postStop(): Unit = {
        releaseBuffers()
        super.postStop()
      }

      private def userInBufferHasRemaining: Boolean = (userInBuffer ne null) && userInBuffer.hasRemaining

      private def growUserInBuffer(availableBytes: Int): ByteBuffer = {
        val requested = math.min(maxUserInBufferSize, math.max(applicationRecordSize, availableBytes))
        val records = (requested + applicationRecordSize - 1) / applicationRecordSize
        val capacity = math.min(maxUserInBufferSize, records * applicationRecordSize)
        val expanded = ByteBuffer.allocate(capacity)
        userInBuffer = expanded
        expanded
      }

      private def growUserOutBuffer(): Unit = growUserOutBuffer(maxUserOutBufferSize)

      private def growUserOutBuffer(requiredCapacity: Int): Unit = {
        val expanded = ByteBuffer.allocate(requiredCapacity)
        userOutBuffer.flip()
        expanded.put(userOutBuffer)
        userOutBuffer = expanded
      }

      private def releaseBuffers(): Unit = {
        releaseTransportBuffer(transportOutBuffer)
        transportOutBuffer = null
        userOutBuffer = null
        releaseTransportBuffer(transportInBuffer)
        transportInBuffer = null
        releaseTransportBuffer(transportUnreadBuffer)
        transportUnreadBuffer = null
        userInBuffer = null
      }

      private def acquireTransportBuffer(requiredCapacity: Int): ByteBuffer =
        if (requiredCapacity <= pooledBufferSize) {
          val buffer = bufferPool.acquire()
          if (buffer.capacity() >= requiredCapacity) buffer
          else {
            releaseTransportBuffer(buffer)
            ByteBuffer.allocate(requiredCapacity)
          }
        } else ByteBuffer.allocate(requiredCapacity)

      private def releaseTransportBuffer(buffer: ByteBuffer): Unit =
        // Stage-owned heap buffers and buffers with another size must not enter the fixed-size TCP pool.
        if ((buffer ne null) && buffer.isDirect && buffer.capacity() == pooledBufferSize) {
          buffer.clear()
          bufferPool.release(buffer)
        }

      private final class UserInputSlot(inlet: Inlet[SslTlsOutbound]) extends InHandler {
        private val capacity = inheritedAttributes.mandatoryAttribute[Attributes.InputBuffer].max
        require(capacity > 0, "TLS input buffer size must be positive")
        private val pendingQueue = new Array[AnyRef](capacity)
        private var pendingHead = 0
        private var pendingCount = 0
        private var bytes: ByteString = ByteString.empty
        private var bytesOffset = 0
        private var bytesRemaining = 0

        def isReady: Boolean = bytesRemaining > 0 || pendingCount != 0 || isDepleted
        def isCompleted: Boolean = (stateBits & UserInputCancelledFlag) != 0
        def isEmpty: Boolean = bytesRemaining == 0 && pendingCount == 0
        def isPending: Boolean = pendingCount != 0
        def isDepleted: Boolean = (stateBits & UserInputFinishedFlag) != 0 && pendingCount == 0 && bytesRemaining == 0
        def isCancelled: Boolean = (stateBits & UserInputCancelledFlag) != 0

        override def onPush(): Unit = {
          stateBits |= InitialPumpEnabledFlag
          val elem = grab(inlet)
          enqueue(elem)
          pullIfNeeded(bytesDrained = true)

          if (shouldDefer(elem) && pendingCount < capacity) {
            stateBits |= UserInputBatchPendingFlag
            if (!isTimerActive(UserInputBatchTimer))
              scheduleOnce(UserInputBatchTimer, Duration.Zero)
          } else {
            cancelPendingBatchTimer()
            runPump()
          }
        }

        override def onUpstreamFinish(): Unit = {
          stateBits |= InitialPumpEnabledFlag
          stateBits |= UserInputFinishedFlag
          cancelPendingBatchTimer()
          runPump()
        }

        override def onUpstreamFailure(ex: Throwable): Unit =
          failTls(ex)

        private def shouldDefer(elem: SslTlsOutbound): Boolean =
          elem match {
            case SendBytes(bs) =>
              bs.size <= MaxBatchedApplicationBytes &&
              (stateBits & PlainDataAllowedFlag) != 0 &&
              (lastHandshakeStatus == NOT_HANDSHAKING || lastHandshakeStatus == FINISHED) &&
              !userInBufferHasRemaining &&
              !engine.isOutboundDone &&
              !transportOutput.isClosed

            case _ => false
          }

        private def cancelPendingBatchTimer(): Unit =
          if ((stateBits & UserInputBatchPendingFlag) != 0) {
            stateBits &= ~UserInputBatchPendingFlag
            if (isTimerActive(UserInputBatchTimer))
              cancelTimer(UserInputBatchTimer)
          }

        // A fused stage can be given a non-power-of-two capacity. Subtract before adding to avoid overflow.
        private def pendingIndex(offset: Int): Int = {
          val toEnd = capacity - pendingHead
          if (offset < toEnd) pendingHead + offset else offset - toEnd
        }

        private def enqueue(elem: SslTlsOutbound): Unit = {
          if (pendingCount >= capacity)
            throw new IllegalStateException("TLS user input queue is full")

          pendingQueue(pendingIndex(pendingCount)) = elem.asInstanceOf[AnyRef]
          pendingCount += 1
          stateBits |= UserInputHasPendingFlag
        }

        private def peek(): SslTlsOutbound =
          pendingQueue(pendingHead).asInstanceOf[SslTlsOutbound]

        private def dequeue(): SslTlsOutbound = {
          val elem = pendingQueue(pendingHead).asInstanceOf[SslTlsOutbound]
          pendingQueue(pendingHead) = null
          pendingHead = pendingIndex(1)
          pendingCount -= 1
          if (pendingCount == 0) {
            pendingHead = 0
            stateBits &= ~UserInputHasPendingFlag
          }
          elem
        }

        def pullIfNeeded(bytesDrained: Boolean): Unit =
          if (bytesDrained &&
            bytesRemaining == 0 &&
            pendingCount < capacity &&
            (stateBits & UserInputFinishedFlag) == 0 &&
            (stateBits & UserInputCancelledFlag) == 0 &&
            !hasBeenPulled(inlet))
            pull(inlet)

        def finishAcceptedInput(): Unit = {
          cancelPendingBatchTimer()
          if (!logic.isClosed(inlet)) logic.cancel(inlet)
          // AfterDelay cancellation leaves the inlet open temporarily; completion must not abort the drain.
          setHandler(inlet,
            new InHandler {
              override def onPush(): Unit = ()
              override def onUpstreamFinish(): Unit = ()
              override def onUpstreamFailure(ex: Throwable): Unit = failTls(ex)
            })
          stateBits |= UserInputFinishedFlag

          // Only drain data belonging to the current session. Do not start a queued renegotiation
          // or send the data following it in the old session while closing.
          var retained = 0
          while (retained < pendingCount &&
            pendingQueue(pendingIndex(retained)).isInstanceOf[SendBytes])
            retained += 1
          var index = retained
          while (index < pendingCount) {
            pendingQueue(pendingIndex(index)) = null
            index += 1
          }
          pendingCount = retained
          if (pendingCount == 0) {
            pendingHead = 0
            stateBits &= ~UserInputHasPendingFlag
          }
        }

        def stopForProtocolClose(): Unit = {
          cancel()
          // With AfterDelay, ignore normal upstream completion while protocol output is draining.
          if (!logic.isClosed(inlet))
            setHandler(inlet,
              new InHandler {
                override def onPush(): Unit = ()
                override def onUpstreamFinish(): Unit = ()
                override def onUpstreamFailure(ex: Throwable): Unit = failTls(ex)
              })
        }

        def cancel(cause: Throwable = NoMoreElementsNeeded): Unit =
          if ((stateBits & UserInputCancelledFlag) == 0) {
            stateBits |= UserInputCancelledFlag
            cancelPendingBatchTimer()
            clearPending()
            clearBytes()
            if ((stateBits & UserInputFinishedFlag) == 0 && !logic.isClosed(inlet)) cancelTlsInput(inlet, cause)
            stateBits |= UserInputFinishedFlag
          }

        private def clearPending(): Unit = {
          var i = 0
          while (i < pendingCount) {
            pendingQueue(pendingIndex(i)) = null
            i += 1
          }
          pendingHead = 0
          pendingCount = 0
          stateBits &= ~UserInputHasPendingFlag
        }

        private def setBytes(next: ByteString): Unit = {
          bytes = next
          bytesOffset = 0
          bytesRemaining = next.size
        }

        private def clearBytes(): Unit = {
          bytes = ByteString.empty
          bytesOffset = 0
          bytesRemaining = 0
        }

        // Returns whether the current transport demand is still available for wrapping.
        def chopInto(buffer: ByteBuffer): Boolean = {
          var target = buffer
          TlsEngineHelpers.prepareForAppend(target)

          var readyToWrap = true
          var continue = true
          while (continue && target.hasRemaining && (bytesRemaining > 0 || pendingCount != 0)) {
            if (bytesRemaining == 0 && pendingCount != 0) {
              peek() match {
                case SendBytes(bs) =>
                  if (bs.isEmpty) dequeue()
                  else if (bs.size > target.remaining && target.position() != 0) continue = false
                  else {
                    if (bs.size > target.remaining && target.capacity < maxUserInBufferSize)
                      target = growUserInBuffer(bs.size)
                    dequeue()
                    setBytes(bs)
                  }

                case n: NegotiateNewSession =>
                  if (target.position() == 0) {
                    dequeue()
                    setNewSessionParameters(n)
                    // Starting a new session may flush bytes from the previous one.
                    readyToWrap = transportOutput.isDemandAvailable
                  }
                  continue = false

                case null =>
                  throw new IllegalArgumentException(s"Unexpected TLS input element: null")
              }
            }

            if (continue && bytesRemaining > 0) {
              if (bytesRemaining > target.remaining && target.position() == 0 && target.capacity < maxUserInBufferSize)
                target = growUserInBuffer(bytesRemaining)

              val copied = bytes.copyToBuffer(target, bytesOffset)
              if (copied == bytesRemaining) clearBytes()
              else if (copied > 0) {
                bytesOffset += copied
                bytesRemaining -= copied
                continue = false
              } else continue = false
            }
          }

          target.flip()
          readyToWrap
        }
      }

      private final class TransportInputSlot(inlet: Inlet[ByteString]) extends InHandler {
        private var pending: ByteString = _
        private var bytes: ByteString = ByteString.empty
        private var bytesOffset = 0
        private var bytesRemaining = 0

        private def unreadBufferHasRemaining: Boolean = (transportUnreadBuffer ne null) &&
          transportUnreadBuffer.hasRemaining

        def isReady: Boolean =
          unreadBufferHasRemaining || bytesRemaining > 0 || (stateBits & TransportInputHasPendingFlag) != 0 ||
          isDepleted
        def isCompleted: Boolean = (stateBits & TransportInputCancelledFlag) != 0
        def isEmpty: Boolean = bytesRemaining == 0 && !unreadBufferHasRemaining
        def isPending: Boolean =
          unreadBufferHasRemaining || bytesRemaining > 0 || (stateBits & TransportInputHasPendingFlag) != 0
        def isDepleted: Boolean = (stateBits & TransportInputFinishedFlag) != 0 &&
          (stateBits & TransportInputHasPendingFlag) == 0 &&
          bytesRemaining == 0 &&
          !unreadBufferHasRemaining
        def isCancelled: Boolean = (stateBits & TransportInputCancelledFlag) != 0

        override def onPush(): Unit = {
          val elem = grab(inlet)
          if ((stateBits & StageClosedFlag) == 0) {
            stateBits |= InitialPumpEnabledFlag
            pending = elem
            stateBits |= TransportInputHasPendingFlag
            runPump()
          }
        }

        override def onUpstreamFinish(): Unit = {
          stateBits |= InitialPumpEnabledFlag
          stateBits |= TransportInputFinishedFlag
          runPump()
        }

        override def onUpstreamFailure(ex: Throwable): Unit =
          failTls(ex)

        private def dequeue(): ByteString = {
          val elem = pending
          pending = null
          stateBits &= ~TransportInputHasPendingFlag
          elem
        }

        def pullIfNeeded(bytesDrained: Boolean): Unit =
          if (bytesDrained &&
            (stateBits & TransportInputHasPendingFlag) == 0 &&
            (stateBits & TransportInputFinishedFlag) == 0 &&
            (stateBits & TransportInputCancelledFlag) == 0 &&
            !hasBeenPulled(inlet))
            pull(inlet)

        def cancel(cause: Throwable = NoMoreElementsNeeded): Unit =
          if ((stateBits & TransportInputCancelledFlag) == 0) {
            stateBits |= TransportInputCancelledFlag
            pending = null
            clearBytes()
            stateBits &= ~TransportInputHasPendingFlag
            if ((stateBits & TransportInputFinishedFlag) == 0 && !logic.isClosed(inlet)) cancelTlsInput(inlet, cause)
            stateBits |= TransportInputFinishedFlag
          }

        private def setBytes(next: ByteString): Unit = {
          bytes = next
          bytesOffset = 0
          bytesRemaining = next.size
        }

        private def clearBytes(): Unit = {
          bytes = ByteString.empty
          bytesOffset = 0
          bytesRemaining = 0
        }

        def chopInto(buffer: ByteBuffer): Unit = {
          TlsEngineHelpers.prepareForAppend(buffer)
          drainUnreadBufferInto(buffer)
          if (bytesRemaining == 0 && (stateBits & TransportInputHasPendingFlag) != 0)
            setBytes(dequeue())

          val copied = bytes.copyToBuffer(buffer, bytesOffset)
          if (copied == bytesRemaining) clearBytes()
          else if (copied > 0) {
            bytesOffset += copied
            bytesRemaining -= copied
          }
          buffer.flip()
        }

        private def drainUnreadBufferInto(buffer: ByteBuffer): Unit =
          if (unreadBufferHasRemaining) {
            val unreadLimit = transportUnreadBuffer.limit()
            if (transportUnreadBuffer.remaining > buffer.remaining)
              transportUnreadBuffer.limit(transportUnreadBuffer.position() + buffer.remaining)

            buffer.put(transportUnreadBuffer)
            transportUnreadBuffer.limit(unreadLimit)

            if (!transportUnreadBuffer.hasRemaining)
              TlsEngineHelpers.emptyReadBuffer(transportUnreadBuffer)
          }

        def putBackUnreadBuffer(buffer: ByteBuffer): Unit = {
          if (buffer.hasRemaining) {
            // A newly acquired buffer is already in write mode.
            if (transportUnreadBuffer eq null) transportUnreadBuffer = acquireTransportBuffer(buffer.capacity())
            else TlsEngineHelpers.prepareForAppend(transportUnreadBuffer)
            if (buffer.remaining > transportUnreadBuffer.remaining)
              throw new IllegalStateException(
                s"TLS unread transport data requires ${buffer.remaining} bytes but only " +
                s"${transportUnreadBuffer.remaining} bytes are available")
            transportUnreadBuffer.put(buffer)
            transportUnreadBuffer.flip()
          }
          TlsEngineHelpers.emptyReadBuffer(buffer)
        }
      }

      private final class OutputSlot[T](
          outlet: Outlet[T],
          cancelledFlag: Int,
          completedFlag: Int,
          erroredFlag: Int,
          deferInitialPumpOutput: Boolean = false)
          extends OutHandler {
        private var pending: T = _

        def isCancelled: Boolean = (stateBits & cancelledFlag) != 0
        def isErrored: Boolean = (stateBits & erroredFlag) != 0
        def hasPending: Boolean = pending != null
        def hasDemand: Boolean = !isClosed && isAvailable(outlet)
        def isClosed: Boolean = (stateBits & (cancelledFlag | completedFlag | erroredFlag)) != 0 ||
          logic.isClosed(outlet)
        def isDemandAvailable: Boolean = pending == null && !isClosed && isAvailable(outlet)

        override def onPull(): Unit = {
          if (deferInitialPumpOutput && (stateBits & InitialPumpEnabledFlag) == 0) {
            stateBits |= InitialPumpEnabledFlag
            stateBits |= InitialPumpDeferringOutputFlag
            runPump()
            stateBits &= ~InitialPumpDeferringOutputFlag
            if (pending != null && isAvailable(outlet))
              scheduleOnce(InitialOutputFlushTimer, Duration.Zero)
          } else {
            pushPending()
            updateUserOutput()
            completeStageIfReady()
            runPump()
          }
        }

        def pushPending(): Unit =
          if (pending != null &&
            (stateBits & (cancelledFlag | erroredFlag)) == 0 &&
            !logic.isClosed(outlet) &&
            isAvailable(outlet)) {
            val elem = pending
            pending = null.asInstanceOf[T]
            push(outlet, elem)
            if ((stateBits & completedFlag) != 0 && !logic.isClosed(outlet)) {
              logic.complete(outlet)
              if (cancelledFlag == TransportOutputCancelledFlag && terminalAlertPending)
                finishTerminalAlert()
            }
          }

        def flushPendingIfReady(): Unit =
          if (pending != null && !shouldDeferInitialOutput) pushPending()

        override def onDownstreamFinish(cause: Throwable): Unit = {
          onCancel()
          if (cancelledFlag == TransportOutputCancelledFlag && terminalAlertPending)
            finishTerminalAlert()
          updateUserOutput()
          completeStageIfReady()
          runPump()
        }

        private def updateUserOutput(): Unit = {
          val pendingFlags = stateBits & (StageCompletionPendingFlag | InboundEofWithoutCloseFlag)
          if ((pendingFlags & StageCompletionPendingFlag) != 0 || phase == PeerClosePhase) completeUserOutput()
          else if ((pendingFlags & InboundEofWithoutCloseFlag) != 0 && cancelledFlag == UserOutputCancelledFlag)
            enqueuePendingTruncation()
        }

        def enqueue(elem: T): Unit =
          if (!isClosed) {
            if (pending == null && isAvailable(outlet) && !shouldDeferInitialOutput) push(outlet, elem)
            else if (pending == null) pending = elem
            else throw new IllegalStateException("TLS output slot already has pending data")
          }

        def enqueueOrAppend(elem: T, append: (T, T) => T): Unit =
          if (!isClosed) {
            if (pending == null) enqueue(elem)
            else pending = append(pending, elem)
          }

        private def shouldDeferInitialOutput: Boolean =
          deferInitialPumpOutput && (stateBits & InitialPumpDeferringOutputFlag) != 0

        def onCancel(): Unit = {
          stateBits |= cancelledFlag
          // A cancellation that initiates closure need not be preceded by demand or input.
          if (cancelledFlag == TransportOutputCancelledFlag || !closing.ignoreCancel)
            stateBits |= InitialPumpEnabledFlag
          val hadPending = pending != null
          pending = null.asInstanceOf[T]
          if (cancelledFlag == TransportOutputCancelledFlag &&
            (stateBits & (StageClosedFlag | StageCompletionPendingFlag)) == 0) {
            userInput.cancel()
            // Wait for the peer only if close_notify was pushed, not discarded from pending on cancellation.
            if (phase != AwaitingClosePhase || hadPending || userOutput.isClosed)
              nextPhase(TransportOutputCancelledPhase)
          } else if (cancelledFlag == UserOutputCancelledFlag && transportOutput.isCancelled &&
            phase == AwaitingClosePhase) {
            nextPhase(CompletedPhase)
          }
        }

        def discardPending(): Unit =
          pending = null.asInstanceOf[T]

        def completeOutput(): Unit =
          if (!isClosed) {
            stateBits |= completedFlag
            if (pending == null)
              logic.complete(outlet)
          }

        def failOutput(ex: Throwable): Unit =
          if (!isClosed) {
            stateBits |= erroredFlag
            logic.fail(outlet, ex)
          }
      }
    }
}

@InternalApi private[pekko] object TlsGraphStage {
  private[pekko] final val TransportFlushTimer = "TlsGraphStageTransportFlush"
  private[pekko] final val UserInputBatchTimer = "TlsGraphStageUserInputBatch"
  private[pekko] final val InitialOutputFlushTimer = "TlsGraphStageInitialOutputFlush"
  private val TerminalAlertTimer = "TlsGraphStageTerminalAlert"
  private val PeerCloseTimer = "TlsGraphStagePeerClose"
  // Allow one growth from the default 128 KiB TCP pool, on the failure path only.
  private val MaxTerminalOutputCapacity = 256 * 1024
  private[pekko] final val MaxInlineEngineProgressAttempts = 1 << 10
  private[pekko] final val MaxApplicationRecordsPerEngineCall = 4
  private[pekko] final val MaxBatchedApplicationBytes = 1024
  private[pekko] final val DeferredTransportFlushLimit = 16

  @inline private[stream] def nextEmptyEngineStep(consecutiveEmptySteps: Int): Int = {
    if (consecutiveEmptySteps >= MaxInlineEngineProgressAttempts)
      throw new IllegalStateException("SSLEngine repeatedly completed operations without moving bytes")
    consecutiveEmptySteps + 1
  }

  private[pekko] final val InputBufferInitialSize = 16
  private[pekko] final val InputBufferMaxSize = 64

  // Keep the default buffer on the outer boundary so an explicit addAttributes takes precedence.
  private[stream] val BoundaryAttributes: Attributes =
    Attributes.asyncBoundary and Attributes.inputBuffer(InputBufferInitialSize, InputBufferMaxSize)
  // Send plaintext messages before a subsequent plaintext-output cancellation from the same handler.
  private[stream] val InputOrdering: Attributes = Attributes(ActorGraphInterpreter.UnbatchedInput)
  private[pekko] val StreamTlsAttributes: Attributes = BoundaryAttributes and InputOrdering

  private[pekko] final val PlainDataAllowedFlag = 1 << 0
  private[pekko] final val StageClosedFlag = 1 << 1
  private[pekko] final val InitialPumpEnabledFlag = 1 << 2
  private[pekko] final val TransportFlushPendingFlag = 1 << 3
  private[pekko] final val UserInputHasPendingFlag = 1 << 4
  private[pekko] final val UserInputFinishedFlag = 1 << 5
  private[pekko] final val UserInputCancelledFlag = 1 << 6
  private[pekko] final val TransportInputHasPendingFlag = 1 << 7
  private[pekko] final val TransportInputFinishedFlag = 1 << 8
  private[pekko] final val TransportInputCancelledFlag = 1 << 9
  private[pekko] final val UserOutputCancelledFlag = 1 << 10
  private[pekko] final val UserOutputCompletedFlag = 1 << 11
  private[pekko] final val UserOutputErroredFlag = 1 << 12
  private[pekko] final val TransportOutputCancelledFlag = 1 << 13
  private[pekko] final val TransportOutputCompletedFlag = 1 << 14
  private[pekko] final val TransportOutputErroredFlag = 1 << 15
  private[pekko] final val StageCompletionPendingFlag = 1 << 16
  private[pekko] final val UserInputBatchPendingFlag = 1 << 17
  private[pekko] final val InitialPumpDeferringOutputFlag = 1 << 18
  private final val InboundEofWithoutCloseFlag = 1 << 19
  private final val HandshakeSessionUnsupportedFlag = 1 << 20

  private[pekko] final val BidirectionalPhase = 1
  private[pekko] final val FlushingOutboundPhase = 2
  private[pekko] final val AwaitingClosePhase = 3
  private[pekko] final val OutboundClosedPhase = 4
  private[pekko] final val InboundClosedPhase = 5
  private[pekko] final val CompletedPhase = 6
  private[pekko] final val TransportOutputCancelledPhase = 7
  private final val PeerClosePhase = 8
}
