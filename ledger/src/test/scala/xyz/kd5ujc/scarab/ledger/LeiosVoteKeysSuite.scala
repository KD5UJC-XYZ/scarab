// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, parser}
import java.util.Base64
import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{DingoFnDsaVoteVectors as V, FnDsaVoteKey, VoteScheme}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}

/** The FN-DSA-512 voting keys of a genesis of Dingo's post-quantum prototype, read as Dingo reads
  * them and registered with their pools, and the keys of the seats of a committee seated from the
  * pools' snapshots. The keys and proofs are those of Dingo's vectors ([[V]]).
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

  private def genesis(leiosVotes: String): Json =
    right(
      parser.parse(
        s"""{"pqCrypto": {"enabled": true, "vrfParamsSeed": "$seedHex", "leiosVotes": "$leiosVotes"}}"""
      )
    )

  private def poolJson(body: String): Json = right(parser.parse(body))

  private def fnDsaVoteKey(body: String): Either[ConfigError, rules.GenesisVoteKey] =
    GenesisPoolFields.voteKey(StateLayout.Leios, VoteScheme.FnDsa512, poolJson(body))

  test("a genesis chooses its vote scheme; the Haskell builds read BLS votes whatever it says") {
    assertEquals(
      GenesisPoolFields.leiosVoteKeys(genesis("fn-dsa-512")),
      Right(LeiosVoteKeys.FnDsa512)
    )
    assertEquals(GenesisPoolFields.leiosVoteKeys(genesis("")), Right(LeiosVoteKeys.Bls))
    assertEquals(
      GenesisPoolFields.leiosVoteKeys(genesis("fn-dsa-512"))(using ReferenceBuild.Release11_2),
      Right(LeiosVoteKeys.Bls)
    )
  }

  test("a genesis pool of FN-DSA-512 votes holds its key whose proof verifies, else none") {
    assertEquals(
      fnDsaVoteKey(s"""{"leiosKey": ${leiosKey(first.publicKey, first.proof)}}"""),
      Right(rules.GenesisVoteKey.FnDsa512(voteKey(first.publicKey)))
    )
    val keyless = Right(rules.GenesisVoteKey.Params(PoolParamsBlsKey.Leios(None)))
    // another key's proof, as `verifiedPQLeiosKey` refuses it
    assertEquals(
      fnDsaVoteKey(s"""{"leiosKey": ${leiosKey(second.publicKey, first.proof)}}"""),
      keyless
    )
    assertEquals(fnDsaVoteKey("""{"blsKey": null}"""), keyless)
    assertEquals(fnDsaVoteKey("""{"leiosKey": null}"""), keyless)
    assertEquals(fnDsaVoteKey("""{}"""), keyless)
  }

  test("the genesis registers a pool's FN-DSA-512 key in the state's epoch, as a BLS one") {
    val key = voteKey(first.publicKey)
    val start = EpochNo.fromUnsigned(0L)
    assertEquals(
      rules.GenesisVoteKey.FnDsa512(key).registered(start),
      PoolBlsKey.Leios(Some(BlsKeyState(PoolVoteKey.FnDsa512(key), start)))
    )
    assertEquals(
      rules.GenesisVoteKey.Params(PoolParamsBlsKey.Leios(None)).registered(start),
      PoolBlsKey.Leios(None)
    )
  }

  test("a field of a leiosKey that is not standard base64 with padding is refused") {
    val text = base64(first.publicKey).dropRight(1)
    assertEquals(
      fnDsaVoteKey(
        s"""{"leiosKey": {"publicKey": "$text", "possessionProof": "${base64(first.proof)}"}}"""
      ).left.map(_.problem),
      Left(ConfigProblem.GenesisPool(GenesisPoolFields.Error.Base64Text("publicKey", text)))
    )
  }

  test("a BLS network, and the 11.1 layout, read a pool's key as the parameters hold it") {
    val fnDsa = poolJson(s"""{"leiosKey": ${leiosKey(first.publicKey, first.proof)}}""")
    assert(
      GenesisPoolFields.voteKey(StateLayout.Leios, VoteScheme.Bls, fnDsa).isLeft,
      "a BLS network reads the FN-DSA-512 key as a BLS one, and refuses it"
    )
    assertEquals(
      GenesisPoolFields.voteKey(StateLayout.Node11_1, VoteScheme.FnDsa512, fnDsa),
      Right(rules.GenesisVoteKey.Params(PoolParamsBlsKey.Node11_1))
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

  private def fnDsaRegistered(key: Bytes): PoolBlsKey =
    PoolBlsKey.Leios(
      Some(BlsKeyState(PoolVoteKey.FnDsa512(voteKey(key)), EpochNo.fromUnsigned(0L)))
    )

  /** Pool 1 of stake 1 and pool 2 of stake 3 with genesis keys, pool 3 of stake 2 with a BLS key,
    * pool 4 of stake 1 keyless, as a genesis pool that registered again without a key is.
    */
  private lazy val pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot] = Sorted.map(
    List(
      pool(1) -> snap(1, fnDsaRegistered(first.publicKey)),
      pool(2) -> snap(3, fnDsaRegistered(second.publicKey)),
      pool(3) -> snap(2, blsRegistered),
      pool(4) -> snap(1, PoolBlsKey.Leios(None))
    )
  )

  private val scheme = LeiosVoteKeys.FnDsa512

  private def committee(size: Int, at: EpochNo = epoch): LeiosCommittee =
    right(
      LeiosCommitteeSelection.select(
        at,
        age,
        right(LeiosCommitteeSize.fromBigInt(BigInt(size))),
        pools
      )
    )

  test("each seat takes its pool's registered key, in the seats' order; a BLS or no key none") {
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, committee(4), pools, epoch, age),
      Right(
        LeiosSeatKeys.FnDsa512(
          Vector(Some(voteKey(second.publicKey)), None, Some(voteKey(first.publicKey)), None)
        )
      )
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, committee(2), pools, epoch, age),
      Right(LeiosSeatKeys.FnDsa512(Vector(Some(voteKey(second.publicKey)), None)))
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(LeiosVoteKeys.Bls, committee(4), pools, epoch, age),
      Right(LeiosSeatKeys.Bls)
    )
  }

  test("a genesis key, registered in epoch 0, is honoured while the epoch is below the key age") {
    val last = EpochNo.fromUnsigned(22L)
    val aged = EpochNo.fromUnsigned(23L)
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, committee(4, last), pools, last, age),
      Right(
        LeiosSeatKeys.FnDsa512(
          Vector(Some(voteKey(second.publicKey)), None, Some(voteKey(first.publicKey)), None)
        )
      )
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, committee(4, aged), pools, aged, age),
      Right(LeiosSeatKeys.FnDsa512(Vector(None, None, None, None)))
    )
  }

  test("a committee that is not the one the pools seat is refused") {
    val seated = committee(4)
    val reweighted = LeiosCommittee(
      seated.seats.updated(1, seated.seats(1).copy(weight = Rational(BigInt(1), BigInt(7))))
    )
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, reweighted, pools, epoch, age),
      Left(LeiosCommitteeError.SeatsNotOfPools)
    )
    val larger = LeiosCommittee(seated.seats :+ seated.seats(0))
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, larger, pools, epoch, age),
      Left(LeiosCommitteeError.SeatsNotOfPools)
    )
    val old = pools.updated(pool(2), snap(3, PoolBlsKey.Node11_1))
    assertEquals(
      LeiosVoteKeys.seatKeys(scheme, seated, old, epoch, age),
      Left(LeiosCommitteeError.LayoutMismatch(pool(2)))
    )
  }
