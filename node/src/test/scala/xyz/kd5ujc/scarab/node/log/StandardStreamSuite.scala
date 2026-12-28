// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.OutputStream
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import cats.effect.{Deferred, IO}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.storage.StorageTestKit

/** The process's standard streams as everything that writes to them shares them, and the libraries'
  * way to the log: whole lines one at a time, and no line on its way to a log that has closed.
  */
class StandardStreamSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private def warning(message: String): NodeEvent.Library =
    NodeEvent.Library("org.http4s.test", Severity.Warning, message, None)

  test("lines written at once to one stream are written one at a time") {
    val inside = new AtomicInteger(0)
    val overlapped = new AtomicBoolean(false)
    val written = new AtomicInteger(0)
    val out = new OutputStream:
      def write(byte: Int): Unit = ()
      override def write(bytes: Array[Byte]): Unit =
        if inside.incrementAndGet() != 1 then overlapped.set(true)
        written.addAndGet(bytes.count(_ == '\n'))
        inside.decrementAndGet()
        ()
    val stream = new StandardStream(out)
    (1 to 8).toList
      .parTraverse_(_ =>
        IO.blocking((1 to 2000).foreach(n => stream.write(s"line $n\n".getBytes, stream.turn)))
      )
      .map { _ =>
        assertEquals(written.get, 16000)
        assert(!overlapped.get, "two writes at once")
      }
  }

  test("once the way to the log has closed, no line is on its way there") {
    // each round closes the way while a library's thread logs without a pause; what the log is
    // reached through is released right after, as the dispatcher is, and must not be called then
    val event = warning("racing")
    (1 to 2000).toList.traverse_ { round =>
      val route = new LibraryRoute
      val released = new AtomicBoolean(false)
      val late = new AtomicBoolean(false)
      val stop = new AtomicBoolean(false)
      val handed = new AtomicInteger(0)
      for
        logging <- Deferred[IO, Unit]
        opened <- route
          .open[IO](
            _ => true,
            _ => if released.get then late.set(true) else { handed.incrementAndGet(); () }
          )
          .allocated
        library <- (IO(route.emit(event)) *> logging.complete(()) *>
          IO.blocking(while !stop.get do route.emit(event))).start
        _ <- logging.get
        open <- IO(route.emit(event))
        before <- IO(handed.get)
        _ <- opened._2 *> IO(released.set(true))
        after <- IO(route.emit(event))
        _ <- IO(stop.set(true)) *> library.joinWithNever
      yield
        assert(open && before > 0, s"round $round: no line reached the open log")
        assert(!late.get, s"round $round: a line reached the log after its release")
        assert(!after, "a line was taken with no log open")
    }
  }

  test("a device that gives each opening an endpoint of its own has no identity; a file has one") {
    for
      file <- IO.blocking(Files.createTempFile("scarab-destination", ""))
      link = file.resolveSibling(s"${file.getFileName}.link")
      _ <- IO.blocking(Files.createSymbolicLink(link, file))
      ptmx <- IO.blocking(Files.exists(Path.of("/dev/ptmx")))
      _ = assume(ptmx, "no /dev/ptmx")
      found <- IO.blocking(
        List(file, link, Path.of("/dev/ptmx"), Path.of("/none")).map(Destination.of)
      )
      _ <- IO.blocking { Files.delete(link); Files.delete(file) }
    yield found match
      case List(Some(one), Some(linked), None, None) => assertEquals(one, linked)
      case other                                     => fail(s"identities: $other")
  }

  test("the device numbers of terminals: consoles and pseudo-terminals' slaves, no selector's") {
    def device(major: Long, minor: Long): Long =
      (major << 8) | (minor & 0xff) | ((minor >> 8) << 20)
    assertEquals(
      List(
        (4, 0),
        (4, 64),
        (5, 0),
        (5, 1),
        (5, 2),
        (136, 0),
        (136, 700),
        (143, 1),
        (144, 0),
        (1, 3)
      )
        .map((major, minor) => (major, minor) -> Destination.terminal(device(major, minor)))
        .collect { case (number, true) => number },
      List((4, 64), (136, 0), (136, 700), (143, 1))
    )
  }

  test("a log file that is a device keeps its path, however much is written") {
    StorageTestKit.tempDir.use { tmp =>
      val dir = tmp.toNioPath
      val link = dir.resolve("log")
      val settings = LogSettings(
        stdout = None,
        file = Some(FileSink(link, Format.Json, maxBytes = 1, keep = 1))
      )
      for
        _ <- IO.blocking(Files.createSymbolicLink(link, Path.of("/dev/null")))
        _ <- LogRouter
          .resource[IO](settings)
          .use(router => (1 to 3).toList.traverse_(_ => router.emit(NodeEvent.Listening("a"))))
        left <- IO.blocking(
          (Files.isSymbolicLink(link), Option(dir.toFile.list).toList.flatMap(_.toList))
        )
      yield assertEquals(left, (true, List("log")))
    }
  }

  test("whose turn a destination is: stderr's where it leads there, stdout's where only it does") {
    val (a, b, c) = (Destination(1, 1), Destination(1, 2), Destination(1, 3))
    val (out, err) = (StandardStream.Out.turn, StandardStream.Err.turn)
    assert(Destinations(Some(a), Some(a)).stdout eq err)
    assert(Destinations(Some(a), Some(b)).stdout eq out)
    // two streams of unknown destinations are two
    assert(Destinations(None, None).stdout eq out)
    val apart = Destinations(Some(a), Some(b))
    assert(apart.at(Some(a)).exists(_ eq out))
    assert(apart.at(Some(b)).exists(_ eq err))
    assert(
      List(apart.at(Some(c)), apart.at(None), Destinations(None, None).at(None)).forall(_.isEmpty)
    )
  }
