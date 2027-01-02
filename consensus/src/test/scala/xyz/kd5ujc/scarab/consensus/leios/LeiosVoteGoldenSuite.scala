// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import xyz.kd5ujc.scarab.crypto.bls.BlsOnly

import java.nio.file.Files
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{
  Committee,
  MinSig,
  RbHash,
  Seat,
  SeatId,
  SecretKey,
  Seed,
  VerificationKey,
  Vote,
  Weight
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{dir, right}

/** The vote this node signs against the reference's own: `fixtures/leios/bls/LeiosVote.golden.cbor`
  * is `typicalVote` of ouroboros-consensus 2416493b (`Test/Consensus/Cardano/Golden.hs:57-62` in
  * `ouroboros-consensus-cardano/test/cardano-test`), `signLeiosVote` of the key
  * `generateWith genLeiosSigningKey 42` at seat 1000 over the hash `[0 .. 31]`. That key is made
  * again here, as the reference's test library makes it, so the signature is the reference's
  * signing of the same key and message, byte for byte.
  *
  * That build signed the hash's CBOR encoding (`58 20` and the 32 bytes), as rc-2026w48 still did
  * (ouroboros-consensus 55fd85049); the vote this node signs is over the 32 bytes alone
  * ([[RbHash.signable]]), so the golden signature is checked over the CBOR here, and the golden
  * vote, which no longer counts, is refused.
  *
  * `generateWith gen seed = unGen gen (mkQCGen seed) 30` (cardano-base c1e1ed8d
  * `cardano-crypto-leios/testlib/Test/Cardano/Crypto/Leios/Gen.hs:162-163`), and
  * `genLeiosSigningKey` binds `genKeyDSIGN` to `arbitrarySeedOfSize 32` (`Gen.hs:50-53`), which is
  * `vector 32` of `arbitrary :: Gen Word8` (`cardano-crypto-class/testlib/Test/Crypto/Util.hs:
  * 209-215`). In QuickCheck a bind gives its left side the first half of a split and its right side
  * the second, `vector` is `replicateM`, which binds each element before the rest, and a `Word8` at
  * size 30 is `chooseInt64 (0, 255)`, a bind over `chooseUpTo 255`, `bitmaskWithRejection64'` of
  * splitmix on the generator it is given. `mkQCGen` is `mkSMGen`, [[StdGen.mk]].
  */
class LeiosVoteGoldenSuite extends munit.FunSuite:

  /** `arbitrary :: Gen Word8` at size 30 on `g`. */
  private def word8(g: StdGen): Byte = g.split._1.uniformR(0L, 255L)._1.toByte

  /** `vector n` of `word8`: each element on the first half of a split, the rest on the first half
    * of a split of the second.
    */
  private def bytes(n: Int, g: StdGen): Vector[Byte] =
    Vector
      .unfold((n, g)) { (left, at) =>
        Option.when(left > 0) {
          val (element, rest) = at.split
          (word8(element), (left - 1, rest.split._1))
        }
      }

  /** `generateWith genLeiosSigningKey 42`. */
  private lazy val goldenKey: SecretKey =
    val seed = bytes(32, StdGen.mk(42L).split._1)
    right(SecretKey.generate(right(Seed.fromBytes(Bytes.wrap(seed.toArray)))))

  private lazy val golden: Bytes =
    Bytes.wrap(Files.readAllBytes(dir.resolve("LeiosVote.golden.cbor")))

  private val hash: RbHash = RbHash.fromBytes(Bytes.wrap(Array.tabulate[Byte](32)(_.toByte))).get
  private val seat: SeatId = right(SeatId.fromInt(1000))

  /** The message the golden vote is over: the CBOR encoding of [[hash]]. */
  private val cborOfHash: Bytes = Bytes.wrap(Array[Byte](0x58, 0x20)) ++ hash.bytes

  test(
    "the reference's key, signing the CBOR of its hash, gives the golden signature, byte for byte"
  ) {
    val vote = right(Vote.decode(golden))
    assertEquals(vote.announcingRbHash, hash)
    assertEquals(vote.voter, seat)
    assertEquals(right(MinSig.sign(goldenKey, cborOfHash)), BlsOnly.signature(vote))
    assertEquals(Vote(hash, seat, right(MinSig.sign(goldenKey, cborOfHash))).encode, golden)
  }

  test("the vote this node signs with the reference's key is over the hash's 32 bytes") {
    val vk = right(VerificationKey.derive(goldenKey))
    val ours = right(Vote.sign(goldenKey, seat, hash))
    assertNotEquals(ours.encode, golden)
    assertEquals(MinSig.verify(vk, hash.bytes, BlsOnly.signature(ours)), Right(()))
  }

  test(
    "the golden vote, over the CBOR of its hash, is refused against a committee holding its key"
  ) {
    val vk = right(VerificationKey.derive(goldenKey))
    val weight = Weight(Rational(1, 4))
    val committee = right(
      Committee.honoured(
        Vector.fill(1000)(Seat(Weight(Rational(3, 4000)), None)) :+ Seat(weight, Some(vk))
      )
    )
    assertEquals(committee.seatOf(vk), Some(seat))
    assertEquals(
      VoteInvalid.validate(committee, right(Vote.decode(golden))),
      Right(Left(VoteInvalid.InvalidSignature))
    )
    assertEquals(
      VoteInvalid.validate(committee, right(Vote.sign(goldenKey, seat, hash))),
      Right(Right(weight))
    )
  }
