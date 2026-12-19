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

package org.apache.pekko.util

import java.io.{ InputStream, ObjectInputStream, ObjectOutputStream, SequenceInputStream }
import java.lang.{ Iterable => JIterable }
import java.nio.charset.{ Charset, StandardCharsets }
import java.nio.{ ByteBuffer, ByteOrder }
import java.util.Base64

import scala.annotation.{ nowarn, tailrec, varargs }
import scala.collection.immutable.{ ArraySeq, IndexedSeq, IndexedSeqOps, StrictOptimizedSeqOps, VectorBuilder }
import scala.collection.mutable.Builder
import scala.collection.{ immutable, mutable }
import scala.jdk.CollectionConverters._
import scala.reflect.ClassTag

import org.apache.pekko
import pekko.annotation.{ DoNotInherit, InternalApi }
import pekko.io.UnsynchronizedByteArrayInputStream

object ByteString {

  /**
   * Creates a new ByteString by copying a byte array.
   */
  def apply(bytes: Array[Byte]): ByteString = CompactByteString(bytes)

  /**
   * Creates a new ByteString by copying bytes.
   */
  def apply(bytes: Byte*): ByteString = CompactByteString(bytes: _*)

  /**
   * Creates a new ByteString by iterating over bytes.
   */
  def apply(bytes: IterableOnce[Byte]): ByteString = CompactByteString(bytes)

  /**
   * Creates a new ByteString by converting from integral numbers to bytes.
   */
  def apply[T](bytes: T*)(implicit num: Integral[T]): ByteString =
    CompactByteString(bytes: _*)(num)

  /**
   * Creates a new ByteString by copying bytes from a ByteBuffer.
   */
  def apply(bytes: ByteBuffer): ByteString = CompactByteString(bytes)

  /**
   * Creates a new ByteString by encoding a String as UTF-8.
   */
  def apply(string: String): ByteString = apply(string, StandardCharsets.UTF_8)

  /**
   * Creates a new ByteString by encoding a String with a charset.
   */
  def apply(string: String, charset: String): ByteString = CompactByteString(string, charset)

  /**
   * Creates a new ByteString by encoding a String with a charset.
   */
  def apply(string: String, charset: Charset): ByteString = CompactByteString(string, charset)

  /**
   * Creates a new ByteString by copying a byte array.
   */
  def fromArray(array: Array[Byte]): ByteString = apply(array)

  /**
   * Unsafe API: Use only in situations you are completely confident that this is what
   * you need, and that you understand the implications documented below.
   *
   * Creates a ByteString without copying the passed in byte array, unlike other factory
   * methods defined on ByteString. This method of creating a ByteString saves one array
   * copy and allocation and therefore can lead to better performance, however it also means
   * that one MUST NOT modify the passed in array, or unexpected immutable data structure
   * contract-breaking behavior will manifest itself.
   *
   * This API is intended for users who have obtained an byte array from some other API, and
   * want wrap it into an ByteArray, and from there on only use that reference (the ByteString)
   * to operate on the wrapped data. For all other intents and purposes, please use the usual
   * apply and create methods - which provide the immutability guarantees by copying the array.
   */
  def fromArrayUnsafe(array: Array[Byte]): ByteString = ByteString1C(array)

  /**
   * Creates a new ByteString by copying length bytes starting at offset from
   * an Array.
   */
  def fromArray(array: Array[Byte], offset: Int, length: Int): ByteString =
    CompactByteString.fromArray(array, offset, length)

  /**
   * Unsafe API: Use only in situations you are completely confident that this is what
   * you need, and that you understand the implications documented below.
   *
   * Creates a ByteString without copying the passed in byte array, unlike other factory
   * methods defined on ByteString. This method of creating a ByteString saves one array
   * copy and allocation and therefore can lead to better performance, however it also means
   * that one MUST NOT modify the passed in array, or unexpected immutable data structure
   * contract-breaking behavior will manifest itself.
   *
   * This API is intended for users who have obtained an byte array from some other API, and
   * want wrap it into an ByteArray, and from there on only use that reference (the ByteString)
   * to operate on the wrapped data. For all other intents and purposes, please use the usual
   * apply and create methods - which provide the immutability guarantees by copying the array.
   */
  def fromArrayUnsafe(array: Array[Byte], offset: Int, length: Int): ByteString = {
    // the same bounds as fromArray
    val startIndex = math.max(offset, 0)
    ByteString1(array, startIndex, math.min(array.length - startIndex, length))
  }

  /**
   * JAVA API
   * Creates a new ByteString by copying an int array by converting from integral numbers to bytes.
   */
  @varargs
  def fromInts(array: Int*): ByteString =
    apply(array: _*)(scala.math.Numeric.IntIsIntegral)

  /**
   * Creates a new ByteString which will contain the UTF-8 representation of the given String
   */
  def fromString(string: String): ByteString = apply(string)

  /**
   * Creates a new ByteString which will contain the representation of the given String in the given charset
   */
  def fromString(string: String, charset: String): ByteString = apply(string, charset)

  /**
   * Creates a new ByteString which will contain the representation of the given String in the given charset
   */
  def fromString(string: String, charset: Charset): ByteString = apply(string, charset)

  /**
   * Standard "UTF-8" charset
   */
  val UTF_8: String = StandardCharsets.UTF_8.name()

  /**
   * Creates a new ByteString by copying bytes out of a ByteBuffer.
   */
  def fromByteBuffer(buffer: ByteBuffer): ByteString = apply(buffer)

  val empty: ByteString = ByteString1C.empty

  /** Java API */
  def emptyByteString: ByteString = empty

  def newBuilder: ByteStringBuilder = new ByteStringBuilder

  /** Java API */
  def createBuilder: ByteStringBuilder = new ByteStringBuilder

  private[pekko] object ByteString1C extends Companion {
    val empty = new ByteString1C(Array.emptyByteArray)

    def fromString(s: String): ByteString1C = new ByteString1C(s.getBytes(StandardCharsets.UTF_8))
    def apply(bytes: Array[Byte]): ByteString1C = new ByteString1C(bytes)
    val SerializationIdentity = 1.toByte

    def readFromInputStream(is: ObjectInputStream): ByteString1C = {
      val length = is.readInt()
      val arr = new Array[Byte](length)
      is.readFully(arr, 0, length)
      ByteString1C(arr)
    }
  }

  /**
   * A compact (unsliced) and unfragmented ByteString, implementation of ByteString1C.
   */
  @SerialVersionUID(3956956327691936932L)
  final class ByteString1C private (private val bytes: Array[Byte]) extends CompactByteString {
    def apply(idx: Int): Byte = bytes(idx)

    private[pekko] override def byteAtUnchecked(offset: Int): Byte = bytes(offset)

    override def length: Int = bytes.length

    // Avoid `iterator` in performance sensitive code, call ops directly on ByteString instead
    override def iterator: ByteIterator.ByteArrayIterator = ByteIterator.ByteArrayIterator(bytes, 0, bytes.length)

    /** INTERNAL API */
    private[pekko] def toByteString1: ByteString1 = ByteString1(bytes, 0, bytes.length)

    /** INTERNAL API */
    private[pekko] def byteStringCompanion = ByteString1C

    override def asByteBuffer: ByteBuffer = toByteString1.asByteBuffer

    override def asByteBuffers: scala.collection.immutable.Iterable[ByteBuffer] = List(asByteBuffer)

    private[pekko] override def asByteBuffersUnsafe: immutable.Iterable[ByteBuffer] =
      if (isEmpty) Nil else List(ByteBuffer.wrap(bytes))

    override def decodeString(charset: String): String =
      if (isEmpty) "" else new String(bytes, charset)

    override def decodeString(charset: Charset): String =
      if (isEmpty) "" else new String(bytes, charset)

    override def decodeBase64: ByteString =
      if (isEmpty) this else ByteString1C(Base64.getDecoder.decode(bytes))

    override def encodeBase64: ByteString =
      if (isEmpty) this else ByteString1C(Base64.getEncoder.encode(bytes))

    override def ++(that: ByteString): ByteString = {
      if (that.isEmpty) this
      else if (this.isEmpty) that
      else
        that match {
          case b: ByteString1C => ByteString2.fromNonEmptySimpleFragments(this, b)
          case b: ByteString1  => ByteString2.fromNonEmptySimpleFragments(this, b)
          case bs: ByteString2 => ByteStrings(this, bs)
          case bs: ByteStrings => ByteStrings(toByteString1, bs)
        }
    }

    override def take(n: Int): ByteString =
      if (n <= 0) ByteString.empty
      else if (n >= length) this
      else toByteString1.take(n)

    override def dropRight(n: Int): ByteString =
      if (n <= 0) this
      else toByteString1.dropRight(n)

    override def drop(n: Int): ByteString =
      if (n <= 0) this
      else toByteString1.drop(n)

    override def indexOf[B >: Byte](elem: B, from: Int): Int = {
      elem match {
        case byte: Byte => indexOf(byte, from)
        case _          =>
          if (from >= length) -1
          else {
            var i = math.max(from, 0)
            while (i < length) {
              if (bytes(i) == elem) return i
              i += 1
            }
            -1
          }
      }
    }

    @nowarn
    override def indexOf(elem: Byte, from: Int): Int = {
      val fromIndex = math.max(0, from)
      if (fromIndex >= length) return -1
      val searchLength = length - fromIndex
      var offset = fromIndex
      val byteCount = searchLength & 7
      if (byteCount > 0) {
        val index = unrolledFirstIndexOf(fromIndex, byteCount, elem)
        if (index != -1) return index
        offset += byteCount
        if (offset == length) return -1
      }
      val longCount = searchLength >>> 3
      val pattern = if (longCount > 0) SWARUtil.compilePattern(elem) else 0L
      var i = 0
      while (i < longCount) {
        val word = SWARUtil.getLong(bytes, offset, ByteOrder.BIG_ENDIAN)
        val result = SWARUtil.applyPattern(word, pattern)
        if (result != 0) return offset + SWARUtil.getIndex(result)
        offset += java.lang.Long.BYTES
        i += 1
      }
      -1
    }

    override def indexOf(elem: Byte, from: Int, to: Int): Int = {
      val fromIndex = math.max(0, from)
      val toIndex = math.min(to, length)
      if (fromIndex >= toIndex) return -1
      val searchLength = toIndex - fromIndex
      var offset = fromIndex
      val byteCount = searchLength & 7
      if (byteCount > 0) {
        val index = unrolledFirstIndexOf(fromIndex, byteCount, elem)
        if (index != -1) return index
        offset += byteCount
        if (offset >= toIndex) return -1
      }
      val longCount = searchLength >>> 3
      val pattern = if (longCount > 0) SWARUtil.compilePattern(elem) else 0L
      var i = 0
      while (i < longCount) {
        val word = SWARUtil.getLong(bytes, offset, ByteOrder.BIG_ENDIAN)
        val result = SWARUtil.applyPattern(word, pattern)
        if (result != 0) return offset + SWARUtil.getIndex(result)
        offset += java.lang.Long.BYTES
        i += 1
      }
      -1
    }

    private[pekko] override def indexOfFirstAndLast(
        firstByte: Byte,
        lastByte: Byte,
        lastOffset: Int,
        from: Int,
        to: Int): Int = {
      if (lastOffset <= 0) return -1
      val start = math.max(from, 0)
      val end = math.min(to, length - lastOffset)
      if (start >= end) return -1
      val searchLength = end - start
      var offset = start
      if (searchLength >= java.lang.Long.BYTES) {
        val firstPattern = SWARUtil.compilePattern(firstByte)
        val lastPattern = SWARUtil.compilePattern(lastByte)
        val lastSwarOffset = end - java.lang.Long.BYTES
        while (offset <= lastSwarOffset) {
          val firstWord = SWARUtil.getLong(bytes, offset, ByteOrder.BIG_ENDIAN)
          val lastWord = SWARUtil.getLong(bytes, offset + lastOffset, ByteOrder.BIG_ENDIAN)
          val matched = SWARUtil.applyPattern(firstWord, firstPattern) & SWARUtil.applyPattern(lastWord, lastPattern)
          if (matched != 0L) return offset + SWARUtil.getIndex(matched)
          offset += java.lang.Long.BYTES
        }
        if (offset < end) {
          // Positions in [lastSwarOffset, offset) were already checked with no matches,
          // so any matching lane in [lastSwarOffset, end) lies in [offset, end).
          val firstWord = SWARUtil.getLong(bytes, lastSwarOffset, ByteOrder.BIG_ENDIAN)
          val lastWord = SWARUtil.getLong(bytes, lastSwarOffset + lastOffset, ByteOrder.BIG_ENDIAN)
          val matched = SWARUtil.applyPattern(firstWord, firstPattern) & SWARUtil.applyPattern(lastWord, lastPattern)
          if (matched != 0L) return lastSwarOffset + SWARUtil.getIndex(matched)
        }
        -1
      } else {
        while (offset < end) {
          if (bytes(offset) == firstByte && bytes(offset + lastOffset) == lastByte) return offset
          offset += 1
        }
        -1
      }
    }

    override def lastIndexOf[B >: Byte](elem: B, end: Int): Int = {
      elem match {
        case byte: Byte => lastIndexOf(byte, end)
        case _          =>
          if (end < 0) -1
          else {
            var found = -1
            var i = math.min(end, length - 1)
            while (i >= 0 && found == -1) {
              if (bytes(i) == elem) found = i
              i -= 1
            }
            found
          }
      }
    }

    override def lastIndexOf(elem: Byte, end: Int): Int = {
      val endIdx = math.min(end, length - 1)
      if (endIdx < 0) return -1
      val searchLength = endIdx + 1
      // Check the rightmost partial chunk first (bytes not fitting in a full 8-byte block)
      val tailBytes = searchLength & 7
      if (tailBytes > 0) {
        val tailStart = searchLength - tailBytes
        val index = unrolledLastIndexOf(tailStart, tailBytes, elem)
        if (index != -1) return index
        if (tailStart == 0) return -1
      }
      // Scan full 8-byte chunks from right to left
      var chunkStart = searchLength - tailBytes - 8
      if (chunkStart >= 0) {
        val pattern = SWARUtil.compilePattern(elem)
        while (chunkStart >= 0) {
          val word = SWARUtil.getLong(bytes, chunkStart, ByteOrder.BIG_ENDIAN)
          val result = SWARUtil.applyPattern(word, pattern)
          if (result != 0) return chunkStart + SWARUtil.getLastIndex(result)
          chunkStart -= 8
        }
      }
      -1
    }

    // Searches byteCount bytes (1-7) starting at fromIndex from highest to lowest index,
    // returning the rightmost (last) match, or -1 if not found.
    private def unrolledLastIndexOf(fromIndex: Int, byteCount: Int, value: Byte): Int = {
      if (byteCount >= 7 && bytes(fromIndex + 6) == value) fromIndex + 6
      else if (byteCount >= 6 && bytes(fromIndex + 5) == value) fromIndex + 5
      else if (byteCount >= 5 && bytes(fromIndex + 4) == value) fromIndex + 4
      else if (byteCount >= 4 && bytes(fromIndex + 3) == value) fromIndex + 3
      else if (byteCount >= 3 && bytes(fromIndex + 2) == value) fromIndex + 2
      else if (byteCount >= 2 && bytes(fromIndex + 1) == value) fromIndex + 1
      else if (bytes(fromIndex) == value) fromIndex
      else -1
    }

    private def unrolledFirstIndexOf(fromIndex: Int, byteCount: Int, value: Byte): Int = {
      if (bytes(fromIndex) == value) fromIndex
      else if (byteCount == 1) -1
      else if (bytes(fromIndex + 1) == value) fromIndex + 1
      else if (byteCount == 2) -1
      else if (bytes(fromIndex + 2) == value) fromIndex + 2
      else if (byteCount == 3) -1
      else if (bytes(fromIndex + 3) == value) fromIndex + 3
      else if (byteCount == 4) -1
      else if (bytes(fromIndex + 4) == value) fromIndex + 4
      else if (byteCount == 5) -1
      else if (bytes(fromIndex + 5) == value) fromIndex + 5
      else if (byteCount == 6) -1
      else if (bytes(fromIndex + 6) == value) fromIndex + 6
      else -1
    }

    override def startsWith(bytes: Array[Byte], offset: Int): Boolean = {
      val needleLen = bytes.length
      val from = math.max(offset, 0)
      if (length - from < needleLen) return false
      var hIdx = from
      var nIdx = 0
      while (needleLen - nIdx >= 8) {
        if (SWARUtil.getLong(this.bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
            SWARUtil.getLong(bytes, nIdx, ByteOrder.BIG_ENDIAN)) return false
        hIdx += 8
        nIdx += 8
      }
      java.util.Arrays.equals(this.bytes, hIdx, hIdx + (needleLen - nIdx), bytes, nIdx, needleLen)
    }

    override def endsWith(bytes: Array[Byte]): Boolean = {
      val needleLen = bytes.length
      if (length < needleLen) return false
      var hIdx = length - needleLen
      var nIdx = 0
      while (needleLen - nIdx >= 8) {
        if (SWARUtil.getLong(this.bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
            SWARUtil.getLong(bytes, nIdx, ByteOrder.BIG_ENDIAN)) return false
        hIdx += 8
        nIdx += 8
      }
      java.util.Arrays.equals(this.bytes, hIdx, hIdx + (needleLen - nIdx), bytes, nIdx, needleLen)
    }

    /**
     * INTERNAL API: compare `len` bytes from this ByteString starting at `haystackOffset`
     * against `needle[needleOffset..needleOffset+len)`.
     */
    private[pekko] override def compareBytesTo(that: ByteString, thatOffset: Int): Boolean =
      that.matchesAt(thatOffset, bytes, 0, length)

    private[pekko] override def matchesAt(
        haystackOffset: Int, needle: Array[Byte], needleOffset: Int, len: Int): Boolean = {
      if (len >= 8) {
        var hIdx = haystackOffset
        var nIdx = needleOffset
        var remaining = len
        while (remaining >= 8) {
          if (SWARUtil.getLong(bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
              SWARUtil.getLong(needle, nIdx, ByteOrder.BIG_ENDIAN)) return false
          hIdx += 8
          nIdx += 8
          remaining -= 8
        }
        remaining == 0 ||
        SWARUtil.getLong(bytes, haystackOffset + len - 8, ByteOrder.BIG_ENDIAN) ==
          SWARUtil.getLong(needle, needleOffset + len - 8, ByteOrder.BIG_ENDIAN)
      } else {
        var i = 0
        while (i < len) {
          if (bytes(haystackOffset + i) != needle(needleOffset + i)) return false
          i += 1
        }
        true
      }
    }

    override def slice(from: Int, until: Int): ByteString =
      if (from <= 0 && until >= length) this
      else if (from >= length || until <= 0 || from >= until) ByteString.empty
      else toByteString1.slice(from, until)

    private[pekko] override def writeToOutputStream(os: ObjectOutputStream): Unit =
      toByteString1.writeToOutputStream(os)

    protected def writeReplace(): AnyRef = new SerializationProxy(this)

    override def copyToBuffer(buffer: ByteBuffer): Int =
      writeToBuffer(buffer, offset = 0)

    override def copyToBuffer(buffer: ByteBuffer, offset: Int): Int =
      writeToBuffer(buffer, math.max(offset, 0))

    /** INTERNAL API: Specialized for internal use, writing multiple ByteString1C into the same ByteBuffer. */
    private[pekko] def writeToBuffer(buffer: ByteBuffer, offset: Int): Int = {
      val copyLength = Math.max(0, Math.min(buffer.remaining, length - offset))
      if (copyLength > 0) {
        buffer.put(bytes, offset, copyLength)
      }
      copyLength
    }

    /** INTERNAL API: Specialized for internal use, appending ByteString1C to a ByteStringBuilder. */
    private[pekko] def appendToBuilder(buffer: ByteStringBuilder) = {
      buffer.putByteArrayUnsafe(bytes)
    }

    override def copyToArray[B >: Byte](dest: Array[B], start: Int, len: Int): Int = {
      val toCopy = math.max(0, math.min(math.min(len, bytes.length), dest.length - start))
      if (toCopy > 0) {
        Array.copy(bytes, 0, dest, start, toCopy)
      }
      toCopy
    }

    override def copyToArray(srcOffset: Int, dest: Array[Byte], destOffset: Int, len: Int): Int = {
      val toCopy = copyableBytes(srcOffset, dest.length, destOffset, len)
      if (toCopy > 0) System.arraycopy(bytes, srcOffset, dest, destOffset, toCopy)
      toCopy
    }

    private[pekko] override def decodeStringUnchecked(charset: Charset, offset: Int, len: Int): String =
      new String(bytes, offset, len, charset)

    override def toArrayUnsafe(): Array[Byte] = bytes

    override def asInputStream: InputStream = new UnsynchronizedByteArrayInputStream(bytes)

    override def foreach[@specialized U](f: Byte => U): Unit = {
      var i = 0
      while (i < bytes.length) {
        f(bytes(i))
        i += 1
      }
    }

    override def map[A](f: Byte => Byte): ByteString = {
      val result = new Array[Byte](bytes.length)
      var i = 0
      while (i < bytes.length) {
        result(i) = f(bytes(i))
        i += 1
      }
      ByteString1C(result)
    }

    private[pekko] override def readShortBEUnchecked(offset: Int): Short =
      SWARUtil.getShort(bytes, offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readShortLEUnchecked(offset: Int): Short =
      SWARUtil.getShort(bytes, offset, ByteOrder.LITTLE_ENDIAN)
    private[pekko] override def readIntBEUnchecked(offset: Int): Int =
      SWARUtil.getInt(bytes, offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readIntLEUnchecked(offset: Int): Int =
      SWARUtil.getInt(bytes, offset, ByteOrder.LITTLE_ENDIAN)
    private[pekko] override def readLongBEUnchecked(offset: Int): Long =
      SWARUtil.getLong(bytes, offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readLongLEUnchecked(offset: Int): Long =
      SWARUtil.getLong(bytes, offset, ByteOrder.LITTLE_ENDIAN)
  }

  /** INTERNAL API: ByteString backed by exactly one array, with start / end markers */
  private[pekko] object ByteString1 extends Companion {
    val empty: ByteString1 = new ByteString1(Array.emptyByteArray, 0, 0)
    def fromString(s: String): ByteString1 = apply(s.getBytes(StandardCharsets.UTF_8))
    def apply(bytes: Array[Byte]): ByteString1 = apply(bytes, 0, bytes.length)
    def apply(bytes: Array[Byte], startIndex: Int, length: Int): ByteString1 =
      if (length <= 0) empty
      else new ByteString1(bytes, Math.max(0, startIndex), Math.max(0, length))

    val SerializationIdentity = 0.toByte

    def readFromInputStream(is: ObjectInputStream): ByteString1 =
      ByteString1C.readFromInputStream(is).toByteString1
  }

  /**
   * An unfragmented ByteString.
   */
  final class ByteString1 private (private val bytes: Array[Byte], private val startIndex: Int, val length: Int)
      extends ByteString
      with Serializable {

    def apply(idx: Int): Byte = bytes(checkRangeConvert(idx))

    private[pekko] override def byteAtUnchecked(offset: Int): Byte = bytes(startIndex + offset)

    // Avoid `iterator` in performance sensitive code, call ops directly on ByteString instead
    override def iterator: ByteIterator.ByteArrayIterator =
      ByteIterator.ByteArrayIterator(bytes, startIndex, startIndex + length)

    private def checkRangeConvert(index: Int): Int = {
      if (0 <= index && length > index)
        index + startIndex
      else
        throw new IndexOutOfBoundsException(index.toString)
    }

    private[pekko] def writeToOutputStream(os: ObjectOutputStream): Unit = {
      os.writeInt(length)
      os.write(bytes, startIndex, length)
    }

    def isCompact: Boolean = length == bytes.length

    private[pekko] def byteStringCompanion = ByteString1

    override def dropRight(n: Int): ByteString =
      dropRight1(n)

    /** INTERNAL API */
    private[pekko] def dropRight1(n: Int): ByteString1 =
      if (n <= 0) this
      else if (length - n <= 0) ByteString1.empty
      else new ByteString1(bytes, startIndex, length - n)

    override def drop(n: Int): ByteString =
      if (n <= 0) this else drop1(n)

    /** INTERNAL API */
    private[pekko] def drop1(n: Int): ByteString1 = {
      val nextStartIndex = startIndex + n
      if (nextStartIndex >= bytes.length) ByteString1.empty
      else ByteString1(bytes, nextStartIndex, length - n)
    }

    override def take(n: Int): ByteString =
      if (n <= 0) ByteString.empty else take1(n)

    private[pekko] def take1(n: Int): ByteString1 =
      if (n >= length) this
      else ByteString1(bytes, startIndex, n)

    override def slice(from: Int, until: Int): ByteString = {
      val lo = math.max(0, from)
      val hi = math.min(until, length)
      if (lo >= hi) ByteString.empty
      else if (lo == 0 && hi == length) this
      else ByteString1(bytes, startIndex + lo, hi - lo)
    }

    override def copyToBuffer(buffer: ByteBuffer): Int =
      writeToBuffer(buffer, offset = 0)

    override def copyToBuffer(buffer: ByteBuffer, offset: Int): Int =
      writeToBuffer(buffer, math.max(offset, 0))

    /** INTERNAL API: Specialized for internal use, writing multiple ByteString1C into the same ByteBuffer. */
    private[pekko] def writeToBuffer(buffer: ByteBuffer, offset: Int): Int = {
      val copyLength = Math.max(0, Math.min(buffer.remaining, length - offset))
      if (copyLength > 0) {
        buffer.put(bytes, startIndex + offset, copyLength)
      }
      copyLength
    }

    def compact: CompactByteString =
      if (isCompact) ByteString1C(bytes) else ByteString1C(toArray)

    def asByteBuffer: ByteBuffer = {
      val buffer = ByteBuffer.wrap(bytes, startIndex, length).asReadOnlyBuffer
      if (buffer.remaining < bytes.length) buffer.slice
      else buffer
    }

    def asByteBuffers: scala.collection.immutable.Iterable[ByteBuffer] = List(asByteBuffer)

    private[pekko] override def asByteBuffersUnsafe: immutable.Iterable[ByteBuffer] =
      if (isEmpty) Nil else List(byteBufferUnsafe)

    /** INTERNAL API: see [[ByteString.asByteBuffersUnsafe]] */
    private[pekko] def byteBufferUnsafe: ByteBuffer = ByteBuffer.wrap(bytes, startIndex, length)

    override def decodeString(charset: String): String =
      if (isEmpty) ""
      else new String(bytes, startIndex, length, charset)

    override def decodeString(charset: Charset): String = // avoids Charset.forName lookup in String internals
      if (isEmpty) ""
      else new String(bytes, startIndex, length, charset)

    override def decodeBase64: ByteString =
      if (isEmpty) this
      else if (isCompact) ByteString1C(Base64.getDecoder.decode(bytes))
      else {
        val dst = Base64.getDecoder.decode(ByteBuffer.wrap(bytes, startIndex, length))
        if (dst.hasArray) {
          if (dst.array.length == dst.remaining) ByteString1C(dst.array)
          else ByteString1(dst.array, dst.arrayOffset + dst.position(), dst.remaining)
        } else CompactByteString(dst)
      }

    override def encodeBase64: ByteString =
      if (isEmpty) this
      else if (isCompact) ByteString1C(Base64.getEncoder.encode(bytes))
      else {
        val dst = Base64.getEncoder.encode(ByteBuffer.wrap(bytes, startIndex, length))
        if (dst.hasArray) {
          if (dst.array.length == dst.remaining) ByteString1C(dst.array)
          else ByteString1(dst.array, dst.arrayOffset + dst.position(), dst.remaining)
        } else CompactByteString(dst)
      }

    def ++(that: ByteString): ByteString = {
      if (that.isEmpty) this
      else if (this.isEmpty) that
      else
        that match {
          case b: ByteString1C => ByteString2.fromNonEmptySimpleFragments(this, b)
          case b: ByteString1  =>
            if ((bytes eq b.bytes) && (startIndex + length == b.startIndex))
              new ByteString1(bytes, startIndex, length + b.length)
            else ByteString2.fromNonEmptySimpleFragments(this, b)
          case bs: ByteString2 => ByteStrings(this, bs)
          case bs: ByteStrings => ByteStrings(this, bs)
        }
    }

    override def indexOf[B >: Byte](elem: B, from: Int): Int = {
      elem match {
        case byte: Byte => indexOf(byte, from)
        case _          =>
          if (from >= length) -1
          else {
            var i = math.max(from, 0)
            while (i < length) {
              if (bytes(startIndex + i) == elem) return i
              i += 1
            }
            -1
          }
      }
    }

    @nowarn
    override def indexOf(elem: Byte, from: Int): Int = {
      val fromIndex = math.max(0, from)
      if (fromIndex >= length) return -1
      val searchLength = length - fromIndex
      var offset = fromIndex
      val byteCount = searchLength & 7
      if (byteCount > 0) {
        val index = unrolledFirstIndexOf(fromIndex + startIndex, byteCount, elem)
        if (index != -1) return index - startIndex
        offset += byteCount
        if (offset == length) return -1
      }
      val longCount = searchLength >>> 3
      val pattern = if (longCount > 0) SWARUtil.compilePattern(elem) else 0L
      var i = 0
      while (i < longCount) {
        val word = SWARUtil.getLong(bytes, startIndex + offset, ByteOrder.BIG_ENDIAN)
        val result = SWARUtil.applyPattern(word, pattern)
        if (result != 0) return offset + SWARUtil.getIndex(result)
        offset += java.lang.Long.BYTES
        i += 1
      }
      -1
    }

    override def indexOf(elem: Byte, from: Int, to: Int): Int = {
      val fromIndex = math.max(0, from)
      val toIndex = math.min(to, length)
      if (fromIndex >= toIndex) return -1
      val searchLength = toIndex - fromIndex
      var offset = fromIndex
      val byteCount = searchLength & 7
      if (byteCount > 0) {
        val index = unrolledFirstIndexOf(fromIndex + startIndex, byteCount, elem)
        if (index != -1) return index - startIndex
        offset += byteCount
        if (offset >= toIndex) return -1
      }
      val longCount = searchLength >>> 3
      val pattern = if (longCount > 0) SWARUtil.compilePattern(elem) else 0L
      var i = 0
      while (i < longCount) {
        val word = SWARUtil.getLong(bytes, startIndex + offset, ByteOrder.BIG_ENDIAN)
        val result = SWARUtil.applyPattern(word, pattern)
        if (result != 0) return offset + SWARUtil.getIndex(result)
        offset += java.lang.Long.BYTES
        i += 1
      }
      -1

    }

    private[pekko] override def indexOfFirstAndLast(
        firstByte: Byte,
        lastByte: Byte,
        lastOffset: Int,
        from: Int,
        to: Int): Int = {
      if (lastOffset <= 0) return -1
      val start = math.max(from, 0)
      val end = math.min(to, length - lastOffset)
      if (start >= end) return -1
      val searchLength = end - start
      var offset = start
      if (searchLength >= java.lang.Long.BYTES) {
        val firstPattern = SWARUtil.compilePattern(firstByte)
        val lastPattern = SWARUtil.compilePattern(lastByte)
        val lastSwarOffset = end - java.lang.Long.BYTES
        while (offset <= lastSwarOffset) {
          val baseOffset = startIndex + offset
          val firstWord = SWARUtil.getLong(bytes, baseOffset, ByteOrder.BIG_ENDIAN)
          val lastWord = SWARUtil.getLong(bytes, baseOffset + lastOffset, ByteOrder.BIG_ENDIAN)
          val matched = SWARUtil.applyPattern(firstWord, firstPattern) & SWARUtil.applyPattern(lastWord, lastPattern)
          if (matched != 0L) return offset + SWARUtil.getIndex(matched)
          offset += java.lang.Long.BYTES
        }
        if (offset < end) {
          val baseOffset = startIndex + lastSwarOffset
          val firstWord = SWARUtil.getLong(bytes, baseOffset, ByteOrder.BIG_ENDIAN)
          val lastWord = SWARUtil.getLong(bytes, baseOffset + lastOffset, ByteOrder.BIG_ENDIAN)
          val matched = SWARUtil.applyPattern(firstWord, firstPattern) & SWARUtil.applyPattern(lastWord, lastPattern)
          if (matched != 0L) return lastSwarOffset + SWARUtil.getIndex(matched)
        }
        -1
      } else {
        while (offset < end) {
          val baseOffset = startIndex + offset
          if (bytes(baseOffset) == firstByte && bytes(baseOffset + lastOffset) == lastByte) return offset
          offset += 1
        }
        -1
      }
    }

    override def lastIndexOf[B >: Byte](elem: B, end: Int): Int = {
      elem match {
        case byte: Byte => lastIndexOf(byte, end)
        case _          =>
          if (end < 0) -1
          else {
            var found = -1
            var i = math.min(end, length - 1)
            while (i >= 0 && found == -1) {
              if (bytes(startIndex + i) == elem) found = i
              i -= 1
            }
            found
          }
      }
    }

    override def lastIndexOf(elem: Byte, end: Int): Int = {
      val endIdx = math.min(end, length - 1)
      if (endIdx < 0) return -1
      val searchLength = endIdx + 1
      // Check the rightmost partial chunk first (bytes not fitting in a full 8-byte block)
      val tailBytes = searchLength & 7
      if (tailBytes > 0) {
        val tailStart = searchLength - tailBytes
        val index = unrolledLastIndexOf(startIndex + tailStart, tailBytes, elem)
        if (index != -1) return index - startIndex
        if (tailStart == 0) return -1
      }
      // Scan full 8-byte chunks from right to left
      var chunkStart = searchLength - tailBytes - 8
      if (chunkStart >= 0) {
        val pattern = SWARUtil.compilePattern(elem)
        while (chunkStart >= 0) {
          val word = SWARUtil.getLong(bytes, startIndex + chunkStart, ByteOrder.BIG_ENDIAN)
          val result = SWARUtil.applyPattern(word, pattern)
          if (result != 0) return chunkStart + SWARUtil.getLastIndex(result)
          chunkStart -= 8
        }
      }
      -1
    }

    // the calling code already adds the startIndex so this method does not need to
    private def unrolledFirstIndexOf(fromIndex: Int, byteCount: Int, value: Byte): Int = {
      if (bytes(fromIndex) == value) fromIndex
      else if (byteCount == 1) -1
      else if (bytes(fromIndex + 1) == value) fromIndex + 1
      else if (byteCount == 2) -1
      else if (bytes(fromIndex + 2) == value) fromIndex + 2
      else if (byteCount == 3) -1
      else if (bytes(fromIndex + 3) == value) fromIndex + 3
      else if (byteCount == 4) -1
      else if (bytes(fromIndex + 4) == value) fromIndex + 4
      else if (byteCount == 5) -1
      else if (bytes(fromIndex + 5) == value) fromIndex + 5
      else if (byteCount == 6) -1
      else if (bytes(fromIndex + 6) == value) fromIndex + 6
      else -1
    }

    // the calling code already adds the startIndex so this method does not need to.
    // Searches byteCount bytes (1-7) starting at fromIndex from highest to lowest index,
    // returning the rightmost (last) match, or -1 if not found.
    private def unrolledLastIndexOf(fromIndex: Int, byteCount: Int, value: Byte): Int = {
      if (byteCount >= 7 && bytes(fromIndex + 6) == value) fromIndex + 6
      else if (byteCount >= 6 && bytes(fromIndex + 5) == value) fromIndex + 5
      else if (byteCount >= 5 && bytes(fromIndex + 4) == value) fromIndex + 4
      else if (byteCount >= 4 && bytes(fromIndex + 3) == value) fromIndex + 3
      else if (byteCount >= 3 && bytes(fromIndex + 2) == value) fromIndex + 2
      else if (byteCount >= 2 && bytes(fromIndex + 1) == value) fromIndex + 1
      else if (bytes(fromIndex) == value) fromIndex
      else -1
    }

    override def startsWith(bytes: Array[Byte], offset: Int): Boolean = {
      val needleLen = bytes.length
      val from = math.max(offset, 0)
      if (length - from < needleLen) return false
      var hIdx = startIndex + from
      var nIdx = 0
      while (needleLen - nIdx >= 8) {
        if (SWARUtil.getLong(this.bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
            SWARUtil.getLong(bytes, nIdx, ByteOrder.BIG_ENDIAN)) return false
        hIdx += 8
        nIdx += 8
      }
      java.util.Arrays.equals(this.bytes, hIdx, hIdx + (needleLen - nIdx), bytes, nIdx, needleLen)
    }

    override def endsWith(bytes: Array[Byte]): Boolean = {
      val needleLen = bytes.length
      if (length < needleLen) return false
      var hIdx = startIndex + length - needleLen
      var nIdx = 0
      while (needleLen - nIdx >= 8) {
        if (SWARUtil.getLong(this.bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
            SWARUtil.getLong(bytes, nIdx, ByteOrder.BIG_ENDIAN)) return false
        hIdx += 8
        nIdx += 8
      }
      java.util.Arrays.equals(this.bytes, hIdx, hIdx + (needleLen - nIdx), bytes, nIdx, needleLen)
    }

    /**
     * INTERNAL API: compare `len` bytes from this ByteString starting at logical `haystackOffset`
     * against `needle[needleOffset..needleOffset+len)`.
     */
    private[pekko] override def compareBytesTo(that: ByteString, thatOffset: Int): Boolean =
      that.matchesAt(thatOffset, bytes, startIndex, length)

    /**
     * INTERNAL API: compares `len` bytes of this fragment starting at `thisOffset` against
     * `other` starting at `otherOffset`. Both sides are single arrays, so this goes straight to
     * the SWAR-based `matchesAt` with no fragment lookup.
     */
    private[pekko] def matchesFragmentAt(
        thisOffset: Int, other: ByteString1, otherOffset: Int, len: Int): Boolean =
      other.matchesAt(otherOffset, bytes, startIndex + thisOffset, len)

    private[pekko] override def matchesAt(
        haystackOffset: Int, needle: Array[Byte], needleOffset: Int, len: Int): Boolean = {
      val base = startIndex + haystackOffset
      if (len >= 8) {
        var hIdx = base
        var nIdx = needleOffset
        var remaining = len
        while (remaining >= 8) {
          if (SWARUtil.getLong(bytes, hIdx, ByteOrder.BIG_ENDIAN) !=
              SWARUtil.getLong(needle, nIdx, ByteOrder.BIG_ENDIAN)) return false
          hIdx += 8
          nIdx += 8
          remaining -= 8
        }
        remaining == 0 ||
        SWARUtil.getLong(bytes, base + len - 8, ByteOrder.BIG_ENDIAN) ==
          SWARUtil.getLong(needle, needleOffset + len - 8, ByteOrder.BIG_ENDIAN)
      } else {
        var i = 0
        while (i < len) {
          if (bytes(base + i) != needle(needleOffset + i)) return false
          i += 1
        }
        true
      }
    }

    override def copyToArray[B >: Byte](dest: Array[B], start: Int, len: Int): Int = {
      // min of the bytes available to copy, bytes there is room for in dest and the requested number of bytes
      val toCopy = math.max(0, math.min(math.min(len, length), dest.length - start))
      if (toCopy > 0) {
        Array.copy(bytes, startIndex, dest, start, toCopy)
      }
      toCopy
    }

    override def copyToArray(srcOffset: Int, dest: Array[Byte], destOffset: Int, len: Int): Int = {
      val toCopy = copyableBytes(srcOffset, dest.length, destOffset, len)
      if (toCopy > 0) System.arraycopy(bytes, startIndex + srcOffset, dest, destOffset, toCopy)
      toCopy
    }

    private[pekko] override def decodeStringUnchecked(charset: Charset, offset: Int, len: Int): String =
      new String(bytes, startIndex + offset, len, charset)

    protected def writeReplace(): AnyRef = new SerializationProxy(this)

    override def toArrayUnsafe(): Array[Byte] = {
      if (startIndex == 0 && length == bytes.length) bytes
      else toArray
    }

    override def asInputStream: InputStream =
      new UnsynchronizedByteArrayInputStream(bytes, startIndex, length)

    override def foreach[@specialized U](f: Byte => U): Unit = {
      var i = startIndex
      val end = startIndex + length
      while (i < end) {
        f(bytes(i))
        i += 1
      }
    }

    override def map[A](f: Byte => Byte): ByteString = {
      val result = new Array[Byte](length)
      var i = 0
      while (i < length) {
        result(i) = f(bytes(startIndex + i))
        i += 1
      }
      ByteString1C(result)
    }

    private[pekko] override def readShortBEUnchecked(offset: Int): Short =
      SWARUtil.getShort(bytes, startIndex + offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readShortLEUnchecked(offset: Int): Short =
      SWARUtil.getShort(bytes, startIndex + offset, ByteOrder.LITTLE_ENDIAN)
    private[pekko] override def readIntBEUnchecked(offset: Int): Int =
      SWARUtil.getInt(bytes, startIndex + offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readIntLEUnchecked(offset: Int): Int =
      SWARUtil.getInt(bytes, startIndex + offset, ByteOrder.LITTLE_ENDIAN)
    private[pekko] override def readLongBEUnchecked(offset: Int): Long =
      SWARUtil.getLong(bytes, startIndex + offset, ByteOrder.BIG_ENDIAN)
    private[pekko] override def readLongLEUnchecked(offset: Int): Long =
      SWARUtil.getLong(bytes, startIndex + offset, ByteOrder.LITTLE_ENDIAN)
  }

  private[pekko] object ByteStrings extends Companion {

    /**
     * INTERNAL API: sentinel for `ByteStrings.fragmentHint` meaning "nothing resolved yet".
     * The high 32 bits hold -1, so the hit test and the forward-resume path both fail and the
     * lookup scans from fragment 0.
     */
    private[ByteString] final val NoHint: Long = -1L << 32

    def apply(bytestrings: Vector[ByteString1]): ByteString =
      apply(bytestrings, bytestrings.foldLeft(0)(_ + _.length))

    def apply(bytestrings: Vector[ByteString1], length: Int): ByteString =
      bytestrings.length match {
        case 0 =>
          assert(length == 0, s"empty ByteStrings length must be 0, was $length")
          ByteString.empty
        case 1 =>
          val only = bytestrings.head
          assert(only.length == length, s"single ByteString length ${only.length} did not match $length")
          only
        case 2 => ByteString2(bytestrings(0), bytestrings(1), length)
        case _ => new ByteStrings(bytestrings, length)
      }

    def apply(b1: ByteString1, b2: ByteString1): ByteString = compare(b1, b2) match {
      case 3 => ByteString2(b1, b2)
      case 2 => b2
      case 1 => b1
      case 0 => ByteString.empty
    }

    def apply(b: ByteString, bs: ByteString2): ByteString = compare(b, bs) match {
      case 3 => new ByteStrings(addFragments(b, bs), b.length + bs.length)
      case 2 => bs
      case 1 => b
      case 0 => ByteString.empty
    }

    def apply(b: ByteString1, bs: ByteStrings): ByteString = compare(b, bs) match {
      case 3 => new ByteStrings(b +: bs.bytestrings, bs.length + b.length)
      case 2 => bs
      case 1 => b
      case 0 => ByteString.empty
    }

    def apply(bs: ByteString2, b: ByteString): ByteString = compare(bs, b) match {
      case 3 => new ByteStrings(addFragments(bs, b), bs.length + b.length)
      case 2 => b
      case 1 => bs
      case 0 => ByteString.empty
    }

    def apply(bs: ByteStrings, b: ByteString1): ByteString = compare(bs, b) match {
      case 3 => new ByteStrings(bs.bytestrings :+ b, bs.length + b.length)
      case 2 => b
      case 1 => bs
      case 0 => ByteString.empty
    }

    def apply(bs: ByteStrings, b: ByteString2): ByteString = compare(bs, b) match {
      case 3 => new ByteStrings(addFragments(bs, b), bs.length + b.length)
      case 2 => b
      case 1 => bs
      case 0 => ByteString.empty
    }

    def apply(b: ByteString2, bs: ByteStrings): ByteString = compare(b, bs) match {
      case 3 => new ByteStrings(addFragments(b, bs), b.length + bs.length)
      case 2 => bs
      case 1 => b
      case 0 => ByteString.empty
    }

    def apply(b1: ByteString2, b2: ByteString2): ByteString = compare(b1, b2) match {
      case 3 => new ByteStrings(addFragments(b1, b2), b1.length + b2.length)
      case 2 => b2
      case 1 => b1
      case 0 => ByteString.empty
    }

    def apply(bs1: ByteStrings, bs2: ByteStrings): ByteString = compare(bs1, bs2) match {
      case 3 => new ByteStrings(bs1.bytestrings ++ bs2.bytestrings, bs1.length + bs2.length)
      case 2 => bs2
      case 1 => bs1
      case 0 => ByteString.empty
    }

    // 0: both empty, 1: 2nd empty, 2: 1st empty, 3: neither empty
    def compare(b1: ByteString, b2: ByteString): Int =
      if (b1.isEmpty)
        if (b2.isEmpty) 0 else 2
      else if (b2.isEmpty) 1
      else 3

    private[ByteString] def addFragments(first: ByteString, second: ByteString): Vector[ByteString1] = {
      val builder = new VectorBuilder[ByteString1]
      addFragments(builder, first)
      addFragments(builder, second)
      builder.result()
    }

    private[ByteString] def addFragments(builder: VectorBuilder[ByteString1], byteString: ByteString): Unit =
      byteString match {
        case b: ByteString1C => builder += b.toByteString1
        case b: ByteString1  => builder += b
        case b: ByteString2  => b.addFragmentsTo(builder)
        case b: ByteStrings  => builder ++= b.bytestrings
      }

    val SerializationIdentity = 2.toByte

    def readFromInputStream(is: ObjectInputStream): ByteString = {
      val nByteStrings = is.readInt()

      val builder = new VectorBuilder[ByteString1]
      var length = 0

      builder.sizeHint(nByteStrings)

      var i = 0
      while (i < nByteStrings) {
        val bs = ByteString1.readFromInputStream(is)
        builder += bs
        length += bs.length
        i += 1
      }
      ByteStrings(builder.result(), length)
    }
  }

  private[pekko] object ByteString2 extends Companion {
    val SerializationIdentity = 3.toByte

    private[ByteString] def fromNonEmptySimpleFragments(first: ByteString, second: ByteString): ByteString =
      fromNonEmptySimpleFragments(first, second, first.length + second.length)

    private[ByteString] def fromNonEmptySimpleFragments(
        first: ByteString,
        second: ByteString,
        length: Int): ByteString =
      new ByteString2(first, second, length)

    def apply(first: ByteString, second: ByteString): ByteString =
      apply(first, second, first.length + second.length)

    private[ByteString] def apply(first: ByteString, second: ByteString, length: Int): ByteString =
      ByteStrings.compare(first, second) match {
        case 3 =>
          if (isSimpleFragment(first) && isSimpleFragment(second))
            fromNonEmptySimpleFragments(first, second, length)
          else
            ByteStrings(ByteStrings.addFragments(first, second), length)
        case 2 =>
          assert(second.length == length, s"second ByteString length ${second.length} did not match $length")
          second
        case 1 =>
          assert(first.length == length, s"first ByteString length ${first.length} did not match $length")
          first
        case 0 =>
          assert(length == 0, s"empty ByteString length must be 0, was $length")
          ByteString.empty
      }

    private def isSimpleFragment(byteString: ByteString): Boolean =
      byteString match {
        case _: ByteString1C | _: ByteString1 => true
        case _: ByteString2 | _: ByteStrings  => false
      }

    def readFromInputStream(is: ObjectInputStream): ByteString =
      ByteString2(ByteString1.readFromInputStream(is), ByteString1.readFromInputStream(is))
  }

  /**
   * A ByteString with exactly two simple fragments.
   */
  private[pekko] final class ByteString2 private (
      private val first: ByteString,
      private val second: ByteString,
      val length: Int)
      extends ByteString
      with Serializable {
    assert(ByteString2.isSimpleFragment(first),
      s"first must be a simple ByteString fragment, was ${first.getClass.getName}")
    assert(
      ByteString2.isSimpleFragment(second),
      s"second must be a simple ByteString fragment, was ${second.getClass.getName}")
    assert(first.nonEmpty, "first must not be empty")
    assert(second.nonEmpty, "second must not be empty")
    assert(
      first.length + second.length == length,
      s"ByteString2 length ${first.length + second.length} did not match $length")

    private val firstLength: Int = first.length

    def apply(idx: Int): Byte =
      if (0 <= idx && idx < length) {
        byteAtUnchecked(idx)
      } else throw new IndexOutOfBoundsException(idx.toString)

    /** Avoid `iterator` in performance sensitive code, call ops directly on ByteString instead */
    override def iterator: ByteIterator.MultiByteArrayIterator =
      ByteIterator.MultiByteArrayIterator(byteArrayIterator(first) :: byteArrayIterator(second) :: Nil)

    private def byteArrayIterator(byteString: ByteString): ByteIterator.ByteArrayIterator =
      byteString match {
        case b: ByteString1C                 => b.iterator
        case b: ByteString1                  => b.iterator
        case _: ByteString2 | _: ByteStrings =>
          throw new IllegalStateException("ByteString2 fragments must be compact or sliced ByteStrings")
      }

    def ++(that: ByteString): ByteString = {
      if (that.isEmpty) this
      else if (this.isEmpty) that
      else
        that match {
          case b: ByteString1C => ByteStrings(this, b)
          case b: ByteString1  => ByteStrings(this, b)
          case bs: ByteString2 => ByteStrings(this, bs)
          case bs: ByteStrings => ByteStrings(this, bs)
        }
    }

    private[pekko] def byteStringCompanion = ByteString2

    def isCompact: Boolean = false

    override def copyToBuffer(buffer: ByteBuffer): Int = {
      val written = first.copyToBuffer(buffer)
      if (buffer.hasRemaining) written + second.copyToBuffer(buffer)
      else written
    }

    override def copyToBuffer(buffer: ByteBuffer, offset: Int): Int =
      if (offset <= 0) {
        val written = first.copyToBuffer(buffer)
        if (buffer.hasRemaining) written + second.copyToBuffer(buffer)
        else written
      } else if (offset >= firstLength) {
        second.copyToBuffer(buffer, offset - firstLength)
      } else {
        val written = first.copyToBuffer(buffer, offset)
        if (buffer.hasRemaining) written + second.copyToBuffer(buffer)
        else written
      }

    def compact: CompactByteString = {
      val ar = new Array[Byte](length)
      first.copyToArray(ar, 0, firstLength)
      second.copyToArray(ar, firstLength, length - firstLength)
      ByteString1C(ar)
    }

    def asByteBuffer: ByteBuffer = compact.asByteBuffer

    def asByteBuffers: scala.collection.immutable.Iterable[ByteBuffer] =
      List(first.asByteBuffer, second.asByteBuffer)

    private[pekko] override def asByteBuffersUnsafe: immutable.Iterable[ByteBuffer] = {
      val builder = new VectorBuilder[ByteString1]
      addFragmentsTo(builder)
      builder.result().collect { case fragment if fragment.nonEmpty => fragment.byteBufferUnsafe }
    }

    override def asInputStream: InputStream =
      new SequenceInputStream(Iterator(first.asInputStream, second.asInputStream).asJavaEnumeration)

    def decodeString(charset: String): String = compact.decodeString(charset)

    def decodeString(charset: Charset): String = compact.decodeString(charset)

    override def decodeBase64: ByteString = compact.decodeBase64

    override def encodeBase64: ByteString = compact.encodeBase64

    private[pekko] def writeToOutputStream(os: ObjectOutputStream): Unit = {
      first.writeToOutputStream(os)
      second.writeToOutputStream(os)
    }

    override def take(n: Int): ByteString =
      if (n <= 0) ByteString.empty
      else if (n >= length) this
      else {
        if (n <= firstLength) first.take(n)
        else ByteString2(first, second.take(n - firstLength), n)
      }

    override def dropRight(n: Int): ByteString =
      if (0 < n && n < length) {
        val secondLength = length - firstLength
        if (n < secondLength) ByteString2(first, second.dropRight(n), length - n)
        else first.dropRight(n - secondLength)
      } else if (n >= length) ByteString.empty
      else this

    override def slice(from: Int, until: Int): ByteString = {
      val lo = math.max(from, 0)
      val hi = math.min(until, length)
      if (lo >= hi) ByteString.empty
      else if (lo == 0 && hi == length) this
      else drop(lo).take(hi - lo)
    }

    override def drop(n: Int): ByteString =
      if (n <= 0) this
      else if (n >= length) ByteString.empty
      else {
        if (n < firstLength) ByteString2(first.drop(n), second, length - n)
        else second.drop(n - firstLength)
      }

    override def indexOf[B >: Byte](elem: B, from: Int): Int =
      if (from >= length) -1
      else {
        val start = math.max(from, 0)
        if (start < firstLength) {
          val firstIndex = first.indexOf(elem, start)
          if (firstIndex >= 0) firstIndex
          else {
            val secondIndex = second.indexOf(elem, 0)
            if (secondIndex >= 0) firstLength + secondIndex else -1
          }
        } else {
          val secondIndex = second.indexOf(elem, start - firstLength)
          if (secondIndex >= 0) firstLength + secondIndex else -1
        }
      }

    override def indexOf(elem: Byte, from: Int): Int =
      if (from >= length) -1
      else {
        val start = math.max(from, 0)
        if (start < firstLength) {
          val firstIndex = first.indexOf(elem, start)
          if (firstIndex >= 0) firstIndex
          else {
            val secondIndex = second.indexOf(elem, 0)
            if (secondIndex >= 0) firstLength + secondIndex else -1
          }
        } else {
          val secondIndex = second.indexOf(elem, start - firstLength)
          if (secondIndex >= 0) firstLength + secondIndex else -1
        }
      }

    override def indexOf(elem: Byte, from: Int, to: Int): Int = {
      val start = math.max(from, 0)
      val end = math.min(to, length)
      if (start >= end) -1
      else {
        if (start < firstLength) {
          val firstIndex = first.indexOf(elem, start, math.min(end, firstLength))
          if (firstIndex >= 0) firstIndex
          else if (end > firstLength) {
            val secondIndex = second.indexOf(elem, 0, end - firstLength)
            if (secondIndex >= 0) firstLength + secondIndex else -1
          } else -1
        } else {
          val secondIndex = second.indexOf(elem, start - firstLength, end - firstLength)
          if (secondIndex >= 0) firstLength + secondIndex else -1
        }
      }
    }

    private[pekko] override def indexOfFirstAndLast(
        firstByte: Byte,
        lastByte: Byte,
        lastOffset: Int,
        from: Int,
        to: Int): Int = {
      if (lastOffset <= 0) return -1
      val start = math.max(from, 0)
      val end = math.min(to, length - lastOffset)
      if (start >= end) return -1
      // 1. Both bytes lie within `first`
      val firstInteriorEnd = math.min(end, firstLength - lastOffset)
      if (start < firstInteriorEnd) {
        val idx = first.indexOfFirstAndLast(firstByte, lastByte, lastOffset, start, firstInteriorEnd)
        if (idx >= 0) return idx
      }
      // 2. First byte lies in `first` and second byte lies in `second`
      var p = math.max(start, firstLength - lastOffset)
      val boundaryEnd = math.min(end, firstLength)
      if (boundaryEnd - p >= java.lang.Long.BYTES) {
        while (p < boundaryEnd) {
          val hit = first.indexOf(firstByte, p, boundaryEnd)
          if (hit == -1) p = boundaryEnd
          else if (second.byteAtUnchecked(hit + lastOffset - firstLength) == lastByte) return hit
          else p = hit + 1
        }
      } else {
        while (p < boundaryEnd) {
          if (first.byteAtUnchecked(p) == firstByte &&
            second.byteAtUnchecked(p + lastOffset - firstLength) == lastByte) return p
          p += 1
        }
      }
      // 3. Both bytes lie within `second`
      if (end > firstLength) {
        val secondStart = math.max(start - firstLength, 0)
        val idx = second.indexOfFirstAndLast(firstByte, lastByte, lastOffset, secondStart, end - firstLength)
        if (idx >= 0) return firstLength + idx
      }
      -1
    }

    override def lastIndexOf[B >: Byte](elem: B, end: Int): Int =
      if (end < 0) -1
      else {
        val cappedEnd = math.min(end, length - 1)
        if (cappedEnd >= firstLength) {
          val secondIndex = second.lastIndexOf(elem, cappedEnd - firstLength)
          if (secondIndex >= 0) firstLength + secondIndex
          else first.lastIndexOf(elem, firstLength - 1)
        } else first.lastIndexOf(elem, cappedEnd)
      }

    override def lastIndexOf(elem: Byte, end: Int): Int =
      if (end < 0) -1
      else {
        val cappedEnd = math.min(end, length - 1)
        if (cappedEnd >= firstLength) {
          val secondIndex = second.lastIndexOf(elem, cappedEnd - firstLength)
          if (secondIndex >= 0) firstLength + secondIndex
          else first.lastIndexOf(elem, firstLength - 1)
        } else first.lastIndexOf(elem, cappedEnd)
      }

    override def copyToArray[B >: Byte](dest: Array[B], start: Int, len: Int): Int = {
      val totalToCopy = math.max(0, math.min(math.min(len, length), dest.length - start))
      if (totalToCopy > 0) {
        val firstCopied = first.copyToArray(dest, start, totalToCopy)
        if (firstCopied < totalToCopy)
          second.copyToArray(dest, start + firstCopied, totalToCopy - firstCopied)
      }
      totalToCopy
    }

    override def copyToArray(srcOffset: Int, dest: Array[Byte], destOffset: Int, len: Int): Int = {
      val toCopy = copyableBytes(srcOffset, dest.length, destOffset, len)
      if (toCopy <= 0) 0
      else {
        val firstLength = first.length
        var copied = 0
        if (srcOffset < firstLength) {
          copied = first.copyToArray(srcOffset, dest, destOffset, toCopy)
        }
        if (copied < toCopy) {
          val secondOffset = math.max(0, srcOffset - firstLength)
          second.copyToArray(secondOffset, dest, destOffset + copied, toCopy - copied)
        }
        toCopy
      }
    }

    private[pekko] override def decodeStringUnchecked(charset: Charset, offset: Int, len: Int): String = {
      // A range that stays on one side decodes straight from that fragment's backing array, with
      // no intermediate array; only a range straddling the two needs the bytes gathered first.
      val firstLength = first.length
      if (offset >= firstLength) second.decodeStringUnchecked(charset, offset - firstLength, len)
      else if (len <= firstLength - offset) first.decodeStringUnchecked(charset, offset, len)
      else super.decodeStringUnchecked(charset, offset, len)
    }

    override def foreach[@specialized U](f: Byte => U): Unit = {
      first.foreach(f)
      second.foreach(f)
    }

    override def startsWith(bytes: Array[Byte], offset: Int): Boolean = {
      val needleLen = bytes.length
      val from = math.max(offset, 0)
      if (length - from < needleLen) return false
      if (needleLen == 0) return true
      if (from >= firstLength) {
        // range starts entirely in second
        second.matchesAt(from - firstLength, bytes, 0, needleLen)
      } else if (from + needleLen <= firstLength) {
        // range ends entirely in first
        first.matchesAt(from, bytes, 0, needleLen)
      } else {
        // range spans both fragments
        val firstPart = firstLength - from
        first.matchesAt(from, bytes, 0, firstPart) &&
        second.matchesAt(0, bytes, firstPart, needleLen - firstPart)
      }
    }

    override def endsWith(bytes: Array[Byte]): Boolean = {
      val needleLen = bytes.length
      if (length < needleLen) return false
      if (needleLen == 0) return true
      val startPos = length - needleLen
      if (startPos >= firstLength) {
        // range is entirely in second
        second.matchesAt(startPos - firstLength, bytes, 0, needleLen)
      } else {
        // range spans both fragments
        val firstPart = firstLength - startPos
        first.matchesAt(startPos, bytes, 0, firstPart) &&
        second.matchesAt(0, bytes, firstPart, needleLen - firstPart)
      }
    }

    private[pekko] override def compareBytesTo(that: ByteString, thatOffset: Int): Boolean =
      first.compareBytesTo(that, thatOffset) && second.compareBytesTo(that, thatOffset + firstLength)

    private[pekko] override def matchesAt(
        haystackOffset: Int, needle: Array[Byte], needleOffset: Int, len: Int): Boolean = {
      if (len == 0) true
      else if (haystackOffset >= firstLength)
        second.matchesAt(haystackOffset - firstLength, needle, needleOffset, len)
      else if (len <= firstLength - haystackOffset)
        first.matchesAt(haystackOffset, needle, needleOffset, len)
      else {
        val firstPart = firstLength - haystackOffset
        first.matchesAt(haystackOffset, needle, needleOffset, firstPart) &&
        second.matchesAt(0, needle, needleOffset + firstPart, len - firstPart)
      }
    }

    override def map[A](f: Byte => Byte): ByteString = {
      val result = new Array[Byte](length)
      val secondLen = length - firstLength
      var i = 0
      while (i < firstLength) {
        result(i) = f(first.byteAtUnchecked(i))
        i += 1
      }
      var j = 0
      while (j < secondLen) {
        result(firstLength + j) = f(second.byteAtUnchecked(j))
        j += 1
      }
      ByteString1C(result)
    }

    private def byteAt(offset: Int, firstLength: Int): Byte =
      if (offset < firstLength) first.byteAtUnchecked(offset) else second.byteAtUnchecked(offset - firstLength)

    private[pekko] override def byteAtUnchecked(offset: Int): Byte = {
      val firstLength = this.firstLength
      byteAt(offset, firstLength)
    }

    private[pekko] override def readShortBEUnchecked(offset: Int): Short = {
      val firstLen = firstLength
      if (offset + java.lang.Short.BYTES <= firstLen) first.readShortBEUnchecked(offset)
      else if (offset >= firstLen) second.readShortBEUnchecked(offset - firstLen)
      else SWARUtil.getShortBE(byteAt(offset, firstLen), byteAt(offset + 1, firstLen))
    }

    private[pekko] override def readShortLEUnchecked(offset: Int): Short = {
      val firstLen = firstLength
      if (offset + java.lang.Short.BYTES <= firstLen) first.readShortLEUnchecked(offset)
      else if (offset >= firstLen) second.readShortLEUnchecked(offset - firstLen)
      else SWARUtil.getShortLE(byteAt(offset, firstLen), byteAt(offset + 1, firstLen))
    }

    private[pekko] override def readIntBEUnchecked(offset: Int): Int = {
      val firstLen = firstLength
      if (offset + java.lang.Integer.BYTES <= firstLen) first.readIntBEUnchecked(offset)
      else if (offset >= firstLen) second.readIntBEUnchecked(offset - firstLen)
      else {
        SWARUtil.getIntBE(
          byteAt(offset, firstLen),
          byteAt(offset + 1, firstLen),
          byteAt(offset + 2, firstLen),
          byteAt(offset + 3, firstLen))
      }
    }

    private[pekko] override def readIntLEUnchecked(offset: Int): Int = {
      val firstLen = firstLength
      if (offset + java.lang.Integer.BYTES <= firstLen) first.readIntLEUnchecked(offset)
      else if (offset >= firstLen) second.readIntLEUnchecked(offset - firstLen)
      else {
        SWARUtil.getIntLE(
          byteAt(offset, firstLen),
          byteAt(offset + 1, firstLen),
          byteAt(offset + 2, firstLen),
          byteAt(offset + 3, firstLen))
      }
    }

    private[pekko] override def readLongBEUnchecked(offset: Int): Long = {
      val firstLen = firstLength
      if (offset + java.lang.Long.BYTES <= firstLen) first.readLongBEUnchecked(offset)
      else if (offset >= firstLen) second.readLongBEUnchecked(offset - firstLen)
      else {
        // Cross-boundary: build two sub-longs from byteAtUnchecked and combine.
        // byteAtUnchecked is a single virtual call per byte (no extra branch per byte),
        // and the Long assembly is pure arithmetic with no per-byte branching.
        val split = firstLen - offset // bytes in first fragment (1-7)
        val firstPart = {
          var i = offset
          var v = 0L
          while (i < firstLen) {
            v = (v << 8) | (first.byteAtUnchecked(i).toLong & 0xFF)
            i += 1
          }
          v << ((8 - split) << 3)
        }
        val secondPart = {
          var j = 0
          var v = 0L
          while (j < 8 - split) {
            v = (v << 8) | (second.byteAtUnchecked(j).toLong & 0xFF)
            j += 1
          }
          v
        }
        firstPart | secondPart
      }
    }

    private[pekko] override def readLongLEUnchecked(offset: Int): Long = {
      val firstLen = firstLength
      if (offset + java.lang.Long.BYTES <= firstLen) first.readLongLEUnchecked(offset)
      else if (offset >= firstLen) second.readLongLEUnchecked(offset - firstLen)
      else {
        val split = firstLen - offset
        val firstPart = {
          var i = offset
          var v = 0L
          var shift = 0
          while (i < firstLen) {
            v |= (first.byteAtUnchecked(i).toLong & 0xFF) << shift
            shift += 8
            i += 1
          }
          v
        }
        val secondPart = {
          var j = 0
          var v = 0L
          var shift = split << 3
          while (j < 8 - split) {
            v |= (second.byteAtUnchecked(j).toLong & 0xFF) << shift
            shift += 8
            j += 1
          }
          v
        }
        firstPart | secondPart
      }
    }

    private[pekko] def addFragmentsTo(builder: VectorBuilder[ByteString1]): Unit = {
      ByteStrings.addFragments(builder, first)
      ByteStrings.addFragments(builder, second)
    }

    protected def writeReplace(): AnyRef = new SerializationProxy(this)
  }

  /**
   * A ByteString with 2 or more fragments.
   */
  final class ByteStrings private (private[pekko] val bytestrings: Vector[ByteString1], val length: Int)
      extends ByteString
      with Serializable {
    if (bytestrings.isEmpty) throw new IllegalArgumentException("bytestrings must not be empty")
    if (bytestrings.head.isEmpty) throw new IllegalArgumentException("bytestrings.head must not be empty")

    def apply(idx: Int): Byte =
      if (0 <= idx && idx < length) byteAtUnchecked(idx)
      else throw new IndexOutOfBoundsException(idx.toString)

    // Remembers the fragment resolved by the last byteAtUnchecked call, so sequential access --
    // the dominant pattern -- stays on the same fragment or steps to the neighbouring one, in
    // either direction, instead of rescanning the fragment vector from index 0 for every byte.
    //
    // Packed into a single long -- the fragment index in the high 32 bits, its start offset in the
    // low 32 -- and volatile so that the two always come from the same write. JLS 17.7 lets a
    // non-volatile 64-bit field be read as two 32-bit halves, which would pair the index of one
    // fragment with the start of another; the fast path below tests that pair against the wrong
    // fragment's length and can pass, returning a byte from the wrong fragment.
    //
    // Volatile is for that atomicity, not for ordering: the value remains only a hint, so a reader
    // that misses another thread's update simply rescans, and ByteString is immutable, so a
    // resolved mapping never becomes wrong. Reads are the hot path; the write happens only when a
    // lookup misses, which is once per fragment crossed rather than once per byte.
    //
    // The end offset is not stored; it is recomputed as start + fragment.length, a cheap array read.
    @volatile private[this] var fragmentHint: Long = ByteStrings.NoHint

    private[pekko] override def byteAtUnchecked(offset: Int): Byte = {
      val hint = fragmentHint // single read: index and start below come from the same write
      val hintIdx = (hint >>> 32).toInt
      val hintStart = hint.toInt
      if (hintIdx >= 0) {
        val frag = bytestrings(hintIdx)
        if (offset >= hintStart && offset - hintStart < frag.length)
          return frag.byteAtUnchecked(offset - hintStart)
      }
      val located = resolveFragment(offset, hintIdx, hintStart)
      bytestrings((located >>> 32).toInt).byteAtUnchecked(offset - located.toInt)
    }

    /**
     * Locates the fragment containing `offset`, consulting and updating the hint. Returns the
     * fragment index in the high 32 bits and its start offset in the low 32, in the same packing
     * the hint uses. `offset` must be within this ByteString.
     */
    private def locateFragment(offset: Int): Long = {
      val hint = fragmentHint // single read: index and start below come from the same write
      val hintIdx = (hint >>> 32).toInt
      val hintStart = hint.toInt
      if (hintIdx >= 0 && offset >= hintStart && offset - hintStart < bytestrings(hintIdx).length) hint
      else resolveFragment(offset, hintIdx, hintStart)
    }

    /**
     * Scans for the fragment containing `offset` and records it as the hint. `hintIdx` and
     * `hintStart` are a previously read hint that missed, used to resume the scan from that
     * fragment -- forward or backward, whichever side of it `offset` is on -- rather than
     * from the start.
     */
    private def resolveFragment(offset: Int, hintIdx: Int, hintStart: Int): Long = {
      var pos = 0
      var seen = 0
      if (hintIdx >= 0) {
        if (offset < hintStart) {
          // Moving backward before the remembered fragment: walk back from it, keeping `seen` at the
          // start of fragment `pos`. The hint pair is atomic (see above), so `seen` is a real
          // fragment start; fragment 0 starts at 0 and `offset >= 0`, so the walk stops at fragment
          // 0 at the latest. At most `hintIdx` steps -- the same O(fragments) bound per call as the
          // from-zero scan it replaces, but not always fewer steps than it, since a far-end hint
          // with a near-zero offset walks the whole way back. That case is random access, which
          // neither strategy serves; backward sequential access, the case this is for, costs one
          // step. Hence no distance heuristic.
          pos = hintIdx
          seen = hintStart
          while (offset < seen) {
            pos -= 1
            seen -= bytestrings(pos).length
          }
          val located = (pos.toLong << 32) | (seen.toLong & 0xFFFFFFFFL)
          fragmentHint = located
          return located
        } else {
          val hintEnd = hintStart + bytestrings(hintIdx).length
          if (offset >= hintEnd && hintIdx + 1 < bytestrings.length) {
            // moving forward past the remembered fragment: resume the scan from it
            pos = hintIdx + 1
            seen = hintEnd
          }
        }
      }
      var frag = bytestrings(pos)
      while (offset >= seen + frag.length) {
        seen += frag.length
        pos += 1
        frag = bytestrings(pos)
      }
      val located = (pos.toLong << 32) | (seen.toLong & 0xFFFFFFFFL)
      fragmentHint = located
      located
    }

    private[pekko] override def compareBytesTo(that: ByteString, thatOffset: Int): Boolean =
      that match {
        case bss: ByteStrings if thatOffset == 0 =>
          // both sides fragmented: walk them with independent cursors so neither side has to
          // re-locate a fragment by scanning from the start
          compareFragmented(bss)
        case _ =>
          var offset = thatOffset
          var i = 0
          while (i < bytestrings.length) {
            val frag = bytestrings(i)
            if (!frag.compareBytesTo(that, offset)) return false
            offset += frag.length
            i += 1
          }
          true
      }

    /** Compares `this` against a prefix of `that` (`this.length <= that.length`) in a single pass over both. */
    private def compareFragmented(that: ByteStrings): Boolean = {
      val mine = this.bytestrings
      val theirs = that.bytestrings
      var i = 0
      var j = 0
      var iOff = 0
      var jOff = 0
      while (i < mine.length) {
        val a = mine(i)
        val b = theirs(j)
        val toCmp = math.min(a.length - iOff, b.length - jOff)
        if (!a.matchesFragmentAt(iOff, b, jOff, toCmp)) return false
        iOff += toCmp
        jOff += toCmp
        if (iOff == a.length) { i += 1; iOff = 0 }
        if (jOff == b.length) { j += 1; jOff = 0 }
      }
      true
    }

    /**
     * Compares against `needle` by walking the fragments covering
     * `[haystackOffset, haystackOffset + len)`, so each contiguous run uses the fragment's own
     * SWAR-based `matchesAt` instead of the inherited per-byte fallback.
     */
    private[pekko] override def matchesAt(
        haystackOffset: Int, needle: Array[Byte], needleOffset: Int, len: Int): Boolean = {
      if (len == 0) return true
      val firstFrag = bytestrings(0)
      var fragIdx = 0
      var fragOffset = haystackOffset
      if (haystackOffset >= firstFrag.length) {
        val located = locateFragment(haystackOffset)
        fragIdx = (located >>> 32).toInt
        fragOffset = haystackOffset - located.toInt
      }
      var nIdx = needleOffset
      val end = needleOffset + len
      while (nIdx < end) {
        val frag = bytestrings(fragIdx)
        val toCmp = math.min(end - nIdx, frag.length - fragOffset)
        if (!frag.matchesAt(fragOffset, needle, nIdx, toCmp)) return false
        nIdx += toCmp
        fragIdx += 1
        fragOffset = 0
      }
      true
    }

    /** Avoid `iterator` in performance sensitive code, call ops directly on ByteString instead */
    override def iterator: ByteIterator.MultiByteArrayIterator =
      ByteIterator.MultiByteArrayIterator(bytestrings.iterator.map(_.iterator).toList)

    def ++(that: ByteString): ByteString = {
      if (that.isEmpty) this
      else if (this.isEmpty) that
      else
        that match {
          case b: ByteString1C => ByteStrings(this, b.toByteString1)
          case b: ByteString1  => ByteStrings(this, b)
          case bs: ByteString2 => ByteStrings(this, bs)
          case bs: ByteStrings => ByteStrings(this, bs)
        }
    }

    private[pekko] def byteStringCompanion = ByteStrings

    def isCompact: Boolean = if (bytestrings.length == 1) bytestrings.head.isCompact else false

    override def copyToBuffer(buffer: ByteBuffer): Int =
      copyToBuffer(buffer, offset = 0)

    override def copyToBuffer(buffer: ByteBuffer, offset: Int): Int = {
      var remainingOffset = math.max(offset, 0)
      var written = 0
      var i = 0
      val count = bytestrings.length

      while (i < count && buffer.hasRemaining) {
        val fragment = bytestrings(i)
        val fragmentLength = fragment.length
        if (remainingOffset >= fragmentLength) {
          remainingOffset -= fragmentLength
        } else {
          written += fragment.writeToBuffer(buffer, remainingOffset)
          remainingOffset = 0
        }
        i += 1
      }

      written
    }

    def compact: CompactByteString = {
      if (isCompact) bytestrings.head.compact
      else {
        val ar = new Array[Byte](length)
        var pos = 0
        bytestrings.foreach { b =>
          b.copyToArray(ar, pos, b.length)
          pos += b.length
        }
        ByteString1C(ar)
      }
    }

    def asByteBuffer: ByteBuffer = compact.asByteBuffer

    def asByteBuffers: scala.collection.immutable.Iterable[ByteBuffer] = bytestrings.map { _.asByteBuffer }

    private[pekko] override def asByteBuffersUnsafe: immutable.Iterable[ByteBuffer] =
      bytestrings.collect { case fragment if fragment.nonEmpty => fragment.byteBufferUnsafe }

    override def asInputStream: InputStream =
      new SequenceInputStream(bytestrings.iterator.map(_.asInputStream).asJavaEnumeration)

    def decodeString(charset: String): String = compact.decodeString(charset)

    def decodeString(charset: Charset): String = compact.decodeString(charset)

    override def decodeBase64: ByteString = compact.decodeBase64

    override def encodeBase64: ByteString = compact.encodeBase64

    private[pekko] def writeToOutputStream(os: ObjectOutputStream): Unit = {
      os.writeInt(bytestrings.length)
      bytestrings.foreach(_.writeToOutputStream(os))
    }

    override def take(n: Int): ByteString =
      if (n <= 0) ByteString.empty
      else if (n >= length) this
      else take0(n)

    private[pekko] def take0(n: Int): ByteString = {
      @tailrec def go(last: Int, restToTake: Int): (Int, Int) = {
        val bs = bytestrings(last)
        if (bs.length > restToTake) (last, restToTake)
        else go(last + 1, restToTake - bs.length)
      }

      val (last, restToTake) = go(0, n)

      if (last == 0) bytestrings(last).take(restToTake)
      else if (restToTake == 0) new ByteStrings(bytestrings.take(last), n)
      else new ByteStrings(bytestrings.take(last) :+ bytestrings(last).take1(restToTake), n)
    }

    override def dropRight(n: Int): ByteString =
      if (0 < n && n < length) dropRight0(n)
      else if (n >= length) ByteString.empty
      else this

    private def dropRight0(n: Int): ByteString = {
      val byteStringsSize = bytestrings.length
      @tailrec def dropRightWithFullDropsAndRemainig(fullDrops: Int, remainingToDrop: Int): ByteString = {
        val bs = bytestrings(byteStringsSize - fullDrops - 1)
        if (bs.length > remainingToDrop) {
          if (fullDrops == byteStringsSize - 1)
            bytestrings(0).dropRight(remainingToDrop)
          else if (remainingToDrop == 0)
            new ByteStrings(bytestrings.dropRight(fullDrops), length - n)
          else
            new ByteStrings(
              bytestrings.dropRight(fullDrops + 1) :+ bytestrings(byteStringsSize - fullDrops - 1)
                .dropRight1(remainingToDrop),
              length - n)
        } else {
          dropRightWithFullDropsAndRemainig(fullDrops + 1, remainingToDrop - bs.length)
        }
      }

      dropRightWithFullDropsAndRemainig(0, n)
    }

    override def slice(from: Int, until: Int): ByteString = {
      val lo = math.max(from, 0)
      val hi = math.min(until, length)
      if (lo >= hi) ByteString.empty
      else if (lo == 0 && hi == length) this
      else {
        // locate start fragment
        var fragIdx = 0
        var fragOff = lo
        while (fragOff >= bytestrings(fragIdx).length) {
          fragOff -= bytestrings(fragIdx).length
          fragIdx += 1
        }
        val builder = new VectorBuilder[ByteString1]
        var remaining = hi - lo
        var firstOff = fragOff
        while (remaining > 0) {
          val frag = bytestrings(fragIdx)
          val take = math.min(remaining, frag.length - firstOff)
          builder += (if (firstOff == 0 && take == frag.length) frag
                      else frag.drop1(firstOff).take1(take))
          remaining -= take
          fragIdx += 1
          firstOff = 0
        }
        ByteStrings(builder.result(), hi - lo)
      }
    }

    override def drop(n: Int): ByteString =
      if (n <= 0) this
      else if (n >= length) ByteString.empty
      else drop0(n)

    private def drop0(n: Int): ByteString = {
      // impl note: could be optimised a bit by using VectorIterator instead,
      //            however then we're forced to call .toVector which halves performance
      //            We can work around that, as there's a Scala private method "remainingVector" which is fast,
      //            but let's not go into calling private APIs here just yet.
      @tailrec def findSplit(fullDrops: Int, remainingToDrop: Int): (Int, Int) = {
        val bs = bytestrings(fullDrops)
        if (bs.length > remainingToDrop) (fullDrops, remainingToDrop)
        else findSplit(fullDrops + 1, remainingToDrop - bs.length)
      }

      val (fullDrops, remainingToDrop) = findSplit(0, n)

      if (remainingToDrop == 0)
        new ByteStrings(bytestrings.drop(fullDrops), length - n)
      else if (fullDrops == bytestrings.length - 1)
        bytestrings(fullDrops).drop(remainingToDrop)
      else
        new ByteStrings(bytestrings(fullDrops).drop1(remainingToDrop) +: bytestrings.drop(fullDrops + 1), length - n)
    }

    override def indexOf[B >: Byte](elem: B, from: Int): Int = elem match {
      case byte: Byte => indexOf(byte, from)
      case _          =>
        val start = math.max(from, 0)
        if (start >= length) -1
        else {
          val firstFrag = bytestrings(0)
          val firstLen = firstFrag.length
          var fragIdx = 0
          var bytesPassed = 0
          var relativeIndex = start
          if (start < firstLen) {
            val sub = firstFrag.indexOf(elem, start)
            if (sub >= 0) return sub
            fragIdx = 1
            bytesPassed = firstLen
            relativeIndex = 0
          } else {
            val located = locateFragment(start)
            fragIdx = (located >>> 32).toInt
            bytesPassed = located.toInt
            relativeIndex = start - bytesPassed
          }
          val numFrags = bytestrings.length
          while (fragIdx < numFrags) {
            val bs = bytestrings(fragIdx)
            val subIndexOf = bs.indexOf(elem, relativeIndex)
            if (subIndexOf >= 0) return subIndexOf + bytesPassed
            bytesPassed += bs.length
            fragIdx += 1
            relativeIndex = 0
          }
          -1
        }
    }

    override def indexOf(elem: Byte, from: Int): Int = {
      val start = math.max(from, 0)
      if (start >= length) return -1
      val firstFrag = bytestrings(0)
      val firstLen = firstFrag.length
      var fragIdx = 0
      var bytesPassed = 0
      var relativeIndex = start
      if (start < firstLen) {
        val sub = firstFrag.indexOf(elem, start)
        if (sub >= 0) return sub
        fragIdx = 1
        bytesPassed = firstLen
        relativeIndex = 0
      } else {
        val located = locateFragment(start)
        fragIdx = (located >>> 32).toInt
        bytesPassed = located.toInt
        relativeIndex = start - bytesPassed
      }
      val numFrags = bytestrings.length
      while (fragIdx < numFrags) {
        val bs = bytestrings(fragIdx)
        val subIndexOf = bs.indexOf(elem, relativeIndex)
        if (subIndexOf >= 0) return subIndexOf + bytesPassed
        bytesPassed += bs.length
        fragIdx += 1
        relativeIndex = 0
      }
      -1
    }

    override def indexOf(elem: Byte, from: Int, to: Int): Int = {
      val start = math.max(from, 0)
      val end = math.min(to, length)
      if (start >= end) return -1
      val firstFrag = bytestrings(0)
      val firstLen = firstFrag.length
      var fragIdx = 0
      var bytesPassed = 0
      var relativeIndex = start
      if (start < firstLen) {
        val sub = firstFrag.indexOf(elem, start, end)
        if (sub >= 0) return sub
        fragIdx = 1
        bytesPassed = firstLen
        relativeIndex = 0
      } else {
        val located = locateFragment(start)
        fragIdx = (located >>> 32).toInt
        bytesPassed = located.toInt
        relativeIndex = start - bytesPassed
      }
      val numFrags = bytestrings.length
      while (fragIdx < numFrags && bytesPassed < end) {
        val bs = bytestrings(fragIdx)
        val subIndexOf = bs.indexOf(elem, relativeIndex, end - bytesPassed)
        if (subIndexOf >= 0) return subIndexOf + bytesPassed
        bytesPassed += bs.length
        fragIdx += 1
        relativeIndex = 0
      }
      -1
    }

    private[pekko] override def indexOfFirstAndLast(
        firstByte: Byte,
        lastByte: Byte,
        lastOffset: Int,
        from: Int,
        to: Int): Int = {
      if (lastOffset <= 0) return -1
      val start = math.max(from, 0)
      val end = math.min(to, length - lastOffset)
      if (start >= end) return -1
      val firstFrag = bytestrings(0)
      var fragIdx = 0
      var fragStart = 0
      if (start >= firstFrag.length) {
        val located = locateFragment(start)
        fragIdx = (located >>> 32).toInt
        fragStart = located.toInt
      }
      val numFrags = bytestrings.length
      // Monotonic target cursor for cross-fragment second-byte lookups: keeps total steps O(N + numFrags)
      var targetIdx = fragIdx
      var targetStart = fragStart
      while (fragIdx < numFrags && fragStart < end) {
        val frag = bytestrings(fragIdx)
        val fragEnd = fragStart + frag.length
        val pStart = math.max(start, fragStart)
        val pEnd = math.min(end, fragEnd)
        // 1. Both bytes lie within the current fragment: run two-byte SWAR directly on `frag`
        val interiorEnd = math.min(pEnd, fragEnd - lastOffset)
        if (pStart < interiorEnd) {
          val subIdx =
            frag.indexOfFirstAndLast(firstByte, lastByte, lastOffset, pStart - fragStart, interiorEnd - fragStart)
          if (subIdx >= 0) return fragStart + subIdx
        }
        // 2. First byte lies in `frag`, second byte lies in a subsequent fragment
        var p = math.max(pStart, fragEnd - lastOffset)
        if (p < pEnd) {
          if (targetIdx <= fragIdx) {
            targetIdx = fragIdx + 1
            targetStart = fragEnd
          }
          if (pEnd - p >= java.lang.Long.BYTES) {
            var localP = p - fragStart
            val localEnd = pEnd - fragStart
            while (localP < localEnd) {
              val hitLocal = frag.indexOf(firstByte, localP, localEnd)
              if (hitLocal == -1) {
                localP = localEnd
              } else {
                val hitGlobal = fragStart + hitLocal
                val secondPos = hitGlobal + lastOffset
                while (secondPos >= targetStart + bytestrings(targetIdx).length) {
                  targetStart += bytestrings(targetIdx).length
                  targetIdx += 1
                }
                if (bytestrings(targetIdx).byteAtUnchecked(secondPos - targetStart) == lastByte) return hitGlobal
                localP = hitLocal + 1
              }
            }
          } else {
            while (p < pEnd) {
              if (frag.byteAtUnchecked(p - fragStart) == firstByte) {
                val secondPos = p + lastOffset
                while (secondPos >= targetStart + bytestrings(targetIdx).length) {
                  targetStart += bytestrings(targetIdx).length
                  targetIdx += 1
                }
                if (bytestrings(targetIdx).byteAtUnchecked(secondPos - targetStart) == lastByte) return p
              }
              p += 1
            }
          }
        }
        fragStart = fragEnd
        fragIdx += 1
      }
      -1
    }

    override def lastIndexOf[B >: Byte](elem: B, end: Int): Int = {
      if (end < 0) -1
      else {
        val byteStringsLast = bytestrings.size - 1

        @tailrec
        def find(bsIdx: Int, relativeIndex: Int, len: Int): Int = {
          if (bsIdx < 0) -1
          else {
            val bs = bytestrings(bsIdx)
            val bsStartIndex = len - bs.length

            if (relativeIndex < bsStartIndex || bs.isEmpty) {
              if (bsIdx == 0) -1
              else find(bsIdx - 1, relativeIndex, bsStartIndex)
            } else {
              val subIndexOf = bs.lastIndexOf(elem, relativeIndex - bsStartIndex)
              if (subIndexOf < 0) {
                if (bsIdx == 0) -1
                else find(bsIdx - 1, relativeIndex, bsStartIndex)
              } else subIndexOf + bsStartIndex
            }
          }
        }

        find(byteStringsLast, math.min(end, length - 1), length)
      }
    }

    override def lastIndexOf(elem: Byte, end: Int): Int = {
      if (end < 0) -1
      else {
        val byteStringsLast = bytestrings.size - 1

        @tailrec
        def find(bsIdx: Int, relativeIndex: Int, len: Int): Int = {
          if (bsIdx < 0) -1
          else {
            val bs = bytestrings(bsIdx)
            val bsStartIndex = len - bs.length

            if (relativeIndex < bsStartIndex || bs.isEmpty) {
              if (bsIdx == 0) -1
              else find(bsIdx - 1, relativeIndex, bsStartIndex)
            } else {
              val subIndexOf = bs.lastIndexOf(elem, relativeIndex - bsStartIndex)
              if (subIndexOf < 0) {
                if (bsIdx == 0) -1
                else find(bsIdx - 1, relativeIndex, bsStartIndex)
              } else subIndexOf + bsStartIndex
            }
          }
        }

        find(byteStringsLast, math.min(end, length - 1), length)
      }
    }

    override def startsWith(bytes: Array[Byte], offset: Int): Boolean = {
      val needleLen = bytes.length
      val from = math.max(offset, 0)
      if (length - from < needleLen) return false
      if (needleLen == 0) return true
      // Locate the fragment that contains position `from`
      var fragIdx = 0
      var fragOffset = from
      while (fragIdx < bytestrings.length && fragOffset >= bytestrings(fragIdx).length) {
        fragOffset -= bytestrings(fragIdx).length
        fragIdx += 1
      }
      // Compare needle against consecutive fragments without compacting
      var nIdx = 0
      while (nIdx < needleLen) {
        val frag = bytestrings(fragIdx)
        val toCmp = math.min(needleLen - nIdx, frag.length - fragOffset)
        if (!frag.matchesAt(fragOffset, bytes, nIdx, toCmp)) return false
        nIdx += toCmp
        fragIdx += 1
        fragOffset = 0
      }
      true
    }

    override def endsWith(bytes: Array[Byte]): Boolean = {
      val needleLen = bytes.length
      if (length < needleLen) return false
      if (needleLen == 0) return true
      // Locate the fragment containing `length - needleLen` by walking backward from the last
      // fragment, so only the suffix fragments are touched (O(suffix fragments), not O(all fragments)).
      var fragIdx = bytestrings.length - 1
      var bytesFromTail = needleLen
      while (fragIdx > 0 && bytesFromTail > bytestrings(fragIdx).length) {
        bytesFromTail -= bytestrings(fragIdx).length
        fragIdx -= 1
      }
      var fragOffset = bytestrings(fragIdx).length - bytesFromTail
      // Compare needle against consecutive fragments without compacting
      var nIdx = 0
      while (nIdx < needleLen) {
        val frag = bytestrings(fragIdx)
        val toCmp = math.min(needleLen - nIdx, frag.length - fragOffset)
        if (!frag.matchesAt(fragOffset, bytes, nIdx, toCmp)) return false
        nIdx += toCmp
        fragIdx += 1
        fragOffset = 0
      }
      true
    }

    override def foreach[@specialized U](f: Byte => U): Unit =
      bytestrings.foreach(_.foreach(f))

    override def map[A](f: Byte => Byte): ByteString = {
      val result = new Array[Byte](length)
      var pos = 0
      bytestrings.foreach { bs =>
        var i = 0
        while (i < bs.length) {
          result(pos) = f(bs.byteAtUnchecked(i))
          pos += 1
          i += 1
        }
      }
      ByteString1C(result)
    }

    override def copyToArray(srcOffset: Int, dest: Array[Byte], destOffset: Int, len: Int): Int = {
      val toCopy = copyableBytes(srcOffset, dest.length, destOffset, len)
      if (toCopy <= 0) 0
      else {
        // Locate the fragment holding srcOffset through the same hint byteAtUnchecked uses, so a
        // caller walking forward through a rope does not rescan the fragment vector on every call,
        // then copy whole runs out of consecutive fragments. Indexing rather than iterating keeps
        // this allocation free.
        val located = locateFragment(srcOffset)
        var fragIdx = (located >>> 32).toInt
        var fragOffset = srcOffset - located.toInt
        var copied = 0
        while (copied < toCopy) {
          val frag = bytestrings(fragIdx)
          val fromFrag = math.min(toCopy - copied, frag.length - fragOffset)
          frag.copyToArray(fragOffset, dest, destOffset + copied, fromFrag)
          copied += fromFrag
          fragIdx += 1
          fragOffset = 0
        }
        toCopy
      }
    }

    private[pekko] override def decodeStringUnchecked(charset: Charset, offset: Int, len: Int): String = {
      // A range lying inside a single fragment -- the common case when a caller decodes a small
      // field out of a large rope -- decodes straight from that fragment's backing array, with no
      // intermediate array. Ranges spanning fragments fall back to gathering the bytes first.
      val located = locateFragment(offset)
      val frag = bytestrings((located >>> 32).toInt)
      val fragOffset = offset - located.toInt
      if (len <= frag.length - fragOffset) frag.decodeStringUnchecked(charset, fragOffset, len)
      else super.decodeStringUnchecked(charset, offset, len)
    }

    override def copyToArray[B >: Byte](dest: Array[B], start: Int, len: Int): Int = {
      if (bytestrings.size == 1) bytestrings.head.copyToArray(dest, start, len)
      else {
        // min of the bytes available to copy, bytes there is room for in dest and the requested number of bytes
        val totalToCopy = math.max(0, math.min(math.min(len, length), dest.length - start))
        if (totalToCopy > 0) {
          val bsIterator = bytestrings.iterator
          var copied = 0
          while (copied < totalToCopy) {
            val current = bsIterator.next()
            copied += current.copyToArray(dest, start + copied, totalToCopy - copied)
          }
        }
        totalToCopy
      }
    }

    protected def writeReplace(): AnyRef = new SerializationProxy(this)
  }

  @SerialVersionUID(1L)
  private class SerializationProxy(@transient private var orig: ByteString) extends Serializable {
    private def writeObject(out: ObjectOutputStream): Unit = {
      out.writeByte(orig.byteStringCompanion.SerializationIdentity)
      orig.writeToOutputStream(out)
    }

    private def readObject(in: ObjectInputStream): Unit = {
      val serializationId = in.readByte()

      orig = Companion(from = serializationId).readFromInputStream(in)
    }

    private def readResolve(): AnyRef = orig
  }

  private[pekko] object Companion {
    private val companionMap = Seq(ByteString1, ByteString1C, ByteStrings, ByteString2)
      .map(x => x.SerializationIdentity -> x)
      .toMap
      .withDefault(x => throw new IllegalArgumentException("Invalid serialization id " + x))

    def apply(from: Byte): Companion = companionMap(from)
  }

  private[pekko] sealed trait Companion {
    def SerializationIdentity: Byte
    def readFromInputStream(is: ObjectInputStream): ByteString
  }
}

/**
 * A rope-like immutable data structure containing bytes.
 * The goal of this structure is to reduce copying of arrays
 * when concatenating and slicing sequences of bytes,
 * and also providing a thread safe way of working with bytes.
 *
 * TODO: Add performance characteristics
 *
 * Not for user extension
 */
@DoNotInherit sealed abstract class ByteString
    extends IndexedSeq[Byte]
    with IndexedSeqOps[Byte, IndexedSeq, ByteString]
    with StrictOptimizedSeqOps[Byte, IndexedSeq, ByteString] {

  override protected def fromSpecific(coll: IterableOnce[Byte]): ByteString = ByteString(coll)
  override protected def newSpecificBuilder: mutable.Builder[Byte, ByteString] = ByteString.newBuilder
  override def empty: ByteString = ByteString.empty

  def apply(idx: Int): Byte
  private[pekko] def byteStringCompanion: ByteString.Companion
  // override so that toString will also be `ByteString(...)` for the concrete subclasses
  // of ByteString which changed for Scala 2.12, see https://github.com/akka/akka/issues/21774
  override final def className: String = "ByteString"

  override def isEmpty: Boolean = length == 0

  // Cache the hash code since ByteString is immutable
  override lazy val hashCode: Int = super.hashCode()

  /**
   * Compares this ByteString to another for equality.
   *
   * The inherited `Seq` implementation compares element by element through `iterator`, boxing
   * every `Byte`. This override compares the underlying byte arrays directly, reusing the
   * SWAR-based [[matchesAt]] so that fragmented ByteStrings are compared without being compacted.
   *
   * Equality with other `Seq[Byte]` implementations is preserved by falling back to the inherited
   * implementation for non-ByteString arguments.
   */
  override def equals(other: Any): Boolean = other match {
    case that: ByteString => (this eq that) || (this.length == that.length && sameBytesAs(that))
    case _                => super.equals(other)
  }

  /**
   * INTERNAL API: compares the bytes of two ByteStrings already known to have the same length.
   *
   * Drives the comparison from whichever side is a single compacted array so [[matchesAt]] can
   * compare 8 bytes at a time; otherwise delegates to [[compareBytesTo]], which walks fragments
   * in place rather than compacting either side.
   */
  private def sameBytesAs(that: ByteString): Boolean =
    if (length == 0) true
    else
      that match {
        case b: ByteString.ByteString1C => this.matchesAt(0, b.toArrayUnsafe(), 0, length)
        case _                          =>
          this match {
            case b: ByteString.ByteString1C => that.matchesAt(0, b.toArrayUnsafe(), 0, length)
            case _                          => that.compareBytesTo(this, 0)
          }
      }

  /**
   * INTERNAL API: compares all `length` bytes of this ByteString against `that` starting at
   * `thatOffset`. Overridden by the concrete layouts so each contiguous run is compared with
   * [[matchesAt]] instead of byte by byte.
   */
  private[pekko] def compareBytesTo(that: ByteString, thatOffset: Int): Boolean = {
    var i = 0
    while (i < length) {
      if (byteAtUnchecked(i) != that.byteAtUnchecked(thatOffset + i)) return false
      i += 1
    }
    true
  }

  // override protected[this] def newBuilder: ByteStringBuilder = ByteString.newBuilder

  // *must* be overridden by derived classes. This construction is necessary
  // to specialize the return type, as the method is already implemented in
  // a parent trait.
  //
  // Avoid `iterator` in performance sensitive code, call ops directly on ByteString instead
  override def iterator: ByteIterator =
    throw new UnsupportedOperationException("Method iterator is not implemented in ByteString")

  override def head: Byte = apply(0)
  override def tail: ByteString = drop(1)
  override def last: Byte = apply(length - 1)
  override def init: ByteString = dropRight(1)

  // *must* be overridden by derived classes.
  override def take(n: Int): ByteString =
    throw new UnsupportedOperationException("Method take is not implemented in ByteString")
  override def takeRight(n: Int): ByteString =
    if (n <= 0) ByteString.empty // length - n could overflow
    else slice(length - n, length)

  // these methods are optimized in derived classes utilising the maximum knowledge about data layout available to them:
  // *must* be overridden by derived classes.
  override def slice(from: Int, until: Int): ByteString =
    throw new UnsupportedOperationException("Method slice is not implemented in ByteString")

  // *must* be overridden by derived classes.
  override def drop(n: Int): ByteString =
    throw new UnsupportedOperationException("Method drop is not implemented in ByteString")

  // *must* be overridden by derived classes.
  override def dropRight(n: Int): ByteString =
    throw new UnsupportedOperationException("Method dropRight is not implemented in ByteString")

  override def takeWhile(p: Byte => Boolean): ByteString = iterator.takeWhile(p).toByteString
  override def dropWhile(p: Byte => Boolean): ByteString = iterator.dropWhile(p).toByteString
  override def span(p: Byte => Boolean): (ByteString, ByteString) = {
    val (a, b) = iterator.span(p)
    (a.toByteString, b.toByteString)
  }

  override def splitAt(n: Int): (ByteString, ByteString) = (take(n), drop(n))

  override def indexWhere(p: Byte => Boolean, from: Int): Int = iterator.indexWhere(p, from)

  // optimized in subclasses
  override def indexOf[B >: Byte](elem: B, from: Int): Int = super.indexOf(elem, from)

  /**
   * Finds index of first occurrence of some byte in this ByteString after or at some start index.
   * This overload allows you to specify an end index (exclusive).
   *
   *  @param   elem   the element value to search for.
   *  @param   from   the start index
   *  @param   to     the end index (exclusive)
   *  @return  the index `>= from` and `< to` of the first element of this ByteString that is equal (as determined by `==`)
   *           to `elem`, or `-1`, if none exists.
   *  @since 1.3.0
   */
  def indexOf(elem: Byte, from: Int, to: Int): Int

  // optimized version of indexOf for bytes, optimized in subclasses
  /**
   * Finds index of first occurrence of some byte in this ByteString after or at some start index.
   *
   * Similar to Seq's indexOf, but it avoids boxing if the value is already a byte.
   *
   *  @param   elem   the element value to search for.
   *  @param   from   the start index
   *  @return  the index `>= from` of the first element of this ByteString that is equal (as determined by `==`)
   *           to `elem`, or `-1`, if none exists.
   *  @since 1.1.0
   */
  def indexOf(elem: Byte, from: Int): Int = indexOf[Byte](elem, from)

  /**
   * Finds index of first occurrence of some byte in this ByteString.
   *
   * Similar to Seq's indexOf, but it avoids boxing if the value is already a byte.
   *
   *  @param   elem   the element value to search for.
   *  @return  the index `>= from` of the first element of this ByteString that is equal (as determined by `==`)
   *           to `elem`, or `-1`, if none exists.
   *  @since 1.1.0
   */
  def indexOf(elem: Byte): Int = indexOf(elem, 0)

  /**
   * Finds index of last occurrence of some byte in this ByteString before or at some end index.
   *
   * Similar to `lastIndexOf`, but it avoids boxing if the value is already a byte.
   *
   *  @param   elem   the element value to search for.
   *  @param   end    the end index (inclusive)
   *  @return  the index `<= end` of the last element of this ByteString that is equal (as determined by `==`)
   *           to `elem`, or `-1`, if none exists.
   *  @since 2.0.0
   */
  def lastIndexOf(elem: Byte, end: Int): Int = lastIndexOf[Byte](elem, end)

  /**
   * Finds index of last occurrence of some byte in this ByteString.
   *
   * Similar to `lastIndexOf`, but it avoids boxing if the value is already a byte.
   *
   *  @param   elem   the element value to search for.
   *  @return  the index of the last element of this ByteString that is equal (as determined by `==`)
   *           to `elem`, or `-1`, if none exists.
   *  @since 2.0.0
   */
  def lastIndexOf(elem: Byte): Int = lastIndexOf(elem, length - 1)

  /**
   * INTERNAL API: Finds the smallest index `p` in `[max(from, 0), min(to, length - lastOffset))`
   * such that `this(p) == firstByte && this(p + lastOffset) == lastByte`, or `-1` if none exists.
   * Requires `lastOffset >= 1` (returns `-1` when `lastOffset <= 0`).
   *
   * Concrete subclasses override this with an 8-byte two-byte SWAR joint filter so callers
   * searching high-false-start multi-byte delimiters (e.g. `\r\n`, `\r\n\r\n`, `\n\n`, or
   * protocol/multipart boundaries) can opt in without adding overhead to `indexOfSlice`.
   */
  @InternalApi
  private[pekko] def indexOfFirstAndLast(
      firstByte: Byte,
      lastByte: Byte,
      lastOffset: Int,
      from: Int,
      to: Int): Int = {
    if (lastOffset <= 0) -1
    else {
      val start = math.max(from, 0)
      val end = math.min(to, length - lastOffset)
      if (start >= end) -1
      else {
        var i = start
        while (i < end) {
          if (byteAtUnchecked(i) == firstByte && byteAtUnchecked(i + lastOffset) == lastByte) return i
          i += 1
        }
        -1
      }
    }
  }

  override def indexOfSlice[B >: Byte](slice: scala.collection.Seq[B], from: Int): Int =
    slice match {
      case c: ByteString.ByteString1C => indexOfSlice(c.toArrayUnsafe(), from)
      case bs: ByteString             =>
        val sliceLength = bs.length
        if (sliceLength == 0) if (from > length) -1 else math.max(from, 0)
        else if (sliceLength > length) -1
        else {
          val headByte = bs.byteAtUnchecked(0)
          if (sliceLength == 1) indexOf(headByte, from)
          else {
            val limit = length - sliceLength + 1
            @tailrec def rec(pos: Int): Int = {
              val startPos = indexOf(headByte, pos, limit)
              if (startPos == -1) -1
              else if (bs.compareBytesTo(this, startPos)) startPos
              else rec(startPos + 1)
            }
            rec(math.max(0, from))
          }
        }
      case _ =>
        val sliceLength = slice.length
        if (sliceLength == 0) if (from > length) -1 else math.max(from, 0)
        else if (sliceLength > length) -1
        else {
          // this is only called if the first byte matches, so we can skip that check
          def check(startPos: Int): Boolean = {
            var i = startPos + 1
            var j = 1
            // Bounds are guaranteed by the indexOf call limiting the search range, so startPos + sliceLength <= length.
            while (j < sliceLength) {
              if (byteAtUnchecked(i) != slice(j)) return false
              i += 1
              j += 1
            }
            true
          }
          slice.head match {
            case headByte: Byte =>
              val limit = length - sliceLength + 1
              @tailrec def rec(pos: Int): Int = {
                val startPos = indexOf(headByte, pos, limit)
                if (startPos == -1) -1
                else if (check(startPos)) startPos
                else rec(startPos + 1)
              }
              if (sliceLength == 1) indexOf(headByte, from)
              else rec(math.max(0, from))
            case headElem =>
              // Non-Byte head: use generic indexOf which handles any B >: Byte via equality
              @tailrec def rec(pos: Int): Int = {
                val startPos = indexOf(headElem, pos)
                if (startPos == -1 || startPos > length - sliceLength) -1
                else if (check(startPos)) startPos
                else rec(startPos + 1)
              }
              if (sliceLength == 1) indexOf(headElem, math.max(0, from))
              else rec(math.max(0, from))
          }
        }
    }

  /**
   * Finds index of first occurrence of some slice in this ByteString.
   *
   * @param   slice   the slice to search for.
   * @param   from    the start index
   * @return  the index greater than or equal to `from` of the first element of this
   *          ByteString that starts a slice equal (as determined by `==`)
   *          to `slice`, or `-1`, if none exists.
   * @since 2.0.0
   */
  def indexOfSlice(slice: Array[Byte], from: Int): Int = {
    val sliceLength = slice.length
    if (sliceLength == 0) if (from > length) -1 else math.max(from, 0)
    else if (sliceLength > length) -1
    else {
      val headByte = slice(0)
      if (sliceLength == 1) indexOf(headByte, from)
      else {
        val limit = length - sliceLength + 1
        @tailrec def rec(pos: Int): Int = {
          val startPos = indexOf(headByte, pos, limit)
          if (startPos == -1) -1
          else if (matchesAt(startPos + 1, slice, 1, sliceLength - 1)) startPos
          else rec(startPos + 1)
        }
        rec(math.max(0, from))
      }
    }
  }

  /**
   * Finds index of first occurrence of some slice in this ByteString.
   *
   * @param   slice   the slice to search for.
   * @return  the index of the first element of this
   *          ByteString that starts a slice equal (as determined by `==`)
   *          to `slice`, or `-1`, if none exists.
   * @since 2.0.0
   */
  def indexOfSlice(slice: Array[Byte]): Int = indexOfSlice(slice, 0)

  override def lastIndexOfSlice[B >: Byte](slice: scala.collection.Seq[B], end: Int): Int = {
    slice match {
      case byteString: ByteString =>
        // check the length first so that an oversized fragmented slice is not copied for nothing
        if (byteString.length > length) -1
        else lastIndexOfSlice(byteString.toArrayUnsafe(), end)
      case _ => lastIndexOfSliceGeneric(slice, end)
    }
  }

  private def lastIndexOfSliceGeneric[B >: Byte](slice: scala.collection.Seq[B], end: Int): Int = {
    val sliceLength = slice.length
    if (sliceLength == 0) if (end < 0) -1 else math.min(end, length)
    else if (sliceLength > length) -1
    else {
      // Check all bytes of the slice except the last one (which was matched by lastIndexOf)
      def check(startPos: Int): Boolean = {
        var i = startPos
        var j = 0
        while (j < sliceLength - 1) {
          // let's trust the calling code has ensured that we have enough bytes in this ByteString
          if (apply(i) != slice(j)) return false
          i += 1
          j += 1
        }
        true
      }
      // Cap end to the max valid slice start position to avoid Int overflow when end is very large
      val effectiveEnd = math.min(end, length - sliceLength)
      val maxEndPos = effectiveEnd + sliceLength - 1
      slice(sliceLength - 1) match {
        case tailByte: Byte =>
          @tailrec def rec(currEnd: Int): Int = {
            val endPos = lastIndexOf(tailByte, currEnd)
            if (endPos < sliceLength - 1) -1
            else {
              val startPos = endPos - sliceLength + 1
              if (check(startPos)) startPos
              else rec(endPos - 1)
            }
          }
          if (sliceLength == 1) lastIndexOf(tailByte, effectiveEnd)
          else rec(maxEndPos)
        case tailElem =>
          // Non-Byte tail: use generic lastIndexOf which handles any B >: Byte via equality
          @tailrec def rec(currEnd: Int): Int = {
            val endPos = lastIndexOf(tailElem, currEnd)
            if (endPos < sliceLength - 1) -1
            else {
              val startPos = endPos - sliceLength + 1
              if (check(startPos)) startPos
              else rec(endPos - 1)
            }
          }
          if (sliceLength == 1) lastIndexOf(tailElem, effectiveEnd)
          else rec(maxEndPos)
      }
    }
  }

  /**
   * Finds index of last occurrence of some slice in this ByteString before or at some end index.
   *
   * Uses `lastIndexOf` on the last byte of the slice to efficiently find candidate positions,
   * then verifies the full slice match.
   *
   * @param   slice   the slice to search for.
   * @param   end     the end index — the largest index at which the slice may start
   * @return  the largest index `<= end` of the first element of this
   *          ByteString that starts a slice equal (as determined by `==`)
   *          to `slice`, or `-1`, if none exists.
   * @since 2.0.0
   */
  def lastIndexOfSlice(slice: Array[Byte], end: Int): Int = {
    val sliceLength = slice.length
    if (sliceLength == 0) if (end < 0) -1 else math.min(end, length)
    else if (sliceLength > length) -1
    else {
      val tailByte = slice(sliceLength - 1)
      // Cap end to the max valid slice start position to avoid Int overflow when end is very large
      val effectiveEnd = math.min(end, length - sliceLength)
      val maxEndPos = effectiveEnd + sliceLength - 1
      @tailrec def rec(currEnd: Int): Int = {
        val endPos = lastIndexOf(tailByte, currEnd)
        if (endPos < sliceLength - 1) -1
        else {
          val startPos = endPos - sliceLength + 1
          // the last byte of the slice was already matched by lastIndexOf
          if (matchesAt(startPos, slice, 0, sliceLength - 1)) startPos
          else rec(endPos - 1)
        }
      }
      if (sliceLength == 1) lastIndexOf(tailByte, effectiveEnd)
      else rec(maxEndPos)
    }
  }

  /**
   * Finds index of last occurrence of some slice in this ByteString.
   *
   * Uses `lastIndexOf` on the last byte of the slice to efficiently find candidate positions,
   * then verifies the full slice match.
   *
   * @param   slice   the slice to search for.
   * @return  the index of the last element of this
   *          ByteString that starts a slice equal (as determined by `==`)
   *          to `slice`, or `-1`, if none exists.
   * @since 2.0.0
   */
  def lastIndexOfSlice(slice: Array[Byte]): Int = lastIndexOfSlice(slice, length)

  override def contains[B >: Byte](elem: B): Boolean = indexOf(elem, 0) != -1

  /**
   * Checks if this ByteString contains a specific byte.
   * Similar to Seq's contains function, but it avoids boxing if the value is already a byte.
   * @since 2.0.0
   */
  def contains(elem: Byte): Boolean = indexOf(elem, 0) != -1

  /**
   * Tests whether this ByteString contains the given bytes as a contiguous slice.
   * Similar to Seq's containsSlice function, but it avoids wrapping the array and boxing its bytes.
   *
   * @param   slice   the slice to search for.
   * @return  true if this ByteString contains the given bytes, or if `slice` is empty
   * @since 2.1.0
   */
  def containsSlice(slice: Array[Byte]): Boolean = indexOfSlice(slice, 0) != -1

  override def startsWith[B >: Byte](iterable: scala.collection.IterableOnce[B], offset: Int): Boolean = {
    var i = math.max(offset, 0)
    val it = iterable.iterator
    while (it.hasNext) {
      if (i >= length || apply(i) != it.next()) return false
      i += 1
    }
    true
  }

  /**
   * Tests whether this ByteString starts with the given slice.
   *
   * @param bytes the slice to test
   * @param offset the offset to start testing from. A negative offset is treated as 0.
   * @return true if this ByteString starts with the given slice
   * @since 2.0.0
   */
  def startsWith(bytes: Array[Byte], offset: Int): Boolean = {
    val from = math.max(offset, 0)
    if (length - from < bytes.length) false
    else {
      var i = from
      var j = 0
      while (j < bytes.length) {
        // we know that byteString is at least as long as bytes,
        // so no need to check i < length
        if (apply(i) != bytes(j)) return false
        i += 1
        j += 1
      }
      true
    }
  }

  /**
   * Tests whether this ByteString starts with the given slice.
   *
   * @param bytes the slice to test
   * @return true if this ByteString starts with the given slice
   * @since 2.0.0
   */
  def startsWith(bytes: Array[Byte]): Boolean = startsWith(bytes, 0)

  override def endsWith[B >: Byte](iterable: scala.collection.Iterable[B]): Boolean = {
    val size = iterable.size
    if (length < size) false
    else {
      var i = length - size
      val iterator = iterable.iterator
      while (iterator.hasNext) {
        if (apply(i) != iterator.next()) return false
        i += 1
      }
      true
    }
  }

  /**
   * Tests whether this ByteString ends with the given bytes.
   *
   * @param bytes the slice to test
   * @return true if this ByteString ends with the given bytes
   * @since 2.0.0
   */
  def endsWith(bytes: Array[Byte]): Boolean = {
    if (length < bytes.length) false
    else {
      var i = length - bytes.length
      var j = 0
      while (j < bytes.length) {
        if (apply(i) != bytes(j)) return false
        i += 1
        j += 1
      }
      true
    }
  }

  /**
   * INTERNAL API: compare `len` bytes from this ByteString starting at `haystackOffset`
   * against `needle[needleOffset..needleOffset+len)`.
   * Overridden by ByteString1C and ByteString1 with SWAR-based 8-byte comparisons.
   */
  private[pekko] def matchesAt(haystackOffset: Int, needle: Array[Byte], needleOffset: Int, len: Int): Boolean = {
    var hIdx = haystackOffset
    var nIdx = needleOffset
    val end = needleOffset + len
    while (nIdx < end) {
      if (apply(hIdx) != needle(nIdx)) return false
      hIdx += 1
      nIdx += 1
    }
    true
  }

  override def grouped(size: Int): Iterator[ByteString] = {
    if (size <= 0) {
      throw new IllegalArgumentException(s"size=$size must be positive")
    }

    Iterator.iterate(this)(_.drop(size)).takeWhile(_.nonEmpty).map(_.take(size))
  }

  override def toString(): String = {
    val maxSize = 100
    if (size > maxSize)
      take(maxSize).toString + s"... and [${size - maxSize}] more"
    else
      super.toString
  }

  /**
   * Java API: copy this ByteString into a fresh byte array
   *
   * @return this ByteString copied into a byte array
   */
  @nowarn("msg=easy to mistake")
  protected[ByteString] def toArray: Array[Byte] = toArray[Byte]

  final override def toArray[B >: Byte](implicit arg0: ClassTag[B]): Array[B] = {
    // super uses byteiterator
    val array = new Array[B](size)
    copyToArray(array, 0, size)
    array
  }

  @nowarn("msg=deprecated")
  final override def copyToArray[B >: Byte](xs: Array[B], start: Int): Int = {
    // super uses byteiterator
    copyToArray(xs, start, size.min(xs.size))
  }

  // optimized in all subclasses, avoiding usage of the iterator to save allocations/transformations
  override def copyToArray[B >: Byte](xs: Array[B], start: Int, len: Int): Int =
    throw new UnsupportedOperationException("Method copyToArray is not implemented in ByteString")

  /**
   * Copies `len` bytes of this ByteString, starting at `srcOffset`, into `dest` starting at
   * `destOffset`.
   *
   * `copyToArray(dest, destOffset, len)` can only copy from the start of this ByteString, so
   * copying from an offset otherwise requires slicing first, which allocates. This overload
   * copies directly out of the backing array(s).
   *
   * Out of range values are clamped: the number of bytes copied is the largest value that fits in
   * both this ByteString from `srcOffset` and `dest` from `destOffset`, and is never negative.
   *
   * @param srcOffset  the index in this ByteString to start copying from
   * @param dest       the array to copy into
   * @param destOffset the index in `dest` to start copying to
   * @param len        the maximum number of bytes to copy
   * @return the number of bytes actually copied
   * @since 2.0.0
   */
  def copyToArray(srcOffset: Int, dest: Array[Byte], destOffset: Int, len: Int): Int = {
    val toCopy = copyableBytes(srcOffset, dest.length, destOffset, len)
    if (toCopy <= 0) 0
    else {
      var i = 0
      while (i < toCopy) {
        dest(destOffset + i) = byteAtUnchecked(srcOffset + i)
        i += 1
      }
      toCopy
    }
  }

  /**
   * INTERNAL API: the number of bytes `copyToArray(srcOffset, dest, destOffset, len)` may copy,
   * clamped to what is available in this ByteString and what fits in the destination.
   */
  private[pekko] final def copyableBytes(srcOffset: Int, destLength: Int, destOffset: Int, len: Int): Int =
    if (srcOffset < 0 || destOffset < 0 || len <= 0 || srcOffset >= length) 0
    else math.max(0, math.min(math.min(len, length - srcOffset), destLength - destOffset))

  /**
   * Unsafe API: Use only in situations you are completely confident that this is what
   * you need, and that you understand the implications documented below.
   *
   * If the ByteString is backed by a single array it is returned without any copy. If it is backed by a rope
   * of multiple ByteString instances a new array will be allocated and the contents will be copied
   * into it before returning it.
   *
   * This method of exposing the bytes of a ByteString can save one array
   * copy and allocation in the happy path scenario which can lead to better performance,
   * however it also means that one MUST NOT modify the returned array, or unexpected
   * immutable data structure contract-breaking behavior will manifest itself.
   *
   * This API is intended for users who need to pass the byte array to some other API, which will
   * only read the bytes and never mutate then. For all other intents and purposes, please use the usual
   * toArray method - which provide the immutability guarantees by copying the backing array.
   */
  def toArrayUnsafe(): Array[Byte] = toArray

  /**
   * Return the bytes in this ByteString as an InputStream.
   *
   * @return the bytes in this ByteString accessible as an InputStream
   * @see [[asByteBuffer]]
   * @since 1.1.0
   */
  def asInputStream: InputStream

  override def foreach[@specialized U](f: Byte => U): Unit = iterator.foreach(f)

  private[pekko] def writeToOutputStream(os: ObjectOutputStream): Unit

  /**
   * Efficiently concatenate another ByteString.
   */
  def ++(that: ByteString): ByteString

  /**
   * Java API: efficiently concatenate another ByteString.
   */
  def concat(that: ByteString): ByteString = this ++ that

  /**
   * Copy as many bytes as possible to a ByteBuffer, starting from it's
   * current position. This method will not overflow the buffer.
   *
   * @param buffer a ByteBuffer to copy bytes to
   * @return the number of bytes actually copied
   */
  def copyToBuffer(@nowarn("msg=never used") buffer: ByteBuffer): Int

  /**
   * Copy as many bytes as possible to a ByteBuffer, starting from a given offset within this ByteString
   * and the buffer's current position. This method will not overflow the buffer.
   *
   * @param buffer a ByteBuffer to copy bytes to
   * @param offset the offset within this ByteString to start copying from. A negative offset is treated as 0.
   * @return the number of bytes actually copied
   * @since 2.0.0
   */
  def copyToBuffer(buffer: ByteBuffer, offset: Int): Int =
    if (offset <= 0) copyToBuffer(buffer)
    else drop(offset).copyToBuffer(buffer)

  /**
   * Create a new ByteString with all contents compacted into a single,
   * full byte array.
   * If isCompact returns true, compact is an O(1) operation, but
   * might return a different object with an optimized implementation.
   */
  def compact: CompactByteString

  /**
   * Check whether this ByteString is compact in memory.
   * If the ByteString is compact, it might, however, not be represented
   * by an object that takes full advantage of that fact. Use compact to
   * get such an object.
   */
  def isCompact: Boolean

  /**
   * Returns a read-only ByteBuffer that directly wraps this ByteString
   * if it is not fragmented.
   */
  def asByteBuffer: ByteBuffer

  /**
   * Scala API: Returns an immutable Iterable of read-only ByteBuffers that directly wraps this ByteStrings
   * all fragments. Will always have at least one entry.
   */
  def asByteBuffers: immutable.Iterable[ByteBuffer]

  /**
   * INTERNAL API
   *
   * Returns array-backed ByteBuffers that wrap the non-empty fragments of this ByteString without
   * copying, for APIs that need heap buffers with an accessible array (read-only buffers have no
   * accessible array). Unlike [[asByteBuffers]] the buffers are writable and expose the backing
   * arrays, so callers must never write to them nor leak them. The bytes of each fragment are
   * between the position and the limit of its buffer. Empty for an empty ByteString.
   */
  private[pekko] def asByteBuffersUnsafe: immutable.Iterable[ByteBuffer] =
    if (isEmpty) Nil else List(ByteBuffer.wrap(toArrayUnsafe()))

  /**
   * Java API: Returns an Iterable of read-only ByteBuffers that directly wraps this ByteStrings
   * all fragments. Will always have at least one entry.
   */
  def getByteBuffers(): JIterable[ByteBuffer] = {
    asByteBuffers.asJava
  }

  /**
   * Creates a new ByteBuffer with a copy of all bytes contained in this
   * ByteString.
   */
  def toByteBuffer: ByteBuffer = ByteBuffer.wrap(toArray)

  /**
   * Decodes this ByteString as a UTF-8 encoded String.
   */
  final def utf8String: String = decodeString(StandardCharsets.UTF_8)

  /**
   * Decodes this ByteString using a charset to produce a String.
   * If you have a `Charset` instance available, use `decodeString(charset: java.nio.charset.Charset` instead.
   */
  def decodeString(charset: String): String

  /**
   * Decodes this ByteString using a charset to produce a String.
   * Avoids Charset.forName lookup in String internals, thus is preferable to `decodeString(charset: String)`.
   */
  def decodeString(charset: Charset): String

  /**
   * Decodes the bytes in `[from, until)` using the given charset.
   *
   * Equivalent to `slice(from, until).decodeString(charset)` but without allocating the
   * intermediate ByteString, which matters for parsers that repeatedly decode small ranges of a
   * larger buffer.
   *
   * The range is clamped to the bounds of this ByteString, so an empty or inverted range decodes
   * to the empty string rather than throwing.
   *
   * @param charset the charset to decode with
   * @param from    the index to start decoding at, inclusive
   * @param until   the index to stop decoding at, exclusive
   * @since 2.0.0
   */
  def decodeString(charset: Charset, from: Int, until: Int): String = {
    val start = math.max(0, from)
    val end = math.min(length, until)
    if (start >= end) ""
    else decodeStringUnchecked(charset, start, end - start)
  }

  /**
   * INTERNAL API: decode `len` bytes starting at `offset`, with the range already validated.
   * Overridden by the array-backed layouts so no intermediate ByteString or array is allocated.
   */
  private[pekko] def decodeStringUnchecked(charset: Charset, offset: Int, len: Int): String = {
    val bytes = new Array[Byte](len)
    copyToArray(offset, bytes, 0, len)
    new String(bytes, charset)
  }

  /**
   * Returns a ByteString which is the binary representation of this ByteString
   * if this ByteString is Base64-encoded.
   */
  def decodeBase64: ByteString

  /**
   * Returns a ByteString which is the Base64 representation of this ByteString
   */
  def encodeBase64: ByteString

  /**
   * map method that will automatically cast Int back into Byte.
   */
  final def mapI(f: Byte => Int): ByteString = map(f.andThen(_.toByte))

  protected final def checkReadBounds(offset: Int, size: Int): Unit =
    if (offset < 0 || offset + size > length)
      throw new IndexOutOfBoundsException(
        s"offset $offset with required size $size exceeds ByteString length $length")

  /**
   * Read a short from this ByteString at the given offset in big-endian byte order.
   *
   * @param offset the offset to read from
   * @return the short value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 2 bytes available from offset
   * @since 2.0.0
   */
  def readShortBE(offset: Int): Short = {
    checkReadBounds(offset, 2)
    readShortBEUnchecked(offset)
  }

  /**
   * Read a short from this ByteString at the given offset in little-endian byte order.
   *
   * @param offset the offset to read from
   * @return the short value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 2 bytes available from offset
   * @since 2.0.0
   */
  def readShortLE(offset: Int): Short = {
    checkReadBounds(offset, 2)
    readShortLEUnchecked(offset)
  }

  /**
   * Read an int from this ByteString at the given offset in big-endian byte order.
   *
   * @param offset the offset to read from
   * @return the int value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 4 bytes available from offset
   * @since 2.0.0
   */
  def readIntBE(offset: Int): Int = {
    checkReadBounds(offset, 4)
    readIntBEUnchecked(offset)
  }

  /**
   * Read an int from this ByteString at the given offset in little-endian byte order.
   *
   * @param offset the offset to read from
   * @return the int value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 4 bytes available from offset
   * @since 2.0.0
   */
  def readIntLE(offset: Int): Int = {
    checkReadBounds(offset, 4)
    readIntLEUnchecked(offset)
  }

  /**
   * Read a long from this ByteString at the given offset in big-endian byte order.
   *
   * @param offset the offset to read from
   * @return the long value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 8 bytes available from offset
   * @since 2.0.0
   */
  def readLongBE(offset: Int): Long = {
    checkReadBounds(offset, 8)
    readLongBEUnchecked(offset)
  }

  /**
   * Read a long from this ByteString at the given offset in little-endian byte order.
   *
   * @param offset the offset to read from
   * @return the long value
   * @throws java.lang.IndexOutOfBoundsException if the offset is negative or there are fewer than 8 bytes available from offset
   * @since 2.0.0
   */
  def readLongLE(offset: Int): Long = {
    checkReadBounds(offset, 8)
    readLongLEUnchecked(offset)
  }

  /**
   * INTERNAL API
   * Fast byte access for callers that have already checked bounds.
   */
  private[pekko] def byteAtUnchecked(offset: Int): Byte =
    apply(offset)

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readShortBEUnchecked(offset: Int): Short =
    ((apply(offset) & 0xFF) << 8 | (apply(offset + 1) & 0xFF)).toShort

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readShortLEUnchecked(offset: Int): Short =
    ((apply(offset) & 0xFF) | (apply(offset + 1) & 0xFF) << 8).toShort

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readIntBEUnchecked(offset: Int): Int =
    (apply(offset) & 0xFF) << 24 |
    (apply(offset + 1) & 0xFF) << 16 |
    (apply(offset + 2) & 0xFF) << 8 |
    (apply(offset + 3) & 0xFF)

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readIntLEUnchecked(offset: Int): Int =
    (apply(offset) & 0xFF) |
    (apply(offset + 1) & 0xFF) << 8 |
    (apply(offset + 2) & 0xFF) << 16 |
    (apply(offset + 3) & 0xFF) << 24

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readLongBEUnchecked(offset: Int): Long =
    (apply(offset).toLong & 0xFF) << 56 |
    (apply(offset + 1).toLong & 0xFF) << 48 |
    (apply(offset + 2).toLong & 0xFF) << 40 |
    (apply(offset + 3).toLong & 0xFF) << 32 |
    (apply(offset + 4).toLong & 0xFF) << 24 |
    (apply(offset + 5).toLong & 0xFF) << 16 |
    (apply(offset + 6).toLong & 0xFF) << 8 |
    (apply(offset + 7).toLong & 0xFF)

  /**
   * INTERNAL API
   * Optimized in subclasses when we have byte arrays where we can use {@link SWARUtil}
   * methods.
   */
  private[pekko] def readLongLEUnchecked(offset: Int): Long =
    (apply(offset).toLong & 0xFF) |
    (apply(offset + 1).toLong & 0xFF) << 8 |
    (apply(offset + 2).toLong & 0xFF) << 16 |
    (apply(offset + 3).toLong & 0xFF) << 24 |
    (apply(offset + 4).toLong & 0xFF) << 32 |
    (apply(offset + 5).toLong & 0xFF) << 40 |
    (apply(offset + 6).toLong & 0xFF) << 48 |
    (apply(offset + 7).toLong & 0xFF) << 56

  def map[A](f: Byte => Byte): ByteString = {
    val b = ByteString.newBuilder
    b.sizeHint(length)
    var i = 0
    while (i < length) {
      b += f(apply(i))
      i += 1
    }
    b.result()
  }
}

object CompactByteString {

  /**
   * Creates a new CompactByteString by copying a byte array.
   */
  def apply(bytes: Array[Byte]): CompactByteString =
    if (bytes.isEmpty) empty else ByteString.ByteString1C(bytes.clone)

  /**
   * Creates a new CompactByteString by copying bytes.
   */
  def apply(bytes: Byte*): CompactByteString = {
    if (bytes.isEmpty) empty
    else {
      val ar = new Array[Byte](bytes.size)
      bytes.copyToArray(ar)
      ByteString.ByteString1C(ar)
    }
  }

  /**
   * Creates a new CompactByteString by traversing bytes.
   */
  def apply(bytes: IterableOnce[Byte]): CompactByteString = {
    val iter = bytes.iterator
    if (iter.hasNext) ByteString.ByteString1C(iter.toArray) else empty
  }

  /**
   * Creates a new CompactByteString by converting from integral numbers to bytes.
   */
  def apply[T](bytes: T*)(implicit num: Integral[T]): CompactByteString = {
    if (bytes.isEmpty) empty
    else ByteString.ByteString1C(bytes.iterator.map(x => num.toInt(x).toByte).to(Array))
  }

  /**
   * Creates a new CompactByteString by copying bytes from a ByteBuffer.
   */
  def apply(bytes: ByteBuffer): CompactByteString = {
    if (bytes.remaining < 1) empty
    else {
      val ar = new Array[Byte](bytes.remaining)
      bytes.get(ar)
      ByteString.ByteString1C(ar)
    }
  }

  /**
   * Creates a new CompactByteString by encoding a String as UTF-8.
   */
  def apply(string: String): CompactByteString = apply(string, StandardCharsets.UTF_8)

  /**
   * Creates a new CompactByteString by encoding a String with a charset.
   */
  def apply(string: String, charset: String): CompactByteString =
    if (string.isEmpty) empty else ByteString.ByteString1C(string.getBytes(charset))

  /**
   * Creates a new CompactByteString by encoding a String with a charset.
   */
  def apply(string: String, charset: Charset): CompactByteString =
    if (string.isEmpty) empty else ByteString.ByteString1C(string.getBytes(charset))

  /**
   * Creates a new CompactByteString by copying length bytes starting at offset from
   * an Array.
   */
  def fromArray(array: Array[Byte], offset: Int, length: Int): CompactByteString = {
    val copyOffset = Math.max(offset, 0)
    val copyLength = Math.max(Math.min(array.length - copyOffset, length), 0)
    if (copyLength == 0) empty
    else {
      val copyArray = java.util.Arrays.copyOfRange(array, copyOffset, copyOffset + copyLength)
      ByteString.ByteString1C(copyArray)
    }
  }

  val empty: CompactByteString = ByteString.ByteString1C.empty
}

/**
 * A compact ByteString.
 *
 * The ByteString is guaranteed to be contiguous in memory and to use only
 * as much memory as required for its contents.
 *
 * Not for user extension
 */
@DoNotInherit sealed abstract class CompactByteString extends ByteString with Serializable {
  def isCompact: Boolean = true
  def compact: this.type = this
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object ByteStringBuilder {

  /** The largest array length that common JVMs can allocate. */
  private final val MaxCapacity = Int.MaxValue - 8

  /**
   * The capacity to grow a buffer to, so that it holds at least `required` bytes. The capacity is
   * doubled as a `Long`, because an `Int` overflows when more than 1 GiB is required.
   */
  def newCapacity(current: Int, required: Int): Int = {
    var capacity = if (current == 0) 16L else current * 2L
    while (capacity < required) capacity *= 2
    math.max(required.toLong, math.min(capacity, MaxCapacity.toLong)).toInt
  }
}

/**
 * A mutable builder for efficiently creating a [[org.apache.pekko.util.ByteString]].
 *
 * The created ByteString is not automatically compacted.
 */
final class ByteStringBuilder extends Builder[Byte, ByteString] {
  builder =>

  import ByteString.{ ByteString1, ByteString1C, ByteString2, ByteStrings }
  private var _length: Int = 0
  private val _builder: VectorBuilder[ByteString1] = new VectorBuilder[ByteString1]()
  private var _temp: Array[Byte] = null
  private var _tempLength: Int = 0
  private var _tempCapacity: Int = 0

  protected def fillArray(len: Int)(fill: (Array[Byte], Int) => Unit): this.type = {
    ensureTempSize(_tempLength + len)
    fill(_temp, _tempLength)
    _tempLength += len
    _length += len
    this
  }

  protected final def fillByteBuffer(len: Int, byteOrder: ByteOrder)(fill: ByteBuffer => Unit): this.type = {
    fillArray(len) {
      case (array, start) =>
        val buffer = ByteBuffer.wrap(array, start, len)
        buffer.order(byteOrder)
        fill(buffer)
    }
  }

  def length: Int = _length

  override def sizeHint(len: Int): Unit = {
    val needed = len - (_length - _tempLength)
    if (needed > _tempCapacity) resizeTemp(needed)
  }

  private def clearTemp(): Unit = {
    if (_tempLength > 0) {
      val arr = java.util.Arrays.copyOf(_temp, _tempLength)
      _builder += ByteString1(arr)
      _tempLength = 0
    }
  }

  /**
   * Like `clearTemp` but for the final flush done by `result()`, where the temporary buffer does not
   * have to be kept around for further writes. When most of the buffer holds data, it is handed over
   * to the resulting `ByteString` instead of being copied; the reference to it is dropped here so that
   * a later write to this builder allocates a fresh buffer rather than mutating the handed over bytes.
   * When only a small part of the buffer is used it is still copied, so that a small result does not
   * retain a much larger array.
   */
  private def clearTempForResult(): Unit = {
    if (_tempLength > 0) {
      if (_tempLength > (_tempCapacity >> 1)) {
        _builder += ByteString1(_temp, 0, _tempLength)
        _temp = null
        _tempCapacity = 0
      } else {
        _builder += ByteString1(java.util.Arrays.copyOf(_temp, _tempLength))
      }
      _tempLength = 0
    }
  }

  private def resizeTemp(size: Int): Unit = {
    val newtemp = if (_temp eq null) new Array[Byte](size) else java.util.Arrays.copyOf(_temp, size)
    _temp = newtemp
    _tempCapacity = _temp.length
  }

  private def shouldResizeTempFor(size: Int): Boolean = _tempCapacity < size || _tempCapacity == 0

  private def ensureTempSize(size: Int): Unit = {
    if (shouldResizeTempFor(size)) {
      resizeTemp(ByteStringBuilder.newCapacity(_tempCapacity, size))
    }
  }

  // We'd really like to have this overload to prevent boxing, but it's forbidden because sc.mutable.Growable makes
  // it final. I guess it assumes to prevent the boxing overhead by using @inline but that doesn't seem to be true.
  // def +=(elem: Byte): this.type = addOne(elem)

  override def addOne(elem: Byte): this.type = {
    ensureTempSize(_tempLength + 1)
    _temp(_tempLength) = elem
    _tempLength += 1
    _length += 1
    this
  }

  def ++=(bytes: ByteString): this.type = addAll(bytes)
  def addAll(bytes: ByteString): this.type = {
    if (bytes.nonEmpty) {
      clearTemp()
      bytes match {
        case b: ByteString1C =>
          _builder += b.toByteString1
          _length += b.length
        case b: ByteString1 =>
          _builder += b
          _length += b.length
        case b: ByteString2 =>
          b.addFragmentsTo(_builder)
          _length += b.length
        case bs: ByteStrings =>
          _builder ++= bs.bytestrings
          _length += bs.length
      }
    }
    this
  }

  override def addAll(xs: IterableOnce[Byte]): this.type = {
    xs match {
      case bs: ByteString              => addAll(bs)
      case xs: mutable.ArraySeq.ofByte =>
        if (xs.nonEmpty) putByteArrayUnsafe(xs.array.clone)
      case xs: ArraySeq.ofByte =>
        if (xs.nonEmpty) putByteArrayUnsafe(xs.unsafeArray.clone)
      case seq: (collection.IndexedSeq[Byte] @unchecked) if shouldResizeTempFor(seq.length) =>
        if (seq.nonEmpty) {
          val copied = Array.from(xs)

          clearTemp()
          _builder += ByteString.ByteString1(copied)
          _length += seq.length
        }
      case seq: (collection.IndexedSeq[Byte] @unchecked) =>
        if (seq.nonEmpty) {
          ensureTempSize(_tempLength + seq.size)
          seq.copyToArray(_temp, _tempLength)
          _tempLength += seq.length
          _length += seq.length
        }
      case _ =>
        super.addAll(xs)
    }
    this
  }

  private[pekko] def putByteArrayUnsafe(xs: Array[Byte]): this.type = {
    if (xs.length > 0) {
      clearTemp()
      _builder += ByteString1(xs)
      _length += xs.length
    }
    this
  }

  /**
   * Java API: append a ByteString to this builder.
   */
  def append(bs: ByteString): this.type = if (bs.isEmpty) this else this ++= bs

  /**
   * Add a single Byte to this builder.
   */
  def putByte(x: Byte): this.type = this += x

  /**
   * Add a single Short to this builder.
   */
  def putShort(x: Int)(implicit byteOrder: ByteOrder): this.type = {
    ensureTempSize(_tempLength + 2)
    SWARUtil.putShort(_temp, _tempLength, x, byteOrder)
    _tempLength += 2
    _length += 2
    this
  }

  /**
   * Add a single Int to this builder.
   */
  def putInt(x: Int)(implicit byteOrder: ByteOrder): this.type = {
    ensureTempSize(_tempLength + 4)
    SWARUtil.putInt(_temp, _tempLength, x, byteOrder)
    _tempLength += 4
    _length += 4
    this
  }

  /**
   * Add a single Long to this builder.
   */
  def putLong(x: Long)(implicit byteOrder: ByteOrder): this.type = {
    ensureTempSize(_tempLength + 8)
    SWARUtil.putLong(_temp, _tempLength, x, byteOrder)
    _tempLength += 8
    _length += 8
    this
  }

  /**
   * Add the `n` least significant bytes of the given Long to this builder.
   */
  def putLongPart(x: Long, n: Int)(implicit byteOrder: ByteOrder): this.type = {
    if (n < 0 || n > java.lang.Long.BYTES)
      throw new IllegalArgumentException(s"n=$n must be between 0 and ${java.lang.Long.BYTES}")
    fillArray(n) { (target, offset) =>
      if (byteOrder == ByteOrder.BIG_ENDIAN) {
        val start = n * 8 - 8
        (0 until n).foreach { i =>
          target(offset + i) = (x >>> start - 8 * i).toByte
        }
      } else if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
        (0 until n).foreach { i =>
          target(offset + i) = (x >>> 8 * i).toByte
        }
      } else throw new IllegalArgumentException("Unknown byte order " + byteOrder)
    }
  }

  /**
   * Add a single Float to this builder.
   */
  def putFloat(x: Float)(implicit byteOrder: ByteOrder): this.type =
    putInt(java.lang.Float.floatToRawIntBits(x))(byteOrder)

  /**
   * Add a single Double to this builder.
   */
  def putDouble(x: Double)(implicit byteOrder: ByteOrder): this.type =
    putLong(java.lang.Double.doubleToRawLongBits(x))(byteOrder)

  /**
   * Add a number of Bytes from an array to this builder.
   */
  def putBytes(array: Array[Byte]): this.type =
    putBytes(array, 0, array.length)

  /**
   * Add a number of Bytes from an array to this builder.
   */
  def putBytes(array: Array[Byte], start: Int, len: Int): this.type =
    fillArray(len) { case (target, targetOffset) => System.arraycopy(array, start, target, targetOffset, len) }

  /**
   * Add a number of Shorts from an array to this builder.
   */
  def putShorts(array: Array[Short])(implicit byteOrder: ByteOrder): this.type =
    putShorts(array, 0, array.length)(byteOrder)

  /**
   * Add a number of Shorts from an array to this builder.
   */
  def putShorts(array: Array[Short], start: Int, len: Int)(implicit byteOrder: ByteOrder): this.type =
    fillByteBuffer(len * 2, byteOrder) { _.asShortBuffer.put(array, start, len) }

  /**
   * Add a number of Ints from an array to this builder.
   */
  def putInts(array: Array[Int])(implicit byteOrder: ByteOrder): this.type =
    putInts(array, 0, array.length)(byteOrder)

  /**
   * Add a number of Ints from an array to this builder.
   */
  def putInts(array: Array[Int], start: Int, len: Int)(implicit byteOrder: ByteOrder): this.type =
    fillByteBuffer(len * 4, byteOrder) { _.asIntBuffer.put(array, start, len) }

  /**
   * Add a number of Longs from an array to this builder.
   */
  def putLongs(array: Array[Long])(implicit byteOrder: ByteOrder): this.type =
    putLongs(array, 0, array.length)(byteOrder)

  /**
   * Add a number of Longs from an array to this builder.
   */
  def putLongs(array: Array[Long], start: Int, len: Int)(implicit byteOrder: ByteOrder): this.type =
    fillByteBuffer(len * 8, byteOrder) { _.asLongBuffer.put(array, start, len) }

  /**
   * Add a number of Floats from an array to this builder.
   */
  def putFloats(array: Array[Float])(implicit byteOrder: ByteOrder): this.type =
    putFloats(array, 0, array.length)(byteOrder)

  /**
   * Add a number of Floats from an array to this builder.
   */
  def putFloats(array: Array[Float], start: Int, len: Int)(implicit byteOrder: ByteOrder): this.type =
    fillByteBuffer(len * 4, byteOrder) { _.asFloatBuffer.put(array, start, len) }

  /**
   * Add a number of Doubles from an array to this builder.
   */
  def putDoubles(array: Array[Double])(implicit byteOrder: ByteOrder): this.type =
    putDoubles(array, 0, array.length)(byteOrder)

  /**
   * Add a number of Doubles from an array to this builder.
   */
  def putDoubles(array: Array[Double], start: Int, len: Int)(implicit byteOrder: ByteOrder): this.type =
    fillByteBuffer(len * 8, byteOrder) { _.asDoubleBuffer.put(array, start, len) }

  def clear(): Unit = {
    _builder.clear()
    _length = 0
    _tempLength = 0
  }

  def result(): ByteString =
    if (_length == 0) ByteString.empty
    else {
      clearTempForResult()
      val bytestrings = _builder.result()
      if (bytestrings.size == 1)
        bytestrings.head
      else
        ByteStrings(bytestrings, _length)
    }

  /**
   * Directly wraps this ByteStringBuilder in an OutputStream. Write
   * operations on the stream are forwarded to the builder.
   */
  def asOutputStream: java.io.OutputStream = new java.io.OutputStream {
    def write(b: Int): Unit = builder += b.toByte

    override def write(b: Array[Byte], off: Int, len: Int): Unit = { builder.putBytes(b, off, len) }
  }

  /**
   * Tests whether this ByteStringBuilder is empty.
   */
  def isEmpty: Boolean = _length == 0

  /**
   * Tests whether this ByteStringBuilder is not empty.
   */
  def nonEmpty: Boolean = _length > 0
}
