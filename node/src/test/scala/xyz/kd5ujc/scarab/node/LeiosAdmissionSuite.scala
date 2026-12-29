// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.Signal
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.state.{PBftState, ProtocolState}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  LeiosAcquisition,
  LeiosNotifyPeerState,
  VoteElection
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  ArrivalBytes,
  WorkAdmission,
  WorkCapacities,
  WorkCapacity,
  WorkClosed
}
import xyz.kd5ujc.scarab.ledger.{LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, LeiosNotification, Settled}
import xyz.kd5ujc.scarab.node.leiosfetch.{
  FetchFacts,
  FetchKernelSuite,
  KernelFault,
  MemoryLeiosWriter
}
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.{forged, forgedBlock, hold}
import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** What the node takes in of an accepted announcement, and of an endorser block it forged, before
  * anything else learns of either, over the node's own handlers and threads: an announcement is
  * accepted, and relayed, once its place in the fetch's queue is taken and not before
  * (`submitWork`, `onForgedLeiosEb`, `withLeiosFetchWorkers`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Kernel.hs:553-681`). The cases of `Ownership.hs` of its
  * `consensus-test`, over the fetch alone, are [[leiosfetch.FetchKernelSuite]]'s.
  */
class LeiosAdmissionSuite extends FailsOnUncaught:
  import FetchKernelSuite.{Announced, at, first, rb}
  import LeiosAdmissionSuite.*
  import MemoryLeiosWriter.Write

  /** A node whose writes land once `landing` lets them, and confirm what `confirming` leaves. */
  private def rig(
      landing: Write => IO[Unit] = _ => IO.unit,
      confirming: SortedSet[Int] => SortedSet[Int] = identity,
      capacities: WorkCapacities = WorkCapacities.default,
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      txCache: Option[LeiosTxCache[IO]] = None
  ): IO[Rig] =
    for
      writer <- MemoryLeiosWriter.create(landing = landing, confirming = confirming)
      acquisitions <- LeiosAcquisitions.create[IO]
      acquired <- acquisitions.subscribed
      node <- LeiosFetchRig
        .node(
          writer,
          acquisitions,
          slotOnset = slotOnset,
          capacities = capacities,
          txCache = txCache.fold(LeiosTxCache.create[IO])(IO.pure)
        )
    yield Rig(node, writer, acquired)

  private val one: WorkCapacity = WorkCapacity.from(1).getOrElse(fail("not a capacity"))

  private def forge(r: Rig, a: Announced): IO[Unit] = LeiosFetchRig.forge(r.node, a.header, forged)

  private def seen(r: Rig, a: Announced): IO[Boolean] =
    r.node.hasAnnouncement(a.point.slot, rb(a.branch))

  /** The announcement from a peer, processed as its client does. */
  private def heard(r: Rig, a: Announced): IO[Either[PeerError, Unit]] =
    Handle
      .allow[PeerError](
        LeiosChainSync
          .processCentrally(r.node.shared, r.node.central)(
            LeiosNotifyRelaySuite.never,
            a.header,
            None,
            BigInt(0)
          )
          .map(_.asRight[PeerError])
      )
      .rescue(e => IO.pure(e.asLeft))

  test("a node that stops while the forge waits for room lets it go on, and writes what it queued")(
    Settled(settle =>
      for
        gate <- hold
        r <- rig(landing = _ => gate.pass)
        started <- LeiosFetchRig.running(r.node, None).allocated
        (_, release) = started
        queued = (0 to 3).toVector.map(at)
        _ <- queued.traverse_(forge(r, _))
        // a forge stopped while it waits leaves nothing behind
        stopped <- begun(settle)(forge(r, at(4)))
        _ <- stopped.fiber.cancel
        fifth <- begun(settle)(forge(r, at(4)))
        waiting <- fifth.result
        stopping <- begun(settle)(release)
        ended <- fifth.result
        accepted <- seen(r, at(4))
        // what a peer announces now ends its client, and is not accepted
        late <- heard(r, at(9))
        lateAccepted <- seen(r, at(9))
        before <- stopping.result
        _ <- gate.release *> settle
        after <- stopping.result
        writes <- r.writer.writes
        claims <- r.node.shared.facts.facts.map(_.localForges)
      yield
        assertEquals(waiting, None, "the forge goes on with four endorser blocks unsettled")
        assertEquals(ended, Some(()))
        assertEquals(accepted, false)
        assertEquals(late, Left(PeerError.LeiosAnnouncementUnadmitted(at(9).header.header.point)))
        assertEquals(lateAccepted, false)
        assertEquals(before, None)
        assertEquals(after, Some(()))
        assertEquals(writes, queued.map(a => Write.Body(a.point)))
        assert(claims.isEmpty, clue(claims))
    )
  )

  // "Announcement novelty does not gate the payload" (`Kernel.hs:601` at ee9649b0)
  test("an endorser block whose announcement a peer relayed first is written all the same")(
    Settled(settle =>
      rig().flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              _ <- heard(r, first) *> settle *> forge(r, first) *> settle
              writes <- r.writer.writes
              acquired <- r.acquired.tryTakeN(None)
            yield
              assertEquals(writes, Vector(Write.Body(first.point)))
              assertEquals(acquired.size, 2)
          )
      )
    )
  )

  /** Whether a forged endorser block given again is new work, the first no longer remembered. */
  private def forgedAgain(r: Rig, a: Announced): IO[Boolean] =
    given Raise[IO, WorkClosed.type] = LeiosFetchRig.failing
    r.node.shared.facts.forged
      .submit(a.point, FetchFacts.ForgedWork(forged, WorkAdmission.Completed()))
      .map(_.newlyOwned)

  // `sharedPruner` (`Ownership.hs:1331-1365` at ee9649b0)
  test("the node's pruning retires announcements, body references and completed forge work")(
    Settled(settle =>
      for
        cache <- LeiosTxCache.create[IO]
        r <- rig(txCache = Some(cache))
        refs = forgedBlock.refs
        held = (
          seen(r, first),
          cache.classifyTxs(first.point, refs),
          r.node.shared.outstanding.read.map(_.ebState.contains(first.point)),
          forgedAgain(r, first)
        ).tupled
        both <- LeiosFetchRig
          .running(r.node, None)
          .surround(
            (forge(r, first) *> settle *> held)
              .product(r.node.prunedToImmTip(Word64.clamped(first.point.slot.toBigInt + 1)) *> held)
          )
        (before, after) = both
      yield
        assertEquals(
          before,
          (true, ArrivalBytes.extra(forgedBlock.closure), true, false)
        )
        assertEquals(after, (false, ArrivalBytes.evicted(forgedBlock.closure), false, true))
    )
  )

  test("a write of the node's own that fails its fetch stops the node, with its cause")(
    Settled(settle =>
      for
        r <- rig(confirming = _ => SortedSet(0))
        told <- IO.ref(Vector.empty[KernelFault])
        before <- r.node
          .kernel[Unit](
            IO.none,
            IO.pure(LeiosFetchRig.unbounded),
            Stream.empty,
            IO.never,
            fault => told.update(_ :+ fault)
          )
          .surround(settle *> told.get <* forge(r, first) <* settle)
        after <- told.get
      yield
        assertEquals(before, Vector.empty)
        assertEquals(
          after,
          Vector(
            KernelFault.Storage(LeiosStoreError.ForgedWriteIncomplete(first.point, 2, 1))
          )
        )
    )
  )

  /** What came of the recorded header's announcement, which `announce` handed to the node while its
    * queue of announcements was full, once `meanwhile` had happened and the clock had moved on by
    * `by`, every slot having begun at `onset`: the wait seen before that, then whether it was
    * accepted, whether it was relayed, and whether the fetch tracks its endorser block.
    */
  private def delayed(
      announce: (Rig, LeiosNotifyView[IO]) => IO[Unit],
      by: FiniteDuration,
      onset: BigInt = LeiosAdmissionSuite.began
  )(
      meanwhile: Rig => IO[Unit]
  ): IO[Delayed] =
    Deferred[IO, Unit].flatMap { moved =>
      val program =
        for
          // room for one announcement
          r <- rig(
            capacities = WorkCapacities.default.copy(metadata = one),
            slotOnset = _ => IO.pure(onset)
          )
          after <- r.node.notifier
            .flatMap(replies =>
              for
                _ <- replies.requested
                _ <- r.node.shared.kernel.admitAnnouncement(rb(0), at(0).toFocus)
                ended <- IO.ref(false)
                running <- (announce(r, BegunAt(onset)) *> ended.set(true)).start
                _ <- moved.get
                waited <- ended.get.map(!_)
                _ <- meanwhile(r)
                _ <- LeiosFetchRig.running(r.node, None).surround(running.joinWithNever)
                accepted <- r.node.central.get.map(
                  _.selfPeer.live.contains(recorded.fields.election)
                )
                relayed <- replies.poll.map(_.isDefined)
                tracked <- r.node.shared.outstanding.read
                  .map(_.ebState.contains(recorded.fields.point))
              yield Delayed(waited, accepted, relayed, tracked)
            )
        yield after
      for
        control <- TestControl.execute(program)
        _ <- control.advance(Start)
        // until the announcement waits for its place, and nothing else can run
        _ <- control.tick
        _ <- control.advanceAndTick(by)
        _ <- moved.complete(())
        _ <- control.tick
        ended <- control.results
      yield ended match
        case Some(Outcome.Succeeded(result)) => result
        case other                           => fail(s"the announcement did not end: $other")
    }

  private def peerless(run: Raise[IO, PeerError] ?=> IO[Unit]): IO[Unit] =
    Handle.allow[PeerError](run).rescue(e => IO.raiseError(new AssertionError(e.toString)))

  /** A way an announcement comes to the node, through the handler the node runs. */
  private final case class Arrival(from: String)(
      val announce: (Rig, LeiosNotifyView[IO]) => IO[Unit]
  )

  private val arrivals: List[Arrival] = List(
    Arrival("ChainSync")((r, _) =>
      peerless(
        r.node.chainSync(id).rolledForwardLeios(LeiosFetchRig.header, beforeLeios)
      )
    ),
    Arrival("LeiosNotify")((r, view) =>
      (
        LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true)),
        IO.ref(LeiosNotifyPeerState.empty)
      ).flatMapN((votes, state) =>
        peerless(
          r.node
            .notifyHandling(
              id,
              LeiosNotifyContext[IO](
                votes,
                view,
                SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
                _ => IO.unit,
                AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
              ),
              state
            )
            .handle(
              LeiosNotification.Announcement(
                HfcHeader
                  .encode(HfcHeader.Dijkstra(LeiosFetchRig.header.raw))
                  .fold(e => fail(e.toString), identity)
              )
            )
        )
      )
    ),
    Arrival("the node's forge")((r, _) => LeiosFetchRig.forge(r.node, recorded, forged))
  )

  arrivals.foreach { arrival =>
    import arrival.{announce, from}

    // `onValidAnnouncement` reads the pruning frontier as it accepts
    // (`Leios/AnnounceState.hs:116-119` at ee9649b0)
    test(s"an announcement from $from whose election is pruned as it waits is not accepted") {
      delayed(announce, 1.second)(r =>
        r.node.prunedToImmTip(Word64.clamped(recorded.header.slot + 1))
      ).map(
        assertEquals(
          _,
          Delayed(waited = true, accepted = false, relayed = false, tracked = false)
        )
      )
    }

    // `announcementAge` is validation's, and the log refuses what it was pruned past, not what is
    // past its time (`Leios/AnnounceState.hs:126-130`, `Leios/NotifyLog.hs:129-138` at ee9649b0)
    test(s"an announcement from $from is relayed by its age as it was validated, unless pruned") {
      val until = LeiosAnnouncementAgeLimits.Default.relayedUntil(began)
      def pruned(at: BigInt)(r: Rig): IO[Unit] = LeiosNotifyRelay.pruned(r.node.relayed, at)
      (
        delayed(announce, 300.seconds + 1.milli)(_ => IO.unit),
        delayed(announce, 300.seconds + 1.milli)(pruned(until)),
        delayed(announce, 300.seconds + 1.milli)(pruned(until + 1))
      ).mapN { (waitedPast, prunedAt, prunedPast) =>
        val relayed = Delayed(waited = true, accepted = true, relayed = true, tracked = true)
        assertEquals(waitedPast, relayed)
        assertEquals(prunedAt, relayed)
        assertEquals(prunedPast, relayed.copy(relayed = false))
      }
    }

    test(s"an announcement from $from too old as it was validated is accepted, not relayed") {
      // nothing was pruned, so that its age alone decides
      val oldest = began - LeiosAnnouncementAgeLimits.Default.relayedUntil(BigInt(0))
      (
        delayed(announce, 1.milli, oldest)(_ => IO.unit),
        delayed(announce, 1.milli, oldest - 1000)(_ => IO.unit)
      ).mapN { (atBound, past) =>
        val relayed = Delayed(waited = true, accepted = true, relayed = true, tracked = true)
        assertEquals(atBound, relayed)
        assertEquals(past, relayed.copy(relayed = false))
      }
    }
  }

object LeiosAdmissionSuite:
  /** When an announcement comes, on the simulated clock, and in picoseconds since the Unix epoch.
    */
  private val Start: FiniteDuration = 1000.seconds
  private val began: BigInt = BigInt(Start.toNanos) * 1000

  /** What came of an announcement that waited for its place. */
  final case class Delayed(
      waited: Boolean,
      accepted: Boolean,
      relayed: Boolean,
      tracked: Boolean
  )

  /** The registration the announcing peer's handlers run under. */
  private val id: LeiosPeerLifetimeId[LeiosPeer] =
    LeiosPeerLifetimeId(LeiosPeer(1L, None), 0L)

  /** The announcement of the testnet's recorded header. */
  lazy val recorded: AnnouncingHeader =
    AnnouncingHeader
      .of(LeiosFetchRig.header)
      .getOrElse(throw new AssertionError("the header announces nothing"))

  private lazy val setup: NodeSetup = RecordedLeiosSetup
    .fromConfigFile(java.nio.file.Path.of("fixtures", "leios", "testnet", "config", "config.json"))
    .fold(e => throw new AssertionError(e.message), identity)

  /** A predecessor of before Leios, whose successor claims nothing certified. */
  lazy val beforeLeios: NodeHeaderState =
    NodeHeaderState.Byron(
      PBftState.empty,
      ProtocolState.initial(Era.Conway, setup.identity.shelleyGenesis),
      None,
      None
    )

  /** An immutable tip at the origin, which finds every announcing header valid, its slot begun as
    * the clock starts.
    */
  object AtOrigin extends BegunAt(BigInt(0))

  /** An immutable tip that takes every header, every slot having begun at `onset`, in picoseconds
    * since the Unix epoch.
    */
  sealed class BegunAt(onset: BigInt) extends LeiosNotifyView[IO]:
    private val begun = HeaderRules.TimeForecast.Known(onset)
    def immutable: IO[LeiosImmutableTip] = IO.pure(new LeiosImmutableTip:
      val slot = None
      def onset(header: LeiosHeader) = begun
      def validate(header: LeiosHeader) =
        AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh))
      def slotOnset(at: Word64) = begun
      def election(at: Word64) = Right(VoteElection.OutsideHorizon))
    def election(imm: LeiosImmutableTip, at: Word64): IO[LeiosVoteElections.Read] =
      IO.pure(imm.election(at).map(_ => VoteElection.OutsideHorizon))
    def gate: Signal[IO, Boolean] = Signal.constant[IO, Boolean](true)

  final case class Rig(
      node: LeiosFetchNode[IO],
      writer: MemoryLeiosWriter,
      acquired: Queue[IO, LeiosAcquisition]
  )

  /** A fiber begun, and its result if it has one. */
  final case class Begun[A](fiber: cats.effect.FiberIO[Unit], result: IO[Option[A]])

  /** `action` on a fiber of its own, run as far as it gets: how it ended, if it did. */
  def begun[A](settle: IO[Unit])(action: IO[A]): IO[Begun[A]] =
    IO.ref(Option.empty[A])
      .flatMap(result =>
        action.flatMap(a => result.set(Some(a))).start.map(Begun(_, result.get)) <* settle
      )
