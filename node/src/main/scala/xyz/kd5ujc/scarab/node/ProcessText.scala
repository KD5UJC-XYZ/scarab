// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*

/** The text a [[ResourceStats]] reading is made of: the kernel's files of the process and HotSpot's
  * names of its threads and collectors, as typed values.
  */
private[node] object ProcessText:
  /** A `stat` file of `/proc`, of a process or a thread: its name, its user and system time and its
    * time waiting for block I/O, in the kernel's ticks, which are hundredths of a second
    * (`USER_HZ`), as the reference also takes them.
    */
  final case class Stat(name: String, centiCpu: Long, centiBlockIo: Long)

  object Stat:
    /** The name is in parentheses and may hold both blanks and parentheses, so the fields are
      * counted from the last one: `utime` and `stime` are the 14th and 15th of proc(5), and
      * `delayacct_blkio_ticks` the 42nd.
      */
    def parse(text: String): Option[Stat] =
      val (open, close) = (text.indexOf('('), text.lastIndexOf(')'))
      val fields = text.drop(close + 1).trim.split("\\s+").toVector
      def field(number: Int): Option[Long] = fields.lift(number - 3).flatMap(_.toLongOption)
      Option
        .when(open >= 0 && close > open)(text.substring(open + 1, close))
        .flatMap(name =>
          (field(14), field(15), field(42))
            .mapN((user, system, blocked) => Stat(name, user + system, blocked))
        )

  /** The number `key` has in a file of `key: value` lines (`/proc/self/status`, `/proc/self/io`),
    * without its unit.
    */
  def valueOf(text: String, key: String): Option[Long] =
    text.linesIterator
      .collectFirst { case line if line.startsWith(s"$key:") => line.drop(key.length + 1).trim }
      .flatMap(_.takeWhile(_.isDigit).toLongOption)

  /** What a thread of the process works for. */
  enum Work:
    case Collector, Program

  object Work:
    /** By the name the JVM gives the thread, which the kernel cuts to 15 characters: HotSpot's for
      * the threads of G1, of the parallel collector, of ZGC and of Shenandoah. A serial collection
      * runs on the `VM Thread`, which does other work too and is not counted.
      */
    def named(thread: String): Work =
      val collectors =
        List("GC Thread#", "G1 ", "ZWorker", "ZDriver", "ZDirector", "ZUncommitter", "Shenandoah")
      if collectors.exists(thread.startsWith(_)) then Collector else Program

  /** The part of the heap a collector collects. */
  enum Generation:
    case Young, Old

  object Generation:
    /** By HotSpot's name of the collector's bean. The old generation's are G1's full collections
      * and the pauses of its concurrent cycles, Remark and Cleanup, which its concurrent bean
      * counts (so two for one cycle). None for a name not here, as for ZGC's beans of its pauses,
      * whose cycles another bean counts.
      */
    def collectedBy(collector: String): Option[Generation] = collector match
      case "G1 Young Generation" | "PS Scavenge" | "Copy" | "ZGC Minor Cycles" => Some(Young)
      case "G1 Old Generation" | "G1 Concurrent GC" | "PS MarkSweep" | "MarkSweepCompact" |
          "ZGC Major Cycles" | "Shenandoah Cycles" =>
        Some(Old)
      case _ => None
