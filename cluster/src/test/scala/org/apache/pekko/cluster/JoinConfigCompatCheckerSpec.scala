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

package org.apache.pekko.cluster

import scala.collection.{ immutable => im }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.cluster.InternalClusterAction._
import pekko.testkit.{ LongRunningTest, PekkoSpec, TestProbe }

import com.typesafe.config.{ Config, ConfigFactory }

object JoinConfigCompatCheckerSpec {

  val baseConfig: Config =
    ConfigFactory.parseString("""
     pekko.actor.provider = "cluster"
     pekko.coordinated-shutdown.terminate-actor-system = on
     pekko.remote.classic.netty.tcp.port = 0
     pekko.remote.artery.canonical.port = 0
     pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
     pekko.remote.artery.advanced.aeron.idle-cpu-level = 3
     """)

  val configWithChecker: Config =
    ConfigFactory.parseString("""
      pekko.cluster {
        config-compat-test = "test"
        sensitive.properties {
          username = "abc"
          password = "def"
        }

        configuration-compatibility-check {
          enforce-on-join = on
          checkers {
           pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
          }
          sensitive-config-paths {
            pekko = [ "pekko.cluster.sensitive.properties" ]
          }
        }
      }
    """).withFallback(baseConfig)
}

class JoinConfigCompatCheckerSpec extends PekkoSpec with ClusterTestKit {
  import JoinConfigCompatCheckerSpec._

  "A Joining Node" must {

    "be allowed to join a cluster when its configuration is compatible" taggedAs LongRunningTest in {

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(configWithChecker)
      clusterTestUtil.formCluster()

      try {
        awaitCond(clusterTestUtil.isMemberUp(joiningNode), message = "awaiting joining node to be 'Up'")
      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to join a cluster when its configuration is incompatible" taggedAs LongRunningTest in {
      // this config is NOT compatible with the cluster config
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is incompatible
              config-compat-test = "test2"
              configuration-compatibility-check {
                enforce-on-join = on
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                }
              }
            }
            """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))

      clusterTestUtil.formCluster()

      try {

        // node will shutdown after unsuccessful join attempt
        within(5.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to join a cluster when one of its required properties are not available on cluster side" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that cluster config are being sent back and checked on joining node as well
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is not available on cluster side
              pekko.cluster.config-compat-test-extra = on

              configuration-compatibility-check {
                enforce-on-join = on
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                 pekko-cluster-extra = "org.apache.pekko.cluster.JoinConfigCompatCheckerExtraTest"
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))

      clusterTestUtil.formCluster()

      try {
        // node will shutdown after unsuccessful join attempt
        within(5.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to join a cluster when one of the cluster required properties are not available on the joining side" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that cluster config are being sent back and checked on joining node as well
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is required on cluster side
              # config-compat-test = "test"

              configuration-compatibility-check {
                enforce-on-join = on
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(baseConfig))

      clusterTestUtil.formCluster()

      try {
        // node will shutdown after unsuccessful join attempt
        within(5.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "be allowed to join a cluster when one of its required properties are not available on cluster side but it's configured to NOT enforce it" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that validation on joining side takes 'configuration-compatibility-check.enforce-on-join' in consideration
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is not available on cluster side
              pekko.cluster.config-compat-test-extra = on

              configuration-compatibility-check {
                enforce-on-join = off
                checkers {
                  pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                  pekko-cluster-extra = "org.apache.pekko.cluster.JoinConfigCompatCheckerExtraTest"
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))

      clusterTestUtil.formCluster()

      try {
        // join with compatible node
        awaitCond(clusterTestUtil.isMemberUp(joiningNode), message = "awaiting joining node to be 'Up'")
      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "be allowed to join a cluster when its configuration is incompatible but it's configured to NOT enforce it" taggedAs
    LongRunningTest in {
      // this config is NOT compatible with the cluster config,
      // but node will ignore the config check and join anyway
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              configuration-compatibility-check {
                # not enforcing config compat check
                enforce-on-join = off
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                }
              }
             # this config is incompatible
             config-compat-test = "test2"
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))

      clusterTestUtil.formCluster()

      try {
        // join with compatible node
        awaitCond(clusterTestUtil.isMemberUp(joiningNode), message = "awaiting joining node to be 'Up'")
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    /** This test verifies the built-in JoinConfigCompatCheckerPekkoCluster */
    "NOT be allowed to join a cluster using a different value for pekko.cluster.downing-provider-class" taggedAs
    LongRunningTest in {

      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # using explicit downing provider class
              downing-provider-class = "org.apache.pekko.cluster.testkit.AutoDowning"
              testkit.auto-down-unreachable-after = 0s

              configuration-compatibility-check {
                enforce-on-join = on
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(baseConfig)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(baseConfig))

      clusterTestUtil.formCluster()

      try {
        // node will shutdown after unsuccessful join attempt
        within(5.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

  }

  "A First Node" must {

    "be allowed to re-join a cluster when its configuration is compatible" taggedAs LongRunningTest in {

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, configWithChecker)
          clusterTestUtil.joinCluster(restartedNode)

          awaitCond(clusterTestUtil.isMemberUp(restartedNode), message = "awaiting restarted first node to be 'Up'")
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to re-join a cluster when its configuration is incompatible" taggedAs LongRunningTest in {
      // this config is NOT compatible with the cluster config
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is incompatible
              config-compat-test = "test2"
              configuration-compatibility-check {
                enforce-on-join = on
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, joinNodeConfig.withFallback(configWithChecker))
          clusterTestUtil.joinCluster(restartedNode)

          // node will shutdown after unsuccessful join attempt
          awaitCond(clusterTestUtil.isTerminated(restartedNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to re-join a cluster when one of its required properties are not available on cluster side" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that cluster config are being sent back and checked on joining node as well
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is not available on cluster side
              pekko.cluster.config-compat-test-extra = on

              configuration-compatibility-check {
                enforce-on-join = on
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                 pekko-cluster-extra = "org.apache.pekko.cluster.JoinConfigCompatCheckerExtraTest"
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, joinNodeConfig.withFallback(configWithChecker))
          clusterTestUtil.joinCluster(restartedNode)

          // node will shutdown after unsuccessful join attempt
          awaitCond(clusterTestUtil.isTerminated(restartedNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "NOT be allowed to re-join a cluster when one of the cluster required properties are not available on the joining side" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that cluster config are being sent back and checked on joining node as well
      val joinNodeConfig =
        ConfigFactory.parseString("""
              pekko.cluster {

                # this config is required on cluster side
                # config-compat-test = "test"

                configuration-compatibility-check {
                  enforce-on-join = on
                }
              }
            """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, joinNodeConfig.withFallback(baseConfig))
          clusterTestUtil.joinCluster(restartedNode)

          // node will shutdown after unsuccessful join attempt
          awaitCond(clusterTestUtil.isTerminated(restartedNode))
        }

      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "be allowed to re-join a cluster when one of its required properties are not available on cluster side but it's configured to NOT enforce it" taggedAs
    LongRunningTest in {

      // this config is NOT compatible with the cluster config
      // because there is one missing required configuration property.
      // This test verifies that validation on joining side takes 'configuration-compatibility-check.enforce-on-join' in consideration
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # this config is not available on cluster side
              pekko.cluster.config-compat-test-extra = on

              configuration-compatibility-check {
                enforce-on-join = off
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                 pekko-cluster-extra = "org.apache.pekko.cluster.JoinConfigCompatCheckerExtraTest"
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // join with compatible node
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, joinNodeConfig.withFallback(configWithChecker))
          clusterTestUtil.joinCluster(restartedNode)

          // node will will have joined the cluster
          awaitCond(clusterTestUtil.isMemberUp(restartedNode), message = "awaiting restarted node to be 'Up'")
        }
      } finally {
        clusterTestUtil.shutdownAll()
      }

    }

    "be allowed to re-join a cluster when its configuration is incompatible but it's configured to NOT enforce it" taggedAs
    LongRunningTest in {
      // this config is NOT compatible with the cluster config,
      // but node will ignore the config check and join anyway
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              configuration-compatibility-check {
                # not enforcing config compat check
                enforce-on-join = off
                checkers {
                 pekko-cluster-test = "org.apache.pekko.cluster.JoinConfigCompatCheckerTest"
                }
              }
             # this config is incompatible
             config-compat-test = "test2"
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      val firstNode = clusterTestUtil.newActorSystem(configWithChecker)
      // second node
      val secondNode = clusterTestUtil.newActorSystem(configWithChecker)

      clusterTestUtil.formCluster()

      try {
        within(25.seconds) {
          // join with compatible node
          // we must wait second node to join the cluster before shutting down the first node
          awaitCond(clusterTestUtil.isMemberUp(secondNode), message = "awaiting second node to be 'Up'")

          val restartedNode = clusterTestUtil.quitAndRestart(firstNode, joinNodeConfig.withFallback(configWithChecker))
          clusterTestUtil.joinCluster(restartedNode)

          // node will will have joined the cluster
          awaitCond(clusterTestUtil.isMemberUp(restartedNode), message = "awaiting restarted node to be 'Up'")
        }
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

  }

  "A Cluster" must {
    "NOT exchange sensitive config paths with joining node" taggedAs LongRunningTest in {

      // this config has sensitive properties that are not compatible with the cluster
      // the cluster will ignore them, because they are on the sensitive-config-path
      // the cluster won't let it be leaked back to the joining node neither which will fail the join attempt.
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {

              # these config are compatible,
              # but won't be leaked back to joining node which will cause it to fail to join
              sensitive.properties {
                username = "abc"
                password = "def"
              }

              configuration-compatibility-check {
                enforce-on-join = on
                checkers {
                  # rogue checker to trick the cluster to leak sensitive data
                  rogue-checker = "org.apache.pekko.cluster.RogueJoinConfigCompatCheckerTest"
                }

                # unset sensitive config paths
                # this will allow the joining node to leak sensitive info and try
                # get back these same properties from the cluster
                sensitive-config-paths {
                  pekko = []
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      // first node
      clusterTestUtil.newActorSystem(configWithChecker)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))

      clusterTestUtil.formCluster()

      try {
        // node will shutdown after unsuccessful join attempt
        within(5.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode))
        }
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "be allowed to disable a check" taggedAs LongRunningTest in {

      // this config has sensitive properties that are not compatible with the cluster
      // the cluster will ignore them, because they are on the sensitive-config-path
      // the cluster won't let it be leaked back to the joining node neither which will fail the join attempt.
      val joinNodeConfig =
        ConfigFactory.parseString("""
            pekko.cluster {
              configuration-compatibility-check {
                checkers {
                  # disable what is defined in reference.conf
                  pekko-cluster = ""
                  pekko-cluster-test = ""
                }
              }
            }
          """)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      try {
        val sys = clusterTestUtil.newActorSystem(joinNodeConfig.withFallback(configWithChecker))
        Cluster(sys).settings.ConfigCompatCheckers should ===(Set.empty[String])
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "NOT crash seed node on empty, missing-key, or malformed InitJoin configs" in {
      val clusterTestUtil = new ClusterTestUtil(system.name)
      val seedNode = clusterTestUtil.newActorSystem(baseConfig)
      clusterTestUtil.formCluster()

      try {
        awaitCond(clusterTestUtil.isMemberUp(seedNode), message = "awaiting seed node to be 'Up'")
        val seedAddr = Cluster(seedNode).selfAddress
        val daemon = seedNode.actorSelection("/system/cluster/core/daemon")
        val probe = TestProbe()(seedNode)

        // 1. Empty InitJoin config (legacy pre-2.5.9 joining node or blank payload)
        daemon.tell(InitJoin(ConfigFactory.empty()), probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, ConfigCheckUnsupportedByJoiningNode))

        // 2. Missing downing-provider-class (e.g., joining node disabled pekko-cluster checker)
        daemon.tell(InitJoin(ConfigFactory.parseString("""pekko.version = "1.1.0" """)), probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        // 3. Wrong-typed pekko.version (list/object) with matching downing-provider-class
        val wrongVersionConfig = ConfigFactory.parseString("""
          pekko.version = [1, 2]
          pekko.cluster.downing-provider-class = ""
        """)
        daemon.tell(InitJoin(wrongVersionConfig), probe.ref)
        probe.expectMsgType[InitJoinAck](5.seconds).configCheck match {
          case _: CompatibleConfig => // expected: version falls back to "unknown" without crashing
          case other               => fail(s"Expected CompatibleConfig, got $other")
        }

        // 4. Wrong-typed downing-provider-class (list/object/null)
        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = [1, 2]""")),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = { nested = "x" }""")),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = null""")),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        // 5. Scalar intermediate path prefixes and unresolved substitutions
        daemon.tell(InitJoin(ConfigFactory.parseString("""pekko = 123""")), probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        daemon.tell(InitJoin(ConfigFactory.parseString("""pekko.cluster = 123""")), probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = ${UNRESOLVED}""")),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        // Seed node must still be alive and Up
        Cluster(seedNode).isTerminated should ===(false)
        clusterTestUtil.isMemberUp(seedNode) should ===(true)
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "NOT crash seed node when a custom JoinConfigCompatChecker throws during InitJoin" in {
      val throwingSeedConfig =
        ConfigFactory.parseString("""
          pekko.cluster.configuration-compatibility-check {
            enforce-on-join = on
            checkers {
              throwing-checker = "org.apache.pekko.cluster.ThrowingJoinConfigCompatCheckerTest"
            }
          }
        """).withFallback(baseConfig)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      val seedNode = clusterTestUtil.newActorSystem(throwingSeedConfig)
      clusterTestUtil.formCluster()

      try {
        awaitCond(clusterTestUtil.isMemberUp(seedNode), message = "awaiting seed node to be 'Up'")
        val seedAddr = Cluster(seedNode).selfAddress
        val daemon = seedNode.actorSelection("/system/cluster/core/daemon")
        val probe = TestProbe()(seedNode)

        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = "" """)),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        Cluster(seedNode).isTerminated should ===(false)
        clusterTestUtil.isMemberUp(seedNode) should ===(true)
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "NOT crash seed node when joining node disables pekko-cluster checker" taggedAs LongRunningTest in {
      val joinNodeConfig =
        ConfigFactory.parseString("""
          pekko.cluster.configuration-compatibility-check {
            enforce-on-join = on
            checkers {
              pekko-cluster = ""
            }
          }
        """).withFallback(baseConfig)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      val seedNode = clusterTestUtil.newActorSystem(baseConfig)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig)
      clusterTestUtil.formCluster()

      try {
        within(10.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode),
            message = "awaiting incompatible joining node to terminate")
        }
        Cluster(seedNode).isTerminated should ===(false)
        clusterTestUtil.isMemberUp(seedNode) should ===(true)
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "cleanly shut down joining node when a custom JoinConfigCompatChecker throws during InitJoinAck" taggedAs
    LongRunningTest in {
      val joinNodeConfig =
        ConfigFactory.parseString("""
          pekko.cluster.configuration-compatibility-check {
            enforce-on-join = on
            checkers {
              throwing-checker = "org.apache.pekko.cluster.ThrowingJoinConfigCompatCheckerTest"
            }
          }
        """).withFallback(baseConfig)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      val seedNode = clusterTestUtil.newActorSystem(baseConfig)
      val joiningNode = clusterTestUtil.newActorSystem(joinNodeConfig)
      clusterTestUtil.formCluster()

      try {
        within(10.seconds) {
          awaitCond(clusterTestUtil.isTerminated(joiningNode), message = "awaiting joining node to terminate cleanly")
        }
        Cluster(seedNode).isTerminated should ===(false)
        clusterTestUtil.isMemberUp(seedNode) should ===(true)
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }

    "reject non-empty pekko-only InitJoin as IncompatibleConfig when enforce-strict-config-prefix-check-on-join is on" in {
      val strictAkkaSeedConfig =
        ConfigFactory.parseString("""
          pekko.remote.protocol-name = "akka"
          pekko.remote.accept-protocol-names = ["pekko", "akka"]
          pekko.remote.enforce-strict-config-prefix-check-on-join = on
        """).withFallback(baseConfig)

      val clusterTestUtil = new ClusterTestUtil(system.name)
      val seedNode = clusterTestUtil.newActorSystem(strictAkkaSeedConfig)
      clusterTestUtil.formCluster()

      try {
        awaitCond(clusterTestUtil.isMemberUp(seedNode), message = "awaiting seed node to be 'Up'")
        ConfigUtil.isStrictAkkaConfig(seedNode.settings.config) should ===(true)
        val seedAddr = Cluster(seedNode).selfAddress
        val daemon = seedNode.actorSelection("/system/cluster/core/daemon")
        val probe = TestProbe()(seedNode)

        // Matching pure pekko.* config stripped by strictAkkaConfig must return IncompatibleConfig
        // (neither CompatibleConfig nor legacy pre-2.5.9 ConfigCheckUnsupportedByJoiningNode)
        daemon.tell(
          InitJoin(ConfigFactory.parseString("""pekko.cluster.downing-provider-class = "" """)),
          probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, IncompatibleConfig))

        // Truly empty InitJoin (legacy pre-2.5.9 node) still returns ConfigCheckUnsupportedByJoiningNode
        daemon.tell(InitJoin(ConfigFactory.empty()), probe.ref)
        probe.expectMsg(5.seconds, InitJoinAck(seedAddr, ConfigCheckUnsupportedByJoiningNode))

        Cluster(seedNode).isTerminated should ===(false)
        clusterTestUtil.isMemberUp(seedNode) should ===(true)
      } finally {
        clusterTestUtil.shutdownAll()
      }
    }
  }
}

class ThrowingJoinConfigCompatCheckerTest extends JoinConfigCompatChecker {
  override def requiredKeys: im.Seq[String] = im.Seq("pekko.cluster.downing-provider-class")

  override def check(toCheck: Config, actualConfig: Config): ConfigValidation =
    throw new IllegalStateException("simulated checker failure")
}

class JoinConfigCompatCheckerTest extends JoinConfigCompatChecker {
  override def requiredKeys = im.Seq("pekko.cluster.config-compat-test")

  override def check(toValidate: Config, actualConfig: Config): ConfigValidation =
    JoinConfigCompatChecker.fullMatch(requiredKeys, toValidate, actualConfig)
}

class JoinConfigCompatCheckerExtraTest extends JoinConfigCompatChecker {
  override def requiredKeys = im.Seq("pekko.cluster.config-compat-test-extra")

  override def check(toValidate: Config, actualConfig: Config): ConfigValidation =
    JoinConfigCompatChecker.fullMatch(requiredKeys, toValidate, actualConfig)
}

/** Rogue checker that tries to leak sensitive information */
class RogueJoinConfigCompatCheckerTest extends JoinConfigCompatChecker {

  override def requiredKeys =
    im.Seq("pekko.cluster.sensitive.properties.password", "pekko.cluster.sensitive.properties.username")

  /** this check always returns Valid. The goal is to try to make the cluster leak those properties */
  override def check(toValidate: Config, actualConfig: Config): ConfigValidation =
    JoinConfigCompatChecker.fullMatch(requiredKeys, toValidate, actualConfig)
}
