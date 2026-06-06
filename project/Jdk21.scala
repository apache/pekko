/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

import sbt.Keys.*
import sbt.*

object Jdk21 extends AutoPlugin {
  import JdkOptions.JavaVersion.*

  private val supportedJavaLTSVersions = List("21")

  lazy val CompileJdk21 = config("CompileJdk21").extend(Compile)

  lazy val TestJdk21 = config("TestJdk21").extend(Test).extend(CompileJdk21)

  lazy val ScalaSourceDirectories: Seq[String] = getAdditionalSourceDirectoryNames("scala")
  lazy val ScalaTestSourceDirectories: Seq[String] = getAdditionalSourceDirectoryNames("scala", isTest = true)

  lazy val JavaSourceDirectories: Seq[String] = getAdditionalSourceDirectoryNames("java")
  lazy val JavaTestSourceDirectories: Seq[String] = getAdditionalSourceDirectoryNames("java", isTest = true)

  lazy val additionalSourceDirectories =
    getAdditionalSourceDirectories(Compile, ScalaSourceDirectories ++ JavaSourceDirectories)

  lazy val additionalTestSourceDirectories =
    getAdditionalSourceDirectories(Test, ScalaTestSourceDirectories ++ JavaTestSourceDirectories)

  private def getAdditionalSourceDirectoryNames(language: String, isTest: Boolean = false): Seq[String] = {
    for {
      version <- supportedJavaLTSVersions if version.toInt <= majorVersion
    } yield {
      if (isTest) {
        s"$language-jdk$version-only"
      } else {
        s"$language-jdk-$version"
      }
    }
  }

  private def getAdditionalSourceDirectories(task: Configuration, sourceDirectoryNames: Seq[String]) = Def.setting {
    for (sourceDirectoryName <- sourceDirectoryNames)
      yield (task / sourceDirectory).value / sourceDirectoryName
  }

  lazy val compileJdk21Settings = Seq(
    unmanagedSourceDirectories := additionalSourceDirectories.value,
    scalacOptions := PekkoBuild.DefaultScalacOptions.value ++ Seq("-release", majorVersion.toString),
    javacOptions := PekkoBuild.DefaultJavacOptions ++ Seq("--release", majorVersion.toString))

  lazy val testJdk21Settings = Seq(
    unmanagedSourceDirectories := additionalTestSourceDirectories.value,
    scalacOptions := PekkoBuild.DefaultScalacOptions.value ++ Seq("-release", majorVersion.toString),
    javacOptions := PekkoBuild.DefaultJavacOptions ++ Seq("--release", majorVersion.toString),
    compile := Def.uncached { compile.dependsOn(CompileJdk21 / compile).value },
    classpathConfiguration := Def.uncached { TestJdk21 },
    externalDependencyClasspath := Def.uncached { (Test / externalDependencyClasspath).value })

  lazy val compileSettings = Seq(
    // It might have been more 'neat' to add the jdk21 products to the jar via packageBin/mappings, but that doesn't work with the OSGi plugin,
    // so we add them to the fullClasspath instead.
    //    Compile / packageBin / mappings
    //      ++= (CompileJdk21 / products).value.flatMap(Path.allSubpaths),
    // Since sbt-osgi upgrade to 0.9.5, the fullClasspath is no longer used on packaging when use sbt-osgi, so we have to
    // add jdk21 products to dependencyClasspathAsJars instead.
    //    Compile / fullClasspath ++= (CompileJdk21 / exportedProducts).value)
    Compile / dependencyClasspathAsJars := Def.uncached {
      (Compile / dependencyClasspathAsJars).value ++ (CompileJdk21 / exportedProducts).value
    })

  // In sbt 2, `test` is an InputTask; use toTask("") to convert to a Task
  lazy val testSettings = Seq((Test / test) := {
    (Test / test).toTask("").value
    (TestJdk21 / test).toTask("").value
  })

  override lazy val trigger = noTrigger
  override lazy val projectConfigurations = Seq(CompileJdk21)
  override lazy val projectSettings =
    inConfig(CompileJdk21)(Defaults.compileSettings) ++
    inConfig(CompileJdk21)(compileJdk21Settings) ++
    compileSettings ++
    inConfig(TestJdk21)(Defaults.testSettings) ++
    inConfig(TestJdk21)(testJdk21Settings) ++
    testSettings
}
