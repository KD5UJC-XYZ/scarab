// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Ref}
import cats.effect.std.AtomicCell
import cats.mtl.{Ask, Handle, Raise, Stateful, Tell}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{
  Anchor,
  BlockRef,
  ChainSelection,
  Compute,
  SelectView,
  VolatileChain
}
import xyz.kd5ujc.scarab.consensus.HeaderRules.Outcome
import xyz.kd5ujc.scarab.consensus.leios.{
  CertRb,
  ElId,
  ElectionFocus,
  LeiosCertification,
  LeiosOutstanding,
  LeiosView,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.ledger.{GenesisInternalProblem, Header, PeerError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{ChainSync, NtNHeader, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile

/** What validating a certifying header revealed reaches the block's add through the session's own
  * fetch (`Peer.over`'s request path), as the reference's request holds the validated header and
  * `blockMatchesHeader` hands `hwtCertRbInfo` on with the block (ouroboros-consensus ee9649b0
  * `BlockFetch/ClientInterface.hs` 180-188): the recorded W49 Musashi chain from the ledger state
  * of block 24,189 (`fixtures/leios/state-w49/testnet-505431`), its headers 24,190 to 24,193
  * validated by the node's own header gate, and the body of the certifying block 24,193 delivered
  * only after the peer has rolled its chain back past the block's predecessor, so that the
  * session's header history no longer holds it (#1688).
  */
class PeerCertRbDeliverySuite extends FailsOnUncaught:
  override def munitIOTimeout: FiniteDuration = 60.seconds

  private given Tell[IO, GenesisInternalProblem] with
    val functor = summon[cats.Functor[IO]]
    def tell(problem: GenesisInternalProblem): IO[Unit] =
      IO.raiseError(new AssertionError(problem.message))

  private val leios = Path.of("fixtures/leios")
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
  private def rows(file: String): Vector[Array[String]] =
    Files
      .readAllLines(leios.resolve("testnet-w49").resolve(file))
      .asScala
      .toVector
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map(_.split('\t'))

  private lazy val setup = RecordedLeiosSetup
    .fromConfigFile(leios.resolve("testnet-w49/config/config.json"))
    .fold(e => fail(e.message), identity)
  private lazy val anchor: MirrorState =
    val raw = Bytes.wrap(Files.readAllBytes(leios.resolve("state-w49/testnet-505431/state")))
    val file =
      HaskellLedgerFile.decode(raw, StateLayout.Leios).fold(e => fail(e.render), identity)
    setup.mirrorStart.copy(ext = file.ext.getOrElse(fail("no Shelley-based ledger")))
  private val anchorTip = BlockRef(
    BigInt(505431),
    hex("f84c073be19118a95d48bd7a9997e1f1b65fc68b144c7bf29eca510388cc5176"),
    BigInt(24189)
  )
  private lazy val rules = NodeHeaderRules[MirrorState](
    setup.praos,
    setup.globals.copy(referenceBuild = ReferenceBuild.Leios),
    setup.byronRules,
    setup.handOver
  )

  /** The ChainSync envelopes of 24,190 through 24,193, and their headers. */
  private lazy val wires: Vector[NtNHeader] = rows("headers-after-505431.tsv")
    .take(4)
    .map(r => NtNHeader.codec.decode(hex(r(4))).fold(e => fail(e.toString), identity))
  private lazy val headers: Vector[Header] = wires.map(w =>
    Header.fromNtN(w, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity)
  )
  private lazy val certifyingHeader: Header = headers(3)
  private lazy val certifyingBytes: Bytes =
    rows("blocks.tsv").find(_(0) == "block-24193").map(r => hex(r(5))).getOrElse(fail("24193"))

  /** What validating the certifying header reveals, from the header states the node's rules give
    * the recorded headers: the value the delivered block must be matched with.
    */
  private lazy val revealed: CertRb =
    val start = rules.at(anchor) match
      case s: NodeHeaderState.Shelley => s.copy(previous = Some(anchorTip))
      case other                      => fail(s"not a Shelley header state: $other")
    val parent = headers.take(3).foldLeft(start) { (state, h) =>
      rules.validate(anchor, Some(anchorTip), state, h) match
        case Outcome.Valid(next) => next
        case other               => fail(s"block ${h.blockNo}: $other")
    }
    val after = rules.validate(anchor, Some(anchorTip), parent, certifyingHeader) match
      case Outcome.Valid(next: NodeHeaderState.Shelley) => next.leiosView
      case other                                        => fail(s"block 24193: $other")
    NodeHeaderRules.certRbInfo(certifyingHeader, Some(headers(2).slot), after, parent)

  private def tipOf(h: Header) =
    ChainSync.Tip(h.point, ChainSync.UInt64.saturating(h.blockNo))

  /** The block the session delivers to the pool once the peer rolled back past its predecessor, and
    * the pool's admission of it, as `Peer.over` hands it on: its header's value.
    */
  private def delivered: IO[BlockPool.Admission] =
    val tip = tipOf(certifyingHeader)
    val anchorPoint = anchorTip.point
    for
      requested <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      // the four headers, then the peer's rollback past the predecessor once the certifying
      // block is requested
      batches <- Ref.of[IO, List[IO[Vector[ChainSyncClient.Update[NtNHeader]]]]](
        List(
          IO.pure(wires.map(ChainSyncClient.Update.RollForward(_, tip))),
          requested.get.as(Vector(ChainSyncClient.Update.RollBackward(anchorPoint, tip)))
        )
      )
      closeReason <- Deferred[IO, NetworkError]
      chainState <- Ref.of[IO, VolatileChain[MirrorState]](
        VolatileChain[MirrorState](
          setup.geometry.k.toInt,
          Anchor(Some(anchorTip), anchor),
          Vector.empty
        )
      )
      given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(chainState)
      anchorView = SelectView(anchorTip.blockNo, anchorTip.slot, None, 0, None)
      given Ask[IO, ChainSelection.Local] =
        Ask.const[IO, ChainSelection.Local](
          ChainSelection.Local(anchorPoint, anchorView, Vector.empty)
        )
      // our chain holds the certifying block's predecessors: only it is to fetch
      ours = ChainSelection.Local(
        anchorPoint,
        anchorView,
        headers.take(3).map(h => ChainSelection.LocalBlock(h.point, SelectView.of(h)))
      )
      pool <- BlockPool.create[IO](
        BlockPool.FetchPolicy(),
        BlockPool.AttributionPolicy(),
        ReferenceBuild.Leios,
        Some(IO.pure(ours))
      )
      chainSync = new ChainSyncClient[IO, NtNHeader]:
        def findIntersect(points: Vector[ChainSync.Point])(using Raise[IO, NetworkError]) =
          IO.pure(Option.when(points.contains(anchorPoint))(anchorPoint -> tip))
        def findIntersectResult(points: Vector[ChainSync.Point])(using
            Raise[IO, NetworkError]
        ) =
          findIntersect(points).map(
            _.fold[ChainSyncClient.Intersection](ChainSyncRuntime.Intersection.NotFound(tip))(
              (point, remote) => ChainSyncRuntime.Intersection.Found(point, remote)
            )
          )
        def requestNext(using Raise[IO, NetworkError]) =
          IO.raiseError[ChainSyncClient.Update[NtNHeader]](
            new AssertionError("batch interface expected")
          )
        def requestNextBatch(n: Int)(using Raise[IO, NetworkError]) =
          batches.modify {
            case next :: rest => rest -> next
            case Nil          => Nil -> IO.never[Vector[ChainSyncClient.Update[NtNHeader]]]
          }.flatten
        def done(using Raise[IO, NetworkError]) = IO.unit
        def idle = IO.pure(true)
        def idling = IO.pure(true)
      blockFetch = new BlockFetchClient[IO]:
        def requestRange(from: ChainSync.Point, to: ChainSync.Point)(using
            Raise[IO, NetworkError]
        ) =
          IO(assertEquals((from, to), (certifyingHeader.point, certifyingHeader.point))) *>
            requested.complete(()) *> release.get.as(Some(Vector(certifyingBytes)))
        def done(using Raise[IO, NetworkError]) = IO.unit
        def idle = IO.pure(true)
      mux = new Mux[IO]:
        def installApplication(initiators: Set[Int], responders: Set[Int])(using
            Raise[IO, NetworkError]
        ): IO[Unit] = IO.unit
        def awaitResponderActivity(using Raise[IO, NetworkError]) = IO.never[Unit]
        def channel(protocol: Int)(using Raise[IO, NetworkError]): IO[MuxChannel[IO]] =
          NetworkError
            .IllegalTransition(protocol, NetworkError.RuntimeViolation.UnexpectedProtocol(protocol))
            .raise[IO, MuxChannel[IO]]
        def channel(protocol: Int, @scala.annotation.unused role: Mux.Role)(using
            Raise[IO, NetworkError]
        ): IO[MuxChannel[IO]] = channel(protocol)
        def closed = closeReason.get
        def failure = closeReason.tryGet
        def abort(reason: NetworkError) = closeReason.complete(reason).void
      gateEvents <- Ref.of[IO, Vector[HeaderCheck.Event]](Vector.empty)
      check = HeaderCheck
        .forNodeChain[IO, MirrorState](rules, Compute.inline[IO], 10000)
        .observed(e => gateEvents.update(_ :+ e))
      admission <- Peer
        .over(
          NodeToNodeConnection(15, chainSync, blockFetch, mux),
          Peer.Settings(
            SocketAddress[Host](ip"10.4.8.1", port"3001"),
            164,
            readAhead = 16,
            byronEpochSlots = setup.geometry.byron.epochSlots,
            referenceBuild = Some(ReferenceBuild.Leios)
          ),
          ChainSyncHeights.selected(Vector.empty, Vector(anchorPoint)),
          chain = Peer.Chain.Praos(Some(check)),
          pool = Some(pool)
        )
        .flatTap(_ => FetchTesting.decisions(pool))
        // admissions queued for the selection worker, which this test stands in for
        .flatTap(_ => pool.admissions.resource(_ => IO.unit))
        .use { peer =>
          Handle
            .allow[PeerError] {
              for
                _ <- peer.intersect(Vector(anchorPoint))
                // the four headers, then the rollback, each accepted by the session's gate
                events <- peer.next.replicateA(5)
                _ <- IO(assert(events.lastOption.exists {
                  case SyncEvent.RollBackward(point, _) => point == anchorPoint
                  case _                                => false
                }))
                // the session's gate validated the four headers, then rolled its history back to
                // 24,189: the predecessor 24,192 is no longer in it when the body arrives
                seen <- gateEvents.get
                _ <- IO(
                  assertEquals(
                    seen,
                    headers.map(HeaderCheck.Event.Validated(_)) :+
                      HeaderCheck.Event.RolledBack(anchorPoint)
                  )
                )
                _ <- release.complete(())
                work <- pool.admissions.next
              yield work match
                case BlockAdmissions.Work.Add(admission) => admission
                case other                               => fail(s"not an admission: $other")
            }
            .rescue(e => IO(fail(s"the session ended: ${e.message}")))
        }
    yield admission

  test(
    "a block delivered after the session rolled back past its predecessor is matched with its header's value, and its claim is recorded and focused"
  ) {
    val parentRef = headers(2)
    val info = revealed match
      case CertRb.Revealed(Some(info)) => info
      case other                       => fail(s"the recorded header reveals nothing: $other")
    // each step is checked before the next: the focus waits for a queued claim
    for
      admission <- delivered
      _ <- IO {
        assertEquals(admission.delivered.header.hash, certifyingHeader.hash)
        assertEquals(info.predecessorSlot, Word64.clamped(parentRef.slot))
        assert(info.leiosLedgerView.isInstanceOf[LeiosView.Of])
        assertEquals(admission.matched, BlockPool.Matched.Validated(revealed))
      }
      claims <- LeiosClaims.empty[IO]
      outcome <- LeiosClaimCheck.precheck[IO](
        claims,
        (c, q) => IO.pure(LeiosCertification.tipCommittee(c, q)),
        _ => IO.pure(CertRb.Unrevealed)
      )(admission.delivered.header, admission.taken.block, admission.matched)
      _ <- IO(
        assertEquals(
          outcome,
          LeiosClaimCheck.Outcome.Recorded(
            Word64.clamped(parentRef.slot),
            RbHash.fromBytes(parentRef.hash).getOrElse(fail("not 32 bytes")),
            1
          )
        )
      )
      outstanding <- AtomicCell[IO].of(
        LeiosOutstanding.empty[Long](StdGen.mk(0), Word64.clamped(0))
      )
      _ <- LeiosFocus.pass(claims.consume, outstanding, IO.unit)
      out <- outstanding.get
    yield assertEquals(
      out.elFocus.get(
        ElId(Word64.clamped(parentRef.slot), info.certifiedAnnouncement.election.pool)
      ),
      Some(ElectionFocus.Certified(info.certifiedAnnouncement.ebHash))
    )
  }
