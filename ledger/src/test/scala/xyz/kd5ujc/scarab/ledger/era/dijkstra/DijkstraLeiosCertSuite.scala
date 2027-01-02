// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import cats.Eval
import cats.data.{NonEmptyChain, NonEmptyVector}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{
  Certificate,
  CertificateSignature,
  DingoFnDsaVoteVectors,
  FnDsaVotes,
  MinSig,
  RbHash,
  Seat,
  SeatId,
  SecretKey,
  Seed,
  Signers,
  VerificationKey,
  Weight
}
import xyz.kd5ujc.scarab.ledger.{LeiosCertificationDefect, TestLedger, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.{W16, W32}
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DijkstraLeiosCert,
  DijkstraLeiosCertPredFailure,
  LeiosCertEnv
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judgment, RuleT}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  EpochNo,
  Hash32,
  LeiosCommittee,
  LeiosSeat,
  LeiosSeatKeys,
  LeiosSeating,
  SlotNo,
  UnitInterval,
  Word64
}

/** LEIOSCERT (`Dijkstra/Rules/LeiosCert.hs`, cardano-ledger 2db03976) on a committee of four seats
  * of a quarter of the stake each, a threshold of three quarters, and periods whose sum is 14
  * seconds, as the cases of `LeiosCertSpec` (`eras/dijkstra/impl/testlib/Test/Cardano/Ledger/
  * Dijkstra/Imp/LeiosCertSpec.hs:33-102`, cardano-ledger 2db03976) set them: slots of a second,
  * epochs of 100 slots.
  */
class DijkstraLeiosCertSuite extends FunSuite:
  private type F[A] =
    RuleT[DijkstraLeiosCertPredFailure[Dijkstra], LeiosCertificationDefect, Unit, A]
  import RuleT.given

  private def right[E, A](e: Either[E, A]): A = e.fold(err => fail(err.toString), identity)

  private val globals: Globals =
    TestLedger.globals.copy(
      ledger = TestLedger.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios),
      geometry = TestLedger.globals.geometry
        .copy(slotLengthMillis = 1000L, epochLength = Word64.fromUnsigned(100L))
    )

  private def keyOf(n: Int): (SecretKey, VerificationKey) =
    val sk = right(
      SecretKey.generate(
        right(Seed.fromBytes(Bytes.wrap(Array.tabulate[Byte](32)(i => (n + i * 7).toByte))))
      )
    )
    (sk, right(VerificationKey.derive(sk)))

  private val keys: Vector[(SecretKey, VerificationKey)] = Vector.tabulate(4)(keyOf)

  /** The seated committee, each seat with its key but `keyless`. */
  private def seated(keyless: Set[Int] = Set.empty): LeiosCommittee =
    LeiosCommittee(
      keys.zipWithIndex.map((k, i) =>
        LeiosSeat(Rational(1, 4), Option.unless(keyless(i))(k._2.bytes))
      )
    )

  private val headerHash: Hash32 = right(Hash32.fromBytes(Bytes.wrap(Array.fill(32)(5.toByte))))
  private val otherHash: Hash32 = right(Hash32.fromBytes(Bytes.wrap(Array.fill(32)(6.toByte))))

  private def ms(n: Long) = Milliseconds32(Unsigned.wrapping[W32](BigInt(n)))

  private val threshold: UnitInterval =
    UnitInterval.boundRational(Rational(3, 4)).getOrElse(fail("not a unit interval"))

  private def env(
      current: Long,
      announced: Long,
      committee: Either[LeiosCertificationDefect, LeiosCommittee] = Right(seated()),
      diffusion: Long = 7000L
  ): LeiosCertEnv =
    LeiosCertEnv(
      SlotNo.fromUnsigned(current),
      SlotNo.fromUnsigned(announced),
      headerHash,
      Eval.later(committee.flatMap(DijkstraLeiosCert.committee)),
      threshold,
      ms(1000L),
      ms(4000L),
      ms(diffusion)
    )

  /** The certificate of the seats `signers`, each signing `over` ([[RbHash.signable]]). */
  private def certOf(signers: Seq[Int], over: Hash32, keyless: Set[Int] = Set.empty): Certificate =
    val committee = right(DijkstraLeiosCert.committee(seated(keyless)))
    val message = right(RbHash.fromBytes(over.bytes).toRight("not 32 bytes")).signable
    right(
      Certificate.aggregateLeiosCert(
        committee,
        signers.map(i => right(SeatId.fromInt(i)) -> right(MinSig.sign(keys(i)._1, message))).toMap
      )
    )

  private def run(env: LeiosCertEnv, cert: Certificate) =
    Judgment.judge(
      DijkstraLeiosCert.leiosCertTransition[F](env, cert),
      RuleT.Policy.Accumulate
    )(globals, ())

  private def refused(env: LeiosCertEnv, cert: Certificate) =
    run(env, cert) match
      case Right(Left(failures)) => failures
      case other                 => fail(s"not refused: $other")

  private def passes(env: LeiosCertEnv, cert: Certificate): Unit =
    run(env, cert) match
      case Right(Right(_)) => ()
      case other           => fail(s"refused: $other")

  private val good = certOf(0 until 3, headerHash)

  test("Certifies the EB announced by the preceding block") {
    passes(env(current = 114, announced = 100), good)
  }

  test("LeiosCertTooEarly, and no signature checked after it") {
    assertEquals(
      refused(env(current = 113, announced = 100), certOf(0 until 3, otherHash)),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertTooEarly[Dijkstra](
          Mismatch[RelGTEQ, SlotNo](SlotNo.fromUnsigned(113L), SlotNo.fromUnsigned(114L))
        )
      )
    )
    passes(env(current = 114, announced = 100), good)
  }

  test("Rounds the certification delay up to whole slots") {
    assertEquals(
      refused(env(current = 114, announced = 100, diffusion = 7001L), good),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertTooEarly[Dijkstra](
          Mismatch[RelGTEQ, SlotNo](SlotNo.fromUnsigned(114L), SlotNo.fromUnsigned(115L))
        )
      )
    )
    passes(env(current = 115, announced = 100, diffusion = 7001L), good)
  }

  test("LeiosCertAnnouncedInPreviousEpoch") {
    assertEquals(
      refused(env(current = 109, announced = 95), good),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertAnnouncedInPreviousEpoch[Dijkstra](
          Mismatch[RelEQ, EpochNo](EpochNo.fromUnsigned(1L), EpochNo.fromUnsigned(0L))
        )
      )
    )
  }

  // the Leios build reports failures in the order they are emitted (cardano-ledger 4aa786fdf,
  // dd6e99648)
  test("too early and in another epoch: both recorded, in the reference's order") {
    assertEquals(
      refused(env(current = 101, announced = 99), good),
      NonEmptyChain(
        DijkstraLeiosCertPredFailure.LeiosCertTooEarly[Dijkstra](
          Mismatch[RelGTEQ, SlotNo](SlotNo.fromUnsigned(101L), SlotNo.fromUnsigned(113L))
        ),
        DijkstraLeiosCertPredFailure.LeiosCertAnnouncedInPreviousEpoch[Dijkstra](
          Mismatch[RelEQ, EpochNo](EpochNo.fromUnsigned(1L), EpochNo.fromUnsigned(0L))
        )
      )
    )
  }

  test("LeiosCertInsufficientWeight") {
    assertEquals(
      refused(env(current = 114, announced = 100), certOf(0 until 2, headerHash)),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertInsufficientWeight[Dijkstra](
          Mismatch[RelGTEQ, Rational](Rational(1, 2), Rational(3, 4))
        )
      )
    )
  }

  test("LeiosCertInvalidSignature") {
    assertEquals(
      refused(env(current = 114, announced = 100), certOf(0 until 3, otherHash)),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
  }

  test("the signature is over the header hash's 32 bytes, not its CBOR (rc-2026w48's 17c3bda47)") {
    val committee = right(DijkstraLeiosCert.committee(seated()))
    val cbor = Bytes.wrap(Array[Byte](0x58, 0x20)) ++ headerHash.bytes
    val overCbor = right(
      Certificate.aggregateLeiosCert(
        committee,
        (0 until 3)
          .map(i => right(SeatId.fromInt(i)) -> right(MinSig.sign(keys(i)._1, cbor)))
          .toMap
      )
    )
    assertEquals(
      refused(env(current = 114, announced = 100), overCbor),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
  }

  test("LeiosCertSignersWithoutKey") {
    assertEquals(
      refused(
        env(current = 114, announced = 100, committee = Right(seated(keyless = Set(0)))),
        certOf(Seq(0), headerHash, keyless = Set(0))
      ),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertSignersWithoutKey[Dijkstra](
          NonEmptyVector.one(Unsigned.wrapping[W16](BigInt(0)))
        )
      )
    )
  }

  test("the committee is decoded only where the signature is checked") {
    val undecodable = Left(LeiosCertificationDefect.CommitteeOfNode11_1)
    // a failure before the signature: no committee read, the failure stands
    assertEquals(
      refused(env(current = 113, announced = 100, committee = undecodable), good),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertTooEarly[Dijkstra](
          Mismatch[RelGTEQ, SlotNo](SlotNo.fromUnsigned(113L), SlotNo.fromUnsigned(114L))
        )
      )
    )
    // none: the committee's defect is the judgment's
    assertEquals(
      run(env(current = 114, announced = 100, committee = undecodable), good),
      Left(LeiosCertificationDefect.CommitteeOfNode11_1)
    )
  }

  test("an undecodable seat key is the node's defect") {
    val broken =
      LeiosCommittee(Vector(LeiosSeat(Rational(1), Some(Bytes.wrap(Array.fill(96)(1.toByte))))))
    run(env(current = 114, announced = 100, committee = Right(broken)), good) match
      case Left(LeiosCertificationDefect.UndecodableSeatKey(0, _)) => ()
      case other => fail(s"not the seat's defect: $other")
  }

  test("committee: every seat's weight and key, keyless where it has none") {
    val committee = right(DijkstraLeiosCert.committee(seated(keyless = Set(2))))
    assertEquals(
      committee.seats,
      keys.zipWithIndex.map((k, i) => Seat(Weight(Rational(1, 4)), Option.unless(i == 2)(k._2)))
    )
    assertEquals(right(DijkstraLeiosCert.committee(LeiosCommittee.empty)).size, 0)
  }

  /** Dingo's certificate of three seats ([[DingoFnDsaVoteVectors]]): seats 0 and 2 signing the hash
    * it announces, each seat with the key of 32 bytes of its index.
    */
  private lazy val dingo = DingoFnDsaVoteVectors.certificates.head
  private lazy val dingoHash = right(Hash32.fromBytes(dingo.rbHash))

  private def fnDsaSeating(keyless: Set[Int] = Set.empty): LeiosSeating =
    val weights = Vector(Rational(1, 2), Rational(1, 4), Rational(1, 4))
    LeiosSeating(
      LeiosCommittee(weights.map(LeiosSeat(_, None))),
      LeiosSeatKeys.FnDsa512(
        Vector.tabulate(3)(i =>
          Option.unless(keyless(i))(
            right(FnDsaVotes.SigningKey.fromSeed(DingoFnDsaVoteVectors.seatSeed(i))).publicKey
          )
        )
      )
    )

  private def fnDsaEnv(header: Hash32, seating: LeiosSeating = fnDsaSeating()): LeiosCertEnv =
    env(current = 114, announced = 100)
      .copy(
        announcedInBlockHeader = header,
        leiosCommittee = Eval.later(DijkstraLeiosCert.committee(seating))
      )

  private def dingoCert(list: Bytes = dingo.voteList): Certificate =
    Certificate(
      right(Signers.fromBytes(dingo.signers).toRight("signers")),
      right(CertificateSignature.decoded(list))
    )

  test("an FN-DSA-512 committee certifies the EB with Dingo's certificate of its votes") {
    passes(fnDsaEnv(dingoHash), dingoCert())
  }

  test(
    "an FN-DSA-512 certificate over another hash, or whose list Dingo refuses, is an invalid signature"
  ) {
    assertEquals(
      refused(fnDsaEnv(otherHash), dingoCert()),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
    val notAscending = DingoFnDsaVoteVectors.listCases
      .find(_.name == "not ascending")
      .getOrElse(fail("no such case"))
    assertEquals(
      refused(fnDsaEnv(dingoHash), dingoCert(notAscending.list)),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
  }

  test("a signer of an FN-DSA-512 seat without a key is LeiosCertSignersWithoutKey") {
    assertEquals(
      refused(fnDsaEnv(dingoHash, fnDsaSeating(keyless = Set(2))), dingoCert()),
      NonEmptyChain.one(
        DijkstraLeiosCertPredFailure.LeiosCertSignersWithoutKey[Dijkstra](
          NonEmptyVector.one(Unsigned.wrapping[W16](BigInt(2)))
        )
      )
    )
  }

  test(
    "a BLS certificate does not certify for an FN-DSA-512 committee, nor Dingo's for a BLS one"
  ) {
    assertEquals(
      refused(fnDsaEnv(headerHash), good),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
    // three of the four BLS seats, the weight the threshold asks: the vote list is no BLS signature
    val threeVoters = DingoFnDsaVoteVectors.listCases
      .find(_.name == "valid: voters 0, 1 and 2")
      .getOrElse(fail("no such case"))
    val listed = Certificate(
      right(Signers.fromBytes(threeVoters.signers).toRight("signers")),
      right(CertificateSignature.decoded(threeVoters.list))
    )
    assertEquals(
      refused(env(current = 114, announced = 100).copy(announcedInBlockHeader = dingoHash), listed),
      NonEmptyChain.one(DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature[Dijkstra]())
    )
  }
