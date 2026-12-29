// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import munit.FunSuite
import scala.collection.mutable
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.ledger.{ForgeError, ForgeKeyProblem}

/** The whole space of a KES key file and its stage (ADR 0015, the amendments of 2026-12-28): every
  * start state of the two names, both protocols, the write-back and the recovery, and at every
  * operation and checkpoint a failure, a crash, a key file or a stage that goes, is replaced by
  * another key or cannot be read; then the write-back again, a SIGHUP and a restart. What must hold
  * is checked before each operation, which is what a crash there leaves, and at the end.
  *
  * The key in memory is `Own(2)`. The files are real, the forces to disk are counted, not made.
  *
  * What is left out of the rules, each a limit the ADR states:
  *   - zeros put in the key file from outside look like the node's own erasure, so a start takes
  *     the stage beside them, whichever period it is at ([[recoverable]]);
  *   - other damage beside a whole stage refuses a start, though the stage may be the later key
  *     ([[recoverable]]), and beside a damaged stage it is not repaired by a write-back
  *     ([[writable]]);
  *   - a file moved back by the second exchange puts an earlier period in the key file again, with
  *     the later key whole at the stage's name ([[Run.check]]);
  *   - what is put at a name between the last look at it and the step after it is lost: no file is
  *     replaced there (the `window` of [[Run.step]]).
  */
class KesFilesSpaceSuite extends FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private enum Held:
    case Own(period: Int)
    case Other(seed: Int)
    case Scrubbed, Damaged, Unreadable, Absent

    /** The period of the key in memory's own key, if it is that. */
    def own: Option[Int] = this match
      case Own(period)                                         => Some(period)
      case Other(_) | Scrubbed | Damaged | Unreadable | Absent => None
    def other: Option[Int] = this match
      case Other(seed)                                       => Some(seed)
      case Own(_) | Scrubbed | Damaged | Unreadable | Absent => None

  import Held.*

  private val Memory = 2
  private val starts =
    Vector(Own(1), Own(2), Own(3), Other(40), Scrubbed, Damaged, Unreadable, Absent)

  private def key(seed: Int, period: Int): Sum6KesSigning.SigningKey =
    val made = Sum6KesSigning.generate(Bytes.fromArray(Array.fill(32)(seed.toByte))).toOption.get
    made.evolveTo(period).toOption.get
    made
  private def envelope(key: Sum6KesSigning.SigningKey): Vector[Byte] =
    LegacyKeyFiles.kesEnvelope("k", key).toOption.get.getBytes(StandardCharsets.UTF_8).toVector

  private val OwnSeed = 39
  private val keys: Map[Held, Sum6KesSigning.SigningKey] =
    Vector(1, 2, 3).map(p => Own(p) -> key(OwnSeed, p)).toMap ++
      Vector(40, 41, 42).map(s => Other(s) -> key(s, 1))
  private val whole: Map[Held, Vector[Byte]] = keys.view.mapValues(envelope).toMap
  private val named: Map[Vector[Byte], Held] = whole.map(_.swap)
  private val unreadable = "unreadable".getBytes(StandardCharsets.UTF_8).toVector

  private def bytesOf(held: Held): Option[Vector[Byte]] = held match
    case Own(_) | Other(_) => Some(whole(held))
    case Scrubbed          => Some(Vector.fill(whole(Own(1)).size)(0.toByte))
    case Damaged           => Some(whole(Own(2)).dropRight(40))
    case Unreadable        => Some(unreadable)
    case Absent            => None

  private def heldAt(file: Path): Held =
    if !Files.exists(file) then Absent
    else
      val bytes = Files.readAllBytes(file).toVector
      named.getOrElse(
        bytes,
        if bytes == unreadable then Unreadable
        else if bytes.contains(0.toByte) then Scrubbed
        else Damaged
      )

  private enum Fault:
    /** The operation fails, a write of it after half its bytes. */
    case Fails
    case KeyFileGoes, KeyFileReplaced, KeyFileLater, KeyFileUnread
    case StageGoes, StageReplaced, StageEarlier, StageUnread

  private enum Doing:
    case WriteBack, Recovery

  private final case class Dir(root: Path):
    val file: Path = root.resolve("kes.skey")
    val next: Path = root.resolve("kes.skey.next")
    def put(at: Path, held: Held): Unit = bytesOf(held) match
      case None => val _ = Files.deleteIfExists(at)
      case Some(bytes) =>
        val made = root.resolve("made")
        Files.write(made, bytes.toArray)
        val _ = Files.move(
          made,
          at,
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING
        )
    def state: (Held, Held) = (heldAt(file), heldAt(next))
    def set(state: (Held, Held)): Unit =
      put(file, state._1)
      put(next, state._2)

  /** One write-back or recovery with at most one fault, at the `n`th point. */
  private final class Run(dir: Dir, renames: Boolean, fault: Option[(Int, Fault)], clue: => String)
      extends KesFiles.FileOps:
    import dir.{file, next}
    private var point = 0
    private var unread = Option.empty[Path]
    private var dirty = false
    private var forced = false
    private var stageForced = false
    private var moved = false
    private var renamed = false
    private var last = dir.state
    private var ownStage = false

    /** The states a crash can leave: as they are before each operation. */
    val crashes: mutable.LinkedHashSet[(Held, Held)] = mutable.LinkedHashSet.empty

    /** The newest whole key of the node's own that no one outside took away: some name holds it, or
      * a later one, at every moment.
      */
    private var newest = own(last)
    private var others = Vector(last._1, last._2).flatMap(_.other).toSet

    def crossed: Boolean = fault.forall(_._1 < point)
    private def own(s: (Held, Held)): Int = Vector(s._1, s._2).flatMap(_.own).maxOption.getOrElse(0)

    /** A broken rule found inside an operation, which the code under test takes for a failure. */
    private var broken = Option.empty[AssertionError]

    def check(): Unit =
      broken.foreach(e => throw e)
      try sound()
      catch
        case e: AssertionError =>
          broken = Some(e)
          throw e

    private def sound(): Unit =
      val now = dir.state
      if now != last then
        assert(own(now) >= newest, s"$clue: $newest is lost: $last, then $now")
        assert(
          others.subsetOf(Vector(now._1, now._2).flatMap(_.other).toSet),
          s"$clue: another key is erased: $last, then $now"
        )
        (last._1.own, now._1.own) match
          // the later key is whole at the stage's name, moved back there by the second exchange
          case (Some(was), Some(is)) if is < was => assert(now._2.own.exists(_ >= was), clue)
          case _                                 => ()
        // a whole key of the node's own is erased only beside one on disk, or, the node's own new
        // stage, beside a key file taken away
        if !moved && last._1.own.isDefined && Set(Scrubbed, Damaged).contains(now._1) then
          assert(stageForced, s"$clue: the stage is not on disk: $last, then $now")
        if !moved && last._2.own.isDefined && Set(Scrubbed, Damaged).contains(now._2) then
          assert(
            (forced && !dirty) || (ownStage && now._1.own.isEmpty),
            s"$clue: the key file is not on disk: $last, then $now"
          )
        last = now
        moved = false
      crashes += now

    private def outside(change: => Unit): Unit =
      check()
      val before = last
      change
      last = dir.state
      // the key file taken away with a whole key in it: the node's new stage beside it may go
      val stage =
        if ownStage && last._1 != before._1 && before._1.own.isDefined then Absent else last._2
      newest = own((last._1, stage))
      others = Vector(last._1, last._2).flatMap(_.other).toSet

    private def act(what: Fault, halfway: => Unit): Unit = what match
      case Fault.Fails =>
        halfway
        throw new IOException(s"injected at $point")
      case Fault.KeyFileGoes     => outside(dir.put(file, Absent))
      case Fault.KeyFileReplaced => outside(dir.put(file, Other(41)))
      case Fault.KeyFileLater    => outside(dir.put(file, Own(3)))
      case Fault.StageGoes       => outside(dir.put(next, Absent))
      case Fault.StageReplaced   => outside(dir.put(next, Other(42)))
      case Fault.StageEarlier    => outside(dir.put(next, Own(1)))
      case Fault.KeyFileUnread   => unread = Some(file)
      case Fault.StageUnread     => unread = Some(next)

    /** @param window
      *   No look lies between this point and the step after it.
      */
    private def step(window: Boolean = false, halfway: => Unit = ()): Unit =
      check()
      val here = point
      point += 1
      fault match
        case Some((`here`, what)) if !(window && what != Fault.Fails) => act(what, halfway)
        case _                                                        => ()

    override def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
      def half: Unit =
        val part = bytes.duplicate()
        part.limit(part.position() + part.remaining() / 2)
        val _ = channel.write(part, position)
      step(window = true, half)
      super.write(channel, bytes, position)
    override def force(channel: FileChannel, metadata: Boolean): Unit = step(window = true)
    override def forceDirectoryAfterRename(channel: FileChannel): Unit =
      step()
      dirty = false
      forced = true
    override def forceDirectoryBeforeErase(channel: FileChannel): Unit =
      step()
      stageForced = true
    override def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
      step(window = true)
      ownStage = true
      stageForced = false
      super.envelope(key)(use)
    override def rename(from: Path, to: Path): Unit =
      step(window = true)
      super.rename(from, to)
      renamed = true
      dirty = true
    override def exchange(from: Path, to: Path): KesFiles.Exchange =
      val failed =
        try
          step()
          false
        catch case _: IOException => true
      if failed then KesFiles.Exchange.Failed(5)
      else if renames then KesFiles.Exchange.Unsupported(NoExchange.Refused(22))
      else if !Files.exists(from) || !Files.exists(to) then KesFiles.Exchange.Absent
      else
        val aside = dir.root.resolve("aside")
        Files.move(to, aside)
        Files.move(from, to)
        Files.move(aside, from)
        dirty = true
        moved = true
        KesFiles.Exchange.Swapped
    override def checkpoint(at: KesFileBoundary): Unit = step()

    private val parsed: KesFiles.Parsed = path =>
      if unread.contains(path) || heldAt(path) == Unreadable then
        Left(ForgeError.KeyFile(path.toString, ForgeKeyProblem.Io(new IOException("unread"))))
      else keys.get(heldAt(path)).fold(KeyFiles.kesSigningKey(path))(k => Right(k.copy))

    def writeBack(period: Int): Persisted =
      val got = KesFiles.persistWith(file, keys(Own(period)), this, parsed)
      check()
      got match
        case Persisted.Written(_) | Persisted.Unchanged =>
          assertEquals(dir.state._1, Own(period), clue)
          assert(dir.state._2 == Absent || dir.state._2.other.isDefined, s"$clue: ${dir.state}")
          assert(forced && !dirty, s"$clue: the directory is not forced")
        case Persisted.Superseded              => assert(dir.state._1.other.isDefined, clue)
        case Persisted.Absent(_)               => assertEquals(dir.state._1, Absent, clue)
        case Persisted.Failed(_)               => assert(!renamed, s"$clue: a rename goes unsaid")
        case Persisted.FailedAfterRename(_, _) => assert(renamed, clue)
      got

    def recovery(certified: Held): Either[ForgeError, Held] =
      val got = KesFiles
        .recoverWith(file, this, keys(certified).verificationKey, parsed)
        .map { found =>
          val held = heldAt(file)
          assert(keys.get(held).exists(found.sameMaterial), s"$clue: a key no file holds")
          assertEquals(found.verificationKey, keys(certified).verificationKey, clue)
          held
        }
      check()
      // it does not look for a stage put there after its own is gone: the write-back does
      if got.isRight && !fault.exists(_._2 == Fault.StageEarlier) then
        (dir.state._1.own, dir.state._2.own) match
          case (Some(_), left) => assertEquals(left, None, s"$clue: a stage of the key is left")
          case _               => ()
      got

  private def succeeded(got: Persisted): Boolean = got match
    case Persisted.Written(_) | Persisted.Unchanged => true
    case Persisted.Superseded | Persisted.Absent(_) | Persisted.Failed(_) |
        Persisted.FailedAfterRename(_, _) =>
      false

  /** What a start and a SIGHUP must take from `state`. */
  private def recoverable(state: (Held, Held)): Option[Int] = state match
    case (_, Unreadable)                     => None
    case (Own(p), Own(q))                    => Some(math.max(p, q))
    case (Own(p), _)                         => Some(p)
    case (Scrubbed, Own(q))                  => Some(q)
    case (Damaged, Own(_))                   => None
    case (Scrubbed | Damaged, _)             => None
    case (Other(_) | Unreadable | Absent, _) => None

  /** Whether the write-back of the key in memory must succeed from `state`. */
  private def writable(state: (Held, Held)): Boolean = state match
    case (Own(2), Other(_))                        => true
    case (Own(1 | 2), Own(1 | 2))                  => true
    case (Own(1 | 2), Scrubbed | Damaged | Absent) => true
    case (Scrubbed | Damaged, Own(1 | 2) | Absent) => true
    case _                                         => false

  private def afterwards(dir: Dir, renames: Boolean, state: (Held, Held), clue: => String): Unit =
    def run(what: String) =
      dir.set(state)
      new Run(dir, renames, None, s"$clue; from $state, $what")
    val again = run("the write-back again").writeBack(Memory)
    assertEquals(succeeded(again), writable(state), s"$clue; from $state, again: $again")
    val taken = run("a SIGHUP or a restart").recovery(Own(Memory))
    assertEquals(taken.toOption.flatMap(_.own), recoverable(state), s"$clue; from $state: $taken")
    // the key in memory of the running node, or, at the restart, the one the file gave
    taken.toOption.flatMap(_.own).foreach { period =>
      val after = dir.state
      val got = new Run(dir, renames, None, s"$clue; from $state, after it")
        .writeBack(math.max(period, Memory))
      assertEquals(succeeded(got), after._2 == Absent || period >= Memory, s"$clue; $state: $got")
    }
    // the certificate of the other pair
    Vector(state._1, state._2).filter(_.other.isDefined).foreach { pair =>
      val other = run(s"a SIGHUP with the certificate of $pair").recovery(pair)
      if state._1 == pair && state._2 != Unreadable then assertEquals(other, Right(pair), clue)
    }

  Vector(true, false).foreach { renames =>
    test(s"every start state, fault and point: ${if renames then "rename" else "exchange"}") {
      val dir = Dir(Files.createTempDirectory("kes-space"))
      val seen = mutable.HashSet.empty[(Held, Held)]
      val broken = mutable.ArrayBuffer.empty[String]
      def note(e: AssertionError): Unit =
        val _ = broken.append(e.getMessage.linesIterator.take(1).mkString)
      var runs = 0
      try
        for
          file <- starts
          stage <- starts
          doing <- Doing.values
          fault <- Fault.values
        do
          def go(point: Option[Int]): Boolean =
            dir.set((file, stage))
            def clue = s"$file beside $stage, $doing, $fault at $point"
            val run = new Run(dir, renames, point.map(_ -> fault), clue)
            runs += 1
            try
              run.check()
              doing match
                case Doing.WriteBack => val _ = run.writeBack(Memory)
                case Doing.Recovery  => val _ = run.recovery(Own(Memory))
            catch case e: AssertionError => note(e)
            (run.crashes.toVector :+ dir.state)
              .filter(seen.add)
              .foreach[Unit](state =>
                try afterwards(dir, renames, state, clue)
                catch case e: AssertionError => note(e)
              )
            run.crossed
          if fault == Fault.Fails then
            val _ = go(None)
          Iterator.from(0).takeWhile(n => go(Some(n))).foreach(_ => ())
        assert(
          broken.isEmpty,
          broken
            .grouped(broken.size / 40 + 1)
            .flatMap(_.headOption)
            .mkString(s"${broken.size} in $runs runs:\n", "\n", "")
        )
        assert(runs > 4500, s"$runs runs")
      finally
        Vector("made", "aside", "kes.skey", "kes.skey.next")
          .foreach(n => Files.deleteIfExists(dir.root.resolve(n)))
        Files.delete(dir.root)
    }
  }
