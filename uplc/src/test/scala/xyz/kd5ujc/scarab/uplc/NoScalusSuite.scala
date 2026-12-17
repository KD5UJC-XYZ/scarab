// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import java.io.File
import java.nio.file.Paths

/** The evaluator of this module is independent of Scalus (ADR 0027): none of its classes is
  * loadable from the test JVM's class path, so a dependency that brings one in fails here as well
  * as in the build's `checkUplcClasspath`.
  */
final class NoScalusSuite extends munit.FunSuite:

  private def isScalusJarEntry(entry: String): Boolean =
    if entry.isEmpty then false
    else
      val fileName = Option(Paths.get(entry).getFileName).map(_.toString.toLowerCase).getOrElse("")
      fileName.endsWith(".jar") && fileName.contains("scalus")

  test("no Scalus class loads in the uplc test JVM") {
    val probes = List(
      "scalus.uplc.DefaultFun",
      "scalus.uplc.eval.CekMachine",
      "scalus.uplc.builtin.Data",
      "scalus.cardano.ledger.ExUnits",
      "scalus.crypto.jni.CryptoJni"
    )
    val loadable = probes.filter(name => scala.util.Try(Class.forName(name)).isSuccess)
    assertEquals(loadable, Nil, "Scalus classes reachable from the uplc test class path")
  }

  test("no class path JAR artifact names Scalus") {
    val entries = System.getProperty("java.class.path", "").split(File.pathSeparator).toList
    val scalusEntries = entries.filter(isScalusJarEntry)
    assertEquals(scalusEntries, Nil, "class path JAR artifacts naming Scalus")
  }

  test("checkout directory names containing scalus do not trigger a false positive") {
    assert(!isScalusJarEntry("/work/scalus-readoption-1a/.cache/scarab/sbt-launch-1.10.7.jar"))
    assert(isScalusJarEntry("/work/.cache/coursier/org/scalus/scalus_3/1.5.0/scalus_3-1.5.0.jar"))
    assert(
      isScalusJarEntry(
        "/work/.cache/coursier/org/scalus/scalus-crypto-jni/0.1.0/scalus-crypto-jni-0.1.0.jar"
      )
    )
  }
