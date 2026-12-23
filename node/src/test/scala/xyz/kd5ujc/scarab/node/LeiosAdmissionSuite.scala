// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Outcome, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.Signal
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.state.{PBftState, ProtocolState}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  BytesSize,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosNotifyPeerState,
  LocalWrites,
  VersionWord16,
  VoteElection
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.ledger.{LeiosHeader, PeerError}
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, LeiosNotification, LeiosNotifyServer, Settled}
import xyz.kd5ujc.scarab.node.forge.{AnnouncedEb, ForgedLeiosEb}
import xyz.kd5ujc.scarab.node.leiosfetch.Admission
import xyz.kd5ujc.scarab.protocol.{Era, HfcHeader}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite

/** What the node takes in of an accepted announcement, and of an endorser block it forged, before
  * anything else learns of either: a place in a queue of the node's, of 128 announcements and of
  * four forged endorser blocks, each kept until its work is settled (`submitWork`,
  * `onForgedLeiosEb`, `withLeiosFetchWorkers`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Kernel.hs:553-681`). The cases are those of `Ownership.hs` of its
  * `consensus-test` that need no part of the new fetch policy, over the node's own fetch and a
  * store whose writes land when told to.
  */
class LeiosAdmissionSuite extends FailsOnUncaught:
  import LeiosAdmissionSuite.*
  import LeiosStoreSuite.slot
  import LeiosWriteReceiptsSuite.Scripted

  private lazy val eb: ForgedLeiosEb =
    ForgedLeiosEb.forge(
      BigInt(5),
      VersionWord16.toVersionWord16(Version.lit(12)),
      LeiosFetchRig.block.transactions.take(2).toNev.getOrElse(fail("no transactions"))
    )

  private def hash(n: Int): Bytes =
    Bytes.fromArray(BigInt(n).toByteArray.reverse.padTo(32, 0.toByte))

  /** The endorser block announced in slot `5 + n` by the header of hash `n`. */
  private def announcing(n: Int): AnnouncingHeader =
    AnnouncingHeader(
      LeiosFetchRig.header.copy(hash = hash(n)),
      AnnouncementFields(
        ElId(slot(5L + n), Bytes(Vector.fill(28)(5.toByte))),
        eb.point.hash,
        BytesSize.wrap(eb.body.encodedSize)
      )
    )

  private def rig: IO[Rig] =
    for
      store <- Scripted.create
      acquisitions <- LeiosAcquisitions.create[IO]
      acquired <- acquisitions.subscribed
      node <- LeiosFetchRig.node(store, acquisitions)
    yield Rig(node, store, acquired)

  private def forge(r: Rig, n: Int): IO[Unit] = LeiosFetchRig.forge(r.node, announcing(n), eb)

  private def rbHash(n: Int): RbHash =
    RbHash.fromBytes(hash(n)).getOrElse(fail("not a hash of 32 bytes"))

  private def seen(r: Rig, n: Int): IO[Boolean] = r.node.hasAnnouncement(slot(5L + n), rbHash(n))

  /** The announcement of `n` from a peer, processed as its client does. */
  private def heard(r: Rig, n: Int): IO[Either[PeerError, Unit]] =
    Handle
      .allow[PeerError](
        LeiosChainSync
          .processCentrally(r.node.shared, r.node.central)(
            IO.pure(ShouldRelay.DoRelay),
            announcing(n),
            None,
            BigInt(0)
          )
          .map(_.asRight[PeerError])
      )
      .rescue(e => IO.pure(e.asLeft))

  /** A peer the node announces to, with room for every announcement. */
  private def downstream(r: Rig): Resource[IO, LeiosNotifyServer.Replies[IO]] =
    r.node.notifier(LeiosVotesSuite.noVotes).evalTap(_.requested.replicateA_(8))

  // `fullForgedAdmission` (`Ownership.hs:461-517` at ee9649b0)
  test("full forged admission rolls back acceptance, metadata and forge claims")(
    Settled(settle =>
      rig.flatMap(r =>
        (LeiosFetchRig.running(r.node, None) *> downstream(r)).use(replies =>
          for
            _ <- (0 to 3).toVector.traverse_(forge(r, _))
            _ <- settle
            told <- replies.poll.replicateA(4)
            fifth <- begun(settle)(forge(r, 4))
            waiting <- fifth.result
            accepted <- seen(r, 4)
            recorded <- r.node.shared.announcements.get
            claims <- r.node.shared.receipts.writes
            fetching <- r.node.shared.outstanding.get
            relayed <- replies.poll
            // what waits holds neither cell: the node goes on with another announcement
            other <- heard(r, 9)
            _ <- r.store.land *> settle
            ended <- fifth.result
            acceptedThen <- seen(r, 4)
            _ <- (r.store.land *> settle).replicateA_(5)
            acquired <- r.acquired.tryTakeN(None)
            written <- r.store.written.get
          yield
            assertEquals(told.count(_.isDefined), 4)
            assertEquals(waiting, None, "the forge goes on with four endorser blocks unsettled")
            assertEquals(accepted, false)
            assertEquals(recorded.isAccepted(rbHash(4)), false)
            assert(!claims.forging.contains(point(4)), clue(claims))
            // the other four took their elections' focus, so their worker has done all it could
            assertEquals(
              (0 to 4).toVector
                .map(n => fetching.elFocus.contains(announcing(n).fields.election)),
              Vector(true, true, true, true, false)
            )
            assertEquals(relayed, None)
            assertEquals(other, Right(()))
            assertEquals(ended, Some(()))
            assertEquals(acceptedThen, true)
            assertEquals(written, 5)
            assertEquals(acquired.size, 10, "each body and closure, once")
        )
      )
    )
  )

  // `fullAdmission` (`Ownership.hs:435-459` at ee9649b0), at the queue's own capacity
  test("full metadata admission rolls back global acceptance")(
    Settled(settle =>
      rig.flatMap(r =>
        downstream(r).use(replies =>
          for
            _ <- (0 until 128).toVector.traverse_(heard(r, _))
            _ <- replies.poll.replicateA_(8) *> replies.requested
            next <- begun(settle)(heard(r, 128))
            waiting <- next.result
            before <- seen(r, 128)
            relayed <- replies.poll
            after <- LeiosFetchRig
              .running(r.node, None)
              .surround(settle *> (next.result, seen(r, 128)).tupled)
          yield
            assertEquals(waiting, None)
            assertEquals(before, false)
            assertEquals(relayed, None)
            assertEquals(after, (Some(Right(())), true))
        )
      )
    )
  )

  test("a forge stopped while it waits for room leaves nothing behind")(
    Settled(settle =>
      rig.flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              _ <- (0 to 3).toVector.traverse_(forge(r, _))
              fifth <- begun(settle)(forge(r, 4))
              _ <- fifth.fiber.cancel
              _ <- (r.store.land *> settle).replicateA_(4)
              accepted <- seen(r, 4)
              written <- r.store.written.get
              writes <- r.node.shared.receipts.writes
              // the same endorser block is then taken in as any other
              _ <- forge(r, 4) *> settle
              later <- r.store.written.get
              _ <- r.store.land
            yield
              assertEquals(accepted, false)
              assertEquals(written, 4)
              assertEquals(writes, LocalWrites.none)
              assertEquals(later, 5)
          )
      )
    )
  )

  test("a node that stops while the forge waits for room lets it go on, and writes what it queued")(
    Settled(settle =>
      for
        r <- rig
        node <- LeiosFetchRig.running(r.node, None).allocated
        (_, release) = node
        _ <- (0 to 3).toVector.traverse_(forge(r, _))
        fifth <- begun(settle)(forge(r, 4))
        waiting <- fifth.result
        stopping <- begun(settle)(release)
        ended <- fifth.result
        accepted <- seen(r, 4)
        // what a peer announces now ends its client, and is not accepted
        late <- heard(r, 9)
        lateAccepted <- seen(r, 9)
        before <- stopping.result
        _ <- (r.store.land *> settle).replicateA_(4)
        after <- stopping.result
        written <- r.store.written.get
        writes <- r.node.shared.receipts.writes
      yield
        assertEquals(waiting, None)
        assertEquals(ended, Some(()))
        assertEquals(accepted, false)
        assertEquals(
          late,
          Left(PeerError.LeiosAnnouncementUnadmitted(announcing(9).header.point))
        )
        assertEquals(lateAccepted, false)
        assertEquals(before, None)
        assertEquals(after, Some(()))
        assertEquals(written, 4)
        assertEquals(writes, LocalWrites.none)
    )
  )

  // `forgeJoin` and `sharedPruner` (`Ownership.hs` there)
  test("forges of one endorser block share its write, and both announcements are accepted")(
    Settled(settle =>
      rig.flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              _ <- forge(r, 1) *> LeiosFetchRig.forge(r.node, rival(1), eb) *> settle
              accepted <- (seen(r, 1), rivalSeen(r, 1)).tupled
              once <- r.store.written.get
              _ <- r.store.land *> settle
              // written already: neither claimed nor written again
              _ <- forge(r, 1) *> settle
              again <- r.store.written.get
              writes <- r.node.shared.receipts.writes
              acquired <- r.acquired.tryTakeN(None)
              // until the immutable tip passes it
              _ <- LeiosFetchKernel.pruned(r.node.shared, r.node.central, slot(7))
              admitted <- r.node.shared.receipts.admitForged(
                LeiosAnnouncementToFocus(announcing(1).fields, None),
                AnnouncedEb(announcing(1), eb),
                pruned = false
              )
              claimed <- r.node.shared.receipts.writes
              _ <- settle *> r.store.land
            yield
              assertEquals(accepted, (true, true))
              assertEquals(once, 1)
              assertEquals(again, 1)
              assertEquals(writes, LocalWrites.none)
              assertEquals(acquired.size, 2)
              assertEquals(admitted, Admission.Admitted())
              assert(claimed.forging.contains(point(1)), clue(claimed))
          )
      )
    )
  )

  // `earlyDrain` and `peerDeath` (`Ownership.hs` there)
  test("what is admitted before the workers run is theirs once they do, and drains at a stop")(
    Settled(settle =>
      for
        r <- rig
        _ <- begun(settle)(forge(r, 0) *> forge(r, 1))
        peer <- begun(settle)(heard(r, 2) *> IO.never[Unit])
        _ <- peer.fiber.cancel
        claims <- r.node.shared.receipts.writes
        before <- r.store.written.get
        stopped <- begun(settle)(LeiosFetchRig.running(r.node, None).use_)
        _ <- (r.store.land *> settle).replicateA_(2)
        ended <- stopped.result
        acquired <- r.acquired.tryTakeN(None)
        state <- r.node.shared.outstanding.get
      yield
        assertEquals(claims.forging.toVector, Vector(point(0), point(1)))
        assertEquals(before, 0)
        assertEquals(ended, Some(()))
        assertEquals(acquired.size, 4)
        assert(state.ebState.contains(point(2)), "the announcement of the peer that left")
    )
  )

  // `failedStartup` (`Ownership.hs` there)
  test("a node that fails as it starts gives up the claims of its forge")(
    Settled(settle =>
      for
        r <- rig
        _ <- forge(r, 0)
        ended <- LeiosFetchRig
          .running(r.node, None)
          .surround(IO.raiseError[Unit](Startup))
          .attempt
        _ <- settle
        writes <- r.node.shared.receipts.writes
      yield
        assertEquals(ended, Left(Startup))
        assertEquals(writes, LocalWrites.none)
    )
  )

  // `retiredBeforeActivation` (`Ownership.hs` there)
  test("an endorser block the immutable tip passed before its turn is not written")(
    Settled(settle =>
      for
        r <- rig
        _ <- forge(r, 0)
        _ <- LeiosFetchKernel.pruned(r.node.shared, r.node.central, slot(7))
        // one forged that late is not queued, though its announcement is taken in
        _ <- forge(r, 1)
        late <- seen(r, 1)
        claims <- r.node.shared.receipts.writes
        _ <- LeiosFetchRig.running(r.node, None).surround(settle)
        written <- r.store.written.get
        state <- r.node.shared.outstanding.get
        writes <- r.node.shared.receipts.writes
      yield
        assertEquals(late, false, "an announcement of an election already pruned is not new")
        assertEquals(claims.forging.toVector, Vector(point(0)))
        assertEquals(written, 0)
        assert(!state.ebState.contains(point(0)), clue(state.ebState))
        assertEquals(writes, LocalWrites.none)
    )
  )

  test("what is admitted is acted on only once its announcement is accepted and relayed")(
    Settled(settle =>
      rig.flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              held <- r.node.central.evalModify(st =>
                r.node.shared.receipts.admitForged(
                  LeiosAnnouncementToFocus(announcing(0).fields, None),
                  AnnouncedEb(announcing(0), eb),
                  pruned = false
                ) *> settle *> (
                  r.store.written.get,
                  r.node.shared.outstanding.get.map(_.ebState.contains(point(0)))
                ).tupled.tupleLeft(st)
              )
              _ <- settle
              after <- r.store.written.get
              _ <- r.store.land
            yield
              assertEquals(held, (0, false))
              assertEquals(after, 1)
          )
      )
    )
  )

  test("an endorser block is written once its announcement is registered, not before")(
    Settled(settle =>
      rig.flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              // registering it needs the fetch logic's state
              held <- r.node.shared.outstanding.evalModify(o =>
                r.node.shared.receipts.admitForged(
                  LeiosAnnouncementToFocus(announcing(0).fields, None),
                  AnnouncedEb(announcing(0), eb),
                  pruned = false
                ) *> settle *> r.store.written.get.tupleLeft(o)
              )
              _ <- settle
              after <- r.store.written.get
              _ <- r.store.land
            yield
              assertEquals(held, 0)
              assertEquals(after, 1)
          )
      )
    )
  )

  // "Announcement novelty does not gate the payload" (`Kernel.hs:601` at ee9649b0)
  test("an endorser block whose announcement a peer relayed first is written all the same")(
    Settled(settle =>
      rig.flatMap(r =>
        LeiosFetchRig
          .running(r.node, None)
          .surround(
            for
              _ <- heard(r, 0) *> settle *> forge(r, 0) *> settle
              written <- r.store.written.get
              _ <- r.store.land *> settle
              acquired <- r.acquired.tryTakeN(None)
            yield
              assertEquals(written, 1)
              assertEquals(acquired.size, 2)
          )
      )
    )
  )

  /** What came of the recorded header's announcement, which `announce` handed to the node while its
    * queue of announcements was full, once `meanwhile` had happened and the clock had moved on by
    * `by`: the wait seen before that, then whether it was accepted, whether it was relayed, and how
    * many announcements it left queued.
    */
  private def delayed(announce: Rig => IO[Unit], by: FiniteDuration)(
      meanwhile: Rig => IO[Unit]
  ): IO[Delayed] =
    Deferred[IO, Unit].flatMap { moved =>
      val program =
        for
          store <- Scripted.create
          acquisitions <- LeiosAcquisitions.create[IO]
          acquired <- acquisitions.subscribed
          // every slot begins as the clock starts
          node <- LeiosFetchRig.node(store, acquisitions, slotOnset = _ => IO.pure(BigInt(0)))
          r = Rig(node, store, acquired)
          after <- r.node
            .notifier(LeiosVotesSuite.noVotes)
            .use(replies =>
              for
                _ <- replies.requested
                _ <- (0 until 128).toVector.traverse_(n =>
                  r.node.shared.receipts.admitAnnouncement(
                    hash(n),
                    LeiosAnnouncementToFocus(announcing(n).fields, None)
                  )
                )
                ended <- IO.ref(false)
                running <- (announce(r) *> ended.set(true)).start
                _ <- moved.get
                waited <- ended.get.map(!_)
                _ <- meanwhile(r)
                _ <- LeiosFetchRig.focused(r.node.shared)
                _ <- running.joinWithNever
                accepted <- r.node.central.get.map(
                  _.selfPeer.live.contains(recorded.fields.election)
                )
                relayed <- replies.poll.map(_.isDefined)
                left <- r.node.shared.receipts.takenAnnouncements
              yield Delayed(waited, accepted, relayed, left.size)
            )
        yield after
      for
        control <- TestControl.execute(program)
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

  /** A way an announcement comes to the node, through the handler the node runs, and how many of an
    * election pruned already it queues: the forge's is queued whether it is new or not
    * (`Kernel.hs:621-627` at ee9649b0).
    */
  private final case class Arrival(from: String, queuedOncePruned: Int)(
      val announce: Rig => IO[Unit]
  )

  private val arrivals: List[Arrival] = List(
    Arrival("ChainSync", 0)(r =>
      LeiosPeerVars
        .create[IO](IsBigLedgerPeer.NotBigLedgerPeer)
        .flatMap(vars =>
          peerless(r.node.chainSync(vars).rolledForwardLeios(LeiosFetchRig.header, beforeLeios))
        )
    ),
    Arrival("LeiosNotify", 0)(r =>
      (
        LeiosVotes.create[IO](IO.pure(Right(None)), IO.pure(_ => true)),
        LeiosPeerVars.create[IO](IsBigLedgerPeer.NotBigLedgerPeer),
        IO.ref(LeiosNotifyPeerState.empty)
      ).flatMapN((votes, vars, state) =>
        peerless(
          r.node
            .notifyHandling(
              1L,
              vars,
              LeiosNotifyContext[IO](
                votes,
                AtOrigin,
                SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
                _ => IO.unit,
                AnnouncedHeaders(BigInt(21600))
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
    Arrival("the node's forge", 1)(r => LeiosFetchRig.forge(r.node, recorded, eb))
  )

  arrivals.foreach { arrival =>
    import arrival.{announce, from}

    // `onValidAnnouncement` reads the pruning frontier as it accepts
    // (`Leios/AnnounceState.hs:116-119` at ee9649b0)
    test(s"an announcement from $from whose election is pruned as it waits is not accepted") {
      delayed(announce, 1.second)(r =>
        LeiosFetchKernel.pruned(
          r.node.shared,
          r.node.central,
          Word64.clamped(recorded.header.slot + 1)
        )
      ).map(
        assertEquals(
          _,
          Delayed(waited = true, accepted = false, relayed = false, arrival.queuedOncePruned)
        )
      )
    }

    // the log's expiry (`Leios/AnnounceState.hs:125-130`, `Leios/NotifyLog.hs:129-138` at ee9649b0)
    test(s"an announcement from $from is relayed by its age once it has waited, not before") {
      (
        delayed(announce, 300.seconds)(_ => IO.unit),
        // the simulated wall clock counts whole milliseconds
        delayed(announce, 300.seconds + 1.milli)(_ => IO.unit)
      ).mapN { (atBound, past) =>
        assertEquals(atBound, Delayed(waited = true, accepted = true, relayed = true, 1))
        assertEquals(past, Delayed(waited = true, accepted = true, relayed = false, 1))
      }
    }
  }

  private def point(n: Int) = announcing(n).fields.point

  /** Another header of the election of `announcing(n)` , of the same endorser block. */
  private def rival(n: Int): AnnouncingHeader =
    announcing(n).copy(header = LeiosFetchRig.header.copy(hash = hash(100 + n)))

  private def rivalSeen(r: Rig, n: Int): IO[Boolean] =
    r.node.hasAnnouncement(slot(5L + n), rbHash(100 + n))

object LeiosAdmissionSuite:
  export LeiosWriteReceiptsSuite.Begun

  /** What came of an announcement that waited for its place. */
  final case class Delayed(waited: Boolean, accepted: Boolean, relayed: Boolean, queued: Int)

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
  object AtOrigin extends LeiosNotifyView[IO]:
    def immutable: IO[LeiosImmutableTip] = IO.pure(new LeiosImmutableTip:
      val slot = None
      def onset(header: LeiosHeader) = HeaderRules.TimeForecast.Known(BigInt(0))
      def validate(header: LeiosHeader) =
        AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh))
      def slotOnset(at: Word64) = HeaderRules.TimeForecast.Known(BigInt(0))
      def election(at: Word64) = Right(VoteElection.OutsideHorizon))
    def election(imm: LeiosImmutableTip, at: Word64): IO[LeiosVoteElections.Read] =
      IO.pure(imm.election(at).map(_ => VoteElection.OutsideHorizon))
    def gate: Signal[IO, Boolean] = Signal.constant[IO, Boolean](true)

  case object Startup extends RuntimeException("the node fails as it starts")

  final case class Rig(
      node: LeiosFetchNode[IO],
      store: LeiosWriteReceiptsSuite.Scripted,
      acquired: Queue[IO, LeiosAcquisition]
  )

  /** `action` on a fiber of its own, run as far as it gets: how it ended, if it did. */
  def begun[A](settle: IO[Unit])(action: IO[A]): IO[Begun[A]] =
    IO.ref(Option.empty[A])
      .flatMap(result =>
        action.flatMap(a => result.set(Some(a))).start.map(Begun(_, result.get)) <* settle
      )
