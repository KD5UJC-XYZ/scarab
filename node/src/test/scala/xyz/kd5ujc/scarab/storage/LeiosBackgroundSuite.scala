// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{IO, Outcome, Ref}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.nio.file.{Files as JFiles, Path as JPath}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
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
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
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
  import LeiosStoreSuite.{body, hash, ok as stored, tx, word32}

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

  /** Consecutive Musashi blocks. The second certifies the endorser block the first announced. */
  private val announcing: Bytes = labelled("blocks.tsv", "block-24192")
  private val certifying: Bytes = labelled("blocks.tsv", "block-24193")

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

  private def word64(n: BigInt): Word64 = Word64.from(n).fold(e => fail(e.toString), identity)

  /** The endorser block block 24,193 certifies: block 24,192's announcement, at its slot. */
  private val certified: EbPoint =
    EbPoint(
      word64(announcerRef.slot),
      LeiosBlockInfo.of(announcer).announced.getOrElse(fail("block 24,192 announces nothing"))
    )

  /** An endorser block older than the collection's slot that nothing certifies. */
  private val unvetoed = EbPoint(word64(announcerRef.slot - 18), hash(1))

  /** An endorser block at a slot after the collection's. */
  private val later = EbPoint(word64(certifierRef.slot + 1), hash(2))

  private val config = ChainStorage.Config(
    SnapshotPolicy.EverySlots(1_000_000),
    byronEpochSlots = epochSlots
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
            leios.writeEbPoint(p, word32(1)) *> leios.writeEbBody(p, body(1), Vector.empty) *>
              leios.writeTxs(p, Vector(0 -> tx(0)))
          }) *> typed(
            ChainStorage
              .open[IO, Int](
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
        val all =
          Held(Vector(unvetoed, certified, later), Vector.fill(3)(true), Vector.fill(3)(true))
        assertEquals(promoted, Some(all), "the promotion collects nothing")
        assertEquals(due, Some(all), "nothing is collected before the collection's 60 s")
        // the collection at the certifying block's slot: the endorser block nothing certifies goes,
        // the promoted one leaves the volatile partition and the immutable one keeps its body and
        // closure, and the one at a later slot stays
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
  private def failing(store: LeiosStore[IO]): LeiosStore[IO] = new LeiosStore[IO]:
    def writeEbPoint(point: EbPoint, announced: Word32)(using Raise[IO, LeiosStoreError]) =
      store.writeEbPoint(point, announced)
    def writeEbBody(point: EbPoint, eb: LeiosEb, fills: Vector[LocalFill])(using
        Raise[IO, LeiosStoreError]
    ) = store.writeEbBody(point, eb, fills)
    def writeTxs(point: EbPoint, txs: Vector[(Int, Bytes)])(using Raise[IO, LeiosStoreError]) =
      store.writeTxs(point, txs)
    def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]) = store.lookupEbBody(point)
    def lookupEbClosure(point: EbPoint)(using Raise[IO, LeiosStoreError]) =
      store.lookupEbClosure(point)
    def lookupDownloadedEbClosure(point: EbPoint)(using Raise[IO, LeiosStoreError]) =
      store.lookupDownloadedEbClosure(point)
    def batchRetrieveTxs(point: EbPoint, offsets: Vector[Int])(using Raise[IO, LeiosStoreError]) =
      store.batchRetrieveTxs(point, offsets)
    def scanEbPoints(using Raise[IO, LeiosStoreError]) = store.scanEbPoints
    def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using Raise[IO, LeiosStoreError]) =
      store.scanCompleteEbClosuresNotOlderThanSlot(slot)
    def garbageCollect(slot: Word64)(using Raise[IO, LeiosStoreError]) = store.garbageCollect(slot)
    def promoteToImmutable(points: Vector[EbPoint])(using raise: Raise[IO, LeiosStoreError]) =
      if points.isEmpty then store.promoteToImmutable(points)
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

  /** The certified endorser block held only under a later announcement, after its certifier's slot:
    * no point of the store is at or before the certifier's slot.
    */
  private val reannounced = EbPoint(word64(certifierRef.slot + 5), certified.hash)

  Vector(
    (
      "held at its announcer's slot",
      certified,
      Vector(unvetoed, later),
      certifierRef.slot + 1,
      // the one nothing certifies is collected, and the one at the collection's slot stays
      Held(Vector(later), Vector(true, false, true), Vector(true, false, true))
    ),
    (
      "held only under a later announcement, after its certifier's slot",
      reannounced,
      Vector(later),
      reannounced.slot.toBigInt + 1,
      // every point is older than the collection's slot: the later endorser block goes too
      Held(Vector.empty, Vector(true, false, false), Vector(true, false, false))
    )
  ).foreach { (how, at, others, collectedAt, expected) =>
    test(
      s"an endorser block $how, whose promotion failed after its certifier's copy, is promoted " +
        "at the next open, so a collection past it keeps it"
    ) {
      StorageTestKit.tempDir.use { dir =>
        val leiosStore = LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
        def opened(leios: LeiosStore[IO])(using Handle[IO, NodeError]) =
          ChainStorage.open[IO, Int](
            dir,
            config,
            rules,
            0,
            _ => IO.unit,
            StateBacking.none[IO, Int],
            _ => IO.unit,
            leios = Some(leios)
          )(ReceivedBlockRecovery.startUp(epochSlots))
        for
          // the first run: both blocks are copied, and the certifier's promotion fails after its
          // append, which stops the copy runner and so the storage
          failed <- leiosStore.use { leios =>
            stored((at +: others).traverse_ { p =>
              leios.writeEbPoint(p, word32(1)) *> leios.writeEbBody(p, body(1), Vector.empty) *>
                leios.writeTxs(p, Vector(0 -> tx(0)))
            }) *> typed(
              opened(failing(leios))
                .use(recovered =>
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
                  ) *> recovered.persistence.published *>
                    recovered.backgroundStopped.timeout(60.seconds)
                )
            )
          }
          _ <- snapshotsDropped(dir)
          // the next run opens both stores again, then the store is collected past the certifier
          reopened <- leiosStore.use { leios =>
            typed(opened(leios).use(_.store.tip)).flatMap(tip =>
              stored(leios.garbageCollect(word64(collectedAt))) *>
                held(leios, at).map(tip -> _)
            )
          }
        yield
          assertEquals(
            failed,
            ChainStorage.BackgroundStopped.Failed(StorageError.LeiosStore(LeiosStoreError.Io(boom)))
          )
          assertEquals(reopened._1, Some(certifierRef), "the certifier was copied before it failed")
          // the certified endorser block's body and closure are in the immutable partition
          assertEquals(reopened._2, expected)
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
        ChainStorage.open[IO, Int](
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
            leios.writeEbPoint(certified, word32(1)) *>
              leios.writeEbBody(certified, closureBody, Vector.empty) *>
              leios.writeTxs(certified, closureTxs.zipWithIndex.map(_.swap))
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
            leios.garbageCollect(word64(certifierRef.slot + 1)) *>
              leios.writeEbPoint(reannounced, word32(1)) *>
              leios.writeEbBody(reannounced, closureBody, Vector.empty)
          )
        }
        // the node stops with no snapshot at or after the certifier, so the next start replays it
        _ <- snapshotsDropped(dir)
        (before, replayed) <- leiosStore.use(leios =>
          stored(leios.stored(certified.hash)).flatMap(before =>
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
        assertEquals(before.volatile.body, Some(closureBody.encoded))
        assertEquals(before.volatile.closure, None)
        assertEquals(
          before.immutable.closure.map(_.toVector),
          Some(closureTxs.zipWithIndex.map(_.swap))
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
      build: Option[ReferenceBuild],
      check: ReceivedBlocks.Check,
      events: StorageEvents[IO] = _ => IO.unit
  )(use: ChainStorage.Recovered[IO, Int] => IO[A])(using Handle[IO, NodeError]): IO[A] =
    ChainStorage
      .open[IO, Int](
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

  private val leios = Some(ReferenceBuild.Leios)

  /** The received log is gone, as an import or the loss of its files leaves it. */
  private def receivedLost(dir: Path): IO[Unit] =
    fs2.io.file.Files[IO].deleteRecursively(dir / "received")

  /** The announcing block copied to the immutable store and the certifying one selected after it,
    * by a run whose received log is lost.
    */
  private def tipAnnounces(dir: Path): IO[Unit] =
    typed(
      underBuild(dir, leios, leiosCheck)(recovered =>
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
        referenceBuild = leios
      )
      .map(_.map(_.ref))

  test(
    "under the Leios build the open gives the received log the immutable tip's block, so the block " +
      "certifying what it announced is selected (#1690)"
  ) {
    StorageTestKit.tempDir.use { dir =>
      tipAnnounces(dir) *> typed(
        underBuild(dir, leios, leiosCheck)(recovered =>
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
              underBuild(dir, leios, leiosCheck, e => seen.update(_ :+ e))(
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
      leios -> Vector(tip),
      Some(ReferenceBuild.Release11_1) -> Vector.empty,
      Some(ReferenceBuild.Release11_2) -> Vector.empty,
      None -> Vector.empty
    ).traverse_ { (build, expected) =>
      val check = build.fold(ReceivedBlockRecovery.startUp(epochSlots))(
        ReceivedBlockRecovery.startUp(epochSlots, _)
      )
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
              leios,
              (_, _) => Left(VolatileStore.Refusal.Undecodable(refusal))
            )(_ => IO.unit).map(_.asRight[NodeError])
          )
          .rescue(error => IO.pure(error.asLeft[Unit]))
        // read back by an open that adds nothing
        refs <- typed(underBuild(dir, None, leiosCheck)(_.received.refs))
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
