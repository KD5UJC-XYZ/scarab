// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, parser}
import java.util.Base64
import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{DingoFnDsaVoteVectors as V, FnDsaVoteKey}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The FN-DSA-512 voting keys of a genesis of Dingo's post-quantum prototype, read as Dingo reads
  * them, and the keys of the seats of a committee seated from its pools. The keys and proofs are
  * those of Dingo's vectors ([[V]]).
  */
class LeiosVoteKeysSuite extends FunSuite:
  given ReferenceBuild = ReferenceBuild.Leios

  private def right[E, A](e: Either[E, A]): A = e.fold(err => fail(err.toString), identity)
  private def base64(b: Bytes): String = Base64.getEncoder.encodeToString(b.toArray)
  private def pool(n: Int): KeyHash[StakePool] =
    right(KeyHash.fromBytes[StakePool](Bytes.wrap(Array.fill[Byte](28)(n.toByte))))
  private def voteKey(b: Bytes): FnDsaVoteKey = FnDsaVoteKey.fromBytes(b).getOrElse(fail("no key"))

  private val seedHex = "64696e676f2d70712d6465766e65742d6c61762d706172616d732d7631000000"
  private lazy val keyOf = V.registrations.map(r => r.name -> r).toMap
  private lazy val first = keyOf("seq00-1f")
  private lazy val second = keyOf("ff-x32")

  private def leiosKey(key: Bytes, proof: Bytes): String =
    s"""{"publicKey": "${base64(key)}", "possessionProof": "${base64(proof)}"}"""

  private def genesis(leiosVotes: String, pools: (Int, String)*): Json =
    val entries = pools.map((n, body) => s""""${"%02x".format(n) * 28}": $body""").mkString(", ")
    right(
      parser.parse(
        s"""{"pqCrypto": {"enabled": true, "vrfParamsSeed": "$seedHex", "leiosVotes": "$leiosVotes"},
           | "staking": {"pools": {$entries}}}""".stripMargin
      )
    )

  test("a genesis of FN-DSA-512 votes holds each pool's key whose proof verifies, no other") {
    val read = GenesisPoolFields.leiosVoteKeys(
      genesis(
        "fn-dsa-512",
        1 -> s"""{"leiosKey": ${leiosKey(first.publicKey, first.proof)}}""",
        2 -> s"""{"leiosKey": ${leiosKey(second.publicKey, first.proof)}}""",
        3 -> s"""{"blsKey": null}""",
        4 -> s"""{"leiosKey": null}"""
      )
    )
    assertEquals(read, Right(LeiosVoteKeys.FnDsa512(Map(pool(1) -> voteKey(first.publicKey)))))
  }

  test("a genesis of BLS votes, or one the Haskell builds read, holds no FN-DSA-512 key") {
    val pools = 1 -> s"""{"leiosKey": ${leiosKey(first.publicKey, first.proof)}}"""
    assertEquals(GenesisPoolFields.leiosVoteKeys(genesis("", pools)), Right(LeiosVoteKeys.Bls))
    assertEquals(
      GenesisPoolFields.leiosVoteKeys(genesis("fn-dsa-512", pools))(using
        ReferenceBuild.Release11_2
      ),
      Right(LeiosVoteKeys.Bls)
    )
  }

  test("a field of a leiosKey that is not standard base64 with padding is refused") {
    val text = base64(first.publicKey).dropRight(1)
    assertEquals(
      GenesisPoolFields
        .leiosVoteKeys(
          genesis(
            "fn-dsa-512",
            1 -> s"""{"leiosKey": {"publicKey": "$text", "possessionProof": "${base64(
                first.proof
              )}"}}"""
          )
        )
        .left
        .map(_.problem),
      Left(ConfigProblem.GenesisPool(GenesisPoolFields.Error.Base64Text("publicKey", text)))
    )
  }

  test("on a network of FN-DSA-512 votes a pool with a leiosKey holds no BLS key") {
    val fnDsa = right(parser.parse(s"""{"leiosKey": ${leiosKey(first.publicKey, first.proof)}}"""))
    assertEquals(
      GenesisPoolFields
        .blsKey(StateLayout.Leios, xyz.kd5ujc.scarab.crypto.bls.VoteScheme.FnDsa512, fnDsa),
      Right(PoolParamsBlsKey.Leios(None))
    )
    assert(
      GenesisPoolFields.blsKey(StateLayout.Leios, fnDsa).isLeft,
      "a BLS network reads the FN-DSA-512 key as a BLS one, and refuses it"
    )
  }

  private val epoch = EpochNo.fromUnsigned(5L)
  private val age = right(EpochInterval.fromBigInt(BigInt(23)))

  private def snap(stake: Long, key: PoolBlsKey): StakePoolSnapShot =
    StakePoolSnapShot(
      CompactCoin.fromUnsigned(stake),
      Rational(BigInt(stake), BigInt(6)),
      Sorted.emptySet,
      Coin.zero,
      right(VRFVerKeyHash.fromBytes(Bytes.wrap(Array.fill[Byte](32)(7)))),
      key,
      Coin.zero,
      Coin.zero,
      Rational.zero,
      Word64.fromUnsigned(1L),
      Credential.KeyHashObj[Staking](
        right(KeyHash.fromBytes[Staking](Bytes.wrap(Array.fill[Byte](28)(9))))
      )
    )

  private val blsRegistered =
    PoolBlsKey.Leios(Some(BlsKeyState.bls(Bytes.wrap(new Array[Byte](96)), epoch)))

  /** Pool 1 of stake 1 and pool 2 of stake 3 with genesis keys, pool 3 of stake 2 with a BLS key.
    */
  private lazy val pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot] = Sorted.map(
    List(
      pool(1) -> snap(1, PoolBlsKey.Leios(None)),
      pool(2) -> snap(3, PoolBlsKey.Leios(None)),
      pool(3) -> snap(2, blsRegistered)
    )
  )

  private lazy val keys = LeiosVoteKeys.FnDsa512(
    Map(
      pool(1) -> voteKey(first.publicKey),
      pool(2) -> voteKey(second.publicKey),
      pool(3) -> voteKey(first.publicKey)
    )
  )

  private def committee(size: Int, at: EpochNo = epoch): LeiosCommittee =
    right(
      LeiosCommitteeSelection.select(
        at,
        age,
        right(LeiosCommitteeSize.fromBigInt(BigInt(size))),
        pools
      )
    )

  test("each seat takes its pool's genesis key, in the seats' order; a pool of a BLS key none") {
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, committee(3), pools, epoch, age),
      Right(
        LeiosSeatKeys.FnDsa512(
          Vector(Some(voteKey(second.publicKey)), None, Some(voteKey(first.publicKey)))
        )
      )
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, committee(2), pools, epoch, age),
      Right(LeiosSeatKeys.FnDsa512(Vector(Some(voteKey(second.publicKey)), None)))
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(LeiosVoteKeys.Bls, committee(3), pools, epoch, age),
      Right(LeiosSeatKeys.Bls)
    )
  }

  test("a genesis key, registered in epoch 0, is honoured while the epoch is below the key age") {
    val last = EpochNo.fromUnsigned(22L)
    val aged = EpochNo.fromUnsigned(23L)
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, committee(3, last), pools, last, age),
      Right(
        LeiosSeatKeys.FnDsa512(
          Vector(Some(voteKey(second.publicKey)), None, Some(voteKey(first.publicKey)))
        )
      )
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, committee(3, aged), pools, aged, age),
      Right(LeiosSeatKeys.FnDsa512(Vector(None, None, None)))
    )
  }

  test("a committee that is not the one the pools seat is refused") {
    val seated = committee(3)
    val reweighted = LeiosCommittee(
      seated.seats.updated(1, seated.seats(1).copy(weight = Rational(BigInt(1), BigInt(7))))
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, reweighted, pools, epoch, age),
      Left(LeiosCommitteeError.SeatsNotOfPools)
    )
    val larger = LeiosCommittee(seated.seats :+ seated.seats(0))
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, larger, pools, epoch, age),
      Left(LeiosCommitteeError.SeatsNotOfPools)
    )
    val old = pools.updated(pool(2), snap(3, PoolBlsKey.Node11_1))
    assertEquals(
      LeiosVoteKeys.seatKeys(keys, seated, old, epoch, age),
      Left(LeiosCommitteeError.LayoutMismatch(pool(2)))
    )
  }
