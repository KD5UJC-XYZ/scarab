// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LeiosValidClaims.{Announcing, Rejection, Verdict}

/** The certified claims of the ChainDB (`LeiosValidClaims`, ouroboros-consensus ee9649b0
  * `Storage/ChainDB/Impl/Leios.hs` 182-219): the eight cases of
  * `Test/Consensus/Leios/ValidClaims.hs` at that pin, whole, and `decide`, which composes
  * `leiosClaim`, `isLeiosValidClaim` and `verifyLeiosClaim` as `checkLeiosCert` does (`ChainSel.hs`
  * 1532-1550).
  */
class LeiosValidClaimsSuite extends ScalaCheckSuite:
  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)

  // `claimA` .. `claimD` and the `claims` holding the first three (`ValidClaims.hs` 76-89)
  private val claimA = LeiosClaim(slot(0), rbHash(1))
  private val claimB = LeiosClaim(slot(1), rbHash(2))
  private val claimC = LeiosClaim(slot(2), rbHash(3))
  private val claimD = LeiosClaim(slot(3), rbHash(4))
  private def insert(claim: LeiosClaim, claims: LeiosValidClaims): LeiosValidClaims =
    claims.inserted(claim).getOrElse(claims)
  private val claims = insert(claimC, insert(claimB, insert(claimA, LeiosValidClaims.empty)))

  test("a recorded claim is valid, and others are not"):
    assertEquals(
      Vector(claimA, claimB, claimC, claimD).map(claims.contains),
      Vector(true, true, true, false)
    )

  test("new claims are inserted once and repeat insertion changes nothing"):
    LeiosValidClaims.empty.inserted(claimA) match
      case None => fail("first claim was rejected")
      case Some(established) =>
        assert(established.contains(claimA), "claim was not retained")
        assert(established.inserted(claimA).isEmpty, "repeat was inserted")

  test("membership includes both the predecessor slot and hash"):
    val sameHash = claimA.copy(slot = slot(1))
    val first = insert(claimA, LeiosValidClaims.empty)
    assert(!first.contains(sameHash), "different slot was already held")
    val both = insert(sameHash, first)
    assertEquals(Vector(claimA, sameHash).map(both.contains), Vector(true, true))

  test("pruning forgets the claims older than the slot"):
    assertEquals(
      Vector(claimA, claimB, claimC).map(claims.pruned(slot(2)).contains),
      Vector(false, false, true)
    )

  test("a claim older than the slot pruned to is not recorded"):
    assert(LeiosValidClaims.empty.pruned(slot(2)).inserted(claimA).isEmpty, "recorded")

  test("an established claim is not recorded again"):
    assert(claims.inserted(claimB).isEmpty, "recorded again")

  test("a claim exactly at the pruning fence is accepted"):
    val pruned = LeiosValidClaims.empty.pruned(slot(2))
    assert(pruned.inserted(claimB).isEmpty, "below-fence insertion succeeded")
    pruned.inserted(claimC) match
      case None => fail("fence equality was rejected")
      case Some(accepted) =>
        assert(accepted.contains(claimC), "equal-fence claim is missing")
        assert(!accepted.contains(claimB), "rejected claim appeared")

  test("an earlier prune cannot reopen a newer pruning fence"):
    val high = claims.pruned(slot(5))
    val earlier = high.pruned(slot(3))
    val below = claimD.copy(slot = slot(4))
    val equal = claimD.copy(slot = slot(5))
    assert(earlier.inserted(below).isEmpty, "backwards prune admitted an old claim")
    earlier.inserted(equal) match
      case None => fail("newer fence equality was rejected")
      case Some(accepted) =>
        assert(accepted.contains(equal), "equal-fence claim is missing")
        assert(!accepted.contains(below), "old claim was restored")

  // the reference's claims are ordered by slot first (`deriving Ord`), which pruning relies on: with
  // hashes that order against the slots, a set ordered by hash would keep a claim older than the
  // slot, or forget a newer one
  property("pruning forgets exactly the claims older than the slot, whatever their hashes"):
    forAll(Gen.listOf(Gen.zip(Gen.choose(0L, 40L), Gen.choose(0, 30))), Gen.choose(0L, 41L)) {
      (made, at) =>
        val claimsMade = made.map((s, r) => LeiosClaim(slot(s), rbHash(40 - r - s.toInt)))
        val held = claimsMade.foldLeft(LeiosValidClaims.empty)((c, claim) => insert(claim, c))
        val pruned = held.pruned(slot(at))
        claimsMade.foreach(claim =>
          assertEquals(pruned.contains(claim), claim.slot.toBigInt >= at, claim)
        )
        assertEquals(pruned.size, claimsMade.distinct.count(_.slot.toBigInt >= at))
    }

  // a committee of five seats of stake ratios 1/10 .. 5/10 and a quorum of 1/2, as the
  // certification suite seats it
  private val seats = 5
  private lazy val keys = Vector.tabulate(seats)(i => key(300 + i))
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

  test("decideClaim: at genesis, without a committee, an invalid certificate, a valid one"):
    val announcing = rbHash(5)
    val good = certify(announcing, Set(1, 3, 4))
    val claims = LeiosValidClaims.empty
    assertEquals(
      LeiosValidClaims.decide(claims, Announcing.AtGenesis, good),
      Right(Verdict.Rejected(Rejection.AfterGenesis))
    )
    assertEquals(
      LeiosValidClaims.decide(claims, Announcing.Block(slot(7), announcing, None), good),
      Right(Verdict.Rejected(Rejection.MissingCommittee(announcing)))
    )
    LeiosValidClaims.decide(
      claims,
      Announcing.Block(slot(7), announcing, Some(committee)),
      certify(rbHash(6), Set(1, 3, 4))
    ) match
      case Right(Verdict.Rejected(Rejection.InvalidCertificate(over, _))) =>
        assertEquals(over, announcing)
      case other => fail(s"a certificate over another block: $other")
    assertEquals(
      LeiosValidClaims.decide(claims, Announcing.Block(slot(7), announcing, Some(committee)), good),
      Right(Verdict.Established(slot(7), announcing))
    )

  test("decideClaim: a recorded claim is not checked again, even with a certificate that fails"):
    val announcing = rbHash(5)
    val claims = insert(LeiosClaim(slot(7), announcing), LeiosValidClaims.empty)
    assertEquals(
      LeiosValidClaims.decide(
        claims,
        Announcing.Block(slot(7), announcing, None),
        certify(rbHash(6), Set(0))
      ),
      Right(Verdict.AlreadyEstablished)
    )
