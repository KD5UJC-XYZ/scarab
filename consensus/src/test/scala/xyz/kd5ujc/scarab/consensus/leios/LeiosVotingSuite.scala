// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import xyz.kd5ujc.scarab.crypto.bls.BlsOnly

import cats.data.NonEmptyVector
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, StateGen}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, Committee, RbHash, Seat, SeatId, Vote, Weight}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.Praos2Defect
import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The decisions of Leios voting and certifying (ouroboros-consensus 2416493b): `tipAnnouncerFor`,
  * the seats of the node's keys, and `decideLeiosCertify` (`NodeKernel/Forge.hs:324-396`) at its
  * boundaries. The voter's rounds are [[LeiosVoteRoundsSuite]] 's.
  */
class LeiosVotingSuite extends ScalaCheckSuite:
  override def scalaCheckTestParameters: org.scalacheck.Test.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(10)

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
        BlsOnly.committee(tip.committee),
        Map(seat(0) -> BlsOnly.signature(right(Vote.sign(keys(0)._1, seat(0), announcing))))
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

  test("decideLeiosCertify: no certificate for the parent certifies nothing, closure or not") {
    assertEquals(
      decide(slot + 20, certs = Map.empty),
      Right(CertifyDecision.NoCertificate(point, announcing))
    )
    assertEquals(
      decide(slot + 20, certs = Map.empty, held = false),
      Right(CertifyDecision.NoCertificate(point, announcing))
    )
    assertEquals(
      decide(slot + 20, certs = Map(rbHash(77) -> cert)),
      Right(CertifyDecision.NoCertificate(point, announcing))
    )
    assertEquals(decide(slot + 20, tipHash = None), Left(CertifyDefect.OnGenesis))
  }

  test("decideLeiosCertify: a certificate without the closure certifies, as rc-2026w49's forge") {
    // `getLeiosCertToForge` asks the vote state alone (ouroboros-consensus a65b396b
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1061-1084`)
    assertEquals(
      decide(slot + 20, held = false),
      Right(CertifyDecision.CertifyWithoutClosure(cert, point))
    )
    assertEquals(
      decide(slot + 13, held = false),
      Right(CertifyDecision.TooEarly(point, Word64.fromUnsigned(slot + 14)))
    )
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
