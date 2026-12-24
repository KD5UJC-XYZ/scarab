// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.Assertions
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  EnactState,
  GovActionId,
  PoolParams,
  Proposal,
  Proposals,
  PulsingSnapshot,
  RatifyState,
  RewardAccount,
  StoredProposals,
  TestLedger,
  Vote,
  Voter
}
import xyz.kd5ujc.scarab.ledger.TestLedger.{Key, body, out, params}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerPredFailure
import xyz.kd5ujc.scarab.ledger.state.*

/** A native Conway state and the transactions on it, for the suites of single obligations of the
  * ledger (#937, #938, #939): an account, a pool, a DRep and a committee as a test names them, and
  * a payment that carries certificates, votes or proposals, judged by Conway's LEDGER on its true
  * bytes with every failure kept.
  */
object ObligationFixture extends Assertions:
  val Ada: BigInt = 1000000

  /** The fee of [[pay]], and of any transaction under [[pparams]]. */
  val Fee: BigInt = 200

  def ok[A](e: Either[VocabError, A]): A = e.fold(v => fail(s"$v"), identity)
  def compact(n: BigInt): CompactCoin = ok(CompactCoin.fromBigInt(n))
  def epochNo(n: BigInt): EpochNo = ok(EpochNo.fromBigInt(n))
  def cred[R <: KeyRole](k: Key): Credential[R] = ok(Convert.credential[R](k.credential))
  def poolId(k: Key): KeyHash[StakePool] = ok(Convert.keyHash[StakePool](k.hash))

  /** The parameters of protocol version `major`: a fee of [[Fee]] whatever the size. */
  def pparams(major: Int = 10): node.ProtocolParams =
    params(major).copy(
      minFeeA = 0,
      minFeeB = Fee,
      drepDeposit = 500 * Ada,
      drepActivity = 20,
      govActionDeposit = 1000 * Ada,
      govActionLifetime = 6,
      costModels = Map(0 -> Vector(1, 2, 3), 1 -> Vector(4, 5, 6, 7), 2 -> Vector(8, 9))
    )

  /** An account with no pool, registered with `deposit`. */
  def account(
      deposit: BigInt = 2 * Ada,
      balance: BigInt = 0,
      drep: Option[DRep] = None
  ): ConwayAccountState =
    ConwayAccountState(compact(balance), compact(deposit), None, drep)

  /** A DRep registered with [[pparams]]' deposit, active until `expiry`. */
  def drepState(expiry: BigInt): DRepState =
    DRepState(epochNo(expiry), None, compact(500 * Ada), Sorted.emptySet)

  /** A pool of `operator`, its rewards and its refund paid to `account`'s. */
  def poolParams(operator: Key, account: Key): PoolParams =
    PoolParams(
      operator.hash,
      Blake2b.hash256.hash(operator.hash),
      pledge = 0,
      cost = 0,
      margin = Rational(1, 100),
      rewardAccount = RewardAccount(0, account.credential),
      owners = Set(operator.hash),
      relays = xyz.kd5ujc.scarab.codec.Bytes.empty,
      metadata = None
    )

  /** A pool of `operator`, its rewards and its refund paid to the operator's own account. */
  def poolParams(operator: Key): PoolParams = poolParams(operator, operator)

  /** `nes` with the pool registered. The keys of the pools' VRFs are counted from protocol version
    * 11 only (`hardforkConwayDisallowDuplicatedVRFKeys`, `Shelley/Era.hs:259-262`, in POOL,
    * `Shelley/Rules/Pool.hs:264-276`, cardano-ledger f649f975), which [[Build.pool]] does at every
    * version.
    */
  private def registered(
      nes: NewEpochState[Conway],
      p: PoolParams,
      deposit: BigInt,
      pp: node.ProtocolParams
  ): NewEpochState[Conway] =
    val pooled = Build.pool(nes, p, deposit)
    if pp.protocolMajor > 10 then pooled
    else
      ConwayNewEpochState.ls
        .andThen(ConwayLedgerState.pState)
        .modify(_.copy(vrfKeyHashes = Sorted.empty))(pooled)

  /** The state in epoch 5 with `pp` in force, `funds` as its UTxO and what else is given, the
    * deposits the obligation and the reserves what makes the total [[TestLedger.Supply]]. Nothing
    * is ratified in it: its first boundary enacts nothing, and leaves the committee as given.
    */
  def state(
      funds: Vector[(node.TxIn, node.TxOut)],
      accounts: Vector[(Credential[Staking], ConwayAccountState)] = Vector.empty,
      pools: Vector[(PoolParams, BigInt)] = Vector.empty,
      dreps: Vector[(Credential[DRepRole], DRepState)] = Vector.empty,
      proposals: Proposals = Proposals.empty,
      committee: Option[Committee] = None,
      committeeState: Vector[(Credential[ColdCommittee], CommitteeAuthorization)] = Vector.empty,
      pp: node.ProtocolParams = pparams()
  ): NewEpochState[Conway] =
    val funded = Build.funded(
      Build.nes[Conway](5, pp),
      funds.map((in, o) => in -> ConwayTestKit.stored(o)).toMap
    )
    val pooled = pools.foldLeft(funded) { case (nes, (p, deposit)) =>
      registered(nes, p, deposit, pp)
    }
    val built = ConwayNewEpochState.ls.modify(ls =>
      val cert = ConwayLedgerState.cert.get(ls)
      val certified = ConwayLedgerState.cert.replace(
        cert.copy(
          vState = cert.vState.copy(
            dreps = Sorted.map(dreps),
            committeeState = CommitteeState(Sorted.map(committeeState))
          ),
          dState = cert.dState.copy(accounts = ConwayAccounts(Sorted.map(accounts)))
        )
      )(ls)
      ConwayLedgerState.gov.modify(gov =>
        val enact = EnactState(
          committee,
          gov.constitution,
          pp,
          pp,
          treasury = 0,
          Map.empty,
          proposals.roots
        )
        gov.copy(
          proposals = StoredProposals.typed(proposals),
          committee = committee,
          drepPulsing = DRComplete(
            PulsingSnapshot.empty,
            RatifyState(enact, Vector.empty, Set.empty, delayed = false)
          )
        )
      )(certified)
    )(pooled)
    val held = NativeRules.obligation(built)
    val balances =
      ConwayNewEpochState.accounts.get(built).states.valuesIterator.map(_.balance.toBigInt).sum
    val reserves = Coin(TestLedger.Supply - built.es.ls.utxo.utxo.utxo.coin - held - balances)
    ConwayNewEpochState.reserves.replace(reserves)(
      ConwayNewEpochState.ls
        .andThen(LedgerState.utxo[Conway])
        .andThen(UTxOState.deposited[Conway])
        .replace(Coin(held))(built)
    )

  /** What each funding output of [[funds]] holds. */
  val Funds: BigInt = 10000 * Ada

  /** `count` outputs of `k`, one for each transaction of a test: `txIn(1)` onwards. */
  def funds(k: Key, count: Int): Vector[(node.TxIn, node.TxOut)] =
    (1 to count).toVector.map(i => TestLedger.txIn(i) -> out(k.address(), Funds))

  /** A transaction of `k` spending its funding output `in` ([[funds]]), the change back to it less
    * the fee and `net`: what the transaction pays into deposits less what it is refunded.
    */
  def pay(
      k: Key,
      in: Int,
      net: BigInt = 0,
      certificates: Vector[TestLedger.Cert] = Vector.empty,
      votes: Vector[(Voter, Vector[(GovActionId, Vote)])] = Vector.empty,
      proposals: Vector[Proposal] = Vector.empty,
      signers: Vector[Key] = Vector.empty
  ): ConwayTestKit.Built =
    val b = body(
      s"obligation $in",
      Vector(TestLedger.txIn(in)),
      Vector(out(k.address(), Funds - Fee - net)),
      Fee,
      certificates = certificates,
      votes = votes,
      proposals = proposals
    )
    ConwayTestKit.encode(
      TestLedger.tx(b, Vector.empty, TestLedger.Witnesses.empty, isValid = true),
      (k +: signers).distinct
    )

  /** The environment of a transaction in the first slot of `epoch`, of [[TestLedger.geometry]]. */
  def envAt(epoch: EpochNo): node.TxEnv =
    val geometry = TestLedger.geometry
    val e = epoch.toBigInt
    TestLedger.env.copy(
      slot = geometry.firstSlot(e),
      epoch = e,
      firstSlotNextEpoch = geometry.firstSlot(e + 1),
      stabilityWindow = geometry.stabilityWindow.toBigInt
    )

  /** Conway's LEDGER on `t` in the first slot of the epoch of `s`, every failure kept. */
  def judge(
      s: NewEpochState[Conway],
      t: ConwayTestKit.Built
  ): Either[Vector[LedgerPredFailure[Conway]], NewEpochState[Conway]] =
    ConwayTestKit.ledger(s, t, envAt(s.epoch))

  /** The state after `t`, whose deposits are the obligation. */
  def accepted(s: NewEpochState[Conway], t: ConwayTestKit.Built)(using
      munit.Location
  ): NewEpochState[Conway] =
    val next = judge(s, t).fold(f => fail(s"expected the transaction to be accepted: $f"), identity)
    assertEquals(next.es.ls.utxo.deposited.value, NativeRules.obligation(next))
    next

  /** `s` one epoch later. */
  def boundary(s: NewEpochState[Conway]): NewEpochState[Conway] =
    NativeRules.boundary(EraNes.InEra(ShelleyBasedEra.SConway, s)) match
      case EraNes.InEra(ShelleyBasedEra.SConway, next) => next
      case other => fail(s"the boundary left Conway: ${other.epoch}")

  def pools(s: NewEpochState[Conway]): PState = ConwayLedgerState.pState.get(s.es.ls)

  def accountOf(s: NewEpochState[Conway], k: Key): Option[ConwayAccountState] =
    ConwayNewEpochState.accounts.get(s).states.get(cred[Staking](k))

  def deposited(s: NewEpochState[Conway]): BigInt = s.es.ls.utxo.deposited.value

  def proposalsOf(s: NewEpochState[Conway]): Proposals =
    StoredProposals.stored(ConwayLedgerState.proposals.get(s.es.ls))
