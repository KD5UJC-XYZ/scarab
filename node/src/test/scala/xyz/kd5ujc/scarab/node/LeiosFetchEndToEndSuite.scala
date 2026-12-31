// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  AcquiredLeiosEbs,
  LeiosBlockInfo,
  LeiosCert,
  LeiosCertGate,
  LeiosForestBlock,
  Praos2
}
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, InsertBodySummary}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  BlockTxSources,
  ClosureCompletion,
  ClosureSummary,
  FetchEvent
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PraosState, ProtocolState}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  EbAnnouncement,
  Header,
  HeaderVersionInfo,
  LeiosHeader,
  LeiosHeaderFields,
  Nonce,
  PeerError,
  VrfCert
}
import xyz.kd5ujc.scarab.ledger.state.{BlockIssuer, KeyHash, SlotNo, Sorted, WithOrigin}
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  NetworkError,
  Protocols
}
import xyz.kd5ujc.scarab.network.Peers.*
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.log.LogSamples
import xyz.kd5ujc.scarab.protocol.{Era, EbHash, EbPoint, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

/** The endorser block a node learns of over ChainSync, fetched and selected, after the first case
  * of the reference's `Test/Consensus/Leios/RecoveryPath.hs` (ouroboros-consensus 2416493b,
  * `test_forgottenCertRBIsSelectedAgain`, 1-200): node B holds an endorser block and its closure;
  * node A rolls forward B's header that announces it, then B's header that certifies it, as its
  * ChainSync client hands them to the connection's Leios handling ([[LeiosChainSync]]); A's
  * decision loop fetches the body and the closure from B over LeiosFetch, A's store completes the
  * closure, and A's chain selection then no longer hides the certifying block ([[LeiosCertGate]]).
  *
  * What is synthetic, as no capture holds an endorser block with its announcement and certificate:
  * the endorser block, and the two headers, which are built rather than decoded and validated (the
  * header rules on the testnet's own announcing and certifying headers are `Praos2ReferenceSuite`
  * 's, the gate's hand-off of each to the handling `GenesisHeaderGateSuite` 's, and the handling of
  * the testnet's own headers [[LeiosChainSyncSuite]]'s); the header state as of each, which is the
  * state `Praos2.reupdate` leaves; and the ledger view's bound. What the reference's case goes on
  * to do, the certificate's verification (the Recovery Path, X5), is not here (#54).
  */
class LeiosFetchEndToEndSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, word32, slot}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  private val txs = Vector.tabulate(70)(LeiosStoreSuite.tx)
  private val eb: LeiosEb = LeiosStoreSuite.eb(
    NonEmptyVector.fromVectorUnsafe(txs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
  )
  private val ebHash: EbHash = EbHash.fromBytes(LeiosEb.hashTx(eb.encoded).bytes)
  private val vkey = bytes(32, 7)

  private def header(
      hash: Bytes,
      slot: Long,
      prev: Option[Bytes],
      cert: Boolean,
      announced: Option[EbAnnouncement]
  ): LeiosHeader =
    LeiosHeader(
      bytes(8, 1),
      bytes(8, 1),
      hash,
      BigInt(slot),
      BigInt(slot),
      prev,
      vkey,
      bytes(32, 3),
      VrfCert(bytes(64, 4), bytes(80, 5)),
      BigInt(0),
      bytes(32, 6),
      Header.OpCert(bytes(32, 8), BigInt(0), BigInt(0), bytes(64, 9)),
      LeiosHeaderFields(HeaderVersionInfo(BigInt(12), BigInt(0)), cert, announced),
      bytes(448, 10)
    )

  private val announcing =
    header(bytes(32, 0xa1), 100, None, cert = false, Some(EbAnnouncement(ebHash, eb.encoded.size)))
  private val certifying =
    header(bytes(32, 0xc1), 110, Some(announcing.hash), cert = false, None)
      .copy(leios =
        LeiosHeaderFields(
          HeaderVersionInfo(BigInt(12), BigInt(0)),
          blockBodyContainsLeiosCert = true,
          None
        )
      )
  private val point = EbPoint(slot(100), ebHash)

  /** B as A's fetch knows it. */
  private val connection = LeiosPeer(1L, Some(LogSamples.diffusionConnection))

  private val praos = PraosState(
    WithOrigin.Origin,
    Sorted.empty,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral,
    Nonce.Neutral
  )
  private val extras = ProtocolState
    .initial(
      xyz.kd5ujc.scarab.protocol.Era.Conway,
      RecordedLeiosSetup
        .fromConfigFile(java.nio.file.Path.of("fixtures/leios/testnet/config/config.json"))
        .fold(e => fail(e.message), identity)
        .identity
        .shelleyGenesis
    )
    .extras

  /** The header state after `h`, as `Praos2.reupdate` leaves it, with the view it was validated
    * against; `None` for the state before the first.
    */
  private def after(h: Option[LeiosHeader]): NodeHeaderState =
    val issuer = KeyHash
      .fromBytes[BlockIssuer](Blake2b.hash224.hash(vkey))
      .fold(e => fail(e.toString), identity)
    NodeHeaderState.Shelley(
      ProtocolState(
        ChainDepState.Praos2(
          Praos2.State(
            h.fold(praos)(x =>
              praos.copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(x.slot.toLong)))
            ),
            h.flatMap(_.leios.announcement).map(Praos2.AnnouncedBy(issuer, _))
          )
        ),
        extras
      ),
      Era.Dijkstra,
      None,
      None,
      LeiosViews.bounded(Word32.wrap(260000))
    )

  /** B's store, holding the endorser block whole. */
  private def holding(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))
      .evalTap(s =>
        ok(
          LeiosFetchRig.write(s, point, eb, txs.zipWithIndex.map((t, i) => i -> t))
        )
      )

  private def empty(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** What A's chain selection reads of the two blocks (`BlockInfo`'s Leios fields). */
  private val forest = Map(
    announcing.hash -> LeiosForestBlock(
      announcing.slot,
      None,
      LeiosBlockInfo(LeiosCert.Absent, Some(ebHash))
    ),
    certifying.hash -> LeiosForestBlock(
      certifying.slot,
      Some(announcing.hash),
      LeiosBlockInfo(LeiosCert.Carried, None)
    )
  )

  private def peer[A](run: cats.mtl.Raise[IO, PeerError] ?=> IO[A]): IO[Either[PeerError, A]] =
    Handle.allow[PeerError](run.map(_.asRight[PeerError])).rescue(e => IO.pure(e.asLeft[A]))

  /** `handler`, with the points whose bodies it is asked for, in order. */
  private final class Asked(handler: LeiosFetchRequestHandler[IO], bodies: Ref[IO, Vector[EbPoint]])
      extends LeiosFetchRequestHandler[IO]:
    def block(point: EbPoint)(using Raise[IO, NetworkError]): IO[Bytes] =
      bodies.update(_ :+ point) *> handler.block(point)
    def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using
        Raise[IO, NetworkError]
    ): IO[Vector[Bytes]] = handler.blockTxs(point, bitmaps)

  /** A's node follows the two blocks over ChainSync, its store `a` as given, and fetches the
    * endorser block from B.
    */
  private def followed(
      a: RocksLeiosStore[IO],
      b: RocksLeiosStore[IO]
  ): IO[Vector[FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]]] =
    for
      acquired <- LeiosAcquired.create[IO]
      events <- Ref.of[IO, Vector[FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]]](Vector.empty)
      node <- LeiosFetchRig.node(a, acquired.acquisitions, events = e => events.update(_ :+ e))
      asked <- Ref.of[IO, Vector[EbPoint]](Vector.empty)
      hiddenBefore = LeiosCertGate.hidden(AcquiredLeiosEbs.empty, forest)
      result <- typed(
        linked(protocols = Set(Protocols.LeiosFetch)).use { (ma, mb) =>
          for
            ca <- ma.channel(Protocols.LeiosFetch)
            cb <- mb.channel(Protocols.LeiosFetch)
            unmeasured <- LeiosFetchRig.unmeasured
            served = LeiosFetchServer.run(cb, Asked(LeiosFetchStoreHandler(b), asked))
            // the peer's registration ends with its ChainSync client, and this client with it
            client = typed(
              node.initiator(connection, PeerPopulation.Ordinary, unmeasured).client.use(_.run(ca))
            )
            kernel = LeiosFetchRig.running(node, Some(slot(120)))
            completed <- (served.background, client.background, kernel).tupled.surround(
              node.chainSyncOf(connection, PeerPopulation.Ordinary) { chainSync =>
                peer(
                  chainSync.rolledForwardLeios(announcing, after(None)) *>
                    chainSync.rolledForwardLeios(certifying, after(Some(announcing)))
                ).flatMap(r => IO(assertEquals(r, Right(())))) *> acquired.next
              }
            )
          yield completed
        }
      )
      novel <- acquired.acquired(point)
      held <- acquired.snapshot
      closure <- ok(a.lookupEbClosure(point))
      bodies <- asked.get
      told <- events.get
    yield
      assertEquals(result, Right(point))
      assertEquals(bodies, Vector(point))
      assert(novel)
      assert(closure.nonEmpty)
      assertEquals(hiddenBefore, Set(certifying.hash))
      assertEquals(LeiosCertGate.hidden(held, forest), Set.empty[Bytes])
      told

  dirs.test("an endorser block announced, then certified, over ChainSync is fetched and selected") {
    dir => (empty(dir / "a"), holding(dir / "b")).tupled.use(followed(_, _).void)
  }

  // the kinds and what each says, as the reference's client traces them (`Client/Replies.hs:640-960`
  // at ouroboros-consensus ee9649b0)
  dirs.test("the node tells what its LeiosFetch client brought, by the peer's connection") { dir =>
    (empty(dir / "a"), holding(dir / "b")).tupled.use(followed(_, _)).map { told =>
      val id = LeiosPeerLifetimeId(connection, 0L)
      val body = BytesSize.wrap(eb.encodedSize)
      val closure = BytesSize.wrap(txs.map(_.size.toLong).sum)
      val whole = Word64.fromUnsigned(closure.toLong)
      val (arrivals, others) = told.partitionMap {
        case FetchEvent.TxsArrived(peer, at, bytes) => Left((peer, at, bytes))
        case other                                  => Right(other)
      }
      assert(arrivals.nonEmpty)
      assert(arrivals.forall((peer, at, _) => peer == id && at == point), arrivals)
      assertEquals(arrivals.map(_._3).combineAll, ArrivalBytes.good(closure))
      assertEquals(
        others.toSet,
        Set[FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]](
          FetchEvent.BlockArrived(id, point, ArrivalBytes.good(body)),
          FetchEvent.TxSources(
            point,
            BlockTxSources(0, 0, txs.size),
            Some(InsertBodySummary(txs.size, 0, 0, 0))
          ),
          FetchEvent.BlockAcquired(point, None),
          FetchEvent.BlockTxsAcquired(point, None),
          FetchEvent.ClosureCompleted(
            point,
            ClosureSummary(
              whole,
              Word64.fromUnsigned(0L),
              whole,
              txs.size,
              Some(whole),
              ClosureCompletion.Fetched
            )
          )
        )
      )
      assertEquals(others.size, 5)
    }
  }

  dirs.test(
    "an endorser block held whole at an older slot is fetched again where it is certified, and selected"
  ) { dir =>
    (empty(dir / "a"), holding(dir / "b")).tupled.use { (a, b) =>
      val older = EbPoint(slot(90), ebHash)
      ok(LeiosFetchRig.write(a, older, eb, txs.zipWithIndex.map((t, i) => i -> t))) *>
        followed(a, b) *> ok(a.scanEbPoints).map(assertEquals(_, Vector(older, point)))
    }
  }
