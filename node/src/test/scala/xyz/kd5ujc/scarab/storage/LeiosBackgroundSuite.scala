// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{IO, Outcome, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.nio.file.{Files as JFiles, Path as JPath}
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  AcquiredLeiosEbs,
  Anchor,
  BlockRef,
  BlockRules,
  LeiosBlockInfo,
  LeiosCert
}
import xyz.kd5ujc.scarab.ledger.{Block, ChainError, DijkstraBlockDefect, NodeError, StorageError}
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.{ReceivedBlockRecovery, RecordedLeiosClosure}
import xyz.kd5ujc.scarab.protocol.{EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import fs2.io.file.Path

/** The chain database drives the Leios store as ouroboros-consensus d6856cd1's background drives
  * its LeiosDB (`Storage/ChainDB/Impl/Background.hs`): a copy to the immutable store promotes the
  * endorser block that a copied ranking block certifies, the one its predecessor announced
  * (`copyToImmutableDB` and `certifiedEbs`, 221-310), and each collection of the received log
  * collects the store at its slot (`garbageCollectBlocks`, 547-559). The storage runs under
  * TestControl, as [[ReceivedCollectionSuite]] runs it; the store is read through its public
  * operations only.
  */
class LeiosBackgroundSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{body, hash, ok as stored, tx}

  private given SnapshotFormat[IO, Int] with
    def encode(snapshot: StateSnapshot[Int]) = IO.pure(Right(Array(snapshot.state.toByte)))
    def decode(content: Array[Byte]) =
      IO.pure(
        Right(StateSnapshot(None, content.headOption.fold(0)(_.toInt), CheckpointBinding.Unbacked))
      )

  private val rules: BlockRules[IO, Int] = BlockRules.from((_, _, _) => IO.pure(0))

  // no Byron block is read
  private val epochSlots = BigInt(21600)

  private val testnet = JPath.of("fixtures", "leios", "testnet-w49")

  private def rows(file: String): Vector[Array[String]] =
    JFiles
      .readAllLines(testnet.resolve(file))
      .asScala
      .toVector
      .filterNot(l => l.startsWith("#") || l.isEmpty)
      .map(_.split('\t'))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private def labelled(file: String, label: String): Bytes =
    rows(file).find(_(0) == label).fold(fail(s"no $label in $file"))(r => hex(r(5)))

  /** Consecutive Musashi blocks. The second certifies the endorser block the first announced, and
    * the third the one the second announced.
    */
  private val announcing: Bytes = labelled("blocks.tsv", "block-24192")
  private val certifying: Bytes = labelled("blocks.tsv", "block-24193")
  private val certifyingNext: Bytes = labelled("blocks.tsv", "block-24194")

  /** The first Conway block of the rc-2026w49 development cluster's chain. */
  private lazy val conway: Bytes =
    JFiles
      .readAllLines(JPath.of("fixtures", "dijkstra-devnet-w49", "blocks.tsv"))
      .asScala
      .map(_.split('\t'))
      .collectFirst { case r if r(0) == "7" => hex(r(4)) }
      .getOrElse(fail("no Conway block in the fixture"))

  private def decoded(raw: Bytes): Block =
    Block.decode(raw, epochSlots).fold(e => fail(e.message), identity)

  private def refOf(block: Block): BlockRef =
    BlockRef(block.header.slot, block.header.hash, block.header.blockNo, block.header.isBoundary)

  private val announcer = decoded(announcing)
  private val certifier = decoded(certifying)
  private val announcerRef = refOf(announcer)
  private val certifierRef = refOf(certifier)
  private val nextCertifierRef = refOf(decoded(certifyingNext))

  private def word64(n: BigInt): Word64 = Word64.from(n).fold(e => fail(e.toString), identity)

  /** What `block` announces, at its slot. */
  private def announcedBy(block: Block): EbPoint =
    EbPoint(
      word64(block.header.slot),
      LeiosBlockInfo
        .of(block)
        .announced
        .getOrElse(fail(s"block ${block.header.blockNo} announces nothing"))
    )

  /** The endorser block block 24,193 certifies: block 24,192's announcement, at its slot. */
  private val certified: EbPoint = announcedBy(announcer)

  /** The one block 24,194 certifies. */
  private val certifiedNext: EbPoint = announcedBy(certifier)

  /** An endorser block older than the collection's slot that nothing certifies. */
  private val unvetoed = EbPoint(word64(announcerRef.slot - 18), hash(1))

  /** An endorser block at a slot after the collection's. */
  private val later = EbPoint(word64(certifierRef.slot + 1), hash(2))

  private val config = StorageTestKit.Opening(
    SnapshotPolicy.EverySlots(1_000_000),
    byronEpochSlots = epochSlots,
    referenceBuild = ReferenceBuild.Leios
  )

  private def typed[A](run: Handle[IO, NodeError] ?=> IO[A]): IO[A] =
    Handle.allow[NodeError](run).rescue(error => IO(fail(error.message)))

  /** What the Leios store holds of the three endorser blocks, read through its operations. */
  private final case class Held(
      points: Vector[EbPoint],
      bodies: Vector[Boolean],
      closures: Vector[Boolean]
  )

  /** What `store` holds, `first` the certified endorser block's point in it. */
  private def held(store: LeiosStore[IO], first: EbPoint = certified): IO[Held] =
    val asked = Vector(first, unvetoed, later)
    stored(
      (
        store.scanEbPoints,
        asked.traverse(p => store.lookupEbBody(p).map(_.isDefined)),
        asked.traverse(p => store.lookupEbClosure(p).map(_.isDefined))
      ).mapN(Held.apply)
    )

  /** A step of the program that holds the storage and the Leios store open. */
  private type Step = (ChainStorage.Recovered[IO, Int], LeiosStore[IO]) => IO[Unit]

  /** The storage and the Leios store in a temporary directory under TestControl, the store holding
    * the three endorser blocks, each with its body and its one transaction. `within` gets a way to
    * run a step at the virtual time now and one to move the clock.
    */
  private def node[A](
      within: (Step => IO[Unit], FiniteDuration => IO[Unit]) => IO[A]
  ): IO[A] =
    StorageTestKit.tempDir.use { dir =>
      for
        steps <- Queue.unbounded[IO, Option[Step]]
        session = LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
        program = session.use { leios =>
          stored(Vector(certified, unvetoed, later).traverse_ { p =>
            leios.writeEbBody(p, body(1), Vector.empty, SortedMap(0 -> tx(0)))
          }) *> typed(
            StorageTestKit
              .opened[IO, Int](
                dir,
                config,
                rules,
                0,
                _ => IO.unit,
                StateBacking.none[IO, Int],
                _ => IO.unit,
                leios = Some(leios)
              )(ReceivedBlockRecovery.startUp(epochSlots))
              .use { recovered =>
                def run: IO[Unit] =
                  steps.take.flatMap(_.traverse_(step => step(recovered, leios) *> run))
                run
              }
          )
        }
        control <- TestControl.execute(program)
        _ <- control.tick
        act = (step: Step) => steps.offer(Some(step)) *> control.tick
        advance = (by: FiniteDuration) => control.tick *> control.advanceAndTick(by)
        result <- within(act, advance).guarantee(steps.offer(None) *> control.tickAll)
        ended <- control.results
        _ <- IO(assertEquals(ended, Some(Outcome.succeeded[cats.Id, Throwable, Unit](()))))
      yield result
    }

  /** The blocks, each applied and made immutable in the extension that applies it, and published,
    * which hands them to the copy runner.
    */
  private def copied(blocks: Vector[(BlockRef, Bytes)]): Step = (recovered, _) =>
    typed(blocks.zipWithIndex.traverse_ { case ((ref, raw), i) =>
      recovered.persistence.extended(ref, raw, Vector(ref), Anchor(Some(ref), i)) *>
        recovered.persistence.published
    })

  /** Both blocks made immutable in the one extension of the certifying block. */
  private val together: Step = (recovered, _) =>
    typed(
      recovered.persistence.extended(announcerRef, announcing, Vector.empty, Anchor(None, 0)) *>
        recovered.persistence.extended(
          certifierRef,
          certifying,
          Vector(announcerRef, certifierRef),
          Anchor(Some(certifierRef), 1)
        ) *> recovered.persistence.published
    )

  private def read(into: Ref[IO, Option[Held]]): Step = (_, leios) =>
    held(leios).flatMap(h => into.set(Some(h)))

  test(
    "the recorded blocks: block 24,193 certifies what its predecessor, block 24,192, announced"
  ) {
    assertEquals(certifier.header.prevHash, Some(announcerRef.hash))
    assertEquals(LeiosBlockInfo.of(certifier).cert, LeiosCert.Carried)
    assertEquals(LeiosBlockInfo.of(announcer).cert, LeiosCert.Absent)
    assert(unvetoed.slot.toBigInt < announcerRef.slot && later.slot.toBigInt > certifierRef.slot)
  }

  Vector(
    "in an extension after its predecessor's" ->
      copied(Vector(announcerRef -> announcing, certifierRef -> certifying)),
    "in the extension that copies its predecessor too" -> together
  ).foreach { (how, copy) =>
    test(
      s"a certifying block copied $how promotes its endorser block, which the collection keeps"
    ) {
      for
        before <- Ref.of[IO, Option[Held]](None)
        early <- Ref.of[IO, Option[Held]](None)
        after <- Ref.of[IO, Option[Held]](None)
        _ <- node { (act, advance) =>
          act(copy) *> act(read(before)) *> advance(60.seconds - 1.nanosecond) *>
            act(read(early)) *> advance(1.nanosecond) *> act(read(after))
        }
        promoted <- before.get
        due <- early.get
        collected <- after.get
      yield
        // the reads of a point older than the promoted slot go to the immutable partition at once,
        // which holds the certified endorser block and not the one nothing certifies
        val all = Held(
          Vector(unvetoed, certified, later),
          Vector(true, false, true),
          Vector(true, false, true)
        )
        assertEquals(promoted, Some(all), "the promotion collects nothing")
        assertEquals(due, Some(all), "nothing is collected before the collection's 60 s")
        // the collection deletes the volatile rows older than the certifying block's slot, the
        // promoted endorser block's among them, and the one at a later slot stays
        assertEquals(
          collected,
          Some(Held(Vector(later), Vector(true, false, true), Vector(true, false, true)))
        )
    }
  }

  test("without a certifying block, the collection at its slot takes every older endorser block") {
    for
      after <- Ref.of[IO, Option[Held]](None)
      _ <- node { (act, advance) =>
        act(copied(Vector(announcerRef -> announcing))) *> advance(60.seconds) *> act(read(after))
      }
      collected <- after.get
    yield
      // the collection at block 24,192's slot: its own announcement is not older than the slot
      assertEquals(
        collected,
        Some(Held(Vector(certified, later), Vector(true, false, true), Vector(true, false, true)))
      )
  }

  /** A failure of the Leios store, as a write that fails. */
  private val boom = new java.io.IOException("the Leios store's write failed")

  /** `store`, its promotions of any endorser block failing with [[boom]]. */
  private def failing(store: LeiosStore[IO]): LeiosStore[IO] = new ForwardingLeiosStore(store):
    override def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
        raise: Raise[IO, LeiosStoreError]
    ): IO[Unit] =
      if points.isEmpty then store.promoteToImmutable(slot, points)
      else raise.raise(LeiosStoreError.Io(boom))

  /** The snapshot files in `dir` deleted: this suite's states are not in a format a start reads. */
  private def snapshotsDropped(dir: Path): IO[Unit] =
    IO.blocking(
      scala.util.Using
        .resource(JFiles.list((dir / "snapshots").toNioPath))(
          _.iterator.asScala.toVector
        )
        .foreach(JFiles.delete)
    )

  /** The certified endorser block at a later announcement, after its certifier's slot. */
  private val reannounced = EbPoint(word64(certifierRef.slot + 5), certified.hash)

  /** The Leios store of `dir`. */
  private def leiosStore(
      dir: Path,
      failed: Option[LeiosStoreError => IO[Unit]] = None
  ): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks =>
        LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks, failed))
      )

  /** The storage of `dir`, driving `leios` if there is one. */
  private def opened(
      dir: Path,
      leios: Option[LeiosStore[IO]],
      events: StorageEvents[IO] = _ => IO.unit,
      beforeCopyStep: Option[ChainStorage.CopyStep => IO[Unit]] = None,
      build: ReferenceBuild = ReferenceBuild.Leios,
      settings: StorageTestKit.Opening = config
  )(using Handle[IO, NodeError]) =
    StorageTestKit.opened[IO, Int](
      dir,
      settings.copy(referenceBuild = build),
      rules,
      0,
      events,
      StateBacking.none[IO, Int],
      _ => IO.unit,
      leios = leios,
      beforeCopyStep = beforeCopyStep
    )(leiosCheck)

  /** Endorser blocks of one transaction, each held whole. */
  private def wholeAt(leios: LeiosStore[IO], points: Vector[EbPoint]): IO[Unit] =
    stored(
      points.traverse_(p => leios.writeEbBody(p, body(1), Vector.empty, SortedMap(0 -> tx(0))).void)
    )

  /** The transactions the immutable partition holds of an endorser block promoted at `p`. */
  private def promotedTxs(
      leios: RocksLeiosStore[IO],
      p: EbPoint
  ): IO[Option[SortedMap[Int, Bytes]]] =
    stored(leios.stored(RocksLeiosStore.Partition.Immutable, p).map(_.map(_._2)))

  /** Both blocks handed to the copy runner in one extension. */
  private def bothAged(recovered: ChainStorage.Recovered[IO, Int])(using
      Handle[IO, NodeError]
  ): IO[Unit] =
    recovered.persistence.extended(announcerRef, announcing, Vector.empty, Anchor(None, 0)) *>
      recovered.persistence.extended(
        certifierRef,
        certifying,
        Vector(announcerRef, certifierRef),
        Anchor(Some(certifierRef), 1)
      ) *> recovered.persistence.published

  /** The same with the block after them, which certifies the second one's endorser block. */
  private def allAged(recovered: ChainStorage.Recovered[IO, Int])(using
      Handle[IO, NodeError]
  ): IO[Unit] =
    recovered.persistence.extended(announcerRef, announcing, Vector.empty, Anchor(None, 0)) *>
      recovered.persistence.extended(certifierRef, certifying, Vector.empty, Anchor(None, 0)) *>
      recovered.persistence.extended(
        nextCertifierRef,
        certifyingNext,
        Vector(announcerRef, certifierRef, nextCertifierRef),
        Anchor(Some(nextCertifierRef), 2)
      ) *> recovered.persistence.published

  /** What a run goes on with after its open under the Leios build: the blocks of the log it
    * selects, with the endorser blocks its store lists from the immutable tip's slot acquired (the
    * origin's is 0), as the node's start seeds them; then the immutable tip once they are handed to
    * the copy runner. They are handed over as aged outright, with a block logged after them: a
    * chain of this length would age none of them yet.
    */
  private def carriedOn(recovered: ChainStorage.Recovered[IO, Int], leios: LeiosStore[IO])(using
      Handle[IO, NodeError]
  ): IO[(Vector[BlockRef], Option[BlockRef])] =
    for
      tip <- recovered.store.tip
      acquired <- stored(
        leios.scanCompleteEbClosuresNotOlderThanSlot(word64(tip.foldMap(_.slot)))
      )
      selected <- ChainStorage
        .resume[IO, Int](
          recovered,
          5,
          decoded(announcing).header.prevHash,
          rules,
          epochSlots,
          _ => IO.unit,
          _ => IO.unit,
          AcquiredLeiosEbs.of(acquired),
          referenceBuild = ReferenceBuild.Leios
        )
        .map(_.map(_.ref))
      _ <- recovered.persistence.extended(
        nextCertifierRef,
        certifyingNext,
        selected,
        Anchor(selected.lastOption.orElse(tip), 1)
      ) *> recovered.persistence.published *> recovered.copied
      reached <- recovered.store.tip
    yield (selected, reached)

  /** The first block the open's check cut, as the immutable store's open reports it. */
  private def cutAt(events: Vector[StorageEvent]): Vector[Option[BlockRef]] =
    events.collect { case StorageEvent.ImmutableOpened(report) => report.incomplete }

  Vector(
    (
      "an endorser block held at its announcer's slot, whose certifier was copied without " +
        "promoting it: the next open cuts the certifier, and a collection keeps the endorser block",
      certified,
      Vector(unvetoed, later),
      // the one nothing certifies is collected; the certified one is not older than the new tip
      Held(Vector(certified, later), Vector(true, false, true), Vector(true, false, true))
    ),
    (
      "an endorser block held at a later announcement only, whose certifier was copied without " +
        "promoting it, is not one held at the certified point: the next open cuts the certifier",
      reannounced,
      Vector(later),
      Held(Vector(later, reannounced), Vector(false, false, true), Vector(false, false, true))
    )
  ).foreach { (name, at, others, expected) =>
    test(name) {
      StorageTestKit.tempDir.use { dir =>
        for
          // the first run copies both blocks and promotes nothing, as a build that appended before
          // it promoted left them when it stopped in between
          _ <- leiosStore(dir).use(wholeAt(_, at +: others))
          _ <- typed(opened(dir, None).use(r => bothAged(r) *> r.copied))
          _ <- snapshotsDropped(dir)
          seen <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
          // the next run opens both stores again, then the store is collected
          reopened <- leiosStore(dir).use { leios =>
            typed(opened(dir, Some(leios), e => seen.update(_ :+ e)).use(_.store.tip)).flatMap(
              tip =>
                stored(leios.garbageCollect) *>
                  (held(leios), stored(leios.chainMark)).mapN((h, m) => (tip, h, m))
            )
          }
          events <- seen.get
        yield
          // the certifier is cut, to be fetched and promoted again (`certifiesPromotedEb`)
          assertEquals(reopened._1, Some(announcerRef))
          assertEquals(cutAt(events), Vector(Some(certifierRef)))
          assertEquals(reopened._2, expected)
          assertEquals(reopened._3, LeiosStore.ChainMark.Checked)
      }
    }
  }

  test(
    "the open cuts the first block whose certified endorser block the store does not hold whole, " +
      "and every block after it"
  ) {
    StorageTestKit.tempDir.use { dir =>
      for
        _ <- leiosStore(dir).use(leios =>
          stored(leios.writeEbBody(certified, body(2), Vector.empty, SortedMap(0 -> tx(0)))) *>
            wholeAt(leios, Vector(certifiedNext))
        )
        _ <- typed(
          opened(dir, None).use(r => allAged(r) *> r.copied)
        )
        _ <- snapshotsDropped(dir)
        seen <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
        (tip, closures, left, points) <- leiosStore(dir).use(leios =>
          (
            typed(opened(dir, Some(leios), e => seen.update(_ :+ e)).use(_.store.tip)),
            stored(
              Vector(certified, certifiedNext).traverse(leios.lookupEbClosure(_).map(_.isDefined))
            ),
            // the promoted slot is the new tip's, which the incomplete one's point is not older
            // than: its missing transaction is still written, and a collection keeps both
            stored(
              leios.writeTxs(certified, SortedMap(1 -> tx(1))) *>
                leios.stored(RocksLeiosStore.Partition.Volatile, certified).map(_.map(_._2))
            ),
            stored(leios.garbageCollect *> leios.scanEbPoints)
          ).tupled
        )
        events <- seen.get
      yield
        assertEquals(tip, Some(announcerRef))
        assertEquals(cutAt(events), Vector(Some(certifierRef)))
        assertEquals(closures, Vector(false, true))
        assertEquals(left, Some(SortedMap(0 -> tx(0), 1 -> tx(1))))
        assertEquals(points, Vector(certified, certifiedNext))
    }
  }

  test("an open with the mark checks the newest chunk alone, and keeps the mark") {
    StorageTestKit.tempDir.use { dir =>
      for
        _ <- leiosStore(dir).use(wholeAt(_, Vector(certified)))
        _ <- typed(opened(dir, None).use(r => bothAged(r) *> r.copied))
        _ <- snapshotsDropped(dir)
        // the mark claims a check this chain never had: the newest chunk is still checked
        _ <- leiosStore(dir).use(l => stored(l.markChain(LeiosStore.ChainMark.Checked)))
        seen <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
        (tip, mark) <- leiosStore(dir).use(leios =>
          typed(opened(dir, Some(leios), e => seen.update(_ :+ e)).use(_.store.tip))
            .product(stored(leios.chainMark))
        )
        events <- seen.get
      yield
        assertEquals(tip, Some(announcerRef))
        assertEquals(cutAt(events), Vector(Some(certifierRef)))
        assertEquals(mark, LeiosStore.ChainMark.Checked)
    }
  }

  test("an open with the mark leaves an older chunk unchecked, which an open without it cuts") {
    // the announcer and the certifier in one chunk, the next certifier in the newest
    val split = config.copy(chunkSlots = nextCertifierRef.slot.toLong)
    Vector(
      LeiosStore.ChainMark.Checked -> nextCertifierRef,
      LeiosStore.ChainMark.Unchecked -> announcerRef
    ).traverse_ { (mark, expected) =>
      StorageTestKit.tempDir.use { dir =>
        for
          _ <- typed(opened(dir, None, settings = split).use(r => allAged(r) *> r.copied))
          _ <- snapshotsDropped(dir)
          // the immutable partition holds the newest chunk's endorser block, not the older one's
          _ <- leiosStore(dir).use(l =>
            wholeAt(l, Vector(certifiedNext)) *> LeiosStoreSuite.promotedAlone(l, certifiedNext) *>
              stored(l.markChain(mark))
          )
          tip <- leiosStore(dir).use(leios =>
            typed(opened(dir, Some(leios), settings = split).use(_.store.tip))
          )
        yield assertEquals(tip, Some(expected), s"with the mark $mark")
      }
    }
  }

  test("a promotion that fails appends no block of its copy, and the next run copies them all") {
    StorageTestKit.tempDir.use { dir =>
      for
        (stopped, held) <- leiosStore(dir).use(leios =>
          wholeAt(leios, Vector(certified)) *> typed(
            opened(dir, Some(failing(leios))).use(recovered =>
              bothAged(recovered) *> recovered.backgroundStopped.timeout(60.seconds) product
                recovered.store.tip
            )
          )
        )
        _ <- snapshotsDropped(dir)
        resumed <- leiosStore(dir).use(leios =>
          typed(opened(dir, Some(leios), build = ReferenceBuild.Leios).use(carriedOn(_, leios)))
        )
      yield
        assertEquals(
          stopped,
          ChainStorage.BackgroundStopped.Failed(StorageError.LeiosStore(LeiosStoreError.Io(boom)))
        )
        assertEquals(held, None, "not even the block before the certifying one")
        assertEquals(resumed, (Vector(announcerRef, certifierRef), Some(certifierRef)))
    }
  }

  test(
    "a certified endorser block the store does not hold whole stops the copy, appending nothing"
  ) {
    StorageTestKit.tempDir.use { dir =>
      leiosStore(dir)
        .use(leios =>
          stored(leios.writeEbBody(certified, body(2), Vector.empty, SortedMap(0 -> tx(0)))) *>
            typed(
              opened(dir, Some(leios)).use(recovered =>
                bothAged(recovered) *> recovered.backgroundStopped.timeout(60.seconds) product
                  recovered.store.tip
              )
            )
        )
        .map { (stopped, tip) =>
          assertEquals(
            stopped,
            ChainStorage.BackgroundStopped.Failed(
              StorageError.LeiosStore(
                LeiosStoreError.IncompleteClosures(NonEmptyVector.one(certified))
              )
            )
          )
          assertEquals(tip, None)
        }
    }
  }

  test("a failed write of the Leios store stops the background, with nobody waiting for it") {
    StorageTestKit.tempDir.use { dir =>
      leiosStore(dir, Some(_ => IO.unit))
        .use(leios =>
          typed(
            opened(dir, Some(leios)).use(recovered =>
              IO.uncancelable(poll =>
                stored(
                  leios.submitThen(LeiosWrite.Txs(certified, SortedMap.empty), poll)(
                    IO.raiseError(boom)
                  )
                )
              ) *> recovered.backgroundStopped.timeout(60.seconds)
            )
          )
        )
        .assertEquals(
          ChainStorage.BackgroundStopped.Failed(StorageError.LeiosStore(LeiosStoreError.Io(boom)))
        )
    }
  }

  test(
    "a copy stopped before any of its steps leaves no certifying block without its endorser block"
  ) {
    // the steps of the one round that copies both blocks, in the reference's order
    val steps = Vector(
      ChainStorage.CopyStep.Promote,
      ChainStorage.CopyStep.Append(announcerRef),
      ChainStorage.CopyStep.Append(certifierRef),
      ChainStorage.CopyStep.Schedule(certifierRef.slot),
      ChainStorage.CopyStep.Advance(certifierRef),
      ChainStorage.CopyStep.Collect
    )
    val stop = new RuntimeException("stopped at a step of the copy")
    steps.zipWithIndex.traverse { (at, i) =>
      StorageTestKit.tempDir.use { dir =>
        for
          taken <- Ref.of[IO, Vector[ChainStorage.CopyStep]](Vector.empty)
          before = (step: ChainStorage.CopyStep) =>
            taken.update(_ :+ step) *> IO.raiseError(stop).whenA(step == at)
          (stopped, tip, promoted) <- leiosStore(dir).use(leios =>
            wholeAt(leios, Vector(certified)) *> typed(
              opened(dir, Some(leios), beforeCopyStep = Some(before)).use(recovered =>
                (
                  bothAged(recovered) *> recovered.backgroundStopped.timeout(60.seconds),
                  recovered.store.tip,
                  promotedTxs(leios, certified)
                ).tupled
              )
            )
          )
          _ <- snapshotsDropped(dir)
          // the next run: what it finds immutable, what it selects of the rest, and its copy
          (tipThen, (selected, reached), closure) <- leiosStore(dir).use(leios =>
            typed(
              opened(dir, Some(leios), build = ReferenceBuild.Leios).use(recovered =>
                (
                  recovered.store.tip,
                  carriedOn(recovered, leios),
                  promotedTxs(leios, certified)
                ).tupled
              )
            )
          )
          seen <- taken.get
        yield
          val where = s"stopped before $at"
          assertEquals(stopped, ChainStorage.BackgroundStopped.Defect(stop), where)
          assertEquals(seen, steps.take(i + 1), where)
          assertEquals(promoted, Option.when(i >= 1)(SortedMap(0 -> tx(0))), where)
          assertEquals(
            tip,
            if i >= 3 then Some(certifierRef) else Option.when(i == 2)(announcerRef),
            where
          )
          assertEquals(tipThen, tip, where)
          // every block not yet immutable is selected again, and copied with its endorser block
          assertEquals(
            selected,
            Vector(announcerRef, certifierRef).filter(b => tip.forall(_.slot < b.slot)),
            where
          )
          assertEquals(reached, Some(certifierRef), where)
          assertEquals(closure, Some(SortedMap(0 -> tx(0))), where)
      }
    }.void
  }

  test("a copy promotes every endorser block its blocks certify before it appends the first") {
    val stop = new RuntimeException("stopped before the first append")
    StorageTestKit.tempDir.use { dir =>
      leiosStore(dir)
        .use(leios =>
          wholeAt(leios, Vector(certified, certifiedNext)) *> typed(
            opened(
              dir,
              Some(leios),
              beforeCopyStep = Some(step =>
                IO.raiseError(stop).whenA(step == ChainStorage.CopyStep.Append(announcerRef))
              )
            ).use(recovered =>
              (
                allAged(recovered) *> recovered.backgroundStopped.timeout(60.seconds),
                recovered.store.tip,
                Vector(certified, certifiedNext).traverse(promotedTxs(leios, _))
              ).tupled
            )
          )
        )
        .map { (stopped, tip, promoted) =>
          assertEquals(stopped, ChainStorage.BackgroundStopped.Defect(stop))
          assertEquals(tip, None)
          assertEquals(promoted, Vector.fill(2)(Some(SortedMap(0 -> tx(0)))))
        }
    }
  }

  /** Two transactions of the public Leios testnet's endorser block of slot 1,455,869, which decode
    * as an endorser block's transactions ([[RecordedLeiosClosure]]), and a body that lists them.
    */
  private val closureTxs: Vector[Bytes] = RecordedLeiosClosure.stored.take(2).map(_._2)

  private val closureBody: LeiosEb =
    LeiosStoreSuite.eb(NonEmptyVector.fromVectorUnsafe(closureTxs.map(LeiosStoreSuite.entry)))

  /** Rules that accept every block but the certifying one, for which they read the closure of the
    * endorser block it certifies as a Dijkstra block's rules read it (`lookupEbClosure`, resolved
    * by [[DijkstraClosure.resolveLeiosClosure]]; `MirrorRules.dijkstraRead`,
    * `MirrorDijkstra.certify`) and stop the node with the defect those rules raise for a closure
    * that does not resolve (`MirrorDijkstra.closure`). The state counts the closure's transactions.
    */
  private def closureReading(leios: LeiosStore[IO]): BlockRules[IO, Int] =
    BlockRules.from { (state, header, _) =>
      if header.hash != certifierRef.hash then IO.pure(state)
      else
        given Raise[IO, LeiosStoreError] = LeiosBackground.lifted[IO]
        leios
          .lookupEbClosure(certified)
          .flatMap(held =>
            DijkstraClosure
              .resolveLeiosClosure(certified.hash, held)
              .fold(
                defect =>
                  Raise[IO, ChainError].raise[ChainError, Int](
                    ChainError.DijkstraBlock(header.slot, DijkstraBlockDefect.Closure(defect))
                  ),
                txs => IO.pure(state + txs.size)
              )
          )
    }

  test(
    "a certifying block replayed at a start resolves the closure the immutable partition holds, " +
      "after its endorser block was evicted and its body alone fetched again"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val leiosStore = LeiosStoreLocks
        .resource[IO]
        .flatMap(locks =>
          LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
        )
      def opened(leios: LeiosStore[IO], judged: BlockRules[IO, Int])(using Handle[IO, NodeError]) =
        StorageTestKit.opened[IO, Int](
          dir,
          config,
          judged,
          0,
          _ => IO.unit,
          StateBacking.none[IO, Int],
          _ => IO.unit,
          leios = Some(leios)
        )(ReceivedBlockRecovery.startUp(epochSlots))
      for
        // the first run: the endorser block held whole; both blocks copied, which promotes it and
        // copies it to the immutable partition; then the collection past the certifier sweeps it
        // from the volatile partition, and a later announcement of it has its body fetched again
        // with none of its transactions
        _ <- leiosStore.use { leios =>
          stored(
            leios.writeEbBody(
              certified,
              closureBody,
              Vector.empty,
              SortedMap.from(closureTxs.zipWithIndex.map(_.swap))
            )
          ) *> typed(
            opened(leios, rules).use(recovered =>
              recovered.persistence.extended(
                announcerRef,
                announcing,
                Vector(announcerRef),
                Anchor(Some(announcerRef), 0)
              ) *> recovered.persistence.published *> recovered.persistence.extended(
                certifierRef,
                certifying,
                Vector(certifierRef),
                Anchor(Some(certifierRef), 1)
              ) *> recovered.persistence.published *> recovered.copied
            )
          ) *> stored(
            leios.garbageCollect *>
              leios.writeEbBody(reannounced, closureBody, Vector.empty, SortedMap.empty)
          )
        }
        // the node stops with no snapshot at or after the certifier, so the next start replays it
        _ <- snapshotsDropped(dir)
        (before, replayed) <- leiosStore.use(leios =>
          stored(
            (
              leios.stored(RocksLeiosStore.Partition.Volatile, reannounced),
              leios.stored(RocksLeiosStore.Partition.Immutable, certified)
            ).tupled
          ).flatMap(before =>
            Handle
              .allow[NodeError](
                opened(leios, closureReading(leios))
                  .use(recovered => IO.pure((recovered.anchor, recovered.state)))
                  .map(_.asRight[NodeError])
              )
              .rescue(error => IO.pure(error.asLeft[(Option[BlockRef], Int)]))
              .map(before -> _)
          )
        )
      yield
        // as the start opens: the volatile partition holds the body alone, the immutable one the
        // whole closure
        assertEquals(
          before,
          (
            Some(closureBody.encoded -> SortedMap.empty[Int, Bytes]),
            Some(closureBody.encoded -> SortedMap.from(closureTxs.zipWithIndex.map(_.swap)))
          )
        )
        assertEquals(replayed, Right((Some(certifierRef), closureTxs.size)))
    }
  }

  /** The storage in `dir` under `build`, or under none, its received log's records checked by
    * `check`. The snapshot the run leaves is dropped: the next open under a build reads its header,
    * which this suite's format does not write.
    */
  private def underBuild[A](
      dir: Path,
      build: ReferenceBuild,
      check: ReceivedBlocks.Check,
      events: StorageEvents[IO] = _ => IO.unit
  )(use: ChainStorage.Recovered[IO, Int] => IO[A])(using Handle[IO, NodeError]): IO[A] =
    StorageTestKit
      .opened[IO, Int](
        dir,
        config.copy(referenceBuild = build),
        rules,
        0,
        events,
        StateBacking.none[IO, Int],
        _ => IO.unit
      )(check)
      .use(use) <* snapshotsDropped(dir)

  private val leiosCheck = ReceivedBlockRecovery.startUp(epochSlots, ReferenceBuild.Leios)

  /** The received log is gone, as an import or the loss of its files leaves it. */
  private def receivedLost(dir: Path): IO[Unit] =
    fs2.io.file.Files[IO].deleteRecursively(dir / "received")

  /** The announcing block copied to the immutable store and the certifying one selected after it,
    * by a run whose received log is lost.
    */
  private def tipAnnounces(dir: Path): IO[Unit] =
    typed(
      underBuild(dir, ReferenceBuild.Leios, leiosCheck)(recovered =>
        recovered.persistence.extended(
          announcerRef,
          announcing,
          Vector(announcerRef),
          Anchor(Some(announcerRef), 0)
        ) *> recovered.persistence.published *> recovered.persistence
          .extended(certifierRef, certifying, Vector.empty, Anchor(Some(announcerRef), 0)) *>
          recovered.persistence.published *> recovered.copied
      )
    ) *> receivedLost(dir)

  /** What chain selection takes from the logs with the certified endorser block acquired. */
  private def resumedAfter(recovered: ChainStorage.Recovered[IO, Int])(using
      Handle[IO, NodeError]
  ): IO[Vector[BlockRef]] =
    ChainStorage
      .resume[IO, Int](
        recovered,
        5,
        None,
        rules,
        epochSlots,
        _ => IO.unit,
        _ => IO.unit,
        AcquiredLeiosEbs.of(Vector(certified)),
        referenceBuild = ReferenceBuild.Leios
      )
      .map(_.map(_.ref))

  test(
    "under the Leios build the open gives the received log the immutable tip's block, so the block " +
      "certifying what it announced is selected (#1690)"
  ) {
    StorageTestKit.tempDir.use { dir =>
      tipAnnounces(dir) *> typed(
        underBuild(dir, ReferenceBuild.Leios, leiosCheck)(recovered =>
          (
            recovered.received.get(announcerRef.hash),
            recovered.received.info.map(_(announcerRef.hash).flatMap(_.announced.map(_.ebHash))),
            resumedAfter(recovered)
          ).tupled
        )
      ).map { (held, announced, resumed) =>
        assertEquals(held, Some(announcerRef -> announcing))
        assertEquals(announced, Some(certified.hash))
        assertEquals(resumed, Vector(certifierRef))
      }
    }
  }

  test("a block the received log holds at the immutable tip is not put again (#1690)") {
    StorageTestKit.tempDir.use { dir =>
      for
        _ <- tipAnnounces(dir)
        seen <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
        refs <- Vector
          .fill(2)(())
          .traverse(_ =>
            typed(
              underBuild(dir, ReferenceBuild.Leios, leiosCheck, e => seen.update(_ :+ e))(
                _.received.refs
              )
            )
          )
        events <- seen.get
      yield
        assertEquals(refs, Vector.fill(2)(Vector(announcerRef)))
        assertEquals(
          events.collect { case StorageEvent.ReceivedOpened(report) => report.blocks },
          Vector(0, 1)
        )
        assertEquals(
          events.collect { case e: StorageEvent.ReceivedBlockAlreadyHere => e },
          Vector()
        )
    }
  }

  test("only the Leios build's open adds the immutable tip's block to the received log (#1690)") {
    // a Conway block, which every build reads
    val raw = conway
    val tip = refOf(decoded(raw))
    Vector(
      ReferenceBuild.Leios -> Vector(tip),
      ReferenceBuild.Release11_1 -> Vector.empty,
      ReferenceBuild.Release11_2 -> Vector.empty
    ).traverse_ { (build, expected) =>
      val check = ReceivedBlockRecovery.startUp(epochSlots, build)
      StorageTestKit.tempDir.use { dir =>
        for
          _ <- typed(
            underBuild(dir, build, check)(recovered =>
              recovered.persistence.extended(tip, raw, Vector(tip), Anchor(Some(tip), 0)) *>
                recovered.persistence.published *> recovered.copied
            )
          )
          _ <- receivedLost(dir)
          opened <- typed(
            underBuild(dir, build, check)(r => r.received.refs.map(r.anchor -> _))
          )
        yield assertEquals(opened, Some(tip) -> expected, s"$build")
      }
    }
  }

  test(
    "an immutable tip the received log's check refuses stops the open, the log unchanged (#1690)"
  ) {
    val refusal = StorageError.Missing("refused by the test")
    StorageTestKit.tempDir.use { dir =>
      for
        _ <- tipAnnounces(dir)
        opened <- Handle
          .allow[NodeError](
            underBuild(
              dir,
              ReferenceBuild.Leios,
              (_, _) => Left(VolatileStore.Refusal.Undecodable(refusal))
            )(_ => IO.unit).map(_.asRight[NodeError])
          )
          .rescue(error => IO.pure(error.asLeft[Unit]))
        // read back from the log alone, which adds nothing
        refs <- typed(
          ReceivedBlocks
            .open[IO](dir / "received")(
              ChainStorage.fieldsOf(epochSlots, ReferenceBuild.Leios),
              leiosCheck
            )
            .use(_.refs)
        )
      yield
        assertEquals(opened, Left(refusal))
        assertEquals(refs, Vector.empty)
    }
  }

  test("a block certifies nothing without a certificate, on genesis, or after no announcement") {
    import LeiosBackground.{Info, certifiedEb}
    val eb = hash(3)
    val announced = LeiosBlockInfo(LeiosCert.Absent, Some(eb))
    val carried = LeiosBlockInfo(LeiosCert.Carried, None)
    def h(i: Int) = Bytes(Vector.fill(32)(i.toByte))
    val blocks = Vector(
      Info(h(1), 10, None, announced),
      Info(h(2), 11, Some(h(1)), carried),
      Info(h(3), 12, Some(h(1)), LeiosBlockInfo(LeiosCert.Absent, None)),
      Info(h(4), 13, None, carried),
      Info(h(5), 14, Some(h(9)), carried),
      Info(h(6), 15, Some(h(3)), carried),
      Info(h(7), Word64.Max + 1, None, announced),
      Info(h(8), Word64.Max + 2, Some(h(7)), carried)
    ).map(i => i.hash -> i).toMap
    val certifies = certifiedEb(blocks.get)
    assertEquals(certifies(h(2)), Some(EbPoint(word64(10), eb)), "its predecessor's announcement")
    assertEquals(certifies(h(3)), None, "no certificate")
    assertEquals(certifies(h(4)), None, "a certifying block on genesis")
    assertEquals(certifies(h(5)), None, "a predecessor not held")
    assertEquals(certifies(h(6)), None, "a predecessor that announced nothing")
    assertEquals(certifies(h(8)), None, "a predecessor at a slot past a Word64")
    assertEquals(certifies(h(9)), None, "a block not held")
  }
