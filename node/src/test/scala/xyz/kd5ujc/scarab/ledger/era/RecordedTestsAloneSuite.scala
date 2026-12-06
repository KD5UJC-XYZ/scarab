// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.FlatRecorded

/** Every recorded test (`FlatRecorded.recordedTest`) passes run alone: each in a suite of its own,
  * made afresh, no other test run before it. A test that judged a case through state another test
  * set up (a lazy value first read inside it) would record its rows under the wrong tag, or miss
  * them, when run alone; this runs each so. The suites are the recorded suites of the ledger's and
  * the node's tests, found among their compiled classes.
  */
class RecordedTestsAloneSuite extends FunSuite:
  override val munitTimeout: Duration = Duration(30, "min")

  /** The concrete recorded suites of the test classes beside `FlatRecorded` and beside this one. */
  private lazy val suites: Vector[Class[? <: FlatRecorded]] =
    val loader = getClass.getClassLoader
    Vector(classOf[FlatRecorded], getClass)
      .map(c => Path.of(c.getProtectionDomain.getCodeSource.getLocation.toURI))
      .distinct
      .flatMap { root =>
        Files
          .walk(root)
          .iterator
          .asScala
          .map(root.relativize(_).toString)
          .filter(n => n.endsWith(".class") && !n.contains('$'))
          .map(_.stripSuffix(".class").replace(java.io.File.separatorChar, '.'))
          .toVector
      }
      .map(Class.forName(_, false, loader))
      .filter(c =>
        classOf[FlatRecorded].isAssignableFrom(c) &&
          !java.lang.reflect.Modifier.isAbstract(c.getModifiers) &&
          c.getConstructors.exists(_.getParameterCount == 0)
      )
      .map(_.asSubclass(classOf[FlatRecorded]))
      .sortBy(_.getName)

  test("the recorded suites are found") {
    assert(suites.size > 30, suites.map(_.getName).toString)
  }

  test("every recorded test passes run alone, in a suite of its own") {
    // every tag of the recordings is a test run here
    assert(suites.map(_.getConstructor().newInstance().recordedTitles.size).sum >= 340)
    val failed = suites.flatMap { c =>
      c.getConstructor().newInstance().recordedTitles.flatMap { title =>
        // a fresh suite for each test, so that nothing another test did is there
        val suite = c.getConstructor().newInstance()
        // the title names one test of the suite: two tests of one title would run the first twice
        val test = suite.munitTests().filter(_.name == title).toList match
          case only :: Nil => only
          case found       => fail(s"${c.getSimpleName}: $title: ${found.size} tests of that title")
        scala.util
          .Try(Await.result(suite.munitTestTransform(test).body(), Duration.Inf))
          .failed
          .toOption
          .map(e => s"${c.getSimpleName}: $title: $e")
      }
    }
    assertEquals(failed, Vector.empty)
  }
