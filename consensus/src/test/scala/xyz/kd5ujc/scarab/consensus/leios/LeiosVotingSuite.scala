// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.{EitherT, NonEmptyVector, State}
import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, StateGen}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.Praos2Defect
import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The decisions of Leios voting and certifying (ouroboros-consensus 2416493b): `goVote`
  * (`LeiosVoting.hs:309-419`) in the order of its checks, `tipAnnouncerFor`, the seats of the
  * node's keys, the vote timing and `decideLeiosCertify` (`NodeKernel/Forge.hs:324-396`) at its
  * boundaries.
  */
class LeiosVotingSuite extends ScalaCheckSuite:
  override def scalaCheckTestParameters: org.scalacheck.Test.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(10)

  /** What the program did and what is left of the clock's readings: the closure checks begun, the
    * votes added, how often the tip's announcing block was read, and the transactions a check went
    * on to.
    */
  final case class World(
      clock: List[FiniteDuration],
      validated: Int,
      added: Vector[Vote],
      tipReads: Int = 0,
      applied: Int = 0,
      accepted: Vector[AcceptedVote[TipCommittee]] = Vector.empty
  )
  type S[A] = State[World, A]
  type F[A] = EitherT[S, LeiosVotingDefect, A]

  private lazy val keys = Vector.tabulate(4)(i => key(700 + i))
  // our keys: the first three; the fourth is a stranger's, seated, and the third holds no seat
  private lazy val voting = keys.take(3).map(k => right(VotingKey.of(k._1)))

  /** Four seats: the first two keys, a stranger's, and the first key again. */
  private lazy val tip = TipCommittee(
    right(
      Committee.honoured(
        Vector(
          Seat(Weight(Rational(1, 4)), Some(keys(0)._2)),
          Seat(Weight(Rational(1, 4)), Some(keys(1)._2)),
          Seat(Weight(Rational(1, 4)), Some(keys(3)._2)),
          Seat(Weight(Rational(1, 4)), Some(keys(0)._2))
        )
      )
    ),
    Weight(Rational(3, 4))
  )

  private def seat(i: Int): SeatId = right(SeatId.fromInt(i))
  private val announcing: RbHash = rbHash(3)
  private val ebHash: EbHash = EbHash.fromBytes(rbHash(4).bytes)
  private val slot = 100L
  private val point = EbPoint(Word64.fromUnsigned(slot), ebHash)

  /** A Praos2 state whose last header, at `slot`, announced `ebHash`, or announced nothing. */
  private def chainDep(announces: Boolean): ChainDepState =
    val fixed = org.scalacheck.rng.Seed(54L)
    val praos = StateGen.praosState
      .pureApply(Gen.Parameters.default, fixed)
      .copy(lastSlot = WithOrigin.At(SlotNo.fromUnsigned(slot)))
    val announced = StateGen.announcedBy.pureApply(Gen.Parameters.default, fixed)
    ChainDepState.Praos2(
      Praos2.State(
        praos,
        Option.when(announces)(
          announced.copy(announcement = announced.announcement.copy(hash = ebHash))
        )
      )
    )

  /** The election of the endorser block's slot: the four seats, in a window. */
  private val election = VoterElection(tip, VoteWindow(BigInt(1), BigInt(2)))

  /** The node with the selection `view`, the block's election `electionOf` as the immutable tip
    * forecasts it, whose closure check of `txs` transactions asks whether to go on before each and
    * ends with `verdict` unless told to stop, whose vote state answers `answer`, and whose tip's
    * announcing block is `tipAt` of the number of reads before.
    */
  private def env(
      view: Option[SelectionView[Unit]],
      verdict: EbClosureVerdict[String, Int],
      answer: Vote => AddVoteResult,
      txs: Int = 0,
      tipAt: Int => Option[RbHash] = _ => Some(announcing),
      electionOf: Option[VoterElection] = Some(election)
  ): LeiosVotingEnv[F, Unit, String, Int] = new LeiosVotingEnv[F, Unit, String, Int]:
    def now: F[FiniteDuration] = EitherT.liftF(State[World, FiniteDuration] { w =>
      (w.copy(clock = w.clock.drop(1)), w.clock.headOption.getOrElse(Duration.Zero))
    })
    def selection: F[Option[SelectionView[Unit]]] = EitherT.pure[S, LeiosVotingDefect](view)
    def election(slot: Word64): F[Option[VoterElection]] =
      EitherT.pure[S, LeiosVotingDefect](electionOf.filter(_ => slot == point.slot))
    def announcedBy(p: EbPoint): F[Option[RbHash]] =
      EitherT.liftF(State[World, Option[RbHash]] { w =>
        (w.copy(tipReads = w.tipReads + 1), Option.when(p == point)(tipAt(w.tipReads)).flatten)
      })
    def validateClosure(
        p: EbPoint,
        ledger: Unit,
        whetherContinue: F[WhetherContinue]
    ): F[EbClosureVerdict[String, Int]] =
      val begun: F[Unit] =
        EitherT.liftF(State.modify[World](w => w.copy(validated = w.validated + 1)))
      val went: F[Unit] = EitherT.liftF(State.modify[World](w => w.copy(applied = w.applied + 1)))
      begun *> cats.Monad[F].tailRecM(0) { i =>
        if i == txs then cats.Monad[F].pure(Right(verdict))
        else
          whetherContinue.flatMap {
            case WhetherContinue.StopValidating =>
              cats.Monad[F].pure(Right(EbClosureVerdict.Stopped))
            case WhetherContinue.ContinueValidating => went.as(Left(i + 1))
          }
      }
    def addVote(vote: AcceptedVote[TipCommittee]): F[AddVoteResult] =
      EitherT.liftF(
        State[World, AddVoteResult](w =>
          (w.copy(added = w.added :+ vote.vote, accepted = w.accepted :+ vote), answer(vote.vote))
        )
      )

  private val added: Vote => AddVoteResult = _ =>
    AddVoteResult.Added(VoteTally(Weight.zero, Weight.zero, Weight.zero), None)

  private def view(announces: Boolean = true, tipHash: Option[RbHash] = Some(announcing)) =
    Some(SelectionView(chainDep(announces), tipHash, ()))

  private def run(
      e: LeiosVotingEnv[F, Unit, String, Int],
      clock: List[FiniteDuration],
      keys: Vector[VotingKey] = voting
  ) =
    LeiosVoting
      .vote[F, Unit, String, Int](e, keys, point, 10.seconds)
      .value
      .run(World(clock, 0, Vector.empty))
      .value

  test("each seat a key holds gets one vote, the key's smallest seat, a stranger's seat none") {
    val (world, result) =
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(1.second, 2.seconds))
    val votes = result.map(_.map(_.map(_._1).toVector))
    assertEquals(
      votes.map(_.map(_.map(v => (v.voter, v.announcingRbHash)))),
      Right(
        Right(
          Vector((seat(0), announcing), (seat(1), announcing))
        )
      )
    )
    assertEquals(world.validated, 1)
    assertEquals(world.added.map(v => Vote.verify(tip.committee, v).isRight), Vector(true, true))
  }

  test("each vote is added with its election's slot, committee and window, not the selection's") {
    // `castVotes`'s `MkAcceptedVote` (ouroboros-consensus a65b396b
    // `Ouroboros/Consensus/Leios/Voting.hs:490-503`): the seats our keys hold in the election's
    // committee, as the immutable tip forecasts it (`seatedElection`, `:548-560`)
    val (world, result) =
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(1.second, 2.seconds))
    assert(result.exists(_.isRight), s"$result")
    assertEquals(
      world.accepted.map(a => (a.vote.voter, a.slot, a.committee, a.window)),
      Vector(
        (seat(0), point.slot, tip, election.window),
        (seat(1), point.slot, tip, election.window)
      )
    )
    // another election seats only the first key, once
    val other = TipCommittee(
      right(Committee.honoured(Vector(Seat(Weight(Rational(1, 1)), Some(keys(0)._2))))),
      Weight(Rational(3, 4))
    )
    val (seated, _) = run(
      env(
        view(),
        EbClosureVerdict.Valid(0, 0),
        added,
        electionOf = Some(VoterElection(other, election.window))
      ),
      List(1.second, 2.seconds)
    )
    assertEquals(seated.accepted.map(a => (a.vote.voter, a.committee)), Vector((seat(0), other)))
  }

  test("the deadline is checked first and is strict: at it a vote is cast, after it none") {
    val (atWorld, at) =
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(10.seconds, 10.seconds))
    assert(at.exists(_.isRight))
    assertEquals(atWorld.added.size, 2)
    val (late, after) =
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(10.seconds + 1.milli))
    assertEquals(after, Right(Left(LeiosNotVotedReason.TooLate)))
    assertEquals(late.validated, 0)
  }

  test("a validation that ends after the deadline casts no vote") {
    val (world, result) =
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(9.seconds, 10.seconds + 1.milli))
    assertEquals(result, Right(Left(LeiosNotVotedReason.TooLate)))
    assertEquals((world.validated, world.added), (1, Vector.empty))
  }

  // ---- the vote round's re-checks (`whetherContinue`, `castVotes`, ouroboros-consensus a65b396b
  // `Ouroboros/Consensus/Leios/Voting.hs:396-402, 449-454, 484-486`) --------------------------------

  private val elsewhere: RbHash = rbHash(5)

  test("the check asks before each transaction and stops once the tip moves on: no vote") {
    // the first two asks find the announcing block the tip, the third another block, and so on
    val tipAt = (read: Int) => Some(if read < 2 then announcing else elsewhere)
    val (world, result) = run(
      env(view(), EbClosureVerdict.Valid(0, 0), added, txs = 5, tipAt = tipAt),
      List(1.second, 2.seconds, 3.seconds)
    )
    assertEquals(result, Right(Left(LeiosNotVotedReason.ChainTipDoesNotAnnounce)))
    // two transactions went on; the stop is read again for its reason
    assertEquals((world.validated, world.applied, world.tipReads), (1, 2, 4))
    assertEquals(world.added, Vector.empty)
  }

  test("the check stops once the window shuts during it: TooLate, no vote") {
    val (world, result) = run(
      env(view(), EbClosureVerdict.Valid(0, 0), added, txs = 5),
      List(1.second, 2.seconds, 10.seconds + 1.milli, 11.seconds)
    )
    assertEquals(result, Right(Left(LeiosNotVotedReason.TooLate)))
    assertEquals((world.validated, world.applied), (1, 1))
    assertEquals(world.added, Vector.empty)
  }

  test(
    "the tip moving on, or to another block announcing the same, once the check ends casts no vote"
  ) {
    Vector(None, Some(elsewhere)).foreach { tip =>
      val (world, result) = run(
        env(
          view(),
          EbClosureVerdict.Valid(0, 0),
          added,
          txs = 3,
          tipAt = r => if r < 3 then Some(announcing) else tip
        ),
        List.fill(4)(1.second)
      )
      assertEquals(result, Right(Left(LeiosNotVotedReason.ChainTipDoesNotAnnounce)))
      assertEquals((world.validated, world.applied, world.added), (1, 3, Vector.empty))
    }
  }

  test("an empty closure asks nothing, and its round is checked once more before the vote") {
    val (world, result) = run(
      env(view(), EbClosureVerdict.Valid(0, 0), added, tipAt = _ => Some(elsewhere)),
      List(1.second)
    )
    assertEquals(result, Right(Left(LeiosNotVotedReason.ChainTipDoesNotAnnounce)))
    assertEquals((world.validated, world.applied, world.tipReads), (1, 0, 1))
  }

  test("a round the tip made current again after a stop is validated again, then voted in") {
    // the second ask finds another tip, the next read (the stop's reason) the announcing block again
    val tipAt = (read: Int) => Some(if read == 1 then elsewhere else announcing)
    val (world, result) = run(
      env(view(), EbClosureVerdict.Valid(0, 0), added, txs = 3, tipAt = tipAt),
      List.fill(10)(1.second)
    )
    assert(result.exists(_.isRight), s"$result")
    // one transaction, then all three again
    assertEquals((world.validated, world.applied, world.added.size), (2, 4, 2))
  }

  test("an invalid closure is no vote, the round not read again after the check") {
    val (world, result) = run(
      env(view(), EbClosureVerdict.Invalid("spent"), added, txs = 2),
      List.fill(3)(1.second)
    )
    assertEquals(result, Right(Left(LeiosNotVotedReason.EbTxsInvalid("spent"))))
    assertEquals((world.applied, world.tipReads), (2, 2))
  }

  test("a selection whose tip does not announce the block, or none, casts no vote, unvalidated") {
    Vector(view(announces = false), view(tipHash = None), None).foreach { v =>
      val (world, result) = run(env(v, EbClosureVerdict.Valid(0, 0), added), List(1.second))
      assertEquals(result, Right(Left(LeiosNotVotedReason.ChainTipDoesNotAnnounce)))
      assertEquals(world.validated, 0)
    }
  }

  test("no Leios view of the election, or no seat of our keys, casts no vote, unvalidated") {
    Vector(
      run(env(view(), EbClosureVerdict.Valid(0, 0), added, electionOf = None), List(1.second)),
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(1.second), Vector(voting(2))),
      run(env(view(), EbClosureVerdict.Valid(0, 0), added), List(1.second), Vector.empty)
    ).foreach { (world, result) =>
      assertEquals(result, Right(Left(LeiosNotVotedReason.NotOnCommittee)))
      assertEquals(world.validated, 0)
    }
  }

  test("an invalid or unreadable closure casts no vote") {
    assertEquals(
      run(env(view(), EbClosureVerdict.Invalid("spent"), added), List(1.second))._2,
      Right(Left(LeiosNotVotedReason.EbTxsInvalid("spent")))
    )
    assertEquals(
      run(env(view(), EbClosureVerdict.Unreadable(7), added), List(1.second))._2,
      Right(Left(LeiosNotVotedReason.ClosureUnavailable(7)))
    )
  }

  test("votes all refused are VoteRejected; one accepted is a vote") {
    val refused: Vote => AddVoteResult = _ => AddVoteResult.AlreadyKnown
    run(env(view(), EbClosureVerdict.Valid(0, 0), refused), List(1.second, 2.seconds))._2 match
      case Right(Left(LeiosNotVotedReason.VoteRejected(answers))) =>
        assertEquals(answers.map(_._2).toVector, Vector.fill(2)(AddVoteResult.AlreadyKnown))
      case other => fail(s"not rejected: $other")
    val oneOf: Vote => AddVoteResult = v => if v.voter == seat(1) then added(v) else refused(v)
    assert(
      run(env(view(), EbClosureVerdict.Valid(0, 0), oneOf), List(1.second, 2.seconds))._2
        .exists(_.isRight)
    )
  }

  test("the vote timing of the parameters and the default of eras without them") {
    val timing = LeiosVoteTiming.of(1000, 4000)
    assertEquals(timing, LeiosVoteTiming(3.seconds, 4.seconds))
    assertEquals(timing, LeiosVoteTiming.default)
    assertEquals(LeiosVoteTiming.of(100, 400).windowFrom(5.seconds), (5300.millis, 5700.millis))
  }

  test("the certification gap: the testnet's 14 slots, rounded up, and no zero slot length") {
    assertEquals(LeiosVoting.minCertificationGap(1000, 1000, 4000, 7000), Right(BigInt(14)))
    assertEquals(LeiosVoting.minCertificationGap(100, 100, 400, 700), Right(BigInt(14)))
    assertEquals(LeiosVoting.minCertificationGap(3000, 1000, 4000, 7000), Right(BigInt(5)))
    assert(LeiosVoting.minCertificationGap(0, 1000, 4000, 7000) match {
      case Left(Praos2Defect.NonPositiveSlotLength(_)) => true
      case _                                           => false
    })
    assertEquals(
      LeiosVoting.minCertificationGap(0, 1, 1, 1),
      Left(Praos2Defect.NonPositiveSlotLength(0))
    )
  }

  // decideLeiosCertify

  private val cert: Certificate =
    right(
      Certificate.aggregate(
        tip.committee,
        Map(seat(0) -> right(Vote.sign(keys(0)._1, seat(0), announcing)).signature)
      )
    )
  type G[A] = Either[CertifyDefect, A]

  private def decide(
      at: Long,
      announced: Option[EbPoint] = Some(point),
      gap: Option[BigInt] = Some(14),
      tipHash: Option[RbHash] = Some(announcing),
      held: Boolean = true,
      certs: Map[RbHash, Certificate] = Map(announcing -> cert)
  ): G[CertifyDecision] =
    LeiosVoting.decideLeiosCertify[G](
      Word64.fromUnsigned(at),
      announced,
      gap,
      tipHash,
      _ => Right(held),
      h => Right(certs.get(h))
    )

  test("decideLeiosCertify: one slot short of the gap is too early, at the gap it certifies") {
    assertEquals(
      decide(slot + 13),
      Right(CertifyDecision.TooEarly(point, Word64.fromUnsigned(slot + 14)))
    )
    assertEquals(decide(slot + 14), Right(CertifyDecision.Certify(cert, point)))
    assertEquals(decide(slot + 15), Right(CertifyDecision.Certify(cert, point)))
  }

  test("decideLeiosCertify: nothing announced, or no Leios gap, is nothing to certify") {
    assertEquals(decide(slot + 20, announced = None), Right(CertifyDecision.NothingAnnounced))
    assertEquals(decide(slot + 20, gap = None), Right(CertifyDecision.NothingAnnounced))
  }

  test("decideLeiosCertify: no closure, then no certificate for the parent, certify nothing") {
    assertEquals(
      decide(slot + 20, held = false),
      Right(CertifyDecision.ClosureNotDownloaded(point))
    )
    assertEquals(decide(slot + 20, certs = Map.empty), Right(CertifyDecision.NoCertificate(point)))
    assertEquals(
      decide(slot + 20, certs = Map(rbHash(77) -> cert)),
      Right(CertifyDecision.NoCertificate(point))
    )
    assertEquals(decide(slot + 20, tipHash = None), Left(CertifyDefect.OnGenesis))
  }

  test("decideLeiosCertify: the earliest slot is the announcement's and the gap, as SlotNo s add") {
    // as header validation and LEIOSCERT find it (`minCertificationSlot`, ouroboros-consensus
    // e22007791 `Leios/Types.hs:591-609`; cardano-ledger 2db03976 `LeiosCert.hs:111-117`): a slot
    // before the announcement is too early, and an announcement whose earliest slot wraps is
    // certifiable from the wrapped slot on
    assertEquals(
      decide(slot - 1),
      Right(CertifyDecision.TooEarly(point, Word64.fromUnsigned(slot + 14)))
    )
    val late = point.copy(slot = Word64.fromUnsigned(-2L))
    assertEquals(decide(12, announced = Some(late)), Right(CertifyDecision.Certify(cert, late)))
    assertEquals(
      decide(11, announced = Some(late)),
      Right(CertifyDecision.TooEarly(late, Word64.fromUnsigned(12L)))
    )
  }

  property("tipAnnouncerFor: the tip's hash exactly when the last header announced the point") {
    forAll(Gen.oneOf(true, false), Gen.option(Gen.const(announcing))) { (announces, tipHash) =>
      assertEquals(
        LeiosVoting.tipAnnouncerFor(chainDep(announces), tipHash, point),
        Option.when(announces)(tipHash).flatten
      )
      assertEquals(
        LeiosVoting.tipAnnouncerFor(
          chainDep(announces),
          tipHash,
          point.copy(slot = Word64.fromUnsigned(slot + 1))
        ),
        None
      )
    }
  }

  test("seats: every key its smallest seat, in the keys' order") {
    assertEquals(
      LeiosVoting.seats(Vector(voting(1), voting(2), voting(0)), tip).map(_._2),
      Vector(seat(1), seat(0))
    )
    assertEquals(NonEmptyVector.fromVector(LeiosVoting.seats(Vector(voting(2)), tip)), None)
  }
