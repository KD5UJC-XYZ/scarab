// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.{FileDescriptor, FileOutputStream, IOException, OutputStream}
import java.nio.file.{Files, Path}
import scala.util.control.Exception.catching
import cats.syntax.all.*

/** The turn at one destination: who holds it writes, and the others wait. Two writers at once on
  * one pipe mix their lines, since a pipe writes whole only what fits in `PIPE_BUF`, so everything
  * that writes to one destination takes its turn there. It is held by a thread for one write, on a
  * thread that may block, never by a fiber that logs.
  */
private[node] final class Turn:
  def apply[A](write: => A): A = synchronized(write)

/** stdout or stderr as the node writes it: whole lines to the process's descriptor, whose write
  * raises for the write that fails, where `println` only sets an error flag (ADR 0028, amendment of
  * 2026-12-16), one at a time under the stream's [[Turn]].
  *
  * There is one of each in the process ([[StandardStream.Out]], [[StandardStream.Err]]), as there
  * is one descriptor of each: a value made per log would neither share its turn with what writes to
  * stderr where no log is open, nor let go of its `FileOutputStream`, which the descriptor keeps.
  * It keeps nothing else, and never closes the descriptor, which is the process's.
  */
private[node] final class StandardStream private[log] (out: OutputStream):
  private[node] val turn: Turn = new Turn

  /** `bytes` written whole at `turn`, the turn of the destination this stream leads to. Blocks
    * while the stream takes nothing; an `IOException` is this write's failure.
    */
  private[log] def write(bytes: Array[Byte], turn: Turn): Unit = turn(out.write(bytes))

private[node] object StandardStream:
  val Out: StandardStream = new StandardStream(new FileOutputStream(FileDescriptor.out))
  val Err: StandardStream = new StandardStream(new FileOutputStream(FileDescriptor.err))

  /** `System.err` as the process had it when this was first used. */
  private val own = System.err

  /** `text` on `System.err`: what is said outside the log (a sink's reports, a failed start's line,
    * a warning with no log open). At stderr's turn, unless a program has put another stream there:
    * that one is not the descriptor's, and does not wait for it. As `println` it does not raise.
    * Blocks while the stream takes nothing.
    */
  private[node] def errorln(text: String): Unit =
    val err = System.err
    if err eq own then Err.turn(err.println(text)) else err.println(text)

/** Where a descriptor or a path leads, by the device and inode of the file there: one file, pipe,
  * socket or terminal has one. A device that gives each opening an endpoint of its own does not:
  * two masters of pseudo-terminals share the identity of `/dev/ptmx`, and the terminals of two
  * sessions, each opened as its own `/dev/tty`, share that of `/dev/tty`. So a character device has
  * an identity only where its number is one terminal's ([[Destination.terminal]]).
  */
private[log] final case class Destination(device: Long, inode: Long)

private[log] object Destination:
  private val TypeMask = 0xf000L
  private val CharacterDevice = 0x2000L

  /** Whether the device number is that of one terminal, by the numbers Linux gives them
    * (`Documentation/admin-guide/devices.txt`): the virtual consoles and serial lines (major 4),
    * and the slaves of pseudo-terminals (majors 136 to 143). The devices that lead to a terminal
    * chosen elsewhere are none: `/dev/tty0`, the console in front (4, 0), and major 5, a process's
    * own terminal, the system console and `/dev/ptmx`.
    */
  def terminal(device: Long): Boolean =
    val major = ((device >> 8) & 0xfffL) | ((device >> 32) & 0xfffff000L)
    val minor = (device & 0xffL) | ((device >> 12) & 0xffffff00L)
    (major == 4 && minor > 0) || (major >= 136 && major <= 143)

  /** The file at `path`, its links followed, if its identity can be read and is one endpoint's.
    * Blocks for the file system.
    */
  def of(path: Path): Option[Destination] =
    catching(
      classOf[IOException],
      classOf[UnsupportedOperationException],
      classOf[IllegalArgumentException],
      classOf[SecurityException]
    ).opt(Files.readAttributes(path, "unix:mode,rdev,dev,ino")).flatMap { read =>
      def number(name: String): Option[Long] =
        Option(read.get(name)).collect { case n: Number => n.longValue }
      (number("mode"), number("rdev"), number("dev"), number("ino")).flatMapN {
        (mode, rdev, device, inode) =>
          Option.when((mode & TypeMask) != CharacterDevice || terminal(rdev))(
            Destination(device, inode)
          )
      }
    }

/** Where stdout and stderr lead, where that is known: whose turn a writer of a destination takes.
  * The writers of one destination take turns; the writers of two never wait on each other, so that
  * a stdout nobody reads cannot hold back stderr.
  */
private[log] final case class Destinations(out: Option[Destination], err: Option[Destination]):
  /** stdout's turn: stderr's when the two are one, as `2>&1` makes them. */
  def stdout: Turn = at(out).getOrElse(StandardStream.Out.turn)

  /** The turn of the standard stream that leads to `destination`, if one is known to: stderr's when
    * both do.
    */
  def at(destination: Option[Destination]): Option[Turn] =
    destination.flatMap(d =>
      if err.contains(d) then Some(StandardStream.Err.turn)
      else Option.when(out.contains(d))(StandardStream.Out.turn)
    )

private[log] object Destinations:
  /** Read through `/dev/fd`. Blocks for the file system. */
  def read(): Destinations =
    Destinations(Destination.of(Path.of("/dev/fd/1")), Destination.of(Path.of("/dev/fd/2")))
