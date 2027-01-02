// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.bls.{DingoFnDsaVoteVectors as V, FnDsaVoteKey}
import xyz.kd5ujc.scarab.ledger.{
  Credential as FlatCredential,
  PoolParams,
  RewardAccount,
  TestLedger
}
import xyz.kd5ujc.scarab.ledger.era.EraCertState
import xyz.kd5ujc.scarab.ledger.era.dijkstra.{DijkstraCorpus, DijkstraState}
import xyz.kd5ujc.scarab.ledger.era.rules.{DijkstraEpoch, EpochGovState, NewEpochGovState}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The FN-DSA-512 voting keys of Dingo's post-quantum prototype through Dijkstra's EPOCH: genesis
  * pools that hold the keys the genesis registered in epoch 0 ([[GenesisVoteKey.registered]], dingo
  * 679bebd `ledger/genesis_set.go:137-142`), one of which registers again without a key, one with a
  * BLS key, and one that retires. A registration without a key drops the pool's key when POOLUPDATE
  * adopts it (`ledger/pools_set.go:266-314`), after SNAP took the mark snapshot with the key, so
  * the committee the next mark snapshot seats is the first without it (dingo
  * `ledger/snapshot/rotation.go:296-395`, the parameters in effect during the ended epoch). An
  * FN-DSA-512 key is never a BLS key hash.
  *
  * The state is [[DijkstraEpochPoolUpdateSuite]]'s: the empty one of the testnet's parameters with
  * four pools, each with a delegator whose account balance is its stake, after one boundary.
  */
class DijkstraFnDsaVoteKeySuite extends FunSuite:
  private given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
  private val certs = EraCertState.dijkstra
  private val accounts = DijkstraState.accounts

  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))
  private def credential(b: Int): Credential[Staking] =
    right(Convert.credential[Staking](FlatCredential.Key(bytes(28, b))))

  private def poolParams(n: Int): PoolParams = PoolParams(
    bytes(28, n),
    bytes(32, n),
    100,
    340000000,
    Rational.zero,
    RewardAccount(0, FlatCredential.Key(bytes(28, 0x40 + n))),
    Set(bytes(28, 0x30 + n)),
    Bytes.empty,
    None
  )
  private def poolId(n: Int): KeyHash[StakePool] = right(Convert.keyHash[StakePool](bytes(28, n)))
  private def delegator(n: Int): Credential[Staking] = credential(0x20 + n)
  private def rewardAccount(n: Int): Credential[Staking] = credential(0x40 + n)

  private def registered(
      c: Credential[Staking],
      balance: Long,
      pool: Option[KeyHash[StakePool]]
  )(a: Accounts[Dijkstra]): Accounts[Dijkstra] =
    val fresh = accounts.mkConwayAccountState(CompactCoin.fromUnsigned(2000000L))
    val state = accounts.stakePoolDelegationAccountStateL.replace(pool)(
      accounts.balanceAccountStateL.replace(CompactCoin.fromUnsigned(balance))(fresh)
    )
    accounts.accountsMapL.modify(_.updated(c, state))(a)

  private def withAccounts(s: EpochGovState[Dijkstra])(
      f: Accounts[Dijkstra] => Accounts[Dijkstra]
  ): EpochGovState[Dijkstra] =
    val ls = s.es.ls
    val cert = certs.certDStateL.modify(ds => ds.copy(accounts = f(ds.accounts)))(ls.cert)
    s.copy(es = s.es.copy(ls = ls.copy[Dijkstra](cert = cert)))

  private def withPState(s: EpochGovState[Dijkstra])(f: PState => PState): EpochGovState[Dijkstra] =
    val ps = f(EraLedger.pState(s.es.ls))
    val keyed = PState.populateBlsKeyHashes(Translate.populateVRFKeyHashes(ps))
    s.copy(es = s.es.copy(ls = EraLedger.withPState(s.es.ls, keyed)))

  private def pState(s: EpochGovState[Dijkstra]): PState = EraLedger.pState(s.es.ls)

  private val e0 = EpochNo.fromUnsigned(10L)
  private def next(e: EpochNo): EpochNo = right(EpochNo.fromBigInt(e.toBigInt + 1))
  private val e1 = next(e0)
  private val e2 = next(e1)
  private val e3 = next(e2)
  private val e4 = next(e3)

  private def epoch(s: EpochGovState[Dijkstra], e: EpochNo): EpochGovState[Dijkstra] =
    right(Sts(DijkstraEpoch.sts)(TestLedger.globals, (), s, e))

  private def voteKey(b: Bytes): FnDsaVoteKey = FnDsaVoteKey.fromBytes(b).getOrElse(fail("no key"))
  private lazy val keys: Vector[FnDsaVoteKey] = V.registrations.map(r => voteKey(r.publicKey))
  private lazy val genesisKeys: Map[Int, FnDsaVoteKey] =
    Map(1 -> keys(0), 2 -> keys(1), 3 -> keys(0), 4 -> keys(1))
  private val genesisEpoch = EpochNo.fromUnsigned(0L)

  /** Four genesis pools, each with its FN-DSA-512 key and its delegator of `n` thousand ada. */
  private lazy val start: EpochGovState[Dijkstra] =
    val nes = Build.dijkstra(e0, DijkstraCorpus.testnetStored)
    val es = nes.es.copy(snapshots = SnapShots.emptyOf(StateLayout.Leios))
    val s0 = EpochGovState(es, NewEpochGovState.record.get(nes))
    val pools = (1 to 4).map { n =>
      poolId(n) -> right(
        Convert.poolState(
          poolParams(n),
          GenesisVoteKey.FnDsa512(genesisKeys(n)).registered(genesisEpoch),
          CompactCoin.fromUnsigned(500000000L),
          Sorted.set(List(delegator(n)))
        )
      )
    }
    val withPools = withPState(s0)(_.copy(stakePools = Sorted.map(pools)))
    val funded = withAccounts(withPools)(a =>
      (1 to 4).foldLeft(a)((a, n) =>
        registered(rewardAccount(n), 0L, None)(
          registered(delegator(n), n * 1000000000L, Some(poolId(n)))(a)
        )
      )
    )
    epoch(funded, e1)

  private val blsKey = BlsKey(bytes(96, 0x5b), bytes(48, 0x5c))

  /** In epoch 1: pool 1 registers again without a key, pool 2 with a BLS key, and pool 3 retires at
    * epoch 3; pool 4 keeps its parameters.
    */
  private lazy val changed: EpochGovState[Dijkstra] =
    def future(n: Int, key: PoolParamsBlsKey) =
      right(Convert.stakePoolParams(poolParams(n), key, None))
    withPState(start)(ps =>
      ps.copy(
        future = ps.future
          .updated(poolId(1), future(1, PoolParamsBlsKey.Leios(None)))
          .updated(poolId(2), future(2, PoolParamsBlsKey.Leios(Some(blsKey)))),
        retiring = ps.retiring.updated(poolId(3), e3)
      )
    )

  private lazy val b2 = epoch(changed, e2)
  private lazy val b3 = epoch(b2, e3)
  private lazy val b4 = epoch(b3, e4)

  private def key(s: EpochGovState[Dijkstra], n: Int): Option[PoolBlsKey] =
    pState(s).stakePools.get(poolId(n)).map(_.blsKey)

  private def fnDsa(n: Int): PoolBlsKey =
    PoolBlsKey.Leios(Some(BlsKeyState(PoolVoteKey.FnDsa512(genesisKeys(n)), genesisEpoch)))

  test("the genesis pools hold their FN-DSA-512 keys, registered in epoch 0, and no BLS key hash") {
    (1 to 4).foreach(n => assertEquals(key(start, n), Some(fnDsa(n)), s"pool $n"))
    assertEquals(pState(start).blsKeyHashes, Sorted.emptySet[BlsVerKeyHash])
    (1 to 4).foreach(n =>
      assertEquals(start.es.snapshots.mark.pools(poolId(n)).blsKey, fnDsa(n), s"pool $n's mark")
    )
  }

  test("a registration without a key drops the key at the boundary that adopts it") {
    assertEquals(key(b2, 1), Some(PoolBlsKey.Leios(None)))
    // a BLS key is registered at the epoch after the boundary, as the reference's POOLUPDATE does
    assertEquals(key(b2, 2), Some(PoolBlsKey.Leios(Some(BlsKeyState.bls(blsKey.key, e3)))))
    assertEquals(key(b2, 4), Some(fnDsa(4)))
    assertEquals(pState(b2).blsKeyHashes, Sorted.set(List(BlsKey.hashKey(blsKey.key))))
  }

  test("a retired pool is gone with its key, which releases no BLS key hash") {
    assertEquals(key(b2, 3), Some(fnDsa(3)))
    assertEquals(key(b3, 3), None)
    assertEquals(pState(b3).blsKeyHashes, Sorted.set(List(BlsKey.hashKey(blsKey.key))))
  }

  private val age = right(EpochInterval.fromBigInt(BigInt(23)))
  private val size = right(LeiosCommitteeSize.fromBigInt(BigInt(4)))

  /** The keys of the committee the mark snapshot of `s` seats for the epoch after `taken`. */
  private def seatKeys(s: EpochGovState[Dijkstra], taken: EpochNo): Map[Int, Option[FnDsaVoteKey]] =
    val mark = s.es.snapshots.mark.pools
    val committeeEpoch = next(taken)
    val committee = right(LeiosCommitteeSelection.select(committeeEpoch, age, size, mark))
    val seated = LeiosCommitteeSelection.seatedPools(committee.seats.size, mark)
    right(
      LeiosVoteKeys.seatKeys(LeiosVoteKeys.FnDsa512, committee, mark, committeeEpoch, age)
    ) match
      case LeiosSeatKeys.FnDsa512(keys) =>
        seated
          .map(_._1)
          .zip(keys)
          .map((id, k) => (1 to 4).find(poolId(_) == id).getOrElse(fail(s"pool $id")) -> k)
          .toMap
      case LeiosSeatKeys.Bls => fail("a BLS seating")

  test(
    "the committee of the mark snapshot after the adopting boundary is the first without a key"
  ) {
    // mark snapshot of epoch 1, before the registrations: every pool's genesis key
    assertEquals(seatKeys(start, e1), (1 to 4).map(n => n -> Some(genesisKeys(n))).toMap)
    // of epoch 2: taken before POOLUPDATE adopted them, the genesis keys still
    assertEquals(seatKeys(b2, e2), (1 to 4).map(n => n -> Some(genesisKeys(n))).toMap)
    // of epoch 3: pool 1 keyless, pool 2's BLS key no FN-DSA-512 key, pool 3 retired
    assertEquals(
      seatKeys(b3, e3),
      Map(1 -> None, 2 -> None, 4 -> Some(genesisKeys(4)))
    )
    assertEquals(seatKeys(b4, e4), Map(1 -> None, 2 -> None, 4 -> Some(genesisKeys(4))))
  }

  test("a genesis key is honoured by the committees of epochs below the key age, not after") {
    val mark = b4.es.snapshots.mark.pools
    def keyOf4(committeeEpoch: EpochNo) =
      val committee = right(LeiosCommitteeSelection.select(committeeEpoch, age, size, mark))
      right(LeiosVoteKeys.seatKeys(LeiosVoteKeys.FnDsa512, committee, mark, committeeEpoch, age))
    assertEquals(
      keyOf4(EpochNo.fromUnsigned(22L)),
      LeiosSeatKeys.FnDsa512(Vector(Some(genesisKeys(4)), None, None))
    )
    assertEquals(
      keyOf4(EpochNo.fromUnsigned(23L)),
      LeiosSeatKeys.FnDsa512(Vector(None, None, None))
    )
  }
