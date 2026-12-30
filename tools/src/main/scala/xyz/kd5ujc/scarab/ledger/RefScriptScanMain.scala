// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.effect.{ExitCode, IO, IOApp}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.Path
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.RefScriptTotals.{verdict, BlockRead, Fault, Live, Totals, Verdict}
import xyz.kd5ujc.scarab.plutus.PlutusLanguage
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.haskell.{
  ChunkNo,
  ChunkSlots,
  HaskellImmutableError,
  HaskellImmutableReader,
  Truncation
}

/** Development tool, not part of the node: `xyz.kd5ujc.scarab.ledger.RefScriptScanMain`.
  *
  * `<immutable dir> <slots per chunk> <first chunk> <end slot> <version>:<first slot>...` reads the
  * chain of a stopped Haskell node's ImmutableDB, never writing to it, and answers two questions
  * about the rules cardano-node 12.0.0 changes for protocol versions already used (#1979):
  *
  *   - the bytes of the reference scripts each block names, as the 11.x rule counts them up to
  *     version 10 and as 12.0's counts them ([[RefScriptTotals.Totals]]): for each version given,
  *     its blocks, the largest of each total, the blocks where the two differ and those above
  *     `maxRefScriptSizePerBlock` by either;
  *   - the Plutus scripts of the blocks' witnesses, auxiliary data and outputs with a constant of
  *     more than 32 type tags or a `constr` of more than 1,024 fields, which plutus 1.71 refuses
  *     from version 11 and 1.73 at every version (`maxBoundsByPV`, `Versions.hs:392-402`, plutus
  *     261766ad).
  *
  * The versions are the ledger's, which a block's header does not tell: the caller gives the first
  * slot of each. The totals are the chain's only if the first chunk is before the chain's first
  * Babbage block, and the Plutus scripts only if it is before the first Alonzo block; the report
  * says both. A chain cut short or with a block missing in the range ends with no report.
  */
object RefScriptScanMain extends IOApp:
  /** `maxRefScriptSizePerBlock` of Conway (`Conway/PParams.hs`, cardano-ledger f649f975). */
  private val Limit = 1024L * 1024

  private val Workers = 8
  private val Shown = 10

  private val Usage =
    "usage: RefScriptScanMain <immutable dir> <slots per chunk> <first chunk> <end slot> " +
      "<version>:<first slot>..."

  private enum Problem:
    case Arguments
    case Database(cause: HaskellImmutableError)
    case Block(slot: Long, hash: Bytes, fault: Fault)

    /** The end of the last chunk is not valid, and no block at or after the end slot is before it.
      */
    case Truncated(chunk: ChunkNo, dropped: Truncation)

    /** A block's number does not follow the one before it: blocks are missing. */
    case Missing(slot: Long, hash: Bytes, expected: BigInt, found: BigInt)
    def message: String = this match
      case Arguments                => Usage
      case Database(cause)          => cause.message
      case Block(slot, hash, fault) => s"block ${hash.hex} at slot $slot: $fault"
      case Truncated(chunk, dropped) =>
        s"INCOMPLETE: chunk ${chunk.value} ends in ${dropped.entries} entries and ${dropped.bytes} " +
          s"bytes that are not valid (${dropped.cause.fold("no fault")(_.toString)})"
      case Missing(slot, hash, expected, found) =>
        s"INCOMPLETE: block ${hash.hex} at slot $slot has number $found, not $expected"

  /** From `from` on the ledger's major version is `major`. */
  private final case class Since(major: Int, from: Long)

  private final case class Options(
      dir: Path,
      chunkSlots: ChunkSlots,
      first: ChunkNo,
      endSlot: Long,
      versions: Vector[Since]
  )

  private def parse(args: List[String]): Option[Options] = args match
    case dir :: slots :: first :: end :: versions =>
      (
        slots.toLongOption.flatMap(ChunkSlots.of),
        first.toIntOption.flatMap(ChunkNo.of),
        end.toLongOption,
        versions.toVector.traverse(_.split(":", -1) match
          case Array(major, from) => (major.toIntOption, from.toLongOption).mapN(Since(_, _))
          case _                  => None)
      ).mapN((s, f, e, v) => Options(Path(dir), s, f, e, v.sortBy(_.from)))
    case _ => None

  private final case class At(slot: Long, hash: Bytes):
    def render: String = s"slot $slot ${hash.hex}"

  /** The larger of what was seen and `n`, with the first block that has it. */
  private final case class Largest(n: Long, at: Option[At]):
    def or(m: Long, where: At): Largest = if m > n then Largest(m, Some(where)) else this
    def render: String = s"$n${at.fold("")(a => s" at ${a.render}")}"

  private final case class Tally(
      blocks: Long,
      naming: Long,
      beforeBlock: Largest,
      asApplied: Largest,
      differ: Vector[(At, Totals)],
      above: Vector[(At, Totals)]
  ):
    def add(era: Era, at: At, t: Totals): Tally = Tally(
      blocks + 1,
      if t.beforeBlock > 0 || t.asApplied > 0 then naming + 1 else naming,
      beforeBlock.or(t.beforeBlock, at),
      asApplied.or(t.asApplied, at),
      if t.beforeBlock != t.asApplied then differ :+ (at, t) else differ,
      if era == Era.Conway && (t.beforeBlock > Limit || t.asApplied > Limit) then above :+ (at, t)
      else above
    )

  private object Tally:
    val empty: Tally = Tally(0, 0, Largest(0, None), Largest(0, None), Vector.empty, Vector.empty)

  /** The scan so far: the blocks read, epoch boundary blocks aside, and the last with its number,
    * which tells whether any is missing; whether a block before Alonzo and one before Babbage were
    * read, the first block read of each era, the reference scripts now unspent and ever created,
    * and the tally of each version (none before the first given).
    */
  private final case class Scan(
      blocks: Long,
      last: Option[(At, BigInt)],
      fromBeforeAlonzo: Boolean,
      fromBeforeBabbage: Boolean,
      firsts: Map[Era, At],
      live: Live,
      created: Long,
      tallies: Map[Option[Int], Tally]
  )

  private type Verdicts = Map[(PlutusLanguage, Bytes), Verdict]

  private final case class Read(at: At, ebb: Boolean, block: BlockRead)

  private def scan(options: Options)(using
      raise: Raise[IO, Problem],
      database: Raise[IO, HaskellImmutableError]
  ): IO[(Scan, Verdicts)] =
    val reader =
      HaskellImmutableReader[IO](options.dir, options.chunkSlots, ReferenceBuild.Release11_1)
    def chunk(seen: IO[Verdicts], add: Verdicts => IO[Unit])(c: ChunkNo): IO[Vector[Read]] =
      for
        contents <- reader.contents(c).head.compile.toVector
        _ <- contents.traverse_(read =>
          read.dropped
            .filterNot(_ => read.blocks.exists(_.slot >= options.endSlot))
            .traverse_(d => raise.raise[Problem, Unit](Problem.Truncated(c, d)))
        )
        blocks <- contents
          .flatMap(_.blocks)
          .filter(_.slot < options.endSlot)
          .traverse(b =>
            RefScriptTotals.read(b.bytes) match
              case Right(block) => IO.pure(Read(At(b.slot, b.hash), b.isEbb, block))
              case Left(fault)  => raise.raise(Problem.Block(b.slot, b.hash, fault))
          )
        known <- seen
        scripts = blocks
          .flatMap(_.block.scripts.toVector.flatMap(_.plutus.toVector))
          .map(p => (p.language, Blake2b.hash256.hash(p.script)) -> p)
          .toMap
          .removedAll(known.keys)
        _ <- add(scripts.view.mapValues(verdict).toMap)
      yield blocks.map(b =>
        b.copy(block = b.block.copy(scripts = b.block.scripts.map(_.copy(plutus = Set.empty))))
      )
    def follows(last: Option[(At, BigInt)], read: Read): IO[Unit] =
      (last, read.block.number).tupled.traverse_ { case ((_, n), found) =>
        IO.unlessA(found == n + 1)(
          raise.raise(Problem.Missing(read.at.slot, read.at.hash, n + 1, found))
        )
      }
    def step(before: Scan, read: Read): Scan =
      val s = before.copy(
        blocks = if read.ebb then before.blocks else before.blocks + 1,
        last = read.block.number.map(read.at -> _).orElse(before.last)
      )
      read.block.scripts match
        case None => s.copy(fromBeforeAlonzo = true, fromBeforeBabbage = true)
        case Some(block) =>
          val (live, totals) = RefScriptTotals(s.live, block.txs)
          val version = options.versions.takeWhile(_.from <= read.at.slot).lastOption.map(_.major)
          s.copy(
            fromBeforeBabbage = s.fromBeforeBabbage || block.era == Era.Alonzo,
            firsts =
              if s.firsts.contains(block.era) then s.firsts
              else s.firsts.updated(block.era, read.at),
            live = live,
            created = s.created + block.txs.iterator.map(_.creates.size.toLong).sum,
            tallies = s.tallies.updated(
              version,
              s.tallies.getOrElse(version, Tally.empty).add(block.era, read.at, totals)
            )
          )
    for
      chunks <- reader.chunks
      wanted = chunks.filter(c =>
        c.value >= options.first.value && options.chunkSlots.firstSlot(c) < options.endSlot
      )
      seen <- IO.ref[Verdicts](Map.empty)
      result <- Stream
        .emits(wanted)
        .covary[IO]
        .parEvalMap(Workers)(c => chunk(seen.get, vs => seen.update(_ ++ vs))(c).map(c -> _))
        .evalTap((c, _) => IO.whenA(c.value % 500 == 0)(IO.println(s"chunk ${c.value}")))
        .flatMap((_, blocks) => Stream.emits(blocks))
        .evalScan(Scan(0L, None, false, false, Map.empty, Map.empty, 0L, Map.empty))((s, read) =>
          follows(s.last, read).as(step(s, read))
        )
        .compile
        .lastOrError
      verdicts <- seen.get
    yield (result, verdicts)

  private def report(s: Scan, verdicts: Verdicts): Vector[String] =
    def shown(name: String, blocks: Vector[(At, Totals)]): Vector[String] =
      s"  $name: ${blocks.size}" +: blocks
        .take(Shown)
        .map((at, t) => s"    ${at.render}: ${t.beforeBlock} before, ${t.asApplied} as applied")
    val versions = s.tallies.toVector.sortBy(_._1).flatMap { (version, t) =>
      Vector(
        s"${version.fold("before the first version given")(v => s"version $v")}: ${t.blocks} " +
          s"blocks, ${t.naming} naming a reference script",
        s"  largest against the set before the block: ${t.beforeBlock.render}",
        s"  largest as applied: ${t.asApplied.render}"
      ) ++ shown("blocks where they differ", t.differ) ++ Vector(
        s"    smaller as applied: ${t.differ.count((_, d) => d.asApplied < d.beforeBlock)}, largest " +
          s"difference ${t.differ.map((_, d) => d.asApplied - d.beforeBlock).maxOption.getOrElse(0L)}"
      ) ++ shown(s"Conway blocks above $Limit", t.above)
    }
    val scripts = verdicts.toVector
      .groupBy { case ((language, _), v) => (language, v) }
      .toVector
      .sortBy { case ((language, v), _) => (language.id, v.ordinal) }
      .map { case ((language, v), all) => s"  $language $v: ${all.size}" }
    val hits = verdicts.toVector.collect {
      case ((language, hash), v @ (Verdict.ManyTags | Verdict.ManyFields)) =>
        s"  $language $v: blake2b-256 ${hash.hex}"
    }
    (if s.fromBeforeBabbage then "from before Babbage: the totals are the chain's"
     else
       "NOT from before Babbage: outputs created earlier are unknown, the totals are too small"
    ) +:
      (if s.fromBeforeAlonzo then "from before Alonzo: the Plutus scripts are the chain's"
       else "NOT from before Alonzo: earlier Plutus scripts are not read") +:
      (s.firsts.toVector
        .sortBy(_._2.slot)
        .map((era, at) => s"first $era block read: ${at.render}") ++
        Vector(
          s"blocks read: ${s.blocks}" +
            s.last.fold("")((at, n) => s", the last number $n at ${at.render}")
        ) ++
        Vector(s"reference scripts created: ${s.created}, unspent at the end: ${s.live.size}") ++
        versions ++ ("distinct Plutus scripts:" +: scripts) ++ hits)

  def run(args: List[String]): IO[ExitCode] =
    parse(args) match
      case None => IO.println(Problem.Arguments.message).as(ExitCode(2))
      case Some(options) =>
        Handle
          .allow[Problem](
            Handle
              .allow[HaskellImmutableError](
                scan(options)
                  .flatMap((s, verdicts) => report(s, verdicts).traverse_(IO.println))
                  .timed
                  .flatMap((took, _) => IO.println(s"${took.toSeconds} s").as(ExitCode.Success))
              )
              .rescue(e => IO.println(Problem.Database(e).message).as(ExitCode.Error))
          )
          .rescue(p => IO.println(p.message).as(ExitCode.Error))
