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

package org.apache.pekko.cluster.sharding.typed.scaladsl

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorPath
import pekko.actor.Address
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.TestProbe
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorRefResolver
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.AskPattern._
import pekko.actor.typed.scaladsl.Behaviors
import pekko.cluster.MemberStatus
import pekko.cluster.sharding.typed.ChangeNumberOfProcesses
import pekko.cluster.sharding.typed.GetNumberOfProcesses
import pekko.cluster.sharding.typed.NumberOfProcesses
import pekko.cluster.sharding.typed.ShardedDaemonProcessCommand
import pekko.cluster.sharding.typed.ShardedDaemonProcessSettings
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.pattern.StatusReply
import pekko.util.Timeout

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

object ShardedDaemonProcessRemoteRescaleSpec {
  private val config = ConfigFactory.parseString("""
      pekko.actor.provider = cluster
      pekko.remote.artery.transport = tcp
      pekko.remote.artery.canonical.hostname = 127.0.0.1
      pekko.remote.artery.canonical.port = 0
      # The classic-remoting CI lane disables Artery.
      pekko.remote.classic.netty.tcp.hostname = 127.0.0.1
      pekko.remote.classic.netty.tcp.port = 0
      pekko.cluster.seed-nodes = []
      pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
      pekko.cluster.singleton.role = daemon-coordinator
      pekko.cluster.sharded-daemon-process.sharding.role = daemon-worker
      pekko.cluster.sharded-daemon-process.sharding.coordinator-singleton-role-override = on
      pekko.cluster.sharded-daemon-process.keep-alive-interval = 1s
      # This test does not validate coordinated cluster shutdown.
      pekko.coordinated-shutdown.run-by-actor-system-terminate = off
      """).withFallback(ActorTestKit.ApplicationTestConfig)
  private sealed trait WorkerCommand
  private case object Stop extends WorkerCommand
  private final case class WorkerStarted(
      address: Address,
      ref: ActorRef[WorkerCommand],
      id: Int,
      size: Int,
      revision: Long)
}

class ShardedDaemonProcessRemoteRescaleSpec extends AnyWordSpec with Matchers with LogCapturing {

  import ShardedDaemonProcessRemoteRescaleSpec._

  private val operationTimeout = 15.seconds

  private implicit val releaseMember: Using.Releasable[ActorSystem[Nothing]] =
    new Using.Releasable[ActorSystem[Nothing]] {
      override def release(member: ActorSystem[Nothing]): Unit = {
        member.terminate()
        val _ = Await.result(member.whenTerminated, operationTimeout)
      }
    }

  private def startMember(roles: String*): ActorSystem[Nothing] = {
    val memberConfig =
      ConfigFactory.parseString(s"pekko.cluster.roles = ${roles.mkString("[", ",", "]")}").withFallback(config)
    ActorSystem[Nothing](Behaviors.empty[Nothing], "ShardedDaemonProcessRemoteRescale", memberConfig)
  }

  private def startOn(
      member: ActorSystem[?],
      started: ActorRef[WorkerStarted]): ActorRef[ShardedDaemonProcessCommand] = {
    val proxy = ShardedDaemonProcess(member).initWithContext[WorkerCommand](
      "remote-rescale",
      1,
      process =>
        Behaviors.setup[WorkerCommand] { ctx =>
          started !
          WorkerStarted(Cluster(ctx.system).selfMember.address, ctx.self, process.processNumber, process.totalProcesses,
            process.revision)
          Behaviors.receiveMessage[WorkerCommand] {
            case Stop => Behaviors.stopped
          }
        },
      ShardedDaemonProcessSettings(member),
      Stop)
    proxy.path.address.hasLocalScope should ===(true)
    val path = ActorPath.fromString(ActorRefResolver(member).toSerializationFormat(proxy))
    path.address should ===(Cluster(member).selfMember.address)
    proxy
  }

  private def changeSize(member: ActorSystem[?], daemon: ActorRef[ShardedDaemonProcessCommand], size: Int): Unit = {
    val replies = TestProbe[StatusReply[Done]]()(member)
    daemon ! ChangeNumberOfProcesses(size, replies.ref)
    val _ = replies.expectMessage(operationTimeout, StatusReply.Ack)
  }

  private def expectCompleted(
      member: ActorSystem[?],
      daemon: ActorRef[ShardedDaemonProcessCommand],
      size: Int,
      revision: Long): Unit = {
    val askTimeout = 2.seconds
    val _ = TestProbe[Nothing]()(member).awaitAssert({
        // Each request has a new reply target, so a late response to an earlier poll cannot satisfy this one.
        val reply = daemon.ask[NumberOfProcesses](GetNumberOfProcesses.apply)(Timeout(askTimeout), member.scheduler)
        val status = Await.result(reply, askTimeout)
        (status.numberOfProcesses, status.revision, status.rescaleInProgress) should ===((size, revision, false))
      }, operationTimeout)
  }

  "Sharded daemon process rescaling" must {
    "apply commands and return completed revisions through different cluster members" in {
      Using.Manager { use =>
        val control = use(startMember("daemon-coordinator"))
        val workers = use(startMember("daemon-worker"))
        val client = use(startMember())
        val coordinator = Cluster(control)
        val workerCluster = Cluster(workers)
        val clientCluster = Cluster(client)
        val members = Vector(coordinator, workerCluster, clientCluster)
        val addresses = members.map(_.selfMember.address).toSet
        addresses.size should ===(3)
        addresses.foreach { address =>
          address.host should ===(Some("127.0.0.1"))
          address.port.exists(_ > 0) should ===(true)
        }
        members.foreach(_.manager ! Join(coordinator.selfMember.address))

        val _ = TestProbe[Nothing]()(client).awaitAssert({
            members.foreach { member =>
              val up = member.state.members.iterator.collect {
                case m if m.status == MemberStatus.Up => m.address
              }.toSet
              up should ===(addresses)
            }
          }, operationTimeout)

        val expectedRoles = Set("daemon-coordinator", "daemon-worker")
        coordinator.selfMember.roles.intersect(expectedRoles) should ===(Set("daemon-coordinator"))
        workerCluster.selfMember.roles.intersect(expectedRoles) should ===(Set("daemon-worker"))
        clientCluster.selfMember.roles.intersect(expectedRoles) should ===(Set.empty[String])

        val started = TestProbe[WorkerStarted]()(workers)
        val stopped = TestProbe[Nothing]()(workers)
        def expectWorkers(size: Int, revision: Long): Seq[WorkerStarted] = {
          val batch = started.receiveMessages(size, operationTimeout)
          val address = workerCluster.selfMember.address
          batch.map(w => (w.id, w.size, w.revision, w.address)).toSet should ===(
            (0 until size).map(id => (id, size, revision, address)).toSet)
          batch
        }
        // Only the first member hosts the daemon coordinator; only the worker member hosts its shards.
        val _ = startOn(control, started.ref)
        val workerProxy = startOn(workers, started.ref)
        val clientProxy = startOn(client, started.ref)

        val initial = expectWorkers(1, 0L).head
        expectCompleted(client, clientProxy, 1, 0L)

        changeSize(client, clientProxy, 3)
        expectCompleted(workers, workerProxy, 3, 1L)
        stopped.expectTerminated(initial.ref, operationTimeout)
        val expanded = expectWorkers(3, 1L)

        changeSize(workers, workerProxy, 2)
        expectCompleted(client, clientProxy, 2, 2L)
        expanded.foreach(worker => stopped.expectTerminated(worker.ref, operationTimeout))
        val _ = expectWorkers(2, 2L)
      }.get
    }
  }
}
