// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  CertRb,
  CertRbInfo,
  EbBounds,
  ElId,
  LeiosView
}
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.ledger.state.LeiosCommittee
import xyz.kd5ujc.scarab.protocol.EbHash
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.ledger.TestGeometry
import cats.Applicative
import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{ChainSelection, HeaderChain, SelectView}
import xyz.kd5ujc.scarab.consensus.genesis.GenesisDensity.{Fragment, LatestSlot}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, Header, HeaderVrf, PeerError, VrfCert}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.network.selection.{ChainSyncJumping, FailureClass, Gsm}
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

class GenesisRuntimeSuite extends FailsOnUncaught:
  private val geometry =
    EpochGeometry(
      Instant.EPOCH,
      1000,
      TestGeometry.slots(100),
      TestGeometry.k(2),
      TestGeometry.f("1")
    )
  private val empty = Fragment(ChainSync.Point.Origin, Vector.empty)
  private val local =
    ChainSelection.Local(ChainSync.Point.Origin, SelectView(-1, 0, None, 0, None), Vector.empty)
  private def header(i: Int): Header = Header.Shelley(
    Era.Babbage,
    Bytes.empty,
    Bytes.empty,
    Bytes(Vector(i.toByte)),
    i,
    i,
    None,
    Bytes.empty,
    Bytes.empty,
    HeaderVrf.Praos(VrfCert(Bytes.empty, Bytes.empty)),
    0,
    Bytes.empty,
    Header.OpCert(Bytes.empty, 0, 0, Bytes.empty),
    (8, 0),
    Bytes.empty
  )
  private def gate(
      history: HeaderChain[NodeHeaderState],
      selected: ChainSelection.Local = local
  ): HeaderGate.Grafting[IO] = new HeaderGate.Grafting[IO]:
    def accept(batch: Vector[SyncEvent])(using Raise[IO, PeerError]): IO[Unit] = IO.unit
    def counts: IO[HeaderGate.Counts] = IO.pure(HeaderGate.Counts(0, 0, 0))
    override def snapshot(using Applicative[IO]): IO[Option[HeaderChain[NodeHeaderState]]] =
      IO.pure(Some(history))
    override def intersectionSelection(using Applicative[IO]): IO[Option[ChainSelection.Local]] =
      IO.pure(Some(selected))
    def graft(
        snapshot: HeaderChain[NodeHeaderState],
        point: ChainSync.Point,
        selection: ChainSelection.Local
    ): IO[Either[HeaderCheck.GraftError, Unit]] =
      IO.pure(Left(HeaderCheck.GraftError.MissingPoint(point)))

  private final case class Rig(runtime: GenesisRuntime[IO]):
    export runtime.{demoteDynamo, governor, session}

  private def setup(
      settings: GenesisSettings = GenesisSettings(),
      changed: IO[Unit] = IO.unit,
      selected: ChainSelection.Local = local,
      events: Option[GenesisEvents[IO]] = None
  ): IO[Rig] =
    for
      governor <- GenesisGovernor.create[IO](GenesisGovernor.View(empty, 2, _ => Some(8)))
      runtime <- GenesisRuntime.create[IO](
        governor,
        settings,
        IO.pure(selected),
        IO.pure(geometry),
        GenesisRuntime.retainedHeaders(geometry, geometry.k),
        IO.pure(BigInt(0)),
        changed,
        TestChains.grafting(None),
        events = events
      )
    yield Rig(runtime)

  test("LoP expiry returns to its watcher, permitting a later GSM refill to expire again") {
    TestControl.executeEmbed {
      for
        errors <- Ref.of[IO, Vector[PeerError]](Vector.empty)
        runtime <- setup(
          GenesisSettings(
            enableCSJ = false,
            bucketCapacity = 1,
            bucketRate = xyz.kd5ujc.scarab.codec.Rational.one
          )
        )
        _ <- runtime
          .session(1, ChainSync.Point.Origin, e => errors.update(_ :+ e), _ => IO.unit)
          .use { _ =>
            for
              _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
              _ <- IO.sleep(2.seconds)
              _ <- runtime.governor.setPhase(Gsm.Phase.CaughtUp)
              _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
              _ <- IO.sleep(2.seconds)
              seen <- errors.get
              _ <- IO(
                assertEquals(
                  seen,
                  Vector.fill(2)(PeerError.Genesis(PeerError.GenesisProblem.LoPExpired))
                )
              )
            yield ()
          }
      yield ()
    }
  }

  test("CSJ role changes do not pause an in-flight batch or wake the fetch scheduler") {
    TestControl.executeEmbed {
      for
        wakes <- Ref.of[IO, Int](0)
        runtime <- setup(changed = wakes.update(_ + 1))
        _ <- runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit).use { first =>
          for
            instruction <- first.control.next
            _ <- IO(assertEquals(instruction, ChainSyncJumping.Instruction.RunNormally))
            before <- wakes.get
            _ <- runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit).use {
              second =>
                for
                  state <- second.patience.snapshot
                  _ <- IO(assert(!state.paused))
                  _ <- runtime.demoteDynamo(1)
                  after <- wakes.get
                  _ <- IO(assertEquals(after, before))
                yield ()
            }
          yield ()
        }
      yield ()
    }
  }

  test("the CSJ and Devoted BlockFetch traces name each session by its connection, until it ends") {
    for
      traced <- Ref.of[IO, Vector[GenesisTrace]](Vector.empty)
      runtime <- setup(events = Some(event => traced.update(_ :+ event)))
      (first, second) = (PeerOrder(101), PeerOrder(102))
      _ <- (
        runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit, Some(first)),
        runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit, Some(second))
      ).tupled.use(_ => runtime.demoteDynamo(1))
      all <- traced.get
    yield assertEquals(
      all,
      Vector(
        GenesisTrace.Csj(first, ChainSyncJumping.Event.InitializedAsDynamo),
        GenesisTrace.Dbf(ChainSyncJumping.RotatedDynamo(first, second)),
        GenesisTrace.Csj(
          second,
          ChainSyncJumping.Event.NoLongerDynamo(Some(first), ChainSyncJumping.Reason.Disconnect)
        ),
        GenesisTrace.Csj(
          first,
          ChainSyncJumping.Event.NoLongerDynamo(None, ChainSyncJumping.Reason.Disconnect)
        )
      )
    )
  }

  test("CSJ pauses while waiting for an instruction, before any intersection is offered") {
    TestControl.executeEmbed {
      setup().flatMap { runtime =>
        (
          runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit),
          runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit)
        ).tupled.use { (_, second) =>
          second.control.next.background.use { _ =>
            IO.sleep(1.millis) *> second.patience.snapshot.flatMap(s => IO(assert(s.paused)))
          }
        }
      }
    }
  }

  test(
    "rollback announcements do not publish the rolled-back latest slot until validation succeeds"
  ) {
    TestControl.executeEmbed {
      for
        runtime <- setup(GenesisSettings(enableCSJ = false))
        _ <- runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit).use { bound =>
          val h = header(3)
          val tip = ChainSync.Tip(h.point, ChainSync.UInt64.saturating(3))
          val history = HeaderChain[NodeHeaderState](
            ChainSync.Point.Origin,
            None,
            Vector(
              HeaderChain.Entry(
                h,
                Some(
                  NodeHeaderState.Shelley(
                    xyz.kd5ujc.scarab.consensus.state.ProtocolState
                      .initial(Era.Babbage, Bytes.empty),
                    Era.Babbage,
                    None,
                    None
                  )
                ),
                CertRb.Unrevealed
              )
            )
          )
          val rollback = SyncEvent.RollBackward(ChainSync.Point.Origin, tip)
          for
            _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
            _ <- bound.control.observed(gate(history), SyncEvent.RollForward(h, tip))
            _ <- bound.received(SyncEvent.RollForward(h, tip))
            before <- runtime.governor.revision
            _ <- bound.received(rollback)
            unvalidated <- runtime.governor.revision
            _ <- IO(assertEquals(unvalidated, before))
            _ <- bound.control.observed(
              gate(HeaderChain(ChainSync.Point.Origin, None, Vector.empty)),
              rollback
            )
            after <- runtime.governor.revision
            _ <- IO(assert(after > before))
          yield ()
        }
      yield ()
    }
  }

  test("GDD disconnect callbacks return, so all losing connections are removed in one evaluation") {
    TestControl.executeEmbed {
      for
        disconnected <- Ref.of[IO, Vector[Long]](Vector.empty)
        runtime <- setup(GenesisSettings(enableCSJ = false))
        _ <- (
          runtime.session(
            1,
            ChainSync.Point.Origin,
            _ => disconnected.update(_ :+ 1L),
            _ => IO.unit
          ),
          runtime.session(
            2,
            ChainSync.Point.Origin,
            _ => disconnected.update(_ :+ 2L),
            _ => IO.unit
          ),
          runtime.governor.session(_ => IO.unit, IO.unit)
        ).tupled.use { (a, b, dense) =>
          val sparse = header(5)
          val tip = ChainSync.Tip(sparse.point, ChainSync.UInt64.saturating(5))
          val history = HeaderChain[NodeHeaderState](
            ChainSync.Point.Origin,
            None,
            Vector(HeaderChain.Entry(sparse, None, CertRb.Unrevealed))
          )
          for
            _ <- a.control.observed(gate(history), SyncEvent.RollForward(sparse, tip))
            _ <- b.control.observed(gate(history), SyncEvent.RollForward(sparse, tip))
            _ <- a.received(SyncEvent.RollForward(header(9), tip))
            _ <- b.received(SyncEvent.RollForward(header(9), tip))
            _ <- dense.publish(
              Some(
                Fragment(
                  ChainSync.Point.Origin,
                  Vector(1, 2, 3).map(i =>
                    ChainSync.Point.Block(ChainSync.UInt64.saturating(i), header(i).hash)
                  )
                )
              ),
              LatestSlot.At(3),
              false
            )
            _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
            _ <- runtime.governor.run.background.use { _ =>
              IO.sleep(10.millis) *> disconnected.get.flatMap(ids =>
                IO(assertEquals(ids, Vector(1L, 2L)))
              )
            }
          yield ()
        }
      yield ()
    }
  }

  test("an intersection different from the offered jump is rejected before mutating the gate") {
    TestControl.executeEmbed {
      for
        failures <- Ref.of[IO, Vector[PeerError]](Vector.empty)
        runtime <- setup()
        _ <- runtime
          .session(1, ChainSync.Point.Origin, error => failures.update(_ :+ error), _ => IO.unit)
          .use { bound =>
            val history = HeaderChain[NodeHeaderState](ChainSync.Point.Origin, None, Vector.empty)
            val info = ChainSyncJumping.JumpInfo(
              ChainSync.Point.Origin,
              Vector.empty,
              GenesisPeer.Checkpoint(history, local, ChainSync.Point.Origin)
            )
            bound.control
              .processJump(gate(history), info, false, Some(header(1).point))
              .background
              .use { _ =>
                IO.sleep(1.millis) *> failures.get.flatMap { seen =>
                  IO(
                    assertEquals(
                      seen,
                      Vector(
                        PeerError.Genesis(
                          PeerError.GenesisProblem
                            .InvalidJumpResponse(ChainSync.Point.Origin, Some(header(1).point))
                        )
                      )
                    )
                  )
                }
              }
          }
      yield ()
    }
  }

  test("offered checkpoints preserve the most recent intersection rather than the history anchor") {
    TestControl.executeEmbed {
      val one = header(1)
      val two = header(2)
      val selected =
        local.copy(blocks = Vector(ChainSelection.LocalBlock(one.point, SelectView.of(one))))
      val history = HeaderChain[NodeHeaderState](
        ChainSync.Point.Origin,
        None,
        Vector(
          HeaderChain.Entry(one, None, CertRb.Unrevealed),
          HeaderChain.Entry(two, None, CertRb.Unrevealed)
        )
      )
      val tip = ChainSync.Tip(two.point, ChainSync.UInt64.saturating(2))
      setup(GenesisSettings(jumpSlots = 0), selected = selected).flatMap { runtime =>
        (
          runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit),
          runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit)
        ).tupled.use { (first, second) =>
          for
            _ <- first.control.observed(gate(history, selected), SyncEvent.RollForward(two, tip))
            _ <- first.received(SyncEvent.RollForward(header(3), tip))
            instruction <- second.control.next
            _ <- IO(instruction match
              case ChainSyncJumping.Instruction.Jump(info, false) =>
                assertEquals(info.payload.intersection, one.point)
                assertEquals(info.payload.history, history)
                assertEquals(info.payload.selection, selected)
              case other => fail(s"expected an offered checkpoint, got $other"))
          yield ()
        }
      }
    }
  }

  test("ordinary accepted jumps publish the graft but do not advance the active validator record") {
    TestControl.executeEmbed {
      val one = header(1)
      // a value of its own, which a graft that dropped what the jumper's history revealed would
      // turn into the unrevealed default
      val revealed = CertRb.Revealed(
        Some(
          CertRbInfo(
            Word64.fromUnsigned(7),
            AnnouncementFields(
              ElId(Word64.fromUnsigned(7), Bytes(Vector.fill(28)(3.toByte))),
              EbHash.fromBytes(Bytes(Vector.fill(32)(5.toByte))),
              BytesSize.wrap(1234)
            ),
            LeiosView.Of(
              EbBounds.zero,
              Praos2.CommitteeSeats.Seated(LeiosCommittee.empty),
              xyz.kd5ujc.scarab.codec.Rational(2, 3)
            )
          )
        )
      )
      val history = HeaderChain[NodeHeaderState](
        ChainSync.Point.Origin,
        None,
        Vector(HeaderChain.Entry(one, None, revealed))
      )
      val tip = ChainSync.Tip(one.point, ChainSync.UInt64.saturating(1))
      for
        installed <- Ref.of[IO, HeaderChain[NodeHeaderState]](
          HeaderChain(ChainSync.Point.Origin, None, Vector.empty)
        )
        target = new HeaderGate.Grafting[IO]:
          def accept(batch: Vector[SyncEvent])(using Raise[IO, PeerError]): IO[Unit] = IO.unit
          def counts: IO[HeaderGate.Counts] = IO.pure(HeaderGate.Counts(0, 0, 0))
          override def snapshot(using Applicative[IO]): IO[Option[HeaderChain[NodeHeaderState]]] =
            installed.get.map(Some(_))
          override def intersectionSelection(using
              Applicative[IO]
          ): IO[Option[ChainSelection.Local]] = IO.pure(Some(local))
          def graft(
              source: HeaderChain[NodeHeaderState],
              point: ChainSync.Point,
              @scala.annotation.unused selected: ChainSelection.Local
          ): IO[Either[HeaderCheck.GraftError, Unit]] =
            if source.tipPoint == point then installed.set(source).as(Right(()))
            else IO.pure(Left(HeaderCheck.GraftError.MissingPoint(point)))
        runtime <- setup(
          GenesisSettings(
            jumpSlots = 0,
            bucketCapacity = 10,
            bucketRate = xyz.kd5ujc.scarab.codec.Rational.one
          )
        )
        _ <- (
          runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit),
          runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit)
        ).tupled.use { (first, second) =>
          for
            _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
            _ <- first.control.observed(gate(history), SyncEvent.RollForward(one, tip))
            _ <- first.received(SyncEvent.RollForward(header(2), tip))
            _ <- IO.sleep(1.second)
            instruction <- second.control.next
            _ <- instruction match
              case ChainSyncJumping.Instruction.Jump(info, false) =>
                second.control.processJump(target, info, false, Some(info.tip)).flatMap { result =>
                  IO(
                    assertEquals(
                      result,
                      GenesisPeer.Applied
                        .Grafted(ChainSelection.Candidate(history.base, Vector(one)))
                    )
                  )
                }
              case other => IO(fail(s"expected ordinary jump, got $other"))
            grafted <- installed.get
            _ <- IO(assertEquals(grafted.certRbOf(one.hash), revealed))
            after <- second.patience.snapshot
            _ <- second.patience.validated(1)
            credited <- second.patience.snapshot
            _ <- IO {
              assert(after.paused)
              assertEquals(after.level, xyz.kd5ujc.scarab.codec.Rational(9))
              assertEquals(credited.level, xyz.kd5ujc.scarab.codec.Rational(10))
            }
          yield ()
        }
      yield ()
    }
  }

  /** The header state at the base of the jumped fragment. */
  private val jumpBase: Option[NodeHeaderState] = Some(
    NodeHeaderState.Shelley(
      xyz.kd5ujc.scarab.consensus.state.ProtocolState.initial(Era.Babbage, Bytes.empty),
      Era.Babbage,
      None,
      Some(BigInt(0))
    )
  )

  /** What the Leios handling of a jumper is handed when its jump of the first header is found: each
    * fragment's anchor and its headers with their predecessors' states, and whether the jump was
    * grafted. With `dynamoLeaves`, the dynamo's session ends between the jump's instruction and its
    * reply, so the jumper is no longer a jumper when the reply comes.
    */
  private def handedOnJump(dynamoLeaves: Boolean): IO[
    (Vector[(ChainSync.Point, Vector[(Header, Option[NodeHeaderState])])], Boolean)
  ] =
    val one = header(1)
    val history = HeaderChain[NodeHeaderState](
      ChainSync.Point.Origin,
      jumpBase,
      Vector(HeaderChain.Entry(one, None, CertRb.Unrevealed))
    )
    val tip = ChainSync.Tip(one.point, ChainSync.UInt64.saturating(1))
    for
      handed <- Ref.of[IO, Vector[(ChainSync.Point, Vector[(Header, Option[NodeHeaderState])])]](
        Vector.empty
      )
      leios = new LeiosChainSync[IO]:
        def rolledForwardLeios(
            header: xyz.kd5ujc.scarab.ledger.LeiosHeader,
            predecessor: NodeHeaderState
        )(using Raise[IO, PeerError]): IO[Unit] = IO.unit
        def jumped(
            anchor: ChainSync.Point,
            headers: Vector[(Header, Option[NodeHeaderState])]
        )(using Raise[IO, PeerError]): IO[Unit] = handed.update(_ :+ (anchor -> headers))
      installed <- Ref.of[IO, HeaderChain[NodeHeaderState]](
        HeaderChain(ChainSync.Point.Origin, None, Vector.empty)
      )
      target = new HeaderGate.Grafting[IO]:
        def accept(batch: Vector[SyncEvent])(using Raise[IO, PeerError]): IO[Unit] = IO.unit
        def counts: IO[HeaderGate.Counts] = IO.pure(HeaderGate.Counts(0, 0, 0))
        override def snapshot(using Applicative[IO]): IO[Option[HeaderChain[NodeHeaderState]]] =
          installed.get.map(Some(_))
        override def intersectionSelection(using
            Applicative[IO]
        ): IO[Option[ChainSelection.Local]] = IO.pure(Some(local))
        def graft(
            source: HeaderChain[NodeHeaderState],
            point: ChainSync.Point,
            @scala.annotation.unused selected: ChainSelection.Local
        ): IO[Either[HeaderCheck.GraftError, Unit]] =
          if source.tipPoint == point then installed.set(source).as(Right(()))
          else IO.pure(Left(HeaderCheck.GraftError.MissingPoint(point)))
      runtime <- setup(
        GenesisSettings(
          jumpSlots = 0,
          bucketCapacity = 10,
          bucketRate = xyz.kd5ujc.scarab.codec.Rational.one
        )
      )
      grafted <- runtime
        .session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit)
        .allocated
        .flatMap { (first, leave) =>
          runtime
            .session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit, None, Some(leios))
            .use { second =>
              for
                _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
                _ <- first.control.observed(gate(history), SyncEvent.RollForward(one, tip))
                _ <- first.received(SyncEvent.RollForward(header(2), tip))
                instruction <- second.control.next
                _ <- leave.whenA(dynamoLeaves)
                applied <- instruction match
                  case ChainSyncJumping.Instruction.Jump(info, false) =>
                    second.control.processJump(target, info, false, Some(info.tip))
                  case other => IO(fail(s"expected ordinary jump, got $other"))
                _ <- leave.unlessA(dynamoLeaves)
              yield applied match
                case GenesisPeer.Applied.Grafted(_)                             => true
                case GenesisPeer.Applied.Retained | GenesisPeer.Applied.Restart => false
            }
        }
      seen <- handed.get
    yield (seen, grafted)

  // #54: an accepted jump hands the Leios build's handling of the connection the fragment it
  // offered, each header with the header state as of its predecessor (`leiosJumpAcceptedCallback`,
  // ouroboros-consensus 2416493b `MiniProtocol/ChainSync/Client.hs` 1378-1383), once
  test(
    "an accepted jump hands its headers, with their predecessors' states, to the Leios handling"
  ) {
    TestControl.executeEmbed {
      handedOnJump(dynamoLeaves = false).map { (seen, grafted) =>
        assert(grafted)
        assertEquals(seen, Vector(ChainSync.Point.Origin -> Vector(header(1) -> jumpBase)))
      }
    }
  }

  // `recvMsgIntersectFound` calls the callback after `jgProcessJumpResult` whatever the jump result
  // did to the peer's role (`Client.hs` 1378-1383): a jumper promoted to dynamo while its jump was
  // in flight still hands over the offered fragment, though the jump is not grafted
  test("a jump found after its jumper was promoted still hands its headers to the Leios handling") {
    TestControl.executeEmbed {
      handedOnJump(dynamoLeaves = true).map { (seen, grafted) =>
        assert(!grafted)
        assertEquals(seen, Vector(ChainSync.Point.Origin -> Vector(header(1) -> jumpBase)))
      }
    }
  }

  test("captured immutable-to-intersection points remain in GDD and offered CSJ fragments") {
    TestControl.executeEmbed {
      val one = header(1)
      val two = header(2)
      val three = header(3)
      val points = Vector(one.point, two.point, three.point)
      val history = HeaderChain[NodeHeaderState](
        two.point,
        None,
        Vector(HeaderChain.Entry(three, None, CertRb.Unrevealed)),
        Vector(HeaderChain.Known(ChainSync.Point.Origin, None), HeaderChain.Known(one.point, None))
      )
      val tip = ChainSync.Tip(three.point, ChainSync.UInt64.saturating(3))
      setup(GenesisSettings(jumpSlots = 0)).flatMap { runtime =>
        (
          runtime.session(1, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit),
          runtime.session(2, ChainSync.Point.Origin, _ => IO.unit, _ => IO.unit)
        ).tupled.use { (first, second) =>
          for
            _ <- first.control.observed(gate(history), SyncEvent.RollForward(three, tip))
            _ <- second.control.observed(gate(history), SyncEvent.RollForward(three, tip))
            _ <- first.received(SyncEvent.RollForward(header(4), tip))
            instruction <- second.control.next
            _ <- IO(instruction match
              case ChainSyncJumping.Instruction.Jump(info, false) =>
                assertEquals(info.anchor, ChainSync.Point.Origin)
                assertEquals(info.headers, points)
                assertEquals(info.payload.history, history)
              case other => fail(s"expected captured-prefix jump, got $other"))
            _ <- runtime.governor.setPhase(Gsm.Phase.Syncing)
            _ <- runtime.governor.run.background.use { _ =>
              IO.sleep(1.millis) *> runtime.governor.limit.flatMap(limit =>
                IO(
                  assertEquals(
                    limit,
                    Some(
                      Fragment(
                        ChainSync.Point.Origin,
                        points.collect { case p: ChainSync.Point.Block => p }
                      )
                    )
                  )
                )
              )
            }
          yield ()
        }
      }
    }
  }

  for csjEnabled <- Vector(true, false) do
    test(s"AwaitReply uses submission historicity independently of CSJ=$csjEnabled") {
      TestControl.executeEmbed {
        val one = header(1)
        val two = header(2)
        val state = NodeHeaderState.Shelley(
          xyz.kd5ujc.scarab.consensus.state.ProtocolState.initial(Era.Babbage, Bytes.empty),
          Era.Babbage,
          None,
          None
        )
        val atOne = HeaderChain[NodeHeaderState](
          ChainSync.Point.Origin,
          None,
          Vector(HeaderChain.Entry(one, Some(state), CertRb.Unrevealed))
        )
        val atTwo = atOne.copy(entries =
          atOne.entries :+ HeaderChain.Entry(two, Some(state), CertRb.Unrevealed)
        )
        val selectedAtOne =
          local.copy(blocks = Vector(ChainSelection.LocalBlock(one.point, SelectView.of(one))))
        val cutoff = NodeGenesisHistory.DefaultCutoffPicos
        val secondPicos = BigInt(10).pow(12)
        val arrival = cutoff + secondPicos + 1
        val tip = ChainSync.Tip(two.point, ChainSync.UInt64.saturating(2))
        for
          failures <- Ref.of[IO, Vector[PeerError]](Vector.empty)
          governor <- GenesisGovernor.create[IO](GenesisGovernor.View(empty, 2, _ => Some(8)))
          runtime <- GenesisRuntime.create[IO](
            governor,
            GenesisSettings(enableCSJ = csjEnabled),
            IO.pure(selectedAtOne),
            IO.pure(geometry),
            GenesisRuntime.retainedHeaders(geometry, geometry.k),
            IO.pure(arrival),
            IO.unit,
            TestChains.grafting(None)
          )
          _ <- runtime
            .session(1, ChainSync.Point.Origin, e => failures.update(_ :+ e), _ => IO.unit)
            .use { bound =>
              for
                _ <- bound.control.restarted(gate(atOne, selectedAtOne), one.point)
                request <- bound.observer.capture
                _ <- bound.control.observed(
                  gate(atTwo, selectedAtOne),
                  SyncEvent.RollForward(two, tip)
                )
                _ <- bound.control.nextAfterReply
                _ <- request.awaitReply.background.use { _ =>
                  IO.sleep(1.millis) *> failures.get.flatMap { seen =>
                    IO(
                      assertEquals(
                        seen,
                        Vector(
                          PeerError.Genesis(
                            PeerError.GenesisProblem
                              .HistoricalAwait(one.point, secondPicos, arrival, cutoff)
                          )
                        )
                      )
                    )
                  }
                }
              yield ()
            }
        yield ()
      }
    }

  private val identityError =
    xyz.kd5ujc.scarab.protocol.ConnectionIdentityError.NonNumericScope("fixture-interface")
  for (metadata, expected) <- Vector[
      (
          Option[Either[
            xyz.kd5ujc.scarab.protocol.ConnectionIdentityError,
            xyz.kd5ujc.scarab.network.ConnectionId
          ]],
          xyz.kd5ujc.scarab.ledger.GenesisInternalProblem
      )
    ](
      None -> xyz.kd5ujc.scarab.ledger.GenesisInternalProblem.MissingConnectionIdentity,
      Some(Left(identityError)) -> xyz.kd5ujc.scarab.ledger.GenesisInternalProblem
        .InvalidConnectionIdentity(identityError)
    )
  do
    // issue 567 (H7): an invariant of one connection ends that connection, not the node
    test(s"a connection without a valid TCP identity ends, typed and uncharged: $metadata") {
      TestControl.executeEmbed {
        for
          problems <- Ref
            .of[IO, Vector[xyz.kd5ujc.scarab.ledger.GenesisInternalProblem]](Vector.empty)
          runtime <- setup()
          pool <- BlockPool.ofDefaultBuild[IO]
          raised <- Handle
            .allow[PeerError](
              GenesisRuntime
                .controls(
                  Some(runtime.runtime),
                  pool,
                  1,
                  metadata,
                  _ => IO.unit,
                  problem => problems.update(_ :+ problem)
                )
                .use(_ => IO.raiseError(new AssertionError("invalid identity was accepted")))
                .as(Option.empty[PeerError])
            )
            .rescue(error => IO.pure(Some(error)))
          seen <- problems.get
        yield
          assertEquals(raised, Some(PeerError.GenesisInvariant(expected)))
          assertEquals(seen, Vector.empty)
      }
    }

  test("an invariant of the Genesis code ends its connection, uncharged") {
    import xyz.kd5ujc.scarab.ledger.GenesisInternalProblem as Problem
    val point = ChainSync.Point.Origin
    List(
      Problem.MissingConnectionIdentity,
      Problem.MissingDynamoJumpInfo,
      Problem.UnexpectedIntersection,
      Problem.GraftMissingPoint(point),
      Problem.HeaderTimeUnavailable(point),
      Problem.HeaderSelectionUnavailable(point),
      Problem.HeaderStateUnavailable(point)
    ).foreach(problem =>
      assertEquals(
        FailurePolicy.classify(PeerError.GenesisInvariant(problem)),
        FailureClass.NotThePeers
      )
    )
  }
