// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import fs2.io.file.Files
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  AcquiredLeiosEbs,
  Anchor,
  BlockRef,
  BlockRules,
  LeiosBlockInfo,
  LeiosCert,
  LeiosForestBlock,
  VolatileChain
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosAcquisition
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsFixtures,
  Certificate,
  Committee,
  Seat,
  SeatId,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  EbAnnouncement,
  Header,
  HeaderVersionInfo,
  LeiosBlock,
  LeiosBlockBody,
  LeiosHeader,
  LeiosHeaderBody,
  LeiosHeaderFields,
  NodeError,
  StorageError,
  VrfCert
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, ChainSync, EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  ChainPersistence,
  ChainStorage,
  FileImmutableStore,
  LeiosStore,
  LeiosStoreLocks,
  LeiosStoreSuite,
  ReceivedBlocks,
  RocksLeiosStore,
  StorageTestKit
}

/** The acquired-endorser-block gate of the node's chain selection (ouroboros-consensus 2416493b
  * `Storage/ChainDB/Impl/ChainSel.hs:1778-1844`, `chainSelReprocessLeiosEb` 636-685,
  * `leiosAcquiredEbsRunner` in `ChainDB/Impl/Background.hs:170-200`, the seed at the ChainDB's open
  * in `ChainDB/Impl.hs:236-247`): a ranking block certifying an endorser block whose closure the
  * store has not completed is parked, and selected once it completes; a closure completed before
  * the open is acquired from the start; at a restart, the journal's replay parks such a block
  * instead of applying it (`ChainStorage.resume`), as the initial chain selection hides it.
  *
  * A Dijkstra chain with an announcement and its certificate cannot be forged here, so the blocks
  * are forged Conway blocks given the Leios fields of an announcing and a certifying block
  * ([[BlockPool.Delivered.withLeios]]); the rules are a stub, as the node has none for Dijkstra.
  */
class LeiosEbGateSuite extends FailsOnUncaught:
  private final case class Node(
      pool: BlockPool[IO],
      follower: Follower[IO, BigInt],
      state: Ref[IO, VolatileChain[BigInt]]
  )

  private val eb: EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(7.toByte)))

  private def node(
      recovered: Vector[BlockPool.Delivered],
      before: BlockPool[IO] => IO[Unit],
      resumed: Vector[ChainStorage.Resumed[BigInt]] = Vector.empty,
      blockRules: BlockRules[IO, BigInt] = rules,
      log: Option[BlockPool.Recovered[IO]] = None
  )(
      use: Node => IO[Unit]
  ): IO[Unit] =
    given Assertions[IO] = Assertions.noop[IO]
    for
      state <- Ref.of[IO, VolatileChain[BigInt]](
        VolatileChain(5, Anchor(None, BigInt(-1)), resumed.map(r => r.ref -> r.state), None)
      )
      given Stateful[IO, VolatileChain[BigInt]] = RefStateful(state)
      pool <- BlockPool
        .create[IO](
          BlockPool.FetchPolicy(),
          BlockPool.AttributionPolicy(),
          xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios,
          None,
          log
        )
      _ <- pool.seedRecoveredHeaders(recovered)
      _ <- before(pool)
      follower <- Follower.create[IO, BigInt](
        blockRules,
        _ => IO.unit,
        ForgedChain.geometry,
        initialViews = resumed.map(r => r.ref.hash -> r.view).toMap
      )
      _ <- follower.installInvalidBlocks(pool.invalidBlocks)
      work <- SelectionWork.create[IO](IO.unit)
      given BlockSelection.Before[IO] = BlockSelection.Before.noop[IO]
      _ <- Handle
        .allow[NodeError] {
          follower
            .blockSelection(pool, work, e => IO(fail(s"stopped: $e")))
            .use(_ => use(Node(pool, follower, state)))
            .timeoutTo(5.seconds, IO(fail("block selection did not finish within 5 seconds")))
        }
        .rescue(error => IO(fail(error.message)))
    yield ()

  private val rules: BlockRules[IO, BigInt] = BlockRules.from((_, h, _) => IO.pure(h.blockNo))

  /** An announcing block and the block certifying its endorser block. */
  private def announcingAndCertifying: IO[(BlockPool.Delivered, BlockPool.Delivered)] =
    ForgedChain.forge(5000 until 5060).flatMap { chain =>
      chain.headers
        .zip(chain.raws)
        .take(2)
        .traverse((h, raw) =>
          BlockPool.Delivered.checked(h, raw).fold(e => IO(fail(e.message)), IO.pure)
        )
        .map(blocks =>
          (
            blocks(0).withLeios(LeiosBlockInfo(LeiosCert.Absent, Some(eb))),
            blocks(1).withLeios(LeiosBlockInfo(LeiosCert.Carried, None))
          )
        )
    }

  private def store: Resource[IO, LeiosStore[IO]] =
    Files
      .forAsync[IO]
      .tempDirectory
      .flatMap(dir =>
        LeiosStoreLocks
          .resource[IO]
          .flatMap(locks =>
            LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
          )
      )

  /** The endorser block written whole at its point, the announcing block's slot, as the store holds
    * one acquired.
    */
  private def written(announcing: BlockPool.Delivered, s: LeiosStore[IO]): IO[EbPoint] =
    val point = EbPoint(
      Word64.from(announcing.header.slot).fold(e => throw new AssertionError(e.toString), identity),
      eb
    )
    LeiosStoreSuite
      .ok(
        LeiosFetchRig.write(s, point, LeiosStoreSuite.body(1), Vector(0 -> LeiosStoreSuite.tx(0)))
      )
      .as(point)

  /** The endorser block [[written]], and its closure reported as the fetch logic reports it. */
  private def acquire(
      announcing: BlockPool.Delivered,
      s: LeiosStore[IO],
      leios: LeiosAcquired[IO]
  ): IO[EbPoint] =
    written(announcing, s).flatTap(point =>
      leios.acquisitions.emit(Vector(LeiosAcquisition.EbTxs(point)))
    )

  /** `body`, its storage errors failing the test. */
  private def allowingStorage[A](
      body: Handle[IO, StorageError] ?=> Resource[IO, A]
  ): Resource[IO, A] =
    Resource
      .make(Handle.allow[StorageError](body.allocated).rescue(e => IO(fail(e.message))))(_._2)
      .map(_._1)

  private def tip(n: Node): IO[Option[Bytes]] = n.state.get.map(_.tipRef.map(_.hash))

  test(
    "a forged block certifying an unacquired endorser block is parked, as any block is, " +
      "though it is not in the forest yet (#1573)"
  ) {
    // rc-2026w49 certifies without the closure, and chain selection parks the block
    // (`getLeiosCertToForge`, ouroboros-consensus a65b396b `NodeKernel.hs:1061-1067`;
    // `isParkedCertRB`, `Storage/ChainDB/Impl/Leios.hs:130-153`)
    announcingAndCertifying.map { (announcing, certifying) =>
      val forest = Map(
        announcing.header.hash ->
          LeiosForestBlock(
            announcing.header.slot,
            announcing.header.prevHash,
            announcing.metadata.leios
          )
      )
      val acquired = AcquiredLeiosEbs.of(
        Vector(EbPoint(Word64.clamped(announcing.header.slot), eb))
      )
      def parked(in: AcquiredLeiosEbs, info: LeiosBlockInfo, lookup: Map[Bytes, LeiosForestBlock]) =
        Follower.parkedForged(in, lookup.get, certifying.header, info)
      assert(parked(AcquiredLeiosEbs.empty, certifying.metadata.leios, forest))
      assert(!parked(acquired, certifying.metadata.leios, forest))
      // a block without a certificate is never parked
      assert(!parked(AcquiredLeiosEbs.empty, LeiosBlockInfo.Absent, forest))
      // nor taken while its predecessor is not in the forest, as `isParkedCertRB` 's `Nothing`
      assert(parked(acquired, certifying.metadata.leios, Map.empty))
    }
  }

  /** A Dijkstra block made here, not forged: a Leios header of placeholder keys, proofs and
    * signature, which the stub rules never check, committing to a body of no transaction and the
    * certificate `cert`, and announcing `announced`.
    */
  private def dijkstra(
      slot: BigInt,
      blockNo: BigInt,
      prev: Option[Bytes],
      announced: Option[EbAnnouncement],
      cert: Option[Certificate]
  ): BlockPool.Delivered =
    def filled(n: Int, b: Int) = Bytes(Vector.fill(n)(b.toByte))
    val body = LeiosBlockBody(Vector.empty, cert, None)
    val signable = LeiosHeaderBody(
      blockNo,
      slot,
      prev,
      filled(32, 1),
      filled(32, 2),
      VrfCert(filled(64, 3), filled(80, 4)),
      BigInt(body.size),
      body.hash,
      Header.OpCert(filled(32, 5), BigInt(0), BigInt(0), filled(64, 6)),
      LeiosHeaderFields(HeaderVersionInfo(BigInt(12), BigInt(0)), cert.isDefined, announced)
    ).encode
    val raw = LeiosHeader.signed(signable, filled(448, 7))
    val header = LeiosHeader.decode(raw).fold(e => fail(e.toString), _.dijkstraView)
    BlockPool.Delivered
      .checked(header, LeiosBlock.encode(raw, body.encode))
      .fold(e => fail(e.message), identity)

  /** A Dijkstra block announcing [[eb]], and the block the forger certifies it with when it does
    * not hold its closure: the certificate and nothing else (`certifying` 's `Nothing`,
    * ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:420-431`).
    */
  private lazy val forgedPair: (BlockPool.Delivered, BlockPool.Delivered) =
    val k = BlsFixtures.key(4711)
    val committee = Committee.honoured(Vector(Seat(Weight(Rational(1, 1)), Some(k._2))))
    val signed = BlsFixtures.right(
      Vote.sign(k._1, BlsFixtures.right(SeatId.fromInt(0)), BlsFixtures.rbHash(1))
    )
    val cert = BlsFixtures.right(
      Certificate.aggregate(BlsFixtures.right(committee), Map(signed.voter -> signed.signature))
    )
    val announcing = dijkstra(BigInt(5000), BigInt(0), None, Some(EbAnnouncement(eb, 100L)), None)
    val certifying =
      dijkstra(BigInt(5014), BigInt(1), Some(announcing.header.hash), None, Some(cert))
    (announcing, certifying)

  test(
    "a forged block certifying without the closure is parked through the forger's submission, " +
      "not applied, and selected once the closure is acquired (#1573)"
  ) {
    // rc-2026w49 certifies without the closure, and chain selection parks the forged block until
    // LeiosFetch acquires it (`getLeiosCertToForge`, ouroboros-consensus a65b396b
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1061-1067`;
    // `isParkedCertRB`, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Leios.hs:130-153`)
    val (announcing, certifying) = forgedPair
    for
      applied <- Ref.of[IO, Vector[Bytes]](Vector.empty)
      judged = BlockRules.from[IO, BigInt]((_, h, _) => applied.update(_ :+ h.hash).as(h.blockNo))
      _ <- store.use { raw =>
        node(Vector.empty, _ => IO.unit, blockRules = judged) { n =>
          n.pool.session.use { sender =>
            for
              _ <- sender.claim(Vector(announcing.header.hash))
              _ <- sender.fillDelivered(Vector(announcing))
              _ <- n.pool.admissions.reprocess
              before <- tip(n)
              submitted <- Handle
                .allow[NodeError](n.follower.submitForged(certifying.header, certifying.block))
                .rescue(e => IO(fail(e.message)))
              parked <- tip(n)
              judgedParked <- applied.get
              revision <- n.follower.headerChanges.revision
              completed <- acquire(announcing, raw, n.pool.leios)
              _ <- n.follower.headerChanges.changed(revision)
              selected <- tip(n)
              judgedAfter <- applied.get
            yield
              assertEquals(before, Some(announcing.header.hash))
              submitted.adoption match
                case Follower.Adoption.Lost(Follower.AdoptionLoss.Parked(_)) => ()
                case other => fail(s"not parked: $other")
              assertEquals(submitted.retention, Follower.Retention.Kept)
              assertEquals(parked, Some(announcing.header.hash))
              assert(!judgedParked.contains(certifying.header.hash), "applied while parked")
              assertEquals(completed.hash, eb)
              assertEquals(selected, Some(certifying.header.hash))
              assert(judgedAfter.contains(certifying.header.hash), "applied once acquired")
          }
        }
      }
    yield ()
  }

  test("a forged block certifying an endorser block whose closure is acquired is adopted at once") {
    val (announcing, certifying) = forgedPair
    node(Vector.empty, _ => IO.unit) { n =>
      n.pool.session.use { sender =>
        for
          _ <- sender.claim(Vector(announcing.header.hash))
          _ <- sender.fillDelivered(Vector(announcing))
          _ <- n.pool.admissions.reprocess
          // the closure acquired, as chain selection's set records it
          _ <- n.pool.leios.acquired(EbPoint(Word64.clamped(announcing.header.slot), eb))
          submitted <- Handle
            .allow[NodeError](n.follower.submitForged(certifying.header, certifying.block))
            .rescue(e => IO(fail(e.message)))
          selected <- tip(n)
        yield
          submitted.adoption match
            case Follower.Adoption.Adopted(ref) => assertEquals(ref.hash, certifying.header.hash)
            case other                          => fail(s"not adopted: $other")
          assertEquals(selected, Some(certifying.header.hash))
      }
    }
  }

  test(
    "a block certifying an unacquired endorser block is parked, and selected once it is acquired"
  ) {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      store.use { raw =>
        node(Vector.empty, _ => IO.unit) { n =>
          n.pool.session.use { sender =>
            for
              _ <- sender.claim(Vector(announcing, certifying).map(_.header.hash))
              _ <- sender.fillDelivered(Vector(announcing, certifying))
              _ <- n.pool.admissions.reprocess
              parked <- tip(n)
              revision <- n.follower.headerChanges.revision
              completed <- acquire(announcing, raw, n.pool.leios)
              // the acquisition reaches the runner, which queues the reprocessing
              _ <- n.follower.headerChanges.changed(revision)
              selected <- tip(n)
            yield
              assertEquals(completed.hash, eb)
              assertEquals(parked, Some(announcing.header.hash))
              assertEquals(selected, Some(certifying.header.hash))
          }
        }
      }
    }
  }

  test(
    "a closure acquired at another slot of the certified endorser block leaves its block parked"
  ) {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      node(Vector.empty, _ => IO.unit) { n =>
        n.pool.session.use { sender =>
          val certified = EbPoint(Word64.clamped(announcing.header.slot), eb)
          val others =
            Vector(-1, 1).map(d => EbPoint(Word64.clamped(announcing.header.slot + d), eb))
          for
            _ <- sender.claim(Vector(announcing, certifying).map(_.header.hash))
            _ <- sender.fillDelivered(Vector(announcing, certifying))
            _ <- others.traverse_(n.pool.leios.acquired)
            _ <- n.pool.admissions.reprocess
            parked <- tip(n)
            revision <- n.follower.headerChanges.revision
            _ <- n.pool.leios.acquisitions.emit(Vector(LeiosAcquisition.EbTxs(certified)))
            _ <- n.follower.headerChanges.changed(revision)
            selected <- tip(n)
          yield
            assertEquals(parked, Some(announcing.header.hash))
            assertEquals(selected, Some(certifying.header.hash))
        }
      }
    }
  }

  test(
    "at a restart, a journaled certifying block whose closure is incomplete is not replayed, " +
      "and is selected once the closure completes"
  ) {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      val leios = Map(
        announcing.header.hash -> announcing.metadata.leios,
        certifying.header.hash -> certifying.metadata.leios
      )
      def ref(d: BlockPool.Delivered) =
        BlockRef(d.header.slot, d.header.hash, d.header.blockNo, d.header.isBoundary)
      // the database of the last run: its journal selected both blocks, its received log holds them
      val database = Files
        .forAsync[IO]
        .tempDirectory
        .flatMap(dir =>
          Resource
            .eval(Ref.of[IO, Vector[ChainSync.Point]](Vector.empty))
            .flatMap(cuts =>
              allowingStorage(
                (
                  FileImmutableStore.open[IO](dir / "immutable").map(_._1),
                  ReceivedBlocks.open[IO](dir / "received")(_ => None, StorageTestKit.decodes)
                ).tupled
              ).map { case (immutable, received) =>
                ChainStorage.Recovered[IO, BigInt](
                  None,
                  BigInt(-1),
                  new ChainPersistence[IO, BigInt]:
                    def published = IO.unit
                    def extended(
                        ref: BlockRef,
                        raw: Bytes,
                        immutable: Vector[BlockRef],
                        anchor: Anchor[BigInt]
                    )(using Raise[IO, StorageError], Raise[IO, ChainError]) = IO.unit
                    def rolledBack(to: ChainSync.Point)(using
                        Raise[IO, StorageError],
                        Raise[IO, ChainError]
                    ) = cuts.update(_ :+ to)
                  ,
                  immutable,
                  Vector(announcing, certifying).map(d => ref(d) -> d.block),
                  _ => IO.unit,
                  received,
                  IO.unit,
                  IO.unit,
                  IO.never[ChainStorage.BackgroundStopped]
                ) -> cuts
              }
            )
        )
      (database, store).tupled.use { case ((recovered, cuts), raw) =>
        for
          resumed <- Handle
            .allow[NodeError](
              ChainStorage.resume[IO, BigInt](
                recovered,
                5,
                None,
                rules,
                ForgedChain.geometry.byron.epochSlots,
                _ => IO.unit,
                _ => IO.unit,
                AcquiredLeiosEbs.empty,
                referenceBuild = ReferenceBuild.Leios,
                leiosOf = b => leios.getOrElse(b.header.hash, LeiosBlockInfo.Absent)
              )
            )
            .rescue(e => IO(fail(e.message)))
          cut <- cuts.get
          _ <- node(Vector(announcing, certifying), _ => IO.unit, resumed) { n =>
            for
              started <- tip(n)
              revision <- n.follower.headerChanges.revision
              _ <- acquire(announcing, raw, n.pool.leios)
              _ <- n.follower.headerChanges.changed(revision)
              selected <- tip(n)
            yield
              assertEquals(started, Some(announcing.header.hash))
              assertEquals(selected, Some(certifying.header.hash))
          }
        yield
          // the eligible prefix is resumed, and the journal cut back to it
          assertEquals(resumed.map(_.ref.hash), Vector(announcing.header.hash))
          assertEquals(cut, Vector(ref(announcing).point))
      }
    }
  }

  test("a closure the store completed before the open is acquired from the start") {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      store.use { s =>
        written(announcing, s) *>
          node(
            Vector(announcing, certifying),
            pool =>
              Handle
                .allow[StorageError](LeiosAcquired.scanned[IO](s, None).flatMap(pool.leios.seed))
                .rescue(e => IO(fail(e.message)))
          ) { n =>
            tip(n).map(selected => assertEquals(selected, Some(certifying.header.hash)))
          }
      }
    }
  }

  test("without the seed, the startup selection parks the certifying block") {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      node(Vector(announcing, certifying), _ => IO.unit) { n =>
        tip(n).map(selected => assertEquals(selected, Some(announcing.header.hash)))
      }
    }
  }

  /** `body`, its storage errors failing the test. */
  private def allowed[A](body: Handle[IO, StorageError] ?=> IO[A]): IO[A] =
    Handle.allow[StorageError](body).rescue(e => IO(fail(e.message)))

  test(
    "after a start that parks it, the received log forgets the certifying block, so that it is fetched again (#1566)"
  ) {
    announcingAndCertifying.flatMap { (announcing, certifying) =>
      val blocks = Vector(announcing, certifying)
      def ref(d: BlockPool.Delivered) =
        BlockRef(d.header.slot, d.header.hash, d.header.blockNo, d.header.isBoundary)
      // the log's index keeps the Leios fields the blocks were given
      val fields: Bytes => Option[ReceivedBlocks.Fields] = raw =>
        blocks
          .find(_.block == raw)
          .map(d =>
            ReceivedBlocks.Fields(
              d.header.predecessor.fold(ReceivedBlocks.Predecessor.Genesis)(
                ReceivedBlocks.Predecessor.Block(_)
              ),
              d.metadata.leios.cert,
              None
            )
          )
      Files
        .forAsync[IO]
        .tempDirectory
        .flatMap(dir =>
          allowingStorage(ReceivedBlocks.open[IO](dir / "received")(fields, StorageTestKit.decodes))
        )
        .use { received =>
          val log = BlockPool.Recovered[IO](
            received.holds,
            h => allowed(received.get(h).map(_.map(_._2))),
            h => allowed(received.original(h).map(_.map(_._2))),
            received.invalidate,
            received.forgetLeiosCertsAtStartUpExcept
          )
          allowed(blocks.traverse_(d => received.put(ref(d), d.block))) *>
            node(blocks, _ => IO.unit, log = Some(log)) { n =>
              for
                selected <- n.state.get
                keep = (selected.anchor.block.map(_.hash).toVector ++ selected.blocks.map(
                  _._1.hash
                )).toSet
                gone <- n.pool.forgetLeiosCertsExcept(keep)
                forest <- n.pool.processedForest
                held <- received.holds
                _ <- allowed(received.put(ref(certifying), certifying.block))
                heldAgain <- received.holds
              yield
                // `forgetLeiosCertsAtStartUpExcept`: the certifying block the start did not select
                // is forgotten by the log, which block fetch reads, and leaves the forest; the
                // selected announcing block stays; a delivery of it again readmits it
                assertEquals(selected.tipRef.map(_.hash), Some(announcing.header.hash))
                assertEquals(gone, Set(certifying.header.hash))
                assert(!forest.contains(certifying.header.hash))
                assert(forest.contains(announcing.header.hash))
                assert(!held(certifying.header.hash), "the log answers it as absent")
                assert(held(announcing.header.hash))
                assert(heldAgain(certifying.header.hash), "readmitted when it is put again")
            }
        }
    }
  }

  test("the acquired set is pruned below the immutable tip with the collection") {
    LeiosAcquired.create[IO].flatMap { acquired =>
      for
        _ <- acquired.acquired(EbPoint(LeiosStoreSuite.slot(3), eb))
        _ <- acquired.pruned(BigInt(3))
        kept <- acquired.snapshot.map(_.contains(EbPoint(LeiosStoreSuite.slot(3), eb)))
        _ <- acquired.pruned(BigInt(4))
        gone <- acquired.snapshot.map(_.contains(EbPoint(LeiosStoreSuite.slot(3), eb)))
        // acquired after the pruning passed it, as a write that lands late is: not recorded, so
        // nothing is selected on an endorser block the store no longer holds
        late <- acquired.acquired(EbPoint(LeiosStoreSuite.slot(3), eb))
        still <- acquired.snapshot.map(_.contains(EbPoint(LeiosStoreSuite.slot(3), eb)))
      yield assertEquals((kept, gone, late, still), (true, false, false, false))
    }
  }
