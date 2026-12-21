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
  * validated by the node's own header gate, and the certifying block 24,193 requested only after
  * the peer has rolled its chain back past the block's predecessor, so that the session's header
  * history no longer holds it when the request is sent (#1688).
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
  private lazy val predecessorBytes: Bytes =
    rows("blocks.tsv").find(_(0) == "block-24192").map(r => hex(r(5))).getOrElse(fail("24192"))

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
      case Outcome.Valid(next: NodeHeaderState.Shelley) => next
      case other                                        => fail(s"block 24193: $other")
    NodeHeaderRules.certRbInfo(after.claimed, Some(headers(2).slot), after.leiosView, parent)

  private def tipOf(h: Header) =
    ChainSync.Tip(h.point, ChainSync.UInt64.saturating(h.blockNo))

  /** What the test sees happen, in the order it must: the certifying block's request is allocated,
    * the peer then rolls back past its predecessor, and only then is the block requested.
    */
  private enum Step derives CanEqual:
    case Allocated, RolledBack, Requested

  /** The certifying block as the session delivers it to the pool, and the pool's admission of it,
    * as `Peer.over` hands it on.
    *
    * Our chain holds 24,190 and 24,191. The session's fetch client is held on the request of
    * 24,192, whose body the peer keeps back, while 24,193's request is allocated with its header's
    * value and the peer rolls back to 24,191; only then is 24,192's body released, and the client
    * takes 24,193's request and enters `requestRun`, when the session's header history no longer
    * holds the predecessor 24,192. Decisions are taken one at a time ([[FetchCoordinator.step]]).
    * The pool decides under the Leios build; the session's settings name `build`.
    */
  private def delivered(build: Option[ReferenceBuild]): IO[BlockPool.Admission] =
    val tip = tipOf(certifyingHeader)
    val anchorPoint = anchorTip.point
    val rollbackPoint = headers(1).point
    val predecessor = headers(2)
    for
      steps <- Ref.of[IO, Vector[Step]](Vector.empty)
      firstRequested <- Deferred[IO, Unit]
      releaseFirst <- Deferred[IO, Unit]
      allocated <- Deferred[IO, Unit]
      // 24,190 to 24,192; 24,193 once 24,192 is requested; the rollback once 24,193's request is
      // allocated
      batches <- Ref.of[IO, List[IO[Vector[ChainSyncClient.Update[NtNHeader]]]]](
        List(
          IO.pure(wires.take(3).map(ChainSyncClient.Update.RollForward(_, tip))),
          firstRequested.get.as(Vector(ChainSyncClient.Update.RollForward(wires(3), tip))),
          allocated.get.as(Vector(ChainSyncClient.Update.RollBackward(rollbackPoint, tip)))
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
      ours = ChainSelection.Local(
        anchorPoint,
        anchorView,
        headers.take(2).map(h => ChainSelection.LocalBlock(h.point, SelectView.of(h)))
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
      // 24,192's body kept back until released; 24,193's given at once, its request recorded
      blockFetch = new BlockFetchClient[IO]:
        def requestRange(from: ChainSync.Point, to: ChainSync.Point)(using
            Raise[IO, NetworkError]
        ) =
          IO(assertEquals(from, to)) *> (
            if from == predecessor.point then
              firstRequested.complete(()) *> releaseFirst.get.as(Some(Vector(predecessorBytes)))
            else if from == certifyingHeader.point then
              steps.update(_ :+ Step.Requested).as(Some(Vector(certifyingBytes)))
            else IO(fail(s"an unexpected request: $from"))
          )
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
            referenceBuild = build
          ),
          ChainSyncHeights.selected(Vector.empty, Vector(anchorPoint)),
          chain = Peer.Chain.Praos(Some(check)),
          pool = Some(pool)
        )
        // admissions queued for the selection worker, which this test stands in for
        .flatTap(_ => pool.admissions.resource(_ => IO.unit))
        .use { peer =>
          Handle
            .allow[PeerError] {
              for
                _ <- peer.intersect(Vector(anchorPoint))
                _ <- peer.next.replicateA(3)
                // 24,192 requested; the fetch client waits on it
                _ <- pool.fetchCoordinator.step
                _ <- firstRequested.get
                _ <- peer.next
                // 24,193's request allocated, with its header's value, and not yet taken
                _ <- pool.fetchCoordinator.step
                flight <- pool.fetchCoordinator.inFlight
                _ <- IO(
                  assert(
                    flight.values.exists(_.blocks.contains(certifyingHeader.hash)),
                    s"24,193 not allocated: $flight"
                  )
                )
                _ <- steps.update(_ :+ Step.Allocated) *> allocated.complete(())
                back <- peer.next
                _ <- IO(back match
                  case SyncEvent.RollBackward(point, _) => assertEquals(point, rollbackPoint)
                  case other                            => fail(s"not the rollback: $other"))
                // the session's gate validated the four headers, then rolled its history back to
                // 24,191: the predecessor 24,192 is no longer in it
                seen <- gateEvents.get
                _ <- IO(
                  assertEquals(
                    seen,
                    headers.map(HeaderCheck.Event.Validated(_)) :+
                      HeaderCheck.Event.RolledBack(rollbackPoint)
                  )
                )
                _ <- steps.update(_ :+ Step.RolledBack)
                _ <- releaseFirst.complete(())
                works <- pool.admissions.next.replicateA(2)
                order <- steps.get
              yield
                assertEquals(order, Vector(Step.Allocated, Step.RolledBack, Step.Requested))
                works.map {
                  case BlockAdmissions.Work.Add(admission) => admission
                  case other                               => fail(s"not an admission: $other")
                } match
                  case List(first, second) =>
                    assertEquals(first.delivered.header.hash, predecessor.hash)
                    second
                  case other => fail(s"not two admissions: $other")
            }
            .rescue(e => IO(fail(s"the session ended: ${e.message}")))
        }
    yield admission

  test(
    "a block requested after the session rolled back past its predecessor is matched with its header's value, and its claim is recorded and focused"
  ) {
    val parentRef = headers(2)
    val info = revealed match
      case CertRb.Revealed(Some(info)) => info
      case other                       => fail(s"the recorded header reveals nothing: $other")
    // each step is checked before the next: the focus waits for a queued claim
    for
      admission <- delivered(Some(ReferenceBuild.Leios))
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

  test("a session whose settings name no build keeps its candidate under the shared pool's build"):
    // the candidate's index is read by the pool's fetch decisions, so it is kept under the build
    // they are taken under: a block of a session that names no build of its own, fetched for the
    // node's Leios pool, is matched with its header's value, not as claiming no certificate
    delivered(None).map(admission =>
      assertEquals(admission.matched, BlockPool.Matched.Validated(revealed))
    )
