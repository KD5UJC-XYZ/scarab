// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import munit.CatsEffectSuite

import ProcessText.{Generation, Stat, Work}

class ResourceStatsSuite extends CatsEffectSuite:
  /** Fields 3 to 42 of a `stat` line after the name: the state, then each field's own number, but
    * for the times under test.
    */
  private def fields(user: Long, system: Long, blocked: Long): String =
    ("S" +: (4 to 44).map {
      case 14 => user.toString
      case 15 => system.toString
      case 42 => blocked.toString
      case n  => n.toString
    }).mkString(" ")

  test("a stat line's times are found after a name with blanks and parentheses") {
    List("main", "GC Thread#0", "a) (b) 1 2").foreach(name =>
      assertEquals(
        Stat.parse(s"4242 ($name) ${fields(70, 9, 3)}\n"),
        Some(Stat(name, 79, 3)),
        name
      )
    )
  }

  test("a line that is not a stat line has no reading") {
    List("", "4242", "4242 (java", "4242 (java) S 1 2", ")(").foreach(text =>
      assertEquals(Stat.parse(text), None, text)
    )
  }

  test("a value of a key: value file, with or without a unit") {
    val text = "VmHWM:\t  90 kB\nVmRSS:\t  1234 kB\nThreads:\t41\nread_bytes: 4096\n"
    assertEquals(ProcessText.valueOf(text, "VmRSS"), Some(1234L))
    assertEquals(ProcessText.valueOf(text, "Threads"), Some(41L))
    assertEquals(ProcessText.valueOf(text, "read_bytes"), Some(4096L))
    assertEquals(ProcessText.valueOf(text, "write_bytes"), None)
  }

  test("the collectors' threads are told from the program's") {
    List("GC Thread#12", "G1 Main Marker", "G1 Conc#0", "G1 Service", "ZWorkerYoung#1").foreach(
      name => assertEquals(Work.named(name), Work.Collector, name)
    )
    List("main", "io-compute-1", "VM Thread", "C2 CompilerThre", "rocksdb:low").foreach(name =>
      assertEquals(Work.named(name), Work.Program, name)
    )
  }

  test("a collector's bean counts for the generation it collects, or for none") {
    assertEquals(Generation.collectedBy("G1 Young Generation"), Some(Generation.Young))
    assertEquals(Generation.collectedBy("G1 Old Generation"), Some(Generation.Old))
    assertEquals(Generation.collectedBy("ZGC Minor Pauses"), None)
  }

  test("two readings of this process: present, plausible and never going back") {
    for
      sampler <- ResourceStats.Sampler.create[IO]
      first <- sampler.sample
      // something to count between the two
      _ <- IO(Vector.fill(1000)(new Array[Byte](10000)).map(_.length).sum)
      second <- sampler.sample
    yield (first, second) match
      case (Some(a), Some(b)) =>
        assert(a.threads > 1 && a.residentBytes > 1000000 && a.centiCpu > 0, a.toString)
        assertEquals(a.centiMutator + a.centiGc, a.centiCpu)
        val rising = List[ResourceStats => Long](
          _.centiCpu,
          _.centiGc,
          _.centiMutator,
          _.majorCollections,
          _.minorCollections,
          _.readBytes,
          _.writtenBytes
        )
        rising.foreach(of => assert(of(b) >= of(a), s"$a $b"))
        assert(b.allocatedBytes > a.allocatedBytes, s"$a $b")
      case other => fail(s"no reading: $other")
  }
