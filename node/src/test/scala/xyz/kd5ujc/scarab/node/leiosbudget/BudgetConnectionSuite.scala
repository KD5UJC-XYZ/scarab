// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.effect.{IO, Resource}
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.Files
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  IsBigLedgerPeer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ChainSyncServer,
  ChainSyncTimeouts,
  FailsOnUncaught,
  LeiosFetchRequestHandler,
  NetworkError,
  NodeToNode,
  Peers,
  ProtocolResults,
  Protocols,
  Served,
  ServerHandlers,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.{
  Fatal,
  LeiosAcquired,
  LeiosAnnouncementAgeLimits,
  LeiosFetchPolicy,
  LeiosFetchRig,
  LeiosFetchStoreHandler,
  LeiosNode,
  LeiosNodeContext,
  LeiosNotifyRelaySuite,
  LeiosPeer,
  LeiosTxCache
}
import xyz.kd5ujc.scarab.node.leiosfetch.KernelFault
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.*
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ChainSyncFixtures,
  EbPoint,
  TxBitmaps,
  TxSubmission2Fixtures
}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError, LeiosStoreSuite}

import Peers.*

/** The fetch of cardano-node 12.0.0 on a node-to-node connection (`withLeiosFetchPeer` and
  * `aLeiosFetchClient`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1501-1524`
  * of ouroboros-consensus ea09ca5b): the node, made by its policy, fetches an endorser block and
  * its closure from a peer's store server; its client ends with the hot protocols and gives back
  * its registration; a peer's fault ends the connection as the peer's, and the store's failure
  * blames nobody and reaches the node.
  */
class BudgetConnectionSuite extends FailsOnUncaught:
  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val magic = 42L
  private val connection = LeiosPeer(7L, None)

  private val source = new ChainSyncServer.Source[IO, Bytes]:
    def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
    def poll = IO.pure(None)
    def await = IO.never[ChainSyncServer.Update[Bytes]]

  private def handlers(leios: LeiosFetchRequestHandler[IO]) =
    ServerHandlers[IO, Bytes](
      ChainSyncFixtures.rawItem,
      Resource.pure(source),
      Peers.blocksOf((_, _) => IO.pure(Peers.unknown)),
      new TxSubmissionServer.Sink[IO]:
        def reader = TxSubmission2Fixtures.structural
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            Raise[IO, NetworkError]
        ) = IO.pure(0)
      ,
      leiosFetch = Some(leios)
    )

  private def node(
      store: LeiosStore[IO],
      acquired: LeiosAcquired[IO]
  ): IO[LeiosNode.Any[IO]] =
    LeiosTxCache
      .create[IO]
      .flatMap(cache =>
        LeiosStoreSuite.ok(
          LeiosNode.of[IO](
            LeiosFetchPolicy.PeerBudget,
            LeiosNodeContext(
              store,
              StdGen.mk(4),
              slot(0),
              IO.monotonic,
              _ => IO.pure(None),
              LeiosNotifyRelaySuite.justBegun,
              acquired.acquisitions,
              IO.pure(BudgetRig.emptyMempool),
              cache,
              LeiosAnnouncementAgeLimits.Default,
              _ => IO.unit
            )
          )
        )
      )

  private def running(
      node: LeiosNode.Any[IO],
      fatal: KernelFault => IO[Unit] = fault => IO.raiseError(new AssertionError(fault.toString))
  ): Resource[IO, Unit] =
    node.kernel[Unit](
      IO.pure(Some(fixture.point.slot)),
      IO.pure(LeiosFetchRig.unbounded),
      Stream.empty,
      IO.never,
      fatal
    )

  /** The fixture announced to `node` and offered by the connection's peer, while `use` runs. */
  private def offering[A](node: LeiosNode.Any[IO])(use: IO[A]): IO[A] =
    given Raise[IO, RuntimeError] = LeiosFetchRig.failing
    val fields =
      AnnouncementFields(
        ElId(fixture.point.slot, electee),
        fixture.point.hash,
        fixture.size
      )
    node.shared.peers
      .registered(connection, IsBigLedgerPeer.NotBigLedgerPeer)
      .use(id =>
        node.shared
          .admitAnnouncement(AnnouncingHeader(LeiosFetchRig.header, fields), None) *>
          node.shared.peers.recordOffer(id, fixture.point, BudgetRig.fullOffer) *> use
      )

  /** `node` 's hot protocols on a connection to a peer that serves `leios`, until `use` ends, which
    * is given their results.
    */
  private def connected[A](node: LeiosNode.Any[IO], leios: LeiosFetchRequestHandler[IO])(
      use: ProtocolResults[IO, Unit] => IO[A]
  )(using Net): IO[A] =
    Bearer
      .inMemory[IO](64)
      .flatMap((ours, theirs) =>
        Served
          .accept(theirs, magic, handlers(leios), LeiosFetchRig.accepting)
          .background
          .surround(
            NodeToNode
              .warmOverWithResults[IO, Bytes, Unit](
                ours,
                magic,
                ChainSyncFixtures.rawItem,
                (),
                LeiosFetchRig.dialling
              )
              .flatMap(warm =>
                Resource
                  .eval(
                    warm.applications.activateHot *>
                      warm.applications.startHot(false, leiosFetch = true)
                  )
                  .flatMap(results =>
                    warm.startHotProtocols(
                      results,
                      None,
                      None,
                      ChainSyncTimeouts.PeerTrust.Untrustable,
                      None,
                      leiosFetch =
                        Some(node.initiator(connection, PeerPopulation.Ordinary, warm.keepAliveRtt))
                    )
                  )
                  .as(warm.applications)
              )
              .use(use)
          )
      )

  private def ended(
      results: ProtocolResults[IO, Unit]
  ): IO[Option[ProtocolResults.Result[Unit]]] =
    results.snapshot.map(_.entries.get(Protocols.LeiosFetch).map(_.result))

  /** How the LeiosFetch client ended, once it has. */
  private def finished(results: ProtocolResults[IO, Unit]): IO[ProtocolResults.Result[Unit]] =
    results.snapshot.flatMap(s =>
      s.entries
        .get(Protocols.LeiosFetch)
        .map(_.result)
        .filterNot(_ == ProtocolResults.Result.Running)
        .fold(s.changed *> finished(results))(IO.pure)
    )

  dirs.test(
    "a node fetches an endorser block and its closure from a peer's store over its hot protocols"
  )(dir =>
    (stored(dir / "a"), stored(dir / "b")).tupled.use((ours, theirs) =>
      for
        _ <- LeiosStoreSuite.ok(
          LeiosFetchRig.write(theirs, fixture.point, fixture.eb, fixture.supplied.toVector)
        )
        acquired <- LeiosAcquired.create[IO]
        node <- node(ours, acquired)
        result <- typed(
          connected(node, LeiosFetchStoreHandler(theirs))(_ =>
            running(node).surround(offering(node)(acquired.next))
          )
        ).soon
        whole <- LeiosStoreSuite.ok(ours.lookupEbClosure(fixture.point))
      yield
        assertEquals(result, Right(fixture.point))
        assertEquals(whole.map(_.map(_._2)), Some(fixture.txs))
    )
  )

  dirs.test("the hot protocols' Terminate lets the LeiosFetch client finish before the release")(
    dir =>
      (stored(dir / "a"), stored(dir / "b")).tupled.use((ours, theirs) =>
        for
          node <- LeiosAcquired.create[IO].flatMap(node(ours, _))
          results <- typed(
            connected(node, LeiosFetchStoreHandler(theirs))(results =>
              results.terminateHot.as(results)
            )
          ).soon
          result <- results.fold(e => IO(fail(e.message)), ended)
        yield assertEquals(result, Some(ProtocolResults.Result.Returned(())))
      )
  )

  dirs.test("a body of another hash ends the client with the peer's fault")(dir =>
    stored(dir / "a").use { ours =>
      val other = blockOf(5, ascii("another tx"))
      val lying = new LeiosFetchRequestHandler[IO]:
        def block(point: EbPoint)(using Raise[IO, NetworkError]) = IO.pure(other.eb.encoded)
        def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          IO.pure(Vector.empty[Bytes])
      for
        node <- LeiosAcquired.create[IO].flatMap(node(ours, _))
        result <- typed(
          connected(node, lying)(results =>
            running(node).surround(offering(node)(finished(results)))
          )
        ).soon
      yield assertEquals(
        result,
        Right(
          ProtocolResults.Result.Errored(
            NetworkError.LeiosFetchInvalidReply(
              xyz.kd5ujc.scarab.protocol.LeiosFetchFault
                .BodyHashMismatch(fixture.point, other.point.hash)
            )
          )
        )
      )
    }
  )

  dirs.test("the store's failure ends the client with no fault of the peer, and stops the node")(
    dir =>
      stored(dir / "b").use(theirs =>
        for
          _ <- LeiosStoreSuite.ok(
            LeiosFetchRig.write(theirs, fixture.point, fixture.eb, fixture.supplied.toVector)
          )
          node <- LeiosAcquired
            .create[IO]
            .flatMap(node(BudgetFailingStore(LeiosStoreError.Closed), _))
          stopped <- IO.deferred[KernelFault]
          result <- running(node, stopped.complete(_).void)
            .surround(
              typed(
                connected(node, LeiosFetchStoreHandler(theirs))(results =>
                  offering(node)(finished(results))
                )
              ).product(stopped.get)
            )
            .soon
        yield
          assertEquals(
            result._1,
            Right(
              ProtocolResults.Result.Errored(
                NetworkError.BearerClosed(
                  NetworkError.Closure.AbortedBy(
                    Fatal.Storage(StorageError.LeiosStore(LeiosStoreError.Closed))
                  )
                )
              )
            )
          )
          result._2 match
            case KernelFault.Storage(cause) => assertEquals(cause, LeiosStoreError.Closed)
            case other                      => fail(s"not the store's failure: $other")
      )
  )
