// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  CertRb,
  CertRbInfo,
  EbBounds,
  LeiosCertification,
  LeiosClaim,
  LeiosRollForward,
  LeiosValidClaims,
  LeiosView,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.StateGen
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId, VerificationError}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  LeiosCertRejection,
  LeiosCertificationDefect,
  ValidationError
}
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certificate check of a block as it is added ([[LeiosClaimCheck]], `checkLeiosCert` at
  * ouroboros-consensus ee9649b0 `Storage/ChainDB/Impl/ChainSel.hs` 1515-1558), with what validating
  * its header revealed ([[CertRb]]), and its judgement before the endorser block is applied.
  */
class LeiosClaimCheckSuite extends FailsOnUncaught:
  private val seats = 5
  private lazy val keys = Vector.tabulate(seats)(i => key(400 + i))
  // the committee the announcing block's slot seats, as a ledger holds it and as its committee
  private lazy val ledgerCommittee: LeiosCommittee =
    LeiosCommittee(keys.zipWithIndex.map { case ((_, vk), i) =>
      LeiosSeat(Rational(i + 1, 10), Some(vk.bytes))
    })
  private val quorum = Rational(1, 2)
  private lazy val committee: TipCommittee =
    right(LeiosCertification.tipCommittee(ledgerCommittee, quorum))
  private def certify(over: RbHash, signers: Set[Int]): Certificate =
    right(
      Certificate.aggregate(
        committee.committee,
        signers
          .map(i => right(SeatId.fromInt(i)) -> right(MinSig.sign(keys(i)._1, over.signable)))
          .toMap
      )
    )

  // the announcing block's state: a Praos2 state that announced an endorser block
  private lazy val announcing: Praos2.State =
    (for
      praos <- StateGen.praosState
      by <- StateGen.announcedBy
    yield Praos2.State(praos, Some(by)))(Gen.Parameters.default, Seed(1566L))
      .getOrElse(fail("no Praos2 state generated"))
  private lazy val fields: AnnouncementFields =
    LeiosRollForward.stateAnnouncement(announcing).getOrElse(fail("the state announces nothing"))

  private val announcer = Bytes(Vector.fill(32)(7.toByte))
  private val offSelection = Bytes(Vector.fill(32)(9.toByte))
  private lazy val rb: RbHash = RbHash.fromBytes(announcer).getOrElse(fail("not 32 bytes"))
  private lazy val rbOff: RbHash = RbHash.fromBytes(offSelection).getOrElse(fail("not 32 bytes"))
  private lazy val elsewhere: RbHash =
    RbHash.fromBytes(Bytes(Vector.fill(32)(8.toByte))).getOrElse(fail("not 32 bytes"))
  private val seatedOf = (c: LeiosCommittee, q: Rational) =>
    IO.pure(LeiosCertification.tipCommittee(c, q))
  private def view(seats: LeiosCommittee): LeiosView.Of =
    LeiosView.Of(
      EbBounds(
        BytesSize.wrap(40000),
        BytesSize.wrap(260000),
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(16547L)
      ),
      Praos2.CommitteeSeats.Seated(seats),
      quorum
    )
  // what validating a certifying header whose predecessor is at slot 100 reveals
  private def revealed(seats: LeiosCommittee = ledgerCommittee): CertRb =
    CertRb.Revealed(Some(CertRbInfo(Word64.clamped(BigInt(100)), fields, view(seats))))

  private def recorded(
      claims: LeiosClaims[IO],
      cert: Certificate,
      previous: Option[Bytes],
      certRb: CertRb,
      seated: (LeiosCommittee, Rational) => IO[Either[LeiosCertificationDefect, TipCommittee]] =
        seatedOf
  ) =
    LeiosClaimCheck.recorded[IO](claims, seated)(cert, previous, certRb)

  test("a claim is verified against the committee of the view its header was validated against"):
    // `checkLeiosCert` (ouroboros-consensus ee9649b0 `ChainSel.hs` 1532-1558): the claim of the
    // predecessor's slot and hash, verified against the committee the view at the block's slot
    // seats, inserted and queued with the announcement it certifies; a held claim is not
    // verified again. The announcing block need not be held
    for
      claims <- LeiosClaims.empty[IO]
      first <- recorded(claims, certify(rbOff, Set(1, 3, 4)), Some(offSelection), revealed())
      // a certificate that would fail is not checked for a claim held
      again <- recorded(claims, certify(elsewhere, Set(0)), Some(offSelection), revealed())
      held <- claims.held
      queued <- claims.queued
    yield
      assertEquals(first, LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rbOff, 1))
      assertEquals(
        again,
        LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished)
      )
      assert(held.contains(LeiosClaim(Word64.clamped(BigInt(100)), rbOff)))
      // queued once, with the announcement the header's validation revealed
      assertEquals(queued, Vector(LeiosClaim(Word64.clamped(BigInt(100)), rbOff) -> fields))

  test("nothing is recorded where nothing was revealed, at genesis, or on a bad certificate"):
    for
      claims <- LeiosClaims.empty[IO]
      unknown <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(announcer), CertRb.Unrevealed)
      // validated, and nothing for the certificate to certify (`certRbInfo`'s `SNothing`)
      nothing <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(announcer), CertRb.Revealed(None))
      genesis <- recorded(claims, certify(rb, Set(1, 3, 4)), None, revealed())
      // signed over another block's hash: rejected, which makes the block invalid on its arrival
      bad <- recorded(claims, certify(elsewhere, Set(1, 3, 4)), Some(announcer), revealed())
      defect <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        revealed(),
        seated = (_, _) => IO.pure(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      )
      held <- claims.held
      queued <- claims.queued
    yield
      assertEquals(unknown, LeiosClaimCheck.Outcome.PredecessorUnknown)
      assertEquals(
        nothing,
        LeiosClaimCheck.Outcome.Decided(
          LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.NothingCertifiable)
        )
      )
      assertEquals(
        genesis,
        LeiosClaimCheck.Outcome.Decided(
          LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.AfterGenesis)
        )
      )
      bad match
        case LeiosClaimCheck.Outcome.Decided(
              LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.InvalidCertificate(r, _))
            ) =>
          assertEquals(r, rb)
        case other => fail(s"a certificate over another block: $other")
      assertEquals(
        defect,
        LeiosClaimCheck.Outcome.Undecided(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      )
      assertEquals(held, LeiosValidClaims.empty)
      assertEquals(queued, Vector.empty)

  test("a claim older than the slot the claims were pruned to is accepted and not queued"):
    // `insertLeiosValidClaim`'s `Nothing` below the fence: `checkLeiosCert` goes on, and
    // `cdbOnNewLeiosValidClaim` is not called (`ChainSel.hs` 1552-1557)
    for
      claims <- LeiosClaims.empty[IO]
      _ <- claims.pruned(Word64.clamped(BigInt(101)))
      outcome <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(announcer), revealed())
      held <- claims.held
      queued <- claims.queued
    yield
      assertEquals(
        outcome,
        LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished)
      )
      assertEquals(held.size, 0)
      assertEquals(queued, Vector.empty)

  // `chainSelSync` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:518-540`): a
  // rejected claim is the block's invalidity, `ExtValidationErrorLeiosCert` of its
  // `LeiosCertRejection`; any other outcome goes on to chain selection
  test("a rejected claim is the block's invalidity, of the rejection's kind; no other outcome is"):
    val point = ChainSync.Point.Block(ChainSync.UInt64.saturating(101), announcer)
    val invalid = xyz.kd5ujc.scarab.crypto.bls.VerificationError.InvalidSignature
    Vector(
      LeiosValidClaims.Rejection.AfterGenesis -> LeiosCertRejection.AtGenesis,
      LeiosValidClaims.Rejection.NothingCertifiable -> LeiosCertRejection.WithoutCommittee,
      LeiosValidClaims.Rejection.MissingCommittee(rb) -> LeiosCertRejection.WithoutCommittee,
      LeiosValidClaims.Rejection.InvalidCertificate(rb, invalid) ->
        LeiosCertRejection.Invalid(invalid)
    ).foreach((rejection, kind) =>
      assertEquals(
        LeiosClaimCheck.refusal(
          point,
          LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.Rejected(rejection))
        ),
        Some(ValidationError(point, BlockFailure.LeiosCert(kind)))
      )
    )
    Vector(
      LeiosClaimCheck.Outcome.NotCertifying,
      LeiosClaimCheck.Outcome.PredecessorUnknown,
      LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rb, 1),
      LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished),
      LeiosClaimCheck.Outcome.Decided(
        LeiosValidClaims.Verdict.Established(Word64.clamped(BigInt(100)), rb)
      ),
      LeiosClaimCheck.Outcome.Undecided(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
    ).foreach(outcome =>
      assertEquals(LeiosClaimCheck.refusal(point, outcome), None, outcome.toString)
    )

  // `chainSelSync` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:518-540`) as the
  // node wires its precheck ([[LeiosClaimCheck.arrival]]): a certificate a minority made is the
  // block's invalidity (W49's `ChainSel rejects a block whose certificate a minority made`, with
  // `InsufficientWeight`), and its outcome traced; a quorum's claim is recorded and traced, and
  // the block goes on to chain selection
  test("on arrival, a certificate a minority made is the block's invalidity, and is traced"):
    for
      forged <- ForgedChain.forge(5000 until 5060)
      header = forged.headers(1)
      claims <- LeiosClaims.empty[IO]
      traced <- Ref.of[IO, Vector[log.NodeEvent]](Vector.empty)
      arrived = (cert: Certificate) =>
        LeiosClaimCheck.arrival[IO](
          (_, _, _) => recorded(claims, cert, Some(announcer), revealed()),
          event => traced.update(_ :+ event)
        )(header, forged.raws(1), BlockPool.Matched.unrevealed)
      minority <- arrived(certify(rb, Set(0, 1)))
      quorum <- arrived(certify(rb, Set(1, 3, 4)))
      events <- traced.get
    yield
      minority match
        case Some(
              ValidationError(
                point,
                BlockFailure.LeiosCert(
                  LeiosCertRejection.Invalid(VerificationError.InsufficientWeight(_))
                )
              )
            ) =>
          assertEquals(point, header.point)
        case other => fail(s"a minority's certificate: $other")
      assertEquals(quorum, None)
      events match
        case Vector(
              log.NodeEvent.LeiosClaimNotRecorded(
                slot,
                hash,
                LeiosClaimCheck.Outcome.Decided(
                  LeiosValidClaims.Verdict.Rejected(
                    LeiosValidClaims.Rejection.InvalidCertificate(r, _)
                  )
                )
              ),
              recordedClaim
            ) =>
          assertEquals((slot, hash, r), (header.slot, header.hash, rb))
          assertEquals(
            recordedClaim,
            log.NodeEvent.LeiosValidClaim(header.slot, header.hash, BigInt(100), announcer, 1)
          )
        case other => fail(s"the arrival's traces: $other")

  // `checkLeiosCert` (ouroboros-consensus d6856cd1 `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`),
  // judged again before the endorser block is applied for a block whose claim chain selection
  // does not hold: on the predecessor's committee, a held claim not judged again (`:1534-1536`),
  // and nothing recorded
  test("a certificate is judged before its endorser block as on arrival, and nothing recorded"):
    val slot = Some(Word64.clamped(BigInt(100)))
    val seated = Some(Right(Some(committee)))
    val good = certify(rb, Set(1, 3, 4))
    val bad = certify(elsewhere, Set(1, 3, 4))
    val held = LeiosValidClaims.empty
      .inserted(LeiosClaim(Word64.clamped(BigInt(100)), rb))
      .getOrElse(fail("not inserted"))
    def judged(
        claims: LeiosValidClaims,
        cert: Certificate,
        previous: Option[Bytes] = Some(announcer),
        predecessorSlot: Option[Word64] = slot,
        seats: Option[Either[LeiosCertificationDefect, Option[TipCommittee]]] = seated
    ) = LeiosClaimCheck.backstop(claims, cert, previous, predecessorSlot, seats)
    // a certificate of the committee's quorum over the announcing block holds
    assertEquals(judged(LeiosValidClaims.empty, good), None)
    // one over another block's hash does not, as the arrival's check finds
    judged(LeiosValidClaims.empty, bad) match
      case Some(LeiosCertRejection.Invalid(_)) => ()
      case other                               => fail(s"not an invalid certificate: $other")
    // a claim held established is not judged again
    assertEquals(judged(held, bad), None)
    // on genesis, by the predecessor's hash or its slot
    assertEquals(
      judged(LeiosValidClaims.empty, good, previous = None),
      Some(LeiosCertRejection.AtGenesis)
    )
    assertEquals(
      judged(LeiosValidClaims.empty, good, predecessorSlot = None),
      Some(LeiosCertRejection.AtGenesis)
    )
    // a state that seats no committee, or of an era that has none
    assertEquals(
      judged(LeiosValidClaims.empty, good, seats = Some(Right(None))),
      Some(LeiosCertRejection.WithoutCommittee)
    )
    assertEquals(
      judged(LeiosValidClaims.empty, good, seats = None),
      Some(LeiosCertRejection.WithoutCommittee)
    )
    // undecided: a committee defect, or a predecessor's hash that is no header hash
    assertEquals(
      judged(
        LeiosValidClaims.empty,
        bad,
        seats = Some(Left(LeiosCertificationDefect.PreviousHashWidth(31)))
      ),
      None
    )
    assertEquals(
      judged(LeiosValidClaims.empty, bad, previous = Some(Bytes(Vector.fill(31)(7.toByte)))),
      None
    )
