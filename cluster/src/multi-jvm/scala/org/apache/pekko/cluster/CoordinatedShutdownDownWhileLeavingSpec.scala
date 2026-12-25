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

package org.apache.pekko.cluster

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.CoordinatedShutdown
import pekko.cluster.ClusterEvent.CurrentClusterState
import pekko.cluster.ClusterEvent.MemberDowned
import pekko.cluster.ClusterEvent.MemberEvent
import pekko.cluster.ClusterEvent.MemberRemoved
import pekko.cluster.MemberStatus._
import pekko.remote.testkit.MultiNodeConfig
import pekko.testkit._

import com.typesafe.config.ConfigFactory

object CoordinatedShutdownDownWhileLeavingMultiJvmSpec extends MultiNodeConfig {
  val first = role("first")
  val second = role("second")
  val third = role("third")

  commonConfig(
    debugConfig(on = false)
      .withFallback(ConfigFactory.parseString("""
        # MultiNodeClusterSpec switches this off, this spec is about the downed node's CoordinatedShutdown
        pekko.cluster.run-coordinated-shutdown-when-down = on
        # keep the ActorSystem, so that the downed node can still take part in the test barriers
        pekko.coordinated-shutdown.terminate-actor-system = off
        # the node stays Leaving in this spec, so without the downing this phase would only end by this timeout
        pekko.coordinated-shutdown.phases.cluster-exiting.timeout = 120 s
        """))
      .withFallback(MultiNodeClusterSpec.clusterConfigWithFailureDetectorPuppet))
}

class CoordinatedShutdownDownWhileLeavingMultiJvmNode1 extends CoordinatedShutdownDownWhileLeavingSpec
class CoordinatedShutdownDownWhileLeavingMultiJvmNode2 extends CoordinatedShutdownDownWhileLeavingSpec
class CoordinatedShutdownDownWhileLeavingMultiJvmNode3 extends CoordinatedShutdownDownWhileLeavingSpec

abstract class CoordinatedShutdownDownWhileLeavingSpec
    extends MultiNodeClusterSpec(CoordinatedShutdownDownWhileLeavingMultiJvmSpec) {

  import CoordinatedShutdownDownWhileLeavingMultiJvmSpec._

  // The leader must not be the node that is made unreachable: that node does not see itself as
  // unreachable, so as leader it would still have convergence and move the leaving node to Exiting.
  private lazy val sortedRoles = roles.sorted
  private lazy val leader = sortedRoles(0)
  private lazy val leaving = sortedRoles(1)
  private lazy val unreachable = sortedRoles(2)

  private def statusOf(role: pekko.remote.testconductor.RoleName): Option[MemberStatus] =
    clusterView.members.find(_.address == address(role)).map(_.status)

  "A node that is downed while it is leaving via CoordinatedShutdown" must {

    "complete its CoordinatedShutdown and be removed from the cluster" taggedAs LongRunningTest in {
      awaitClusterUp(first, second, third)

      // Without convergence the leader cannot move the leaving node from Leaving to Exiting.
      runOn(leader, leaving) {
        markNodeAsUnavailable(unreachable)
        awaitAssert(clusterView.unreachableMembers.map(_.address) should contain(address(unreachable)))
      }
      enterBarrier("no-convergence")

      runOn(leaving) {
        val eventProbe = TestProbe()
        cluster.subscribe(eventProbe.ref, classOf[MemberEvent])
        eventProbe.expectMsgType[CurrentClusterState]

        val enteredExiting = Promise[Done]()
        CoordinatedShutdown(system).addTask(CoordinatedShutdown.PhaseClusterExiting, "entered-exiting") { () =>
          enteredExiting.trySuccess(Done)
          Future.successful(Done)
        }
        val shutdownDone = CoordinatedShutdown(system).run(CoordinatedShutdown.UnknownReason)
        awaitCond(enteredExiting.isCompleted)
        awaitAssert(statusOf(leaving) should ===(Some(Leaving)))

        // cluster-leave is done, cluster-exiting waits for Exiting, which cannot happen.
        // Check this before the barrier: the leader downs this node as soon as the barrier is passed.
        shutdownDone.isCompleted should ===(false)
        enterBarrier("leaving")
        enterBarrier("downed")

        // well within the cluster-exiting timeout: it is the downing that completes the shutdown,
        // and MemberDowned must be published before MemberRemoved(Down).
        within(30.seconds) {
          eventProbe.fishForMessage(remaining) {
            case MemberDowned(m) if m.uniqueAddress == cluster.selfUniqueAddress     => true
            case MemberRemoved(m, _) if m.uniqueAddress == cluster.selfUniqueAddress =>
              fail("Expected MemberDowned before MemberRemoved on leaving node")
            case _ => false
          }
          val removed = eventProbe.fishForMessage(remaining) {
            case MemberRemoved(m, _) if m.uniqueAddress == cluster.selfUniqueAddress => true
            case _                                                                   => false
          }.asInstanceOf[MemberRemoved]
          removed.previousStatus should ===(Down)

          Await.result(shutdownDone, remaining) should ===(Done)
          awaitCond(cluster.isTerminated)
        }
        enterBarrier("shutdown-completed")
      }

      runOn(leader, unreachable) {
        // the unreachable node is not gossiped to, so it does not see the status changes for now
        runOn(leader) {
          awaitAssert(statusOf(leaving) should ===(Some(Leaving)))
        }
        enterBarrier("leaving")

        runOn(leader) {
          cluster.down(address(leaving))
        }
        enterBarrier("downed")
        enterBarrier("shutdown-completed")
      }

      // With convergence again the leader removes the downed node, once it is seen as unreachable.
      // The failure detector puppet does not notice by itself that the node has stopped.
      runOn(leader) {
        markNodeAsAvailable(unreachable)
      }
      runOn(leader, unreachable) {
        markNodeAsUnavailable(leaving)
        awaitAssert {
          clusterView.members.map(_.address) should ===(Set(address(leader), address(unreachable)))
          clusterView.members.unsorted.map(_.status) should ===(Set[MemberStatus](Up))
          clusterView.unreachableMembers shouldBe empty
        }
      }

      enterBarrier("finished")
    }

    "publish MemberDowned before MemberRemoved when an Up node is downed via gossip" taggedAs LongRunningTest in {
      runOn(unreachable) {
        val eventProbe = TestProbe()
        cluster.subscribe(eventProbe.ref, classOf[MemberEvent])
        eventProbe.expectMsgType[CurrentClusterState]
        enterBarrier("up-node-subscribed")
        enterBarrier("up-node-downed")

        within(30.seconds) {
          eventProbe.fishForMessage(remaining) {
            case MemberDowned(m) if m.uniqueAddress == cluster.selfUniqueAddress     => true
            case MemberRemoved(m, _) if m.uniqueAddress == cluster.selfUniqueAddress =>
              fail("Expected MemberDowned before MemberRemoved when downed while Up")
            case _ => false
          }
          val removed = eventProbe.fishForMessage(remaining) {
            case MemberRemoved(m, _) if m.uniqueAddress == cluster.selfUniqueAddress => true
            case _                                                                   => false
          }.asInstanceOf[MemberRemoved]
          removed.previousStatus should ===(Down)
          awaitCond(cluster.isTerminated)
          awaitAssert(
            CoordinatedShutdown(system).shutdownReason() should ===(Some(CoordinatedShutdown.ClusterDowningReason)))
        }
        enterBarrier("up-node-shutdown-completed")
      }

      runOn(leader) {
        enterBarrier("up-node-subscribed")
        cluster.down(address(unreachable))
        enterBarrier("up-node-downed")
        enterBarrier("up-node-shutdown-completed")
        markNodeAsUnavailable(unreachable)
        awaitAssert {
          clusterView.members.map(_.address) should ===(Set(address(leader)))
        }
      }

      runOn(leaving) {
        enterBarrier("up-node-subscribed")
        enterBarrier("up-node-downed")
        enterBarrier("up-node-shutdown-completed")
      }

      enterBarrier("up-node-finished")
    }
  }
}
