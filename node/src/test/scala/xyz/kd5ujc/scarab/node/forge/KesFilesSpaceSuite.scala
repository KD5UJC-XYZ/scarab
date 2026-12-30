// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.IO
import cats.kernel.Monoid
import cats.syntax.all.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.{Files, LinkOption, Path, StandardCopyOption}
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import munit.CatsEffectSuite
import scala.collection.mutable
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.crypto.secret.Scratch
import xyz.kd5ujc.scarab.ledger.{ForgeError, ForgeKeyProblem}
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The whole space of a KES key file and its stage (ADR 0015, the amendments of 2026-12-28): every
  * start state of the two names, with a symbolic link at each, both protocols, the write-back and
  * the recovery, and at every operation of the [[KesFiles.FileOps]] seam ([[Point]]: each lookup,
  * read, write, force, rename and removal) and checkpoint a failure, a crash, a key file or a stage
  * that goes, is replaced by another key (the key file also by a file of another type) or cannot be
  * read; then the write-back again, a SIGHUP and a restart. What must hold is checked before each
  * operation, which is what a crash there leaves, and at the end; and each path must have reached
  * the points it is made of ([[expected]]), a success with its last looks at the files after the
  * last force to disk ([[Run.lookedAfter]]). The opening, sizing and closing of a file are no
  * points.
  *
  * A file is on disk only if the run wrote all its bytes and forced them after, with no failure
  * since ([[Run.durable]]): one that was there at the start, or whose force failed, can be read but
  * may be lost, whatever force succeeds on it later, until it is written again.
  *
  * The key in memory is `Own(2)`. The files are real, the forces to disk are counted, not made.
  *
  * What the rules permit, or leave out, each stated in the ADR:
  *   - the one exception to what may be erased: a damaged stage, whoever left it, beside a key file
  *     that holds the key wanted whole, forced and read back ([[Run.erasable]]);
  *   - zeros put in the key file from outside look like the node's own erasure, so a start takes
  *     the stage beside them, whichever period it is at ([[recoverable]]);
  *   - other damage beside a whole stage refuses a start, though the stage may be the later key
  *     ([[recoverable]]), and beside a damaged stage it is not repaired by a write-back
  *     ([[writable]]);
  *   - a file moved back by the second exchange puts an earlier period in the key file again, with
  *     the later key whole at the stage's name.
  *
  * What a green run does not show. Each of these lets something pass that another program does to
  * the files while an operation runs, or a state that is not enumerated:
  *   - `unseen` ([[Run.view]]): a change after the last look at a name is not held against the run
  *     until it looks there again, so the stage can go right before the key file is overwritten,
  *     which then leaves no whole key; and the key file can be replaced right before the stage
  *     beside it is erased.
  *   - `taken`: once the run saw that a whole key of the node's own was taken from the key file, it
  *     may erase the stage it wrote itself, so that key can be lost from both names if a stage was
  *     erased before the key file was replaced by another key.
  *   - `settled`: a rename or an exchange with a change still unseen makes what the files hold then
  *     the measure of what may not be lost, so a stage replaced right before it was moved is not
  *     missed. What a recovery gives back is held to `highest`, which does not fall.
  *   - `window` ([[Run.step]]): nothing is put at the name the next operation removes or renames
  *     over, so a file lost that way is not seen.
  *   - `unforced`: a recovery may take a key file whose force to disk failed.
  *   - `changedSince`: a recovery may take a key file put there after the force, not on disk
  *     itself.
  *   - alike: a file with the same key at the same period put over the key file is no change, since
  *     the files are told apart by what they hold, so one put there between the force and the
  *     readback is taken for the one forced (#2022).
  *   - links: symbolic links are start states only, no fault makes one, and hard links are neither.
  *     A stage made a second name of the key file after it was told apart from it is overwritten,
  *     and the key file with it; the removal of such a name at the end of a write-back is followed
  *     by no last look.
  *   - a write cut short leaves a prefix of the new bytes and the rest of the old: a sector that a
  *     loss of power leaves unreadable, or as zeros, while a file is written over itself is not
  *     modelled (the ADR's limit of the disk).
  *   - the directory: a force of it that failed is only made again, and the next that succeeds is
  *     taken for it.
  */
class KesFilesSpaceSuite extends CatsEffectSuite with FailsOnUncaught:
  override val munitIOTimeout = scala.concurrent.duration.Duration(10, "min")

  private enum Held:
    case Own(period: Int)
    case Other(seed: Int)
    case Scrubbed, Damaged, Unreadable, Absent

    /** The pool's VRF key, in a file of its own type. */
    case Foreign

    /** A symbolic link, to a name of the same directory. */
    case Link(to: Target)

    /** The period of the key in memory's own key, if it is that. */
    def own: Option[Int] = this match
      case Own(period)                                                             => Some(period)
      case Other(_) | Scrubbed | Damaged | Unreadable | Absent | Foreign | Link(_) => None

    /** What the node may not lose or change though it is not its own: a key, and a link. */
    def other: Option[Held] = this match
      case Other(_) | Foreign | Link(_)                      => Some(this)
      case Own(_) | Scrubbed | Damaged | Unreadable | Absent => None

  /** Where a symbolic link leads. */
  private enum Target(val name: String):
    case Nowhere extends Target("nowhere")
    case KeyFile extends Target("kes.skey")
    case Stage extends Target("kes.skey.next")

    /** The pool's VRF key. */
    case Vrf extends Target("vrf.skey")

  import Held.*

  private val Memory = 2
  private val starts =
    Vector(Own(1), Own(2), Own(3), Other(40), Scrubbed, Damaged, Unreadable, Absent, Foreign)

  /** What the key file and the stage can be at the start; a link at each leads to nothing, to the
    * other of the two names and to another key's file.
    */
  private val files = starts ++ Vector(Target.Nowhere, Target.Stage, Target.Vrf).map(Link(_))
  private val stages = starts ++ Vector(Target.Nowhere, Target.KeyFile, Target.Vrf).map(Link(_))

  private def key(seed: Int, period: Int): Sum6KesSigning.SigningKey =
    val made = Sum6KesSigning.generate(Bytes.fromArray(Array.fill(32)(seed.toByte))).toOption.get
    made.evolveTo(period).toOption.get
    made
  private def envelope(key: Sum6KesSigning.SigningKey): Array[Byte] =
    LegacyKeyFiles.kesEnvelope("k", key).toOption.get.getBytes(StandardCharsets.UTF_8)

  private val OwnSeed = 39
  private val keys: Map[Held, Sum6KesSigning.SigningKey] =
    Vector(1, 2, 3).map(p => Own(p) -> key(OwnSeed, p)).toMap ++
      Vector(40, 41, 42).map(s => Other(s) -> key(s, 1))
  private val whole: Map[Held, Array[Byte]] = keys.view.mapValues(envelope).toMap
  private val unreadable = "unreadable".getBytes(StandardCharsets.UTF_8)
  private val vrf =
    s"""{"type": "${KeyFiles.VrfSigningKeyType}", "description": "", "cborHex": "5840${"07" * 64}"}"""
      .getBytes(StandardCharsets.UTF_8)

  /** The contents that are told by comparing all their bytes, as arrays: a file is read and
    * compared around every operation of every run.
    */
  private val named: Vector[(Array[Byte], Held)] =
    whole.toVector.map(_.swap) ++ Vector(unreadable -> Unreadable, vrf -> Foreign)

  private def bytesOf(held: Held): Option[Array[Byte]] = held match
    case Own(_) | Other(_) => Some(whole(held))
    case Scrubbed          => Some(new Array[Byte](whole(Own(1)).length))
    case Damaged           => Some(whole(Own(2)).dropRight(40))
    case Unreadable        => Some(unreadable)
    case Foreign           => Some(vrf)
    case Absent | Link(_)  => None

  private def heldAt(file: Path): Held =
    if Files.isSymbolicLink(file) then
      val to = Files.readSymbolicLink(file).toString
      Link(Target.values.find(_.name == to).get)
    else if !Files.exists(file) then Absent
    else
      val bytes = Files.readAllBytes(file)
      named
        .collectFirst { case (known, held) if Arrays.equals(known, bytes) => held }
        .getOrElse(if bytes.contains(0.toByte) then Scrubbed else Damaged)

  private enum Fault:
    /** The operation fails, a write of it after half its bytes. */
    case Fails
    case KeyFileGoes, KeyFileReplaced, KeyFileLater, KeyFileUnread

    /** A file of another type is put at the key file's name. */
    case KeyFileForeign
    case StageGoes, StageReplaced, StageEarlier, StageUnread

  private enum Doing:
    case WriteBack, Recovery

  private final case class Dir(root: Path):
    val file: Path = root.resolve("kes.skey")
    val next: Path = root.resolve("kes.skey.next")

    /** Another key's file, which a link can lead to. */
    val elsewhere: Path = root.resolve(Target.Vrf.name)
    private val made = root.resolve("made")
    def put(at: Path, held: Held): Unit = (held, bytesOf(held)) match
      case (Link(to), _) =>
        placed(Files.createSymbolicLink(made, Path.of(to.name)), at)
      case (_, None)        => val _ = Files.deleteIfExists(at)
      case (_, Some(bytes)) => placed(Files.write(made, bytes), at)
    private def placed(from: Path, at: Path): Unit =
      val _ = Files.move(
        from,
        at,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING
      )
    def state: (Held, Held) = (heldAt(file), heldAt(next))
    def set(state: (Held, Held)): Unit =
      put(file, state._1)
      put(next, state._2)

  /** The operations a fault is put before. */
  private enum Point:
    case LookUp, SameFile, Parse, ReadStage, ReadDamaged
    case Envelope, Write, Reread, Rewrite, ForceStage, ForcePredecessor, ForceKey
    case DirectoryBeforeErase, DirectoryAfterRename, DirectoryAfterErase
    case Exchange, Rename, Remove, Checkpoint

  /** One write-back or recovery with at most one fault, at the `n`th point. */
  private final class Run(dir: Dir, renames: Boolean, fault: Option[(Int, Fault)], clue: => String)
      extends KesFiles.FileOps:
    import dir.{file, next}
    private var point = 0
    private var unread = Option.empty[Path]

    /** The names changed from outside and not looked at since: what was there, and what was put. */
    private var unseen = Map.empty[Path, (Held, Held)]

    /** The files whose content was forced to disk since it was last changed. */
    private var forced = Set.empty[Path]

    /** The files whose bytes this run has written, all of them, before a force that succeeded, and
      * none that failed came after. Only these are known to be on disk: a force that failed can
      * leave bytes that read back whole and that a later force passes over, and a file that was
      * there at the start may have met one.
      */
    private var durable = Set.empty[Path]

    /** The channel last written through, and up to where from the start of its file. */
    private var wrote = Option.empty[(FileChannel, Long)]

    /** The channel bytes were last written over themselves through. */
    private var rewrote = Option.empty[FileChannel]

    /** The files read back at their names since they came there. */
    private var readBack = Set.empty[Path]

    /** The names looked at since the last force to disk, of either file or the directory. */
    private var lookedAfter = Set.empty[Path]

    /** A name was made, moved or removed, and the directory was not forced since. */
    private var dirty = true
    private var scrubForced = false
    private var renamed = false

    /** The key the run is for: the one in memory, or the certificate's. */
    private var wanted: Held = Own(Memory)

    /** The stage is one this run wrote. */
    private var ownStage = false

    /** A key file with a whole key of the node's was taken away from outside: a stage this run
      * wrote is not needed then.
      */
    private var taken = false

    /** A failure was put into the force of the key file or its directory. */
    private var unforced = false

    /** The key file was changed from outside after it was last forced. */
    private var changedSince = false
    private var last = view

    /** The states a crash can leave: as they are before each operation. */
    val crashes: mutable.LinkedHashSet[(Held, Held)] = mutable.LinkedHashSet.empty
    val reached: mutable.Set[Point] = mutable.Set.empty

    /** The newest whole key of the node's own there has been, also a stage this run wrote, since
      * someone outside last took one away: some name holds it, or a later one, at every moment.
      */
    private var newest = needed(last)
    private var others = othersIn(last)

    /** The latest period of the node's own key the run has read whole at either name. It does not
      * fall, whoever took that key away: a recovery gives back no earlier one.
      */
    private var highest = 0

    def crossed: Boolean = fault.forall(_._1 < point)

    /** What the two names hold, as far as the run could see. */
    private def view: (Held, Held) =
      def seen(at: Path) = unseen.get(at).fold(heldAt(at))(_._1)
      (seen(file), seen(next))
    private def needed(s: (Held, Held)): Int =
      (s._1.own.toVector ++ s._2.own.filterNot(_ => ownStage && taken)).maxOption.getOrElse(0)
    private def othersIn(s: (Held, Held)): Set[Held] = Vector(s._1, s._2).flatMap(_.other).toSet

    /** A broken rule found inside an operation, which the code under test takes for a failure. */
    private var broken = Option.empty[AssertionError]

    private def holding(rules: => Unit): Unit =
      broken.foreach(e => throw e)
      try rules
      catch
        case e: AssertionError =>
          broken = Some(e)
          throw e

    def check(): Unit = holding(sound())

    /** Whether what `was` at one name may be erased beside what `held` at the other, `at`: a whole
      * copy of the key, or a later one, on disk and read back there. Nothing says which key damage
      * was: a whole copy of the key wanted beside it is enough, which is the exception.
      */
    private def erasable(was: Held, at: Path, held: Held): Boolean =
      val whole = was.own.fold(held.own.isDefined || held == wanted)(p => held.own.exists(_ >= p))
      whole && forced(at) && durable(at) && readBack(at) && !dirty

    private def sound(): Unit =
      // a name the run changed holds what the run put there, whatever was put there before it
      unseen = unseen.filter((at, put) => heldAt(at) == put._2)
      val now = view
      if now != last then
        def erased(was: Held, is: Held) =
          (was.own.isDefined || was == Damaged) && is.own.isEmpty && is.other.isEmpty && is != was
        if (last._1 == Absent) != (now._1 == Absent) || (last._2 == Absent) != (now._2 == Absent)
        then dirty = true
        if erased(last._1, now._1) then
          assert(
            erasable(last._1, next, last._2),
            s"$clue: the stage is not on disk: $last, then $now"
          )
        if erased(last._2, now._2) then
          assert(
            erasable(last._2, file, last._1) || (ownStage && taken),
            s"$clue: the key file is not on disk: $last, then $now"
          )
        if last._1 != now._1 then
          durable -= file
          forced -= file
          readBack -= file
        if last._2 != now._2 then
          durable -= next
          forced -= next
          readBack -= next
        assert(needed(now) >= newest, s"$clue: $newest is lost: $last, then $now")
        assert(
          others.subsetOf(othersIn(now)),
          s"$clue: another key is erased: $last, then $now"
        )
        last = now
      // read here, as munit evaluates an assertion's condition in the suite's own lock
      val kept = Arrays.equals(Files.readAllBytes(dir.elsewhere), vrf)
      assert(kept, s"$clue: the VRF key's file")
      newest = math.max(newest, needed(now))
      crashes += dir.state

    /** What the run has seen from now on is what is at `at`. */
    private def look(at: Path): Unit =
      lookedAfter += at
      unseen.get(at).foreach { _ =>
        unseen -= at
        val now = view
        if at == file then
          changedSince = true
          if last._1.own.isDefined && now._1.own.isEmpty then taken = true
        durable -= at
        forced -= at
        readBack -= at
        last = now
        newest = needed(now)
        others = othersIn(now)
      }

    private def outside(at: Path, held: Held): Unit =
      val before = heldAt(at)
      dir.put(at, held)
      if before != held then unseen += at -> (before, held)

    private def act(what: Fault, halfway: => Unit): Unit = what match
      case Fault.Fails =>
        halfway
        throw new IOException(s"injected at $point")
      case Fault.KeyFileGoes     => outside(file, Absent)
      case Fault.KeyFileReplaced => outside(file, Other(41))
      case Fault.KeyFileLater    => outside(file, Own(3))
      case Fault.KeyFileForeign  => outside(file, Foreign)
      case Fault.StageGoes       => outside(next, Absent)
      case Fault.StageReplaced   => outside(next, Other(42))
      case Fault.StageEarlier    => outside(next, Own(1))
      case Fault.KeyFileUnread   => unread = Some(file)
      case Fault.StageUnread     => unread = Some(next)

    /** The name a fault changes the file at. */
    private def changed(what: Fault): Option[Path] = what match
      case Fault.KeyFileGoes | Fault.KeyFileReplaced | Fault.KeyFileLater | Fault.KeyFileForeign =>
        Some(file)
      case Fault.StageGoes | Fault.StageReplaced | Fault.StageEarlier => Some(next)
      case Fault.Fails | Fault.KeyFileUnread | Fault.StageUnread      => None

    /** The fault was put in, and before which operation. */
    var met: Option[(Point, Fault)] = None

    /** @param window
      *   The name whose file the operation removes or replaces without a look at it.
      */
    private def step(at: Point, window: Option[Path] = None, halfway: => Unit = ()): Unit =
      check()
      val _ = reached.add(at)
      val here = point
      point += 1
      fault match
        case Some((`here`, what)) if window.isEmpty || changed(what) != window =>
          met = Some(at -> what)
          act(what, halfway)
        case _ => ()

    override def lookUp(path: Path): BasicFileAttributes =
      step(Point.LookUp)
      if !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) then look(path)
      super.lookUp(path)
    override def sameFile(a: Path, b: Path): Boolean =
      step(Point.SameFile)
      super.sameFile(a, b)
    private def readable(path: Path): Unit =
      if unread.contains(path) then throw new IOException("unread")
    override def readStage(s: Scratch, path: Path): s.Buffer =
      step(Point.ReadStage)
      readable(path)
      look(path)
      super.readStage(s, path)
    override def readDamaged(s: Scratch, path: Path): s.Buffer =
      step(Point.ReadDamaged)
      readable(path)
      super.readDamaged(s, path)
    private def half(channel: FileChannel, bytes: ByteBuffer, position: Long): Unit =
      val part = bytes.duplicate()
      part.limit(part.position() + part.remaining() / 2)
      val _ = channel.write(part, position)
    private def writing(channel: FileChannel, position: Long)(write: => Int): Int =
      val written = write
      val before = wrote.filter(_._1 eq channel).fold(0L)(_._2)
      wrote = Some(channel -> (if position == before then before + written else before))
      written
    override def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
      step(Point.Write, halfway = half(channel, bytes, position))
      scrubForced = false
      writing(channel, position)(super.write(channel, bytes, position))
    override def reread[A](channel: FileChannel)(use: ByteBuffer => A): A =
      step(Point.Reread)
      super.reread(channel)(use)
    override def rewrite(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
      step(Point.Rewrite, halfway = half(channel, bytes, position))
      rewrote = Some(channel)
      writing(channel, position)(super.rewrite(channel, bytes, position))

    /** The force `at` of the file at `path`: once it fails, the file is not known to be on disk
      * until it is written again. A file on disk already is not written over itself: it may be the
      * only whole copy, and the write is a risk to it that nothing asks for.
      */
    private def forcing(at: Point, path: Path, channel: FileChannel): Unit =
      check()
      holding(
        assert(
          !(durable(path) && rewrote.exists(_ eq channel)),
          s"$clue: ${path.getFileName}, on disk already, is written over itself: $last"
        )
      )
      try step(at)
      catch
        case e: IOException =>
          durable -= path
          wrote = None
          throw e
      if wrote.exists((to, until) => (to eq channel) && until >= channel.size()) then
        durable += path
    override def forceStageFile(channel: FileChannel): Unit =
      forcing(Point.ForceStage, next, channel)
      forced += next
      readBack -= next
      lookedAfter = Set.empty
    override def forcePredecessorFile(channel: FileChannel): Unit =
      step(Point.ForcePredecessor)
      scrubForced = true
      lookedAfter = Set.empty

    /** A failure put into it is one of the key file's own force. */
    private def keyForce(step: => Unit): Unit =
      try step
      catch
        case e: IOException =>
          unforced = true
          throw e
    override def forceKeyFile(channel: FileChannel): Unit =
      keyForce(forcing(Point.ForceKey, file, channel))
      forced += file
      readBack -= file
      lookedAfter = Set.empty
      changedSince = false
    override def forceDirectoryAfterRename(channel: FileChannel): Unit =
      keyForce(step(Point.DirectoryAfterRename))
      directoryForced()
    override def forceDirectoryBeforeErase(channel: FileChannel): Unit =
      step(Point.DirectoryBeforeErase)
      directoryForced()
    override def forceDirectoryAfterErase(channel: FileChannel): Unit =
      step(Point.DirectoryAfterErase)
      directoryForced()
    private def directoryForced(): Unit =
      dirty = false
      lookedAfter = Set.empty
    override def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
      step(Point.Envelope)
      ownStage = !Files.exists(next)
      super.envelope(key)(use)
    override def rename(from: Path, to: Path): Unit =
      step(Point.Rename, window = Some(to))
      holding {
        assertEquals(last._1, Scrubbed, s"$clue: renamed over a file that is not erased")
        assert(scrubForced, s"$clue: renamed over a file whose erasure is not on disk")
      }
      super.rename(from, to)
      renamed = true
      dirty = true
      forced = if forced(next) then Set(file) else Set.empty
      durable = if durable(next) then Set(file) else Set.empty
      settled()
    override def exchange(from: Path, to: Path): KesFiles.Exchange =
      val failed =
        try
          step(Point.Exchange)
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
        forced = forced.map(at => if at == file then next else file)
        durable = durable.map(at => if at == file then next else file)
        settled()
        KesFiles.Exchange.Swapped

    /** The files were moved, which loses nothing: what was put there unseen is at its new name. */
    private def settled(): Unit =
      readBack = Set.empty
      lookedAfter = Set.empty
      if unseen.nonEmpty then
        unseen = Map.empty
        newest = needed(view)
        others = othersIn(view)
      last = view
    override def remove(path: Path): Unit =
      step(Point.Remove, window = Some(path))
      holding {
        val held = heldAt(path)
        assert(held == Scrubbed || held == Absent, s"$clue: $held is removed before its erasure")
        assert(scrubForced, s"$clue: removed before its erasure is on disk")
      }
      super.remove(path)
      dirty = true
    override def checkpoint(at: KesFileBoundary): Unit = at match
      case KesFileBoundary.DirectoryForcedAfterRename => keyForce(step(Point.Checkpoint))
      case _                                          => step(Point.Checkpoint)

    private val parsed: KesFiles.Parsed = path =>
      Either
        .catchOnly[IOException](step(Point.Parse))
        .leftMap(e => ForgeError.KeyFile(path.toString, ForgeKeyProblem.Io(e)))
        .flatMap { _ =>
          look(path)
          val held = heldAt(path)
          if unread.contains(path) || held == Unreadable then
            Left(ForgeError.KeyFile(path.toString, ForgeKeyProblem.Io(new IOException("unread"))))
          else
            readBack += path
            highest = math.max(highest, held.own.getOrElse(0))
            keys.get(held).fold(KeyFiles.kesSigningKey(path))(k => Right(k.copy))
        }

    def writeBack(period: Int): Persisted =
      val got = KesFiles.persistWith(file, keys(Own(period)), this, parsed)
      check()
      got match
        case Persisted.Written(_) | Persisted.Unchanged =>
          assertEquals(last, (Own(period), Absent), clue)
          assert(
            forced(file) && durable(file) && readBack(file),
            s"$clue: the key file is not on disk"
          )
          assert(!dirty, s"$clue: the directory is not forced")
          assertEquals(lookedAfter, Set(file, next), s"$clue: no last look after the last force")
        case Persisted.Superseded =>
          val another = last._1 match
            case Other(_)                                                              => true
            case Own(_) | Scrubbed | Damaged | Unreadable | Absent | Foreign | Link(_) => false
          assert(another, s"$clue: ${last._1} is not another KES key")
        case Persisted.Absent(_)               => assertEquals(last._1, Absent, clue)
        case Persisted.Failed(_)               => assert(!renamed, s"$clue: a rename goes unsaid")
        case Persisted.FailedAfterRename(_, _) => assert(renamed, clue)
      got

    def recovery(certified: Held): Either[ForgeError, Held] =
      wanted = certified
      val got = KesFiles
        .recoverWith(file, this, keys(certified).verificationKey, parsed)
        .map { found =>
          val held = heldAt(file)
          assert(keys.get(held).exists(found.sameMaterial), s"$clue: a key no file holds")
          assertEquals(found.verificationKey, keys(certified).verificationKey, clue)
          held
        }
      check()
      got.foreach { held =>
        assert(held.own.forall(_ == newest), s"$clue: $held, not $newest")
        assert(held.own.forall(_ >= highest), s"$clue: $held, after a key at $highest")
        assert(lookedAfter(file), s"$clue: the key is not read after the last force")
        if held.own.isDefined then assertEquals(last._2.own, None, s"$clue: a stage of it is left")
        assert(
          (forced(file) && !dirty) || unforced || changedSince,
          s"$clue: the key file taken is not forced"
        )
      }
      got

  private def succeeded(got: Persisted): Boolean = got match
    case Persisted.Written(_) | Persisted.Unchanged => true
    case Persisted.Superseded | Persisted.Absent(_) | Persisted.Failed(_) |
        Persisted.FailedAfterRename(_, _) =>
      false

  /** What a start and a SIGHUP must take from `state`. */
  private def recoverable(state: (Held, Held)): Option[Int] = state match
    case (_, Unreadable | Link(_))         => None
    case (Own(p), Own(q))                  => Some(math.max(p, q))
    case (Own(p), _)                       => Some(p)
    case (Scrubbed, Own(q))                => Some(q)
    case (Damaged, Own(_))                 => None
    case (Scrubbed | Damaged, _)           => None
    case (Other(_) | Foreign | Link(_), _) => None
    case (Unreadable | Absent, _)          => None

  /** Whether the write-back of the key in memory must succeed from `state`. */
  private def writable(state: (Held, Held)): Boolean = state match
    case (Own(1 | 2), Own(1 | 2))                  => true
    case (Own(1 | 2), Scrubbed | Damaged | Absent) => true
    case (Scrubbed | Damaged, Own(1 | 2) | Absent) => true
    case _                                         => false

  /** The points a run without a fault reaches from `state`: those of the path it must take. */
  private def expected(state: (Held, Held), doing: Doing, renames: Boolean): Set[Point] =
    import Point.*
    val looked = Set(LookUp, Parse)
    val judged = looked + SameFile
    val forced = Set(ForceKey, DirectoryAfterRename, Checkpoint)
    // what was there is written over itself before its force, but for a recovery that erases nothing
    val again = Set(Reread, Rewrite)
    val keyOnDisk = if doing == Doing.WriteBack then forced ++ again else forced
    val erased = Set(Write, ForcePredecessor, Remove, DirectoryAfterErase, Checkpoint)
    val staged = Set(Envelope, Write, ForceStage, ReadStage, Checkpoint)
    val placed = Set(ForceStage, DirectoryBeforeErase, Exchange, Checkpoint) ++ forced ++
      (if renames then Set(Write, ForcePredecessor, Rename) else erased)
    def ordered(main: Held, stage: Held): Set[Point] = (main, stage, doing) match
      // a stage in the way, or in doubt, of which nothing is touched
      case (_, Unreadable, _)                                               => judged
      case (_, Link(_), _)                                                  => looked
      case (Scrubbed | Damaged, Other(_) | Foreign | Scrubbed | Damaged, _) => judged
      case (Own(_), Own(3), Doing.WriteBack)                                => judged
      case (Scrubbed | Damaged, Own(3), Doing.WriteBack)                    => judged
      case (Damaged, Own(_), Doing.Recovery)                                => judged + ReadDamaged
      case (Own(2), Other(_) | Foreign, Doing.WriteBack)                    => judged ++ keyOnDisk
      case (_, Other(_) | Foreign, Doing.WriteBack)                         => judged
      case (_, Other(_) | Foreign, Doing.Recovery)                          => judged ++ keyOnDisk
      // the write-back of a key the files do not hold
      case (Own(1), Absent | Scrubbed | Damaged | Own(1), Doing.WriteBack) =>
        judged ++ staged ++ placed ++
          (if stage == Absent then Set.empty else keyOnDisk ++ erased ++ again)
      case (Scrubbed | Damaged, Absent, Doing.WriteBack) => judged ++ staged ++ placed
      // the stage is put in the key file's place first, and then replaced
      case (Scrubbed | Damaged, Own(1), Doing.WriteBack) => judged ++ staged ++ placed ++ again
      // a stage put in the key file's place, or erased, or none
      case (Own(p), Own(q), _) if q > p        => judged ++ placed ++ again
      case (Scrubbed, Own(_), Doing.Recovery)  => judged ++ placed ++ again + ReadDamaged
      case (Scrubbed | Damaged, Own(_), _)     => judged ++ placed ++ again
      case (Scrubbed | Damaged, Absent, _)     => judged
      case (_, Absent, _)                      => judged ++ keyOnDisk
      case (_, Own(_) | Scrubbed | Damaged, _) => judged ++ keyOnDisk ++ erased ++ again
    (state._1, doing) match
      case (Absent | Link(_), _)                => Set(LookUp)
      case (Unreadable | Other(_) | Foreign, _) => looked
      case (Own(3), Doing.WriteBack)            => looked
      case (main, _)                            => ordered(main, state._2)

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
      assertEquals(succeeded(got), after._2 == Absent, s"$clue; $state: $got")
    }
    // the certificate of the other pair
    Vector(state._1, state._2).collect { case pair @ Other(_) => pair }.foreach { pair =>
      val other = run(s"a SIGHUP with the certificate of $pair").recovery(pair)
      val refuses = state._2 match
        case Unreadable | Link(_)                                      => true
        case Own(_) | Other(_) | Scrubbed | Damaged | Absent | Foreign => false
      if state._1 == pair && !refuses then assertEquals(other, Right(pair), clue)
    }

  /** What the runs from some start states found: the broken rules, how many runs there were, and
    * the operations and faults they met.
    */
  private final case class Explored(
      broken: Vector[String],
      runs: Int,
      reached: Set[Point],
      met: Set[(Point, Fault)]
  )
  private given Monoid[Explored] = Monoid.instance(
    Explored(Vector.empty, 0, Set.empty, Set.empty),
    (a, b) =>
      Explored(a.broken ++ b.broken, a.runs + b.runs, a.reached ++ b.reached, a.met ++ b.met)
  )

  /** Every run with `file` as the key file at the start, in a directory of its own. */
  private def from(
      file: Held,
      renames: Boolean,
      seen: java.util.Set[(Held, Held)]
  ): Explored =
    val dir = Dir(Files.createTempDirectory("kes-space"))
    val broken = mutable.ArrayBuffer.empty[String]
    def note(e: AssertionError): Unit =
      val _ = broken.append(e.getMessage.linesIterator.filter(_.nonEmpty).take(14).mkString(" "))
    var runs = 0
    val reached = mutable.Set.empty[Point]
    val met = mutable.Set.empty[(Point, Fault)]
    try
      Files.write(dir.elsewhere, vrf)
      for
        stage <- stages
        doing <- Doing.values
        fault <- Fault.values
      do
        def go(point: Option[Int]): Boolean =
          dir.set((file, stage))
          def clue = s"$file beside $stage, $doing, $fault at $point"
          val run = new Run(dir, renames, point.map(_ -> fault), clue)
          try
            run.check()
            doing match
              case Doing.WriteBack => val _ = run.writeBack(Memory)
              case Doing.Recovery  => val _ = run.recovery(Own(Memory))
            if point.isEmpty then
              assertEquals(run.reached.toSet, expected((file, stage), doing, renames), clue)
          catch case e: AssertionError => note(e)
          (run.crashes.toVector :+ dir.state)
            .filter(seen.add)
            .foreach[Unit](state =>
              try afterwards(dir, renames, state, clue)
              catch case e: AssertionError => note(e)
            )
          reached ++= run.reached
          met ++= run.met
          // the runs past the last point, and those of a `window`, had no fault
          if point.isEmpty || run.met.isDefined then runs += 1
          run.crossed
        if fault == Fault.Fails then
          val _ = go(None)
        Iterator.from(0).takeWhile(n => go(Some(n))).foreach(_ => ())
      Explored(broken.toVector, runs, reached.toSet, met.toSet)
    finally
      Vector("made", "aside", "kes.skey", "kes.skey.next", Target.Vrf.name)
        .foreach(n => Files.deleteIfExists(dir.root.resolve(n)))
      Files.delete(dir.root)

  Vector(true, false).foreach { renames =>
    test(s"every start state, fault and point: ${if renames then "rename" else "exchange"}") {
      // the states a crash leaves, each followed up once, whichever start state came to it first
      val seen = ConcurrentHashMap.newKeySet[(Held, Held)]()
      IO.parTraverseN(Runtime.getRuntime.availableProcessors)(files)(file =>
        IO.blocking(from(file, renames, seen))
      ).map { all =>
        val Explored(broken, runs, reached, met) = all.combineAll
        assert(
          broken.isEmpty,
          broken
            .grouped(broken.size / 40 + 1)
            .flatMap(_.headOption)
            .mkString(s"${broken.size} in $runs runs:\n", "\n", "")
        )
        assert(runs > 20500, s"$runs runs")
        // every fault is put in before every operation, but for the name it removes or renames over
        val hidden = Set[(Point, Fault)](
          Point.Remove -> Fault.StageGoes,
          Point.Remove -> Fault.StageReplaced,
          Point.Remove -> Fault.StageEarlier,
          Point.Rename -> Fault.KeyFileGoes,
          Point.Rename -> Fault.KeyFileReplaced,
          Point.Rename -> Fault.KeyFileLater,
          Point.Rename -> Fault.KeyFileForeign
        )
        val every = (reached.toVector, Fault.values.toVector).tupled.toSet
        assertEquals(every -- met, hidden.filter((at, _) => reached(at)))
      }
    }
  }
