// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import xyz.kd5ujc.scarab.crypto.bls.BlsOnly

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, MinSig, RbHash, SeatId}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, LeiosSeat}
import xyz.kd5ujc.scarab.protocol.EbHash
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LeiosValidClaims.{Announcing, Rejection, Verdict}

/** The certified claims of the ChainDB (`LeiosValidClaims.hs` at ouroboros-consensus 2416493b): a
  * claim recorded once, the certified endorser block of each election, pruning strictly below the
  * immutable tip's slot, and `decideClaim` 's four outcomes.
  */
class LeiosValidClaimsSuite extends ScalaCheckSuite:
  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  private def eb(c: Char): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(c.toByte)))
  private def el(s: Long, pool: Char): ElId = ElId(slot(s), Bytes(Vector.fill(28)(pool.toByte)))
  private def fields(s: Long, pool: Char, c: Char): AnnouncementFields =
    AnnouncementFields(el(s, pool), eb(c), BytesSize.wrap(1000))

  test("a claim is recorded once, and its announced endorser block is certified for its election"):
    val r = rbHash(1)
    val c = LeiosValidClaims.empty.inserted(slot(10), Some(fields(10, 'p', 'a')), r)
    assert(c.contains(r))
    assert(c.isCertifiedEb(el(10, 'p'), eb('a')))
    assert(!c.isCertifiedEb(el(10, 'p'), eb('b')))
    // the same claim again, naming another endorser block, changes nothing
    val again = c.inserted(slot(10), Some(fields(10, 'p', 'b')), r)
    assertEquals(again, c)
    assertEquals(again.size, 1)

  test("a claim that names no endorser block certifies none, and a later one wins its election"):
    val c = LeiosValidClaims.empty
      .inserted(slot(10), None, rbHash(1))
      .inserted(slot(10), Some(fields(10, 'p', 'a')), rbHash(2))
      .inserted(slot(10), Some(fields(10, 'p', 'b')), rbHash(3))
    assertEquals(c.size, 3)
    assert(c.isCertifiedEb(el(10, 'p'), eb('b')))
    assert(!c.isCertifiedEb(el(10, 'p'), eb('a')))

  test("pruning forgets the claims strictly below the immutable tip's slot, with their elections"):
    val c = LeiosValidClaims.empty
      .inserted(slot(10), Some(fields(10, 'p', 'a')), rbHash(1))
      .inserted(slot(20), Some(fields(20, 'q', 'b')), rbHash(2))
    val atTen = c.pruned(slot(10))
    assertEquals(atTen, c)
    val pastTen = c.pruned(slot(11))
    assert(!pastTen.contains(rbHash(1)))
    assert(!pastTen.isCertifiedEb(el(10, 'p'), eb('a')))
    assert(pastTen.contains(rbHash(2)))
    assert(pastTen.isCertifiedEb(el(20, 'q'), eb('b')))
    val all = c.pruned(slot(21))
    assertEquals(all.size, 0)
    assert(all.certifiedEbs.isEmpty && all.claimsBySlot.isEmpty)
    // a pruning keeps the fingerprint, which only an insertion moves
    assertEquals(all.revision, c.revision)
    assertEquals(c.revision, 2L)

  property("the claims by hash and by slot hold the same claims after any inserts and prunes"):
    val step: Gen[Either[Long, (Long, Int, Option[(Char, Char)])]] = Gen.oneOf(
      Gen.choose(0L, 40L).map(Left(_)),
      for
        s <- Gen.choose(0L, 40L)
        r <- Gen.choose(0, 30)
        f <- Gen.option(Gen.zip(Gen.oneOf('p', 'q', 'r'), Gen.oneOf('a', 'b', 'c')))
      yield Right((s, r, f))
    )
    forAll(Gen.listOf(step)) { steps =>
      val c = steps.foldLeft(LeiosValidClaims.empty) {
        case (acc, Left(immutable)) => acc.pruned(slot(immutable))
        case (acc, Right((s, r, f))) =>
          acc.inserted(slot(s), f.map((pool, h) => fields(s, pool, h)), rbHash(r))
      }
      val bySlot = c.claimsBySlot.toVector.flatMap((s, hs) => hs.toSortedSet.toVector.map(_ -> s))
      assertEquals(bySlot.map(_._1).toSet, c.slotOfClaim.keySet.toSet)
      bySlot.foreach((r, s) => assertEquals(c.slotOfClaim.get(r).map(_.slot), Some(s)))
      assertEquals(c.size, bySlot.size)
      // an election is certified only by a claim still held that names it
      c.certifiedEbs.keysIterator.foreach(election =>
        assert(c.slotOfClaim.values.exists(_.fields.exists(_.election == election)))
      )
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
        BlsOnly.committee(committee.committee),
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
    val claims = LeiosValidClaims.empty.inserted(slot(7), None, announcing)
    assertEquals(
      LeiosValidClaims.decide(
        claims,
        Announcing.Block(slot(7), announcing, None),
        certify(rbHash(6), Set(0))
      ),
      Right(Verdict.AlreadyEstablished)
    )
