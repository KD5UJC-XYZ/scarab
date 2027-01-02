// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{PoolParams, RewardAccount, TestLedger}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.DijkstraNotYet

/** Dijkstra's POOLREAP and POOLUPDATE at an epoch boundary (cardano-ledger df9c5805
  * `Dijkstra/Rules/PoolReap.hs:77-185`, `Dijkstra/Rules/PoolUpdate.hs:69-91`, ledger #6310):
  * POOLREAP retires the pools retiring at the epoch in the state they are in and releases the VRF
  * and BLS key hashes the pools stop using; every pool's future parameters stay pending until
  * POOLUPDATE adopts those of the pools still registered, after SNAP. The voting key a pool holds
  * once its future parameters take effect: `mkStakePoolState` (`State/StakePool.hs:316-351`), whose
  * `registerBlsKey` keeps the registration epoch of the key the pool holds, starts a new key's at
  * the epoch after the one reaped into (`succ e`, `PoolUpdate.hs:76-88`), and leaves a pool whose
  * parameters carry none without one. Shelley's rule passes `SNothing`
  * (`Shelley/Rules/PoolReap.hs:144-152`, 9df9f98c): every key is new. At cardano-ledger 7e72138b
  * the retiring pools adopted their future parameters in POOLREAP, and POOLUPDATE released the
  * other pools' keys.
  */
class DijkstraPoolReapSuite extends FunSuite:
  private given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra

  private val owner = TestLedger.key()
  private val vrf = Bytes(Vector.fill(32)(3.toByte))
  private val params = PoolParams(
    owner.hash,
    vrf,
    0,
    1,
    Rational.zero,
    RewardAccount(0, owner.credential),
    Set(owner.hash),
    Bytes.empty,
    None
  )
  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)
  private val id = right(Convert.keyHash[StakePool](params.operator))

  private def key(n: Int) =
    BlsKey(Bytes(Vector.fill(96)(n.toByte)), Bytes(Vector.fill(48)(n.toByte)))
  private val registeredIn = EpochNo.fromUnsigned(3L)
  private val reaped = EpochNo.fromUnsigned(7L)

  /** A pool holding `held`, its future parameters carrying `future`, through POOLREAP into epoch 7
    * and then POOLUPDATE, as Dijkstra's EPOCH runs them (`Dijkstra/Rules/Epoch.hs:161-176,
    * 249-258`, cardano-ledger df9c5805).
    */
  private def reap(
      held: PoolBlsKey,
      future: PoolParamsBlsKey
  ): Either[TickFailure, PoolBlsKey] =
    val ls = xyz.kd5ujc.scarab.ledger.state.Build
      .ledgerState[Dijkstra](xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.testnetStored)
    val pool = right(
      Convert.poolState(
        params,
        held,
        CompactCoin.fromUnsigned(5L),
        Sorted.emptySet[Credential[Staking]]
      )
    )
    val ps = Empty.pState.copy(
      vrfKeyHashes = Sorted.map(List(right(VRFVerKeyHash.fromBytes(vrf)) -> NonZero.oneWord)),
      stakePools = Sorted.map(List(id -> pool)),
      future = Sorted.map(List(id -> Build.stakePoolParams(params, future)))
    )
    val cert = EraLedger.withPState(ls, ps).cert
    Sts(DijkstraPoolReap.sts)(
      TestLedger.globals,
      (),
      PoolreapState(ls.utxo, ChainAccountState(Coin(0), Coin(0)), cert),
      reaped
    )
      .flatMap { after =>
        val p = EraLedger.pState(LedgerState[Dijkstra](after.cert, after.utxo, None))
        // POOLREAP leaves the future parameters of a pool that does not retire pending
        assertEquals(p.future.keySet, Set(id))
        assertEquals(p.stakePools(id).blsKey, held)
        DijkstraPoolUpdate.step(reaped, p)
      }
      .map { updated =>
        assertEquals(updated.future.size, 0)
        updated.stakePools(id).blsKey
      }

  private def held(n: Int) = PoolBlsKey.Leios(Some(BlsKeyState.bls(key(n).key, registeredIn)))

  /** The epoch after the one reaped into: POOLUPDATE's `succ e`. */
  private val updatedInto = EpochNo.fromUnsigned(8L)

  test("a re-registration with the key the pool holds keeps the epoch it was registered in") {
    assertEquals(reap(held(1), PoolParamsBlsKey.Leios(Some(key(1)))), Right(held(1)))
  }

  test("a re-registration with another key registers it at the epoch after the one reaped into") {
    assertEquals(
      reap(held(1), PoolParamsBlsKey.Leios(Some(key(2)))),
      Right(PoolBlsKey.Leios(Some(BlsKeyState.bls(key(2).key, updatedInto))))
    )
  }

  test("a pool without a key re-registered with one holds it from the epoch after the reap") {
    assertEquals(
      reap(PoolBlsKey.Leios(None), PoolParamsBlsKey.Leios(Some(key(1)))),
      Right(PoolBlsKey.Leios(Some(BlsKeyState.bls(key(1).key, updatedInto))))
    )
  }

  test("a pool with a key re-registered without one holds none") {
    assertEquals(reap(held(1), PoolParamsBlsKey.Leios(None)), Right(PoolBlsKey.Leios(None)))
  }

  test(
    "Shelley's adoption registers the parameters' key afresh, as `mkStakePoolState e SNothing`"
  ) {
    val pool = right(
      Convert.poolState(
        params,
        held(1),
        CompactCoin.fromUnsigned(5L),
        Sorted.emptySet[Credential[Staking]]
      )
    )
    def adopted(future: PoolParamsBlsKey) =
      PoolReap.shelleyAdopt(pool, Build.stakePoolParams(params, future), reaped)
    assertEquals(
      adopted(PoolParamsBlsKey.Leios(Some(key(1)))),
      Right(PoolBlsKey.Leios(Some(BlsKeyState.bls(key(1).key, reaped))))
    )
    assertEquals(adopted(PoolParamsBlsKey.Leios(None)), Right(PoolBlsKey.Leios(None)))
    assertEquals(adopted(PoolParamsBlsKey.Node11_1), Right(PoolBlsKey.Node11_1))
  }

  test("a pool or parameters of the 11.1 layout are not held in Dijkstra") {
    val notYet = Left(TickFailure.NotYet(DijkstraNotYet.LedgerState))
    assertEquals(reap(PoolBlsKey.Node11_1, PoolParamsBlsKey.Leios(Some(key(1)))), notYet)
    assertEquals(reap(held(1), PoolParamsBlsKey.Node11_1), notYet)
    assertEquals(reap(PoolBlsKey.Node11_1, PoolParamsBlsKey.Node11_1), notYet)
  }

  test("the BLS key hashes pools stop using are released, as the reference recomputes them") {
    // `releasedKeys`, `Dijkstra/Rules/PoolReap.hs:98-133`, and POOLUPDATE's post-condition
    // (`PoolUpdate.hs:43-48`), cardano-ledger df9c5805
    def pool(n: Int) = params.copy(
      operator = Bytes(Vector.fill(28)(n.toByte)),
      vrfKeyHash = Bytes(Vector.fill(32)(n.toByte))
    )
    def poolId(n: Int) = right(Convert.keyHash[StakePool](pool(n).operator))
    def state(n: Int, k: Option[Int]) = right(
      Convert.poolState(
        pool(n),
        PoolBlsKey.Leios(k.map(i => BlsKeyState.bls(key(i).key, registeredIn))),
        CompactCoin.fromUnsigned(5L),
        Sorted.emptySet[Credential[Staking]]
      )
    )
    def waiting(n: Int, k: Option[Int]) =
      poolId(n) -> Build.stakePoolParams(pool(n), PoolParamsBlsKey.Leios(k.map(key)))
    // 1 switches from key 1 to 2; 2 keeps 3; 3 drops 4; 4 retires with 5; 5 switches from 6 to 7
    // and retires; 6 takes 8
    val active =
      Vector(1 -> Some(1), 2 -> Some(3), 3 -> Some(4), 4 -> Some(5), 5 -> Some(6), 6 -> None)
    val ps0 = PState.populateBlsKeyHashes(
      Translate.populateVRFKeyHashes(
        Empty.pState.copy(
          stakePools = Sorted.map(active.map((n, k) => poolId(n) -> state(n, k))),
          future = Sorted.map(
            Vector(
              waiting(1, Some(2)),
              waiting(2, Some(3)),
              waiting(3, None),
              waiting(5, Some(7)),
              waiting(6, Some(8))
            )
          ),
          retiring = Sorted.map(Vector(poolId(4) -> reaped, poolId(5) -> reaped))
        )
      )
    )
    assertEquals(ps0.blsKeyHashes.toSet, (1 to 8).map(n => BlsKey.hash(key(n))).toSet)
    val ls = xyz.kd5ujc.scarab.ledger.state.Build
      .ledgerState[Dijkstra](xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.testnetStored)
    val after = right(
      Sts(DijkstraPoolReap.sts)(
        TestLedger.globals,
        (),
        PoolreapState(
          ls.utxo,
          ChainAccountState(Coin(0), Coin(0)),
          EraLedger.withPState(ls, ps0).cert
        ),
        reaped
      )
    )
    val reapedPs = EraLedger.pState(LedgerState[Dijkstra](after.cert, after.utxo, None))
    // POOLREAP: 1 releases 1 for 2, 3 releases 4 for none, 2 keeps 3, 6 takes 8 and releases
    // nothing; the retiring pools retire in the state they are in, 4 releasing 5, and 5 its active
    // 6 and the 7 it will never adopt; every future parameter stays pending
    assertEquals(reapedPs.stakePools.keySet, Set(1, 2, 3, 6).map(poolId))
    assertEquals(reapedPs.future.keySet, Set(1, 2, 3, 5, 6).map(poolId))
    assertEquals(reapedPs.blsKeyHashes.toSet, Set(2, 3, 8).map(n => BlsKey.hash(key(n))))
    // POOLUPDATE: the registered pools adopt theirs, 5's is dropped; it releases nothing
    val ps = right(DijkstraPoolUpdate.step(reaped, reapedPs))
    assertEquals(ps.future.size, 0)
    assertEquals(ps.blsKeyHashes.toSet, Set(2, 3, 8).map(n => BlsKey.hash(key(n))))
    assertEquals(ps.blsKeyHashes, PState.populateBlsKeyHashes(ps).blsKeyHashes)
  }

  test("a pool switching its VRF key releases its active reference in POOLREAP") {
    // `releasedKeys spsVrf sppVrf`, `PoolReap.hs:98-133`, cardano-ledger df9c5805: pool 1 switches
    // from VRF 1 to 2; pool 2 shares VRF 1 and stays; pool 3 retires with VRF 3, its future
    // parameters carrying 4
    def pool(n: Int, vrfOf: Int) = params.copy(
      operator = Bytes(Vector.fill(28)(n.toByte)),
      vrfKeyHash = Bytes(Vector.fill(32)(vrfOf.toByte))
    )
    def poolId(n: Int) = right(Convert.keyHash[StakePool](pool(n, n).operator))
    def state(n: Int, vrfOf: Int) = right(
      Convert.poolState(
        pool(n, vrfOf),
        PoolBlsKey.Leios(None),
        CompactCoin.fromUnsigned(5L),
        Sorted.emptySet[Credential[Staking]]
      )
    )
    def vrfHash(n: Int) = right(VRFVerKeyHash.fromBytes(Bytes(Vector.fill(32)(n.toByte))))
    val ps0 = Translate.populateVRFKeyHashes(
      Empty.pState.copy(
        stakePools = Sorted.map(
          Vector(poolId(1) -> state(1, 1), poolId(2) -> state(2, 1), poolId(3) -> state(3, 3))
        ),
        future = Sorted.map(
          Vector(
            poolId(1) -> Build.stakePoolParams(pool(1, 2), PoolParamsBlsKey.Leios(None)),
            poolId(3) -> Build.stakePoolParams(pool(3, 4), PoolParamsBlsKey.Leios(None))
          )
        ),
        retiring = Sorted.map(Vector(poolId(3) -> reaped))
      )
    )
    def counts(p: PState) = p.vrfKeyHashes.view.mapValues(_.value.bits).toMap
    assertEquals(
      counts(ps0),
      Map(vrfHash(1) -> 2L, vrfHash(2) -> 1L, vrfHash(3) -> 1L, vrfHash(4) -> 1L)
    )
    val ls = xyz.kd5ujc.scarab.ledger.state.Build
      .ledgerState[Dijkstra](xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.testnetStored)
    val after = right(
      Sts(DijkstraPoolReap.sts)(
        TestLedger.globals,
        (),
        PoolreapState(
          ls.utxo,
          ChainAccountState(Coin(0), Coin(0)),
          EraLedger.withPState(ls, ps0).cert
        ),
        reaped
      )
    )
    val reapedPs = EraLedger.pState(LedgerState[Dijkstra](after.cert, after.utxo, None))
    // pool 3 retired: its 3 and the 4 it will never adopt released; pool 1, still active with VRF
    // 1, released its reference to it already, pool 2's kept
    assertEquals(reapedPs.stakePools.keySet, Set(poolId(1), poolId(2)))
    assertEquals(reapedPs.stakePools(poolId(1)).vrf, vrfHash(1))
    assertEquals(counts(reapedPs), Map(vrfHash(1) -> 1L, vrfHash(2) -> 1L))
    val ps = right(DijkstraPoolUpdate.step(reaped, reapedPs))
    assertEquals(ps.stakePools(poolId(1)).vrf, vrfHash(2))
    assertEquals(counts(ps), Map(vrfHash(1) -> 1L, vrfHash(2) -> 1L))
    assertEquals(ps.vrfKeyHashes, Translate.populateVRFKeyHashes(ps).vrfKeyHashes)
  }

  test("a retiring pool retires with its active parameters, its deposit to their reward account") {
    // `EpochSpec.hs:106-121` ("retire with their active parameters at the next epoch boundary"),
    // cardano-ledger df9c5805: the pool re-registered with another reward account and key, then
    // retires at the boundary; its deposit goes back to the active parameters' account, registered,
    // not to the future parameters' (at 7e72138b the pool adopted those first, and the deposit went
    // to the treasury, their account not being registered); both keys are released, and the future
    // parameters are dropped by POOLUPDATE
    val accounts = xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraState.accounts
    val certs = xyz.kd5ujc.scarab.ledger.era.EraCertState.dijkstra
    val built = xyz.kd5ujc.scarab.ledger.state.Build
      .ledgerState[Dijkstra](xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraCorpus.testnetStored)
    val active = right(Convert.credential[Staking](owner.credential))
    val ls = built.copy[Dijkstra](cert =
      certs.certDStateL.modify(ds =>
        ds.copy(accounts =
          accounts.accountsMapL.modify(
            _.updated(active, accounts.mkConwayAccountState(CompactCoin.fromUnsigned(2000000L)))
          )(ds.accounts)
        )
      )(built.cert)
    )
    val other = TestLedger.key()
    val pool = right(
      Convert.poolState(
        params,
        held(1),
        CompactCoin.fromUnsigned(5L),
        Sorted.emptySet[Credential[Staking]]
      )
    )
    val futureParams = params.copy(rewardAccount = RewardAccount(0, other.credential))
    val ps0 = PState.populateBlsKeyHashes(
      Empty.pState.copy(
        vrfKeyHashes = Sorted.map(List(right(VRFVerKeyHash.fromBytes(vrf)) -> NonZero.oneWord)),
        stakePools = Sorted.map(List(id -> pool)),
        future = Sorted.map(
          List(id -> Build.stakePoolParams(futureParams, PoolParamsBlsKey.Leios(Some(key(2)))))
        ),
        retiring = Sorted.map(List(id -> reaped))
      )
    )
    val before = PoolreapState(
      UTxOState.deposited[Dijkstra].replace(Coin(5))(ls.utxo),
      ChainAccountState(Coin(0), Coin(0)),
      EraLedger.withPState(ls, ps0).cert
    )
    val after = right(Sts(DijkstraPoolReap.sts)(TestLedger.globals, (), before, reaped))
    val reapedLs = LedgerState[Dijkstra](after.cert, after.utxo, None)
    val ps = EraLedger.pState(reapedLs)
    assertEquals(ps.stakePools.size, 0)
    assertEquals(ps.retiring.size, 0)
    assertEquals(ps.blsKeyHashes.size, 0)
    assertEquals(ps.vrfKeyHashes.size, 0)
    assertEquals(ps.future.keySet, Set(id))
    // refunded, not unclaimed
    assertEquals(after.chainAccount.treasury, Coin(0))
    assertEquals(after.utxo.deposited, Coin(0))
    assertEquals(
      accounts.accountsMapL
        .get(certs.certDStateL.get(after.cert).accounts)
        .get(active)
        .map(accounts.balanceAccountStateL.get),
      Some(CompactCoin.fromUnsigned(5L))
    )
    assertEquals(right(DijkstraPoolUpdate.step(reaped, ps)).future.size, 0)
  }
