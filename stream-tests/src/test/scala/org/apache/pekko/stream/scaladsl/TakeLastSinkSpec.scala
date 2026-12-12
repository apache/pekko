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

package org.apache.pekko.stream.scaladsl

import scala.annotation.nowarn
import scala.concurrent.{ Await, Future, Promise }

import org.apache.pekko
import pekko.stream.testkit.{ StreamSpec, TestPublisher }
import pekko.stream.{
  AbruptStageTerminationException,
  AbruptTerminationException,
  ActorMaterializer,
  ActorMaterializerSettings,
  Materializer
}

import com.typesafe.config.ConfigFactory

@nowarn
class TakeLastSinkSpec
    extends StreamSpec(ConfigFactory.parseString("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 16
    """)) {

  val settings = ActorMaterializerSettings(system)

  implicit val mat: Materializer = ActorMaterializer(settings)

  "Sink.takeLast" must {
    "return the last 3 elements" in {
      val input = 1 to 6
      val future: Future[Seq[Int]] = Source(input).runWith(Sink.takeLast(3))
      val result: Seq[Int] = Await.result(future, remainingOrDefault)
      result should be(Seq(4, 5, 6))
    }

    "return top three student based on GPA correctly" in {
      implicit val ex = system.dispatcher
      // #takeLast-operator-example
      case class Student(name: String, gpa: Double)

      val students = List(
        Student("Alison", 4.7),
        Student("Adrian", 3.1),
        Student("Alexis", 4),
        Student("Benita", 2.1),
        Student("Kendra", 4.2),
        Student("Jerrie", 4.3)).sortBy(_.gpa)

      val sourceOfStudents = Source(students)

      val result: Future[Seq[Student]] = sourceOfStudents.runWith(Sink.takeLast(3))

      result.foreach { topThree =>
        println("#### Top students ####")
        topThree.reverse.foreach { s =>
          println(s"Name: ${s.name}, GPA: ${s.gpa}")
        }
      }
      /*
          #### Top students ####
          Name: Alison, GPA: 4.7
          Name: Jerrie, GPA: 4.3
          Name: Kendra, GPA: 4.2
       */

      // #takeLast-operator-example

      result.futureValue shouldEqual students.takeRight(3)
    }

    "return the number of elements taken when the stream completes" in {
      val input = 1 to 4
      val future: Future[Seq[Int]] = Source(input).runWith(Sink.takeLast(5))
      val result: Seq[Int] = Await.result(future, remainingOrDefault)
      result should be(Seq(1, 2, 3, 4))
    }

    "fail future when stream abruptly terminated" in {
      val mat = ActorMaterializer()
      val probe = TestPublisher.probe()
      val future: Future[Seq[Int]] =
        Source.fromPublisher(probe).runWith(Sink.takeLast(2))(mat)
      mat.shutdown()
      future.failed.futureValue shouldBe an[AbruptTerminationException]
    }

    "yield empty seq for empty stream" in {
      val future: Future[Seq[Int]] = Source.empty[Int].runWith(Sink.takeLast(3))
      val result: Seq[Int] = Await.result(future, remainingOrDefault)
      result should be(Seq.empty)
    }

    "return the last element" in {
      val input = 1 to 4
      val future: Future[Seq[Int]] = Source(input).runWith(Sink.takeLast(1))
      val result: Seq[Int] = Await.result(future, remainingOrDefault)
      result should be(Seq(4))
    }
  }

  List(
    "takeLast" -> Sink.takeLast[Int](2),
    "last" -> Sink.last[Int],
    "lastOption" -> Sink.lastOption[Int]).foreach { case (name, sink) =>
    s"Sink.$name" must {
      "fail the materialized value when stopped with a buffered element and no input boundary" in {
        val materializer = Materializer(system)
        val waiting = Promise[Unit]()
        val result = try {
          // The second pull confirms the sink has buffered the first element. No external
          // publisher is present to signal a failure through onUpstreamFailure on shutdown.
          val future = Source.unfoldAsync[Int, Int](0) {
            case 0 => Future.successful(Some((1, 42)))
            case _ =>
              waiting.success(())
              Future.never
          }.runWith(sink)(materializer)

          waiting.future.futureValue
          future.value shouldBe None
          future
        } finally materializer.shutdown()

        result.failed.futureValue shouldBe an[AbruptStageTerminationException]
      }
    }
  }
}
