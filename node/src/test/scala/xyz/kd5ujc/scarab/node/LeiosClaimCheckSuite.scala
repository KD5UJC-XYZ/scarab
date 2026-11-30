// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.effect.std.AtomicCell
import fs2.Stream
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, Praos2, VolatileChain}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  ElId,
  LeiosCertification,
  LeiosOutstanding,
  LeiosRollForward,
  LeiosValidClaims,
  StdGen,
  TipCommittee
}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, StateGen}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, right}
import xyz.kd5ujc.scarab.ledger.LeiosCertificationDefect
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certificate precheck's claim recording ([[LeiosClaimCheck]], `precheckLeiosCert` at
  * ouroboros-consensus 2416493b) on a selection of announcing blocks, and the Recovery Path that
  * lists a certified endorser block to fetch ([[LeiosFocus]], `NodeKernel.leiosFocus`).
  */
class LeiosClaimCheckSuite extends FailsOnUncaught:
  private val seats = 5
  private lazy val keys = Vector.tabulate(seats)(i => key(400 + i))
  private lazy val committee: TipCommittee = right(
    LeiosCertification.tipCommittee(
      LeiosCommittee(keys.zipWithIndex.map { case ((_, vk), i) =>
        LeiosSeat(Rational(i + 1, 10), Some(vk.bytes))
      }),
      Rational(1, 2)
    )
  )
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
  private lazy val rb: RbHash = RbHash.fromBytes(announcer).getOrElse(fail("not 32 bytes"))
  private lazy val elsewhere: RbHash =
    RbHash.fromBytes(Bytes(Vector.fill(32)(8.toByte))).getOrElse(fail("not 32 bytes"))
  private val chain: VolatileChain[Option[Praos2.State]] =
    VolatileChain(
      108,
      Anchor(None, None),
      Vector(BlockRef(BigInt(99), Bytes(Vector.fill(32)(6.toByte)), BigInt(9)) -> None) :+
        (BlockRef(BigInt(100), announcer, BigInt(10)) -> Some(announcing)),
      None
    )
  private def protocol(s: Option[Praos2.State]): ChainDepState =
    s.fold(ChainDepState.Praos2(Praos2.State(announcing.praos, None)))(ChainDepState.Praos2(_))
  private def seated(found: Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]) =
    (_: Option[Praos2.State]) => IO.pure(found)
  private val seatedHere = seated(Some(Right(Some(committee))))

  private def recorded(
      claims: Ref[IO, LeiosValidClaims],
      cert: Certificate,
      previous: Option[Bytes],
      committeeOf: Option[Praos2.State] => IO[
        Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]
      ] = seatedHere
  ) =
    LeiosClaimCheck
      .recorded[IO, Option[Praos2.State]](claims, IO.pure(chain), protocol, committeeOf)(
        cert,
        previous
      )

  test("an established claim is recorded with what its announcing block announced, once"):
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      first <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(announcer))
      again <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(announcer))
      held <- claims.get
    yield
      assertEquals(first, LeiosClaimCheck.Outcome.Recorded(Word64.clamped(BigInt(100)), rb, 1))
      assertEquals(
        again,
        LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished)
      )
      assert(held.contains(rb))
      assert(held.isCertifiedEb(fields.election, fields.ebHash))

  test("nothing is recorded for an announcer off the selection, a bad certificate or no verdict"):
    for
      claims <- Ref.of[IO, LeiosValidClaims](LeiosValidClaims.empty)
      off <- recorded(claims, certify(rb, Set(1, 3, 4)), Some(Bytes(Vector.fill(32)(9.toByte))))
      genesis <- recorded(claims, certify(rb, Set(1, 3, 4)), None)
      // signed over another block's hash: rejected, and left to the block's application
      bad <- recorded(claims, certify(elsewhere, Set(1, 3, 4)), Some(announcer))
      defect <- recorded(
        claims,
        certify(rb, Set(1, 3, 4)),
        Some(announcer),
        seated(Some(Left(LeiosCertificationDefect.PreviousHashWidth(31))))
      )
      held <- claims.get
    yield
      assertEquals(off, LeiosClaimCheck.Outcome.AnnouncerUnknown)
      assertEquals(genesis, LeiosClaimCheck.Outcome.AnnouncerUnknown)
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

  test("the Recovery Path lists each newly certified endorser block, and wakes the decision"):
    val el = fields.election
    val other = AnnouncementFields(ElId(el.slot, el.pool), fields.ebHash, fields.ebBodySize)
    assertEquals(
      LeiosFocus.arrived(SortedMap(el -> fields), SortedMap(el -> fields)),
      Vector.empty
    )
    assertEquals(LeiosFocus.arrived(SortedMap.empty, SortedMap(el -> other)), Vector(other))
    val claims = LeiosValidClaims.empty.inserted(Word64.clamped(BigInt(100)), Some(fields), rb)
    for
      outstanding <- AtomicCell[IO].of(
        LeiosOutstanding.empty[Long](StdGen.mk(0), Word64.clamped(0))
      )
      woken <- Ref.of[IO, Int](0)
      _ <- LeiosFocus.run(
        Stream(LeiosValidClaims.empty, claims, claims, claims.pruned(Word64.clamped(BigInt(101)))),
        outstanding,
        woken.update(_ + 1)
      )
      after <- outstanding.get
      wakes <- woken.get
    yield
      assertEquals(after.elFocus.get(el), Some(fields.ebHash))
      assert(after.ebState.contains(fields.ebHash))
      // the start's empty claims, the repeated claims and a pruning are no pass: one
      assertEquals(wakes, 1)
