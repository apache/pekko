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

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.io.BufferPool

/**
 * INTERNAL API.
 *
 * Owns the active transport buffers and optional unread scratch for one TLS stage. The stage
 * still drives the engine, decides when capacity changes are needed, and owns application buffers.
 * All accesses, including uses of the borrowed input and output references, are stage-confined.
 */
@InternalApi private[io] final class TlsBufferManager {
  private var bufferPool: BufferPool = _
  private var heapWrapOutput = false
  private var pooledBufferSize = 0
  private var initialHeapOutputFloor = 0
  private var inputBuffer: ByteBuffer = _
  private var outputBuffer: ByteBuffer = _
  private var unreadBuffer: ByteBuffer = _

  def input: ByteBuffer = inputBuffer
  def output: ByteBuffer = outputBuffer
  def hasUnread: Boolean = (unreadBuffer ne null) && unreadBuffer.hasRemaining

  // After initialization, the pump either holds both primary buffers or neither.
  def hasPrimaryPair: Boolean = inputBuffer ne null

  def canReturnIdlePair: Boolean =
    isPooled(inputBuffer) && isPooled(outputBuffer) &&
    !inputBuffer.hasRemaining && outputBuffer.position() == 0 && (unreadBuffer eq null)

  def returnIdlePair(): Unit = {
    require(canReturnIdlePair, "TLS can only return an empty pooled transport pair")
    val in = inputBuffer
    val out = outputBuffer
    inputBuffer = null
    outputBuffer = null
    try release(in)
    finally release(out)
  }

  def reacquireIdlePair(): Unit = {
    require((inputBuffer eq null) && (outputBuffer eq null) && (unreadBuffer eq null),
      "TLS transport pair must be returned before reacquiring it")
    // Restore the previous capacities and input/read, output/write modes. The stage's
    // negotiated size estimates and its application buffer sizes do not change.
    val out = acquire(pooledBufferSize)
    var in: ByteBuffer = null
    var adopted = false
    try {
      in = acquire(pooledBufferSize)
      TlsEngineHelpers.emptyReadBuffer(in)
      inputBuffer = in
      outputBuffer = out
      adopted = true
    } finally {
      if (!adopted) {
        try release(in)
        finally release(out)
      }
    }
  }

  def setPool(pool: BufferPool, size: Int): Unit = setPool(pool, size, useHeapWrapOutput = false)

  def setPool(pool: BufferPool, size: Int, useHeapWrapOutput: Boolean): Unit = {
    bufferPool = pool
    pooledBufferSize = size
    heapWrapOutput = useHeapWrapOutput
  }

  // A provider's application size is an estimate, not necessarily the plaintext it consumes
  // per record. Leave one packet of wrap headroom for the tail of a full application batch.
  private def preferredOutputCapacity(packetSize: Int): Int =
    if (heapWrapOutput) {
      val batchWithHeadroom = packetSize.toLong * (TlsGraphStage.MaxApplicationRecordsPerEngineCall + 1)
      math.max(initialHeapOutputFloor, math.max(packetSize, math.min(pooledBufferSize.toLong, batchWithHeadroom).toInt))
    } else packetSize

  def allocate(packetSize: Int): Unit = {
    val outputCapacity = preferredOutputCapacity(packetSize)
    // Application write scratch can retain its initial size when a peer negotiates smaller
    // records. Keep the initial batching headroom rather than splitting that same write.
    if (heapWrapOutput) initialHeapOutputFloor = math.min(pooledBufferSize, outputCapacity)
    if (packetSize > pooledBufferSize && packetSize <= Int.MaxValue / 3) {
      // Keep the shared-allocation cutoff, but reserve space only for the two active buffers.
      val transportBuffers = ByteBuffer.allocate(packetSize * 2)
      outputBuffer = transportBuffers.slice(0, packetSize)
      inputBuffer = transportBuffers.slice(packetSize, packetSize)
    } else {
      outputBuffer = acquireOutput(outputCapacity)
      inputBuffer = acquire(packetSize)
    }
    TlsEngineHelpers.emptyReadBuffer(inputBuffer)
  }

  def ensureInputCapacity(requiredCapacity: Int): Unit =
    inputBuffer = ensureReadBufferCapacity(inputBuffer, requiredCapacity)

  def ensureUnreadCapacity(requiredCapacity: Int): Unit =
    if (unreadBuffer ne null)
      unreadBuffer = ensureReadBufferCapacity(unreadBuffer, requiredCapacity)

  def ensureOutputForPacket(packetSize: Int): Int = {
    val requiredCapacity = preferredOutputCapacity(packetSize)
    ensureOutputCapacity(requiredCapacity)
    requiredCapacity
  }

  def ensureOutputCapacity(requiredCapacity: Int): Unit =
    if (outputBuffer.capacity() < requiredCapacity) {
      val old = outputBuffer
      outputBuffer = TlsUtils.expandWriteBuffer(old, requiredCapacity, acquireOutput)
      release(old)
    }

  def growTerminalOutput(packetSize: => Int, limit: Int): Boolean = {
    val capacity = outputBuffer.capacity()
    // There is only one terminal retry. Starting with a smaller heap buffer must not reduce
    // the space it can provide compared with the pool-sized destination.
    val previousCapacity =
      if (heapWrapOutput) math.max(capacity, math.min(pooledBufferSize, limit)) else capacity
    val next = math.min(limit, TlsUtils.nextTransportOutputCapacity(previousCapacity, packetSize))
    if (next <= capacity) false
    else {
      ensureOutputCapacity(next)
      true
    }
  }

  def shrinkOutputIfNeeded(minimumCapacity: Int): Boolean = {
    val requiredCapacity = if (heapWrapOutput) minimumCapacity else math.max(pooledBufferSize, minimumCapacity)
    if (outputBuffer.position() == 0 && outputBuffer.capacity() > requiredCapacity) {
      val old = outputBuffer
      outputBuffer = acquireOutput(requiredCapacity)
      release(old)
      true
    } else false
  }

  // Enter write mode and consume older bytes before the inlet appends its next element.
  def prepareInputForAppend(): ByteBuffer = {
    val input = inputBuffer
    TlsEngineHelpers.prepareForAppend(input)
    val unread = unreadBuffer
    if ((unread ne null) && unread.hasRemaining) {
      val unreadLimit = unread.limit()
      if (unread.remaining > input.remaining)
        unread.limit(unread.position() + input.remaining)

      input.put(unread)
      unread.limit(unreadLimit)
    }
    input
  }

  def putBackUnreadInput(): Unit = {
    val input = inputBuffer
    if (input.hasRemaining) {
      // A newly acquired buffer is already in write mode.
      if (unreadBuffer eq null) unreadBuffer = acquire(input.capacity())
      else TlsEngineHelpers.prepareForAppend(unreadBuffer)
      if (input.remaining > unreadBuffer.remaining)
        throw new IllegalStateException(
          s"TLS unread transport data requires ${input.remaining} bytes but only " +
          s"${unreadBuffer.remaining} bytes are available")
      unreadBuffer.put(input)
      unreadBuffer.flip()
    }
    TlsEngineHelpers.emptyReadBuffer(input)
  }

  def releaseDrainedUnread(): Unit = {
    // An unwrap retry may put bytes back immediately. Return the scratch only after the pump yields.
    val unread = unreadBuffer
    if ((unread ne null) && !unread.hasRemaining) {
      unreadBuffer = null
      release(unread)
    }
  }

  def release(): Unit = {
    release(outputBuffer)
    outputBuffer = null
    release(inputBuffer)
    inputBuffer = null
    release(unreadBuffer)
    unreadBuffer = null
  }

  private def ensureReadBufferCapacity(buffer: ByteBuffer, requiredCapacity: Int): ByteBuffer =
    if (buffer.capacity() >= requiredCapacity) buffer
    else {
      val expanded = acquire(requiredCapacity)
      expanded.put(buffer)
      expanded.flip()
      release(buffer)
      expanded
    }

  private def acquireOutput(requiredCapacity: Int): ByteBuffer =
    if (heapWrapOutput) ByteBuffer.allocate(requiredCapacity)
    else acquire(requiredCapacity)

  private def acquire(requiredCapacity: Int): ByteBuffer =
    if (requiredCapacity <= pooledBufferSize) {
      val buffer = bufferPool.acquire()
      if (buffer.capacity() >= requiredCapacity) buffer
      else {
        release(buffer)
        ByteBuffer.allocate(requiredCapacity)
      }
    } else ByteBuffer.allocate(requiredCapacity)

  private def isPooled(buffer: ByteBuffer): Boolean =
    (buffer ne null) && buffer.isDirect && buffer.capacity() == pooledBufferSize

  private def release(buffer: ByteBuffer): Unit =
    // Stage-owned heap buffers and buffers with another size must not enter the fixed-size TCP pool.
    if (isPooled(buffer)) {
      buffer.clear()
      bufferPool.release(buffer)
    }
}
