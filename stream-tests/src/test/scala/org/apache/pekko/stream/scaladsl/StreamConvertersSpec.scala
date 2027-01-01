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

package org.apache.pekko.stream.scaladsl

import java.util
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.BiConsumer
import java.util.function.BinaryOperator
import java.util.function.Supplier
import java.util.function.ToIntFunction
import java.util.stream.BaseStream
import java.util.stream.Collector
import java.util.stream.Collector.Characteristics
import java.util.stream.Collectors
import java.util.{ Spliterator, Spliterators }

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.{ AbruptStageTerminationException, ActorAttributes, Materializer, Supervision }
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.DefaultTimeout
import pekko.util.ByteString

import org.scalatest.time.Millis
import org.scalatest.time.Span

class StreamConvertersSpec extends StreamSpec with DefaultTimeout {

  implicit val config: PatienceConfig = PatienceConfig(timeout = Span(timeout.duration.toMillis, Millis))

  "Java Stream source" must {
    import java.util.stream.{ DoubleStream, IntStream, LongStream }
    import java.util.stream.Stream

    import scala.jdk.FunctionConverters._

    def javaStreamInts =
      IntStream.iterate(1,
        { (i: Int) =>
          i + 1
        }.asJava)

    "work with Java collections" in {
      val list = new java.util.LinkedList[Integer]()
      list.add(0)
      list.add(1)
      list.add(2)

      StreamConverters.fromJavaStream(() => list.stream()).map(_.intValue).runWith(Sink.seq).futureValue should ===(
        List(0, 1, 2))
    }

    "work with primitive streams" in {
      StreamConverters
        .fromJavaStream(() => IntStream.rangeClosed(1, 10))
        .map(_.intValue)
        .runWith(Sink.seq)
        .futureValue should ===(1 to 10)
    }

    "work with an empty stream" in {
      StreamConverters.fromJavaStream(() => Stream.empty[Int]()).runWith(Sink.seq).futureValue should ===(Nil)
    }

    "work with an infinite stream" in {
      StreamConverters.fromJavaStream(() => javaStreamInts).take(1000).runFold(0)(_ + _).futureValue should ===(500500)
    }

    "work with a filtered stream" in {
      StreamConverters
        .fromJavaStream(() =>
          javaStreamInts.filter({ (i: Int) =>
            i % 2 == 0
          }.asJava))
        .take(1000)
        .runFold(0)(_ + _)
        .futureValue should ===(1001000)
    }

    val inflightFlatteners: Seq[(String, Source[Integer, NotUsed] => Source[Integer, NotUsed])] = Seq(
      ("flatMapConcat", inner => Source.single(NotUsed).flatMapConcat(_ => inner)),
      ("flatMapConcat(2)", inner => Source.single(NotUsed).flatMapConcat(2, _ => inner)),
      ("flatMapMerge(2)", inner => Source.single(NotUsed).flatMapMerge(2, _ => inner)))

    def trackedValues(sized: Boolean, traversed: AtomicInteger, closed: AtomicInteger): Stream[Integer] = {
      val values = Stream.of[Integer](1, 2)
      val input = if (sized) values else values.filter(_ => true)
      input
        .map[Integer] { value =>
          traversed.incrementAndGet()
          Integer.valueOf(value.intValue() + 10)
        }
        .onClose(() => {
          closed.incrementAndGet()
          ()
        })
    }

    for ((name, flatten) <- inflightFlatteners) {
      s"not evaluate the second sized inflight Java Stream value after taking one with $name" in {
        val traversed = new AtomicInteger()
        val closed = new AtomicInteger()
        val inner = Source.fromJavaStream(() => trackedValues(sized = true, traversed, closed))
        flatten(inner).take(1).runWith(Sink.seq).futureValue shouldBe Seq[Integer](11)
        awaitAssert(closed.get() shouldBe 1)
        traversed.get() shouldBe 1
      }

      for (sized <- Seq(true, false)) {
        s"close a finite inflight Java Stream after exact demand with $name (sized = $sized)" in {
          val traversed = new AtomicInteger()
          val closed = new AtomicInteger()
          val inner = Source.fromJavaStream(() => trackedValues(sized, traversed, closed))
          val out = flatten(inner).runWith(TestSink())
          out.request(2).expectNextN(2) shouldBe Seq[Integer](11, 12)
          out.expectComplete()
          awaitAssert(closed.get() shouldBe 1)
          traversed.get() shouldBe 2
        }
      }

      s"close an inflight Java Stream whose first unsized traversal fails with $name" in {
        val error = TE("first element failed")
        val closed = new AtomicInteger()
        val inner = Source.fromJavaStream(() =>
          Stream.of[Integer](1).filter(_ => throw error).onClose(() => {
            closed.incrementAndGet()
            ()
          }))
        val out = flatten(inner).runWith(TestSink())
        assert(out.request(1).expectError() eq error)
        closed.get() shouldBe 1
      }

      s"skip a known empty inflight Java Stream and close it once with $name" in {
        val closed = new AtomicInteger()
        val inner = Source.fromJavaStream(() =>
          Stream.empty[Integer]().onClose(() => {
            closed.incrementAndGet()
            ()
          }))
        val out = flatten(inner).runWith(TestSink())
        out.request(1).expectComplete()
        awaitAssert(closed.get() shouldBe 1)
      }
    }

    def checkPrimitiveInflight[T, S <: BaseStream[T, S]](
        name: String,
        open: (Boolean, AtomicInteger) => S,
        expected: Seq[T]): Unit = {
      def flatten(sized: Boolean, traversed: AtomicInteger, closed: AtomicInteger) = {
        val inner = Source.fromJavaStream[T, S](() =>
          open(sized, traversed).onClose(() => {
            closed.incrementAndGet()
            ()
          }))
        Source.single(NotUsed).flatMapConcat(2, _ => inner)
      }

      s"evaluate one sized primitive inflight Java Stream element after take(1) ($name)" in {
        val traversed = new AtomicInteger()
        val closed = new AtomicInteger()
        flatten(sized = true, traversed, closed).take(1).runWith(Sink.seq).futureValue shouldBe Seq(expected.head)
        awaitAssert(closed.get() shouldBe 1)
        traversed.get() shouldBe 1
      }

      for (sized <- Seq(true, false)) {
        s"complete primitive inflight Java Stream after exact demand ($name, sized = $sized)" in {
          val traversed = new AtomicInteger()
          val closed = new AtomicInteger()
          val out = flatten(sized, traversed, closed).runWith(TestSink())
          out.request(2).expectNextN(2) shouldBe expected
          out.expectComplete()
          awaitAssert(closed.get() shouldBe 1)
          traversed.get() shouldBe 2
        }
      }
    }

    checkPrimitiveInflight[Integer, IntStream](
      "IntStream",
      (sized, traversed) => {
        val stream = IntStream.of(1, 2)
        val input = if (sized) stream else stream.filter(_ => true)
        input.map { value =>
          traversed.incrementAndGet()
          value + 10
        }
      },
      Seq[Integer](11, 12))

    checkPrimitiveInflight[java.lang.Long, LongStream](
      "LongStream",
      (sized, traversed) => {
        val stream = LongStream.of(1L, 2L)
        val input = if (sized) stream else stream.filter(_ => true)
        input.map { value =>
          traversed.incrementAndGet()
          value + 3000000000L
        }
      },
      Seq[java.lang.Long](3000000001L, 3000000002L))

    checkPrimitiveInflight[java.lang.Double, DoubleStream](
      "DoubleStream",
      (sized, traversed) => {
        val stream = DoubleStream.of(1.0, 2.0)
        val input = if (sized) stream else stream.filter(_ => true)
        input.map { value =>
          traversed.incrementAndGet()
          value / 2.0
        }
      },
      Seq[java.lang.Double](0.5, 1.0))

    "properly report errors during iteration" in {
      import pekko.stream.testkit.Utils.TE
      // Filtering is lazy on Java Stream

      val failyFilter: Int => Boolean = _ => throw TE("failing filter")

      a[TE] must be thrownBy {
        Await.result(
          StreamConverters.fromJavaStream(() => javaStreamInts.filter(failyFilter.asJava)).runWith(Sink.ignore),
          3.seconds)
      }
    }

    "close the underlying stream when completed" in {
      @volatile var closed = false

      final class EmptyStream extends BaseStream[Unit, EmptyStream] {
        override def unordered(): EmptyStream = this
        override def sequential(): EmptyStream = this
        override def parallel(): EmptyStream = this
        override def isParallel: Boolean = false

        override def spliterator(): util.Spliterator[Unit] = Spliterators.emptySpliterator()
        override def onClose(closeHandler: Runnable): EmptyStream = ???

        override def iterator(): util.Iterator[Unit] = new util.Iterator[Unit] {
          override def next(): Unit = ???
          override def hasNext: Boolean = false
        }

        override def close(): Unit = closed = true
      }

      Await.ready(StreamConverters.fromJavaStream(() => new EmptyStream).runWith(Sink.ignore), 3.seconds)

      closed should ===(true)
    }

    "close the underlying stream when failed" in {
      @volatile var closed = false

      final class FailingStream extends BaseStream[Unit, FailingStream] {
        override def unordered(): FailingStream = this
        override def sequential(): FailingStream = this
        override def parallel(): FailingStream = this
        override def isParallel: Boolean = false

        override def spliterator(): util.Spliterator[Unit] = Spliterators.spliteratorUnknownSize(
          iterator(),
          Spliterator.NONNULL
        )
        override def onClose(closeHandler: Runnable): FailingStream = ???

        override def iterator(): util.Iterator[Unit] = new util.Iterator[Unit] {
          override def next(): Unit = throw new TE("ouch")
          override def hasNext: Boolean = true
        }

        override def close(): Unit = closed = true
      }

      Await.ready(StreamConverters.fromJavaStream(() => new FailingStream).runWith(Sink.ignore), 3.seconds)

      closed should ===(true)
    }

    // Repeater for #24304
    "not throw stack overflow with a large source" in {
      Source
        .repeat(Integer.valueOf(1))
        .take(100000)
        .runWith(StreamConverters.javaCollector[Integer, Integer] { () =>
          Collectors.summingInt(new ToIntFunction[Integer] {
            def applyAsInt(value: Integer): Int = value
          })
        })
        .futureValue
    }

    "not share collector across materializations" in {
      val stream = Source
        .repeat(1)
        .take(10)
        .toMat(StreamConverters.javaCollector[Int, Integer] { () =>
          Collectors.summingInt(new ToIntFunction[Int] {
            def applyAsInt(value: Int): Int = value
          })
        })(Keep.right)
      stream.run().futureValue should ===(Integer.valueOf(10))
      stream.run().futureValue should ===(Integer.valueOf(10))
    }

  }

  "Java collector Sink" must {

    class TestCollector(
        _supplier: () => Supplier[Array[Int]],
        _accumulator: () => BiConsumer[Array[Int], Int],
        _combiner: () => BinaryOperator[Array[Int]],
        _finisher: () => java.util.function.Function[Array[Int], Int])
        extends Collector[Int, Array[Int], Int] {
      override def supplier(): Supplier[Array[Int]] = _supplier()
      override def combiner(): BinaryOperator[Array[Int]] = _combiner()
      override def finisher(): java.util.function.Function[Array[Int], Int] = _finisher()
      override def accumulator(): BiConsumer[Array[Int], Int] = _accumulator()
      override def characteristics(): util.Set[Characteristics] = util.Collections.emptySet()
    }

    val intIdentity: ToIntFunction[Int] = new ToIntFunction[Int] {
      override def applyAsInt(value: Int): Int = value
    }

    def supplier(): Supplier[Array[Int]] = new Supplier[Array[Int]] {
      override def get(): Array[Int] = new Array(1)
    }
    def accumulator(): BiConsumer[Array[Int], Int] = new BiConsumer[Array[Int], Int] {
      override def accept(a: Array[Int], b: Int): Unit = a(0) = intIdentity.applyAsInt(b)
    }

    def combiner(): BinaryOperator[Array[Int]] = new BinaryOperator[Array[Int]] {
      override def apply(a: Array[Int], b: Array[Int]): Array[Int] = {
        a(0) += b(0); a
      }
    }
    def finisher(): java.util.function.Function[Array[Int], Int] = new java.util.function.Function[Array[Int], Int] {
      override def apply(a: Array[Int]): Int = a(0)
    }

    "work in the happy case" in {
      Source(1 to 100)
        .map(_.toString)
        .runWith(StreamConverters.javaCollector(() => Collectors.joining(", ")))
        .futureValue should ===((1 to 100).mkString(", "))
    }

    "work with an empty source" in {
      Source
        .empty[Int]
        .map(_.toString)
        .runWith(StreamConverters.javaCollector(() => Collectors.joining(", ")))
        .futureValue should ===("")
    }

    "initialize lazily per materialization and not finish after upstream failure" in {
      val failure = TE("upstream")
      var calls = Vector.empty[String]
      val sink = StreamConverters.javaCollector(() => {
        calls :+= "factory"
        new TestCollector(
          () => {
            calls :+= "supplier"
            () => {
              calls :+= "get"
              Array(0)
            }
          },
          () => {
            calls :+= "accumulator"
            (a: Array[Int], n: Int) => {
              calls :+= s"accept $n"
              a(0) += n
            }
          },
          () => throw TE("sequential collector must not combine"),
          () => {
            calls :+= "finisher"
            (a: Array[Int]) => {
              calls :+= "finish"
              a(0)
            }
          })
      })

      calls shouldBe empty
      assert(Source.failed[Int](failure).runWith(sink).failed.futureValue eq failure)
      calls shouldBe empty
      Source.empty[Int].runWith(sink).futureValue shouldBe 0
      calls shouldBe Vector("factory", "finisher", "supplier", "get", "finish")

      calls = Vector.empty
      Source(1 to 2).runWith(sink).futureValue shouldBe 3
      calls shouldBe Vector("factory", "accumulator", "supplier", "get", "accept 1", "accept 2", "finisher", "finish")

      calls = Vector.empty
      val result = Source(1 to 2).map(n => if (n == 2) throw failure else n).runWith(sink)
      assert(result.failed.futureValue eq failure)
      calls shouldBe Vector("factory", "accumulator", "supplier", "get", "accept 1")
    }

    "resume with only a previously established container and restart with a fresh one" in {
      def collect(input: List[Int], decider: Supervision.Decider): (Int, Int) = {
        var factories = 0
        val sink = StreamConverters.javaCollector(() => {
          factories += 1
          new TestCollector(
            supplier _,
            () =>
              (a: Array[Int], n: Int) => {
                a(0) += n
                if (n == 2) throw TE("after mutation")
              },
            combiner _,
            finisher _)
        })
        val result = Source(input).runWith(sink.withAttributes(ActorAttributes.supervisionStrategy(decider)))
        (result.futureValue, factories)
      }

      // A failed first update has not published a container. Later mutations cannot be rolled back.
      collect(List(2, 3), Supervision.resumingDecider) shouldBe ((3, 2))
      collect(List(1, 2, 3), Supervision.resumingDecider) shouldBe ((6, 1))
      collect(List(1, 2, 3), Supervision.restartingDecider) shouldBe ((3, 2))
      collect(List(1, 2), Supervision.restartingDecider) shouldBe ((0, 2))
    }

    "fail when supervision drops the only result" in {
      val failure = TE("finisher")
      val sink = StreamConverters.javaCollector(() =>
        new TestCollector(supplier _, accumulator _, combiner _, () => (_: Array[Int]) => throw failure))

      for (source <- List(Source.empty[Int], Source.single(1))) {
        assert(source.runWith(sink).failed.futureValue eq failure)
        for (decider <- List[Supervision.Decider](Supervision.resumingDecider, Supervision.restartingDecider)) {
          val result = source.runWith(sink.withAttributes(ActorAttributes.supervisionStrategy(decider)))
          result.failed.futureValue shouldBe a[NoSuchElementException]
        }
      }
    }

    "fail the materialized result on abrupt termination" in {
      val mat = Materializer(system)
      val sink = StreamConverters.javaCollector(() => Collectors.summingInt[Int](intIdentity))
      val result = Source.maybe[Int].runWith(sink)(mat)
      mat.shutdown()
      result.failed.futureValue shouldBe a[AbruptStageTerminationException]
    }

    "work parallelly in the happy case" in {
      Source(1 to 100)
        .runWith(StreamConverters.javaCollectorParallelUnordered(4)(() => Collectors.summingInt[Int](intIdentity)))
        .futureValue
        .toInt should ===(5050)
    }

    "work parallelly with an empty source" in {
      Source
        .empty[Int]
        .map(_.toString)
        .runWith(StreamConverters.javaCollectorParallelUnordered(4)(() => Collectors.joining(", ")))
        .futureValue should ===("")
    }

    "be reusable" in {
      val sink = StreamConverters.javaCollector[Int, Integer](() => Collectors.summingInt[Int](intIdentity))
      Source(1 to 4).runWith(sink).futureValue.toInt should ===(10)

      // Collector has state so it preserves all previous elements that went though
      Source(4 to 6).runWith(sink).futureValue.toInt should ===(15)
    }

    "be reusable with parallel version" in {
      val sink = StreamConverters.javaCollectorParallelUnordered(4)(() => Collectors.summingInt[Int](intIdentity))

      Source(1 to 4).runWith(sink).futureValue.toInt should ===(10)
      Source(4 to 6).runWith(sink).futureValue.toInt should ===(15)
    }

    "fail if getting the supplier fails" in {
      def failedSupplier(): Supplier[Array[Int]] = throw TE("")
      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(failedSupplier _, accumulator _, combiner _, finisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }

    "fail if the supplier fails" in {
      def failedSupplier(): Supplier[Array[Int]] = new Supplier[Array[Int]] {
        override def get(): Array[Int] = throw TE("")
      }
      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(failedSupplier _, accumulator _, combiner _, finisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }

    "fail if getting the accumulator fails" in {
      def failedAccumulator(): BiConsumer[Array[Int], Int] = throw TE("")

      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(supplier _, failedAccumulator _, combiner _, finisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }

    "fail if the accumulator fails" in {
      def failedAccumulator(): BiConsumer[Array[Int], Int] = new BiConsumer[Array[Int], Int] {
        override def accept(a: Array[Int], b: Int): Unit = throw TE("")
      }

      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(supplier _, failedAccumulator _, combiner _, finisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }

    "fail if getting the finisher fails" in {
      def failedFinisher(): java.util.function.Function[Array[Int], Int] = throw TE("")

      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(supplier _, accumulator _, combiner _, failedFinisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }

    "fail if the finisher fails" in {
      def failedFinisher(): java.util.function.Function[Array[Int], Int] =
        new java.util.function.Function[Array[Int], Int] {
          override def apply(a: Array[Int]): Int = throw TE("")
        }
      val future = Source(1 to 100).runWith(StreamConverters.javaCollector(() =>
        new TestCollector(supplier _, accumulator _, combiner _, failedFinisher _)))
      a[TE] shouldBe thrownBy {
        Await.result(future, 300.millis)
      }
    }
  }

  "InputStream Sink" must {
    "produce a single value" in {
      val source = Source.single(ByteString("ASDF"))
      val sink =
        StreamConverters.asInputStream().withAttributes(ActorAttributes.dispatcher("pekko.test.stream-dispatcher"))

      val is = source.runWith(sink)
      is.read() should be('A')
      val target = Array[Byte](0, 0, 0)
      is.read(target, 1, 2)
      target should be(Array[Byte](0, 'S', 'D'))
      is.read() should be('F')
      is.read() should be(-1)
      is.close()
    }
    // As specified in the Closeable interface, #28664
    "withstand being closed twice" in {
      val source = Source.single(ByteString("ASDF"))
      val sink =
        StreamConverters.asInputStream().withAttributes(ActorAttributes.dispatcher("pekko.test.stream-dispatcher"))

      val is = source.runWith(sink)
      is.read() should be('A')
      is.close()
      is.close()
    }
  }

  "OutputStream Source" must {
    "ignore empty arrays" in {
      val source =
        StreamConverters.asOutputStream().withAttributes(ActorAttributes.dispatcher("pekko.test.stream-dispatcher"))

      val (out, result) = source.toMat(Sink.seq)(Keep.both).run()

      out.write(1)
      out.write(Array[Byte](2, 3, 4))
      out.write(Array[Byte]())
      out.write(5)
      out.write(Array(6, 7, 8), 0, 3)
      out.write(Array(), 0, 0)
      out.write(9)
      out.close()

      result.futureValue should contain theSameElementsInOrderAs Seq(
        ByteString(1),
        ByteString(2, 3, 4),
        ByteString(5),
        ByteString(6, 7, 8),
        ByteString(9))
    }
  }
}
