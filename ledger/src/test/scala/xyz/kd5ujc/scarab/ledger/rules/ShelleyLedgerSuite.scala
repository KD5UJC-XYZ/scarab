// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.{NonEmptyMap, NonEmptySet}
import munit.FunSuite
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{
  Address,
  BootstrapWitness,
  Datum,
  GenDelegPair,
  NativeScript,
  ParamUpdate,
  PoolParams,
  Ptr,
  Redeemer,
  RewardAccount,
  Script,
  ScriptKind,
  TestLedger,
  TxEnv,
  TxOut,
  Update,
  Value,
  VotingPeriod
}
import xyz.kd5ujc.scarab.ledger.era.{
  IsPhase2Valid,
  Mismatch,
  PreConwayFailures,
  PreConwayPool,
  ProtVer,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  ShelleyDelegPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyPoolPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  TagMismatchDescription
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.given
import xyz.kd5ujc.scarab.ledger.TestLedger.*
import xyz.kd5ujc.scarab.ledger.testByteStrings

/** The LEDGER rules of Shelley, Allegra, Mary, Alonzo and Babbage on the era types, on one
  * transaction at a time and in every era, as the pool judges a submitted transaction
  * ([[PreConwayPool.ledger]]): the state is built natively ([[NativeRules.stateUnder]], [[Build]]),
  * the transaction is read by its era's decoder, and what the rules do with it is checked: its
  * refusal, every failure in the reference's order with its payload, and the state after it if it
  * is accepted, together with what the rules maintain incrementally and the reference defines: the
  * pools' delegators against the accounts, the accounts' pointers against the pointer map, the
  * instant stake against the UTxO and the deposits against the obligation.
  *
  * The suite's parameters ask a fee of 200 whatever a transaction's size, and its transactions are
  * judged at slot 550 (epoch 5 of the test era history: epochs of 100 slots, a stability window
  * `3k/f` of 12), unless a test says otherwise.
  */
class ShelleyLedgerSuite extends FunSuite:
  private given cats.Order[Bytes] = cats.Order.fromOrdering
  private val alice = key()
  private val bob = key()
  private val carol = key()
  private val ada = BigInt(1000000)
  private val at: TxEnv = TestLedger.env.copy(slot = 550)

  /** An era: its name, the protocol version its parameters have, and what its run takes. */
  private final class Case[E <: EraTag](
      val name: String,
      val pv: Int,
      witness: ShelleyBasedEra[E],
      ofE: PreConwayPool.Of[E],
      failuresE: PreConwayFailures[E],
      val certIs: CertState[E] =:= ShelleyCertState,
      val stakeIs: InstantStake[E] =:= ShelleyInstantStake,
      val govIs: GovState[E] =:= ShelleyGovState
  ):
    given era: ShelleyBasedEra[E] = witness
    given pool: PreConwayPool.Of[E] = ofE
    given failures: PreConwayFailures[E] = failuresE
    def f: PreConwayFailures[E] = failuresE

  private def caseOf[E <: EraTag](name: String, pv: Int)(using
      era: ShelleyBasedEra[E],
      pool: PreConwayPool.Of[E],
      f: PreConwayFailures[E],
      c: CertState[E] =:= ShelleyCertState,
      s: InstantStake[E] =:= ShelleyInstantStake,
      g: GovState[E] =:= ShelleyGovState
  ): Case[E] = Case[E](name, pv, era, pool, f, c, s, g)

  private val shelley = caseOf[Shelley]("Shelley", 2)
  private val allegra = caseOf[Allegra]("Allegra", 3)
  private val mary = caseOf[Mary]("Mary", 4)
  private val alonzo = caseOf[Alonzo]("Alonzo", 5)
  private val babbage = caseOf[Babbage]("Babbage", 7)
  private val eras: Vector[Case[?]] = Vector(shelley, allegra, mary, alonzo, babbage)

  /** One test body for every era, at the era's type. */
  private def forEras(f: [E <: EraTag] => Case[E] => Unit): Unit =
    eras.foreach { case c: Case[e] => f[e](c) }

  // ---- the native vocabulary of the keys

  private def staking(k: Key): Credential[Staking] =
    Convert.credential[Staking](k.credential).fold(e => fail(s"$e"), identity)

  private def poolId(k: Key): KeyHash[StakePool] =
    Convert.keyHash[StakePool](k.hash).fold(e => fail(s"$e"), identity)

  private def genesisId(b: Bytes): KeyHash[Genesis] =
    Convert.keyHash[Genesis](b).fold(e => fail(s"$e"), identity)

  private def compact(n: BigInt): CompactCoin =
    CompactCoin.fromBigInt(n).fold(e => fail(s"$e"), identity)

  private def coin(n: BigInt): Coin = Coin(n)

  private def epoch(n: Long): EpochNo = EpochNo.fromUnsigned(n)

  private def one(b: Bytes): NonEmptySet[Bytes] = NonEmptySet.one(b)

  // ---- the parts of a state the assertions read

  private def accounts[E <: EraTag](c: Case[E], n: NewEpochState[E]): ShelleyAccounts =
    c.certIs(n.es.ls.cert).dState.accounts

  private def pools[E <: EraTag](c: Case[E], n: NewEpochState[E]): PState =
    c.certIs(n.es.ls.cert).pState

  private def iRewards[E <: EraTag](c: Case[E], n: NewEpochState[E]): InstantaneousRewards =
    c.certIs(n.es.ls.cert).dState.iRewards

  private def gov[E <: EraTag](c: Case[E], n: NewEpochState[E]): ShelleyGovState =
    c.govIs(n.es.ls.utxo.gov)

  private def stake[E <: EraTag](c: Case[E], n: NewEpochState[E]): ShelleyInstantStake =
    c.stakeIs(n.es.ls.utxo.instantStake)

  private def utxo[E <: EraTag](n: NewEpochState[E]): node.Utxo = n.es.ls.utxo.utxo.utxo

  private def fees[E <: EraTag](n: NewEpochState[E]): BigInt = n.es.ls.utxo.fees.value

  private def deposited[E <: EraTag](n: NewEpochState[E]): BigInt = n.es.ls.utxo.deposited.value

  /** All the lovelace of a state: the UTxO, the pots, the deposits and the reward balances. */
  private def total[E <: EraTag](c: Case[E], n: NewEpochState[E]): BigInt =
    val u = n.es.ls.utxo
    utxo(n).valuesIterator.map(_.value.coin).sum + u.fees.value + u.deposited.value +
      n.es.chainAccount.treasury.value + n.es.chainAccount.reserves.value +
      accounts(c, n).states.valuesIterator.map(_.balance.toBigInt).sum + u.donation.value

  /** What the rules keep incrementally must be what the reference defines it as. */
  private def consistent[E <: EraTag](c: Case[E], n: NewEpochState[E]): Unit =
    import c.given
    val cert = c.certIs(n.es.ls.cert)
    assertEquals(Invariants.poolDelegators(cert), Vector.empty[Inconsistency], c.name)
    val held = cert.dState.accounts
    held.ptrs.foreach((p, k) => assertEquals(held.states.get(k).map(_.ptr), Some(p), c.name))
    val fromUtxo = ShelleyInstantStakeOps
      .update(ShelleyInstantStake(Sorted.empty, Sorted.empty), utxo(n).valuesIterator.toVector, Nil)
      .fold(e => fail(s"${c.name}: $e"), identity)
    assertEquals(stake(c, n), fromUtxo, c.name)
    assertEquals(deposited(n), NativeRules.obligation(n), c.name)

  // ---- the rules on one transaction

  /** A transaction's body, its signers and its other witnesses. */
  private final case class Signed(
      body: TestLedger.Body,
      signers: Vector[Key],
      witnesses: TestLedger.Witnesses = TestLedger.Witnesses.empty,
      isValid: Boolean = true,
      bootstrap: Bytes => Vector[BootstrapWitness] = _ => Vector.empty
  )

  /** The era's LEDGER on `t` from `s` under `ctx`, at the transaction index `txIx`: its failures,
    * or the state after it, which must be [[consistent]].
    */
  private def run[E <: EraTag](
      c: Case[E],
      s: NewEpochState[E],
      t: Signed,
      ctx: TxEnv = at,
      txIx: TxIx = TxIx.minBound
  ): Either[Vector[ShelleyLedgerPredFailure[E]], NewEpochState[E]] =
    import c.given
    PreConwayPool
      .ledger[E](s, t.body, t.signers, t.witnesses, t.isValid, ctx, t.bootstrap, txIx)
      .map { after =>
        consistent(c, after)
        after
      }

  private def accepted[E <: EraTag](
      c: Case[E],
      s: NewEpochState[E],
      t: Signed,
      ctx: TxEnv = at,
      txIx: TxIx = TxIx.minBound
  ): NewEpochState[E] =
    run(c, s, t, ctx, txIx).fold(
      f => fail(s"${c.name}: expected the transaction accepted: $f"),
      identity
    )

  /** The era's failures of the transaction, which must be refused. */
  private def refused[E <: EraTag](
      c: Case[E],
      s: NewEpochState[E],
      t: Signed,
      ctx: TxEnv = at
  ): Vector[ShelleyLedgerPredFailure[E]] =
    run(c, s, t, ctx).swap.getOrElse(fail(s"${c.name}: expected a refusal"))

  // ---- the states and the transactions

  private val coinIn = txIn(1)

  /** What an account holds when the test starts. */
  private final case class Held(balance: BigInt, deposit: BigInt)

  /** The parameters of the era of `c` with a fee of 200 for any transaction. */
  private def paramsOf[E <: EraTag](c: Case[E]) =
    TestLedger.params(c.pv).copy(minFeeA = 0, minFeeB = 200)

  /** The state of an era with `funds` as its UTxO, the accounts registered by no certificate (the
    * zero pointer and no entry in the pointer map), the pools of the operators with the pool
    * deposit and the genesis delegations; the deposits are taken out of the reserves.
    */
  private def base[E <: EraTag](
      c: Case[E],
      funds: Vector[(node.TxIn, TxOut)],
      held: Map[Key, Held] = Map.empty,
      operators: Vector[Key] = Vector.empty,
      genDelegs: Map[Bytes, GenDelegPair] = Map.empty,
      maxTxSize: BigInt = 16384
  ): NewEpochState[E] =
    import c.given
    val start = NativeRules.stateUnder[E](paramsOf(c).copy(maxTxSize = maxTxSize), funds)
    val pooled = operators.foldLeft(start)((n, op) => Build.pool(n, poolParams(op), poolDeposit))
    val ls = pooled.es.ls
    val cert = c.certIs(ls.cert)
    val ds = cert.dState
    val dState = ds.copy(
      accounts = ds.accounts.copy(states = Sorted.map(held.iterator.map { (k, h) =>
        staking(k) -> ShelleyAccountState(
          Ptr(0, 0, 0),
          compact(h.balance),
          compact(h.deposit),
          None
        )
      })),
      genDelegs = Sorted.map(genDelegs.iterator.map((k, p) => genesisId(k) -> p))
    )
    // the reference fills the VRF key-count map at protocol version 11, after these eras
    val pState = cert.pState.copy(vrfKeyHashes = c.certIs(start.es.ls.cert).pState.vrfKeyHashes)
    val deposits = held.values.map(_.deposit).sum + poolDeposit * operators.size
    val next = ls.copy[E](cert = c.certIs.flip(cert.copy(dState = dState, pState = pState)))
    pooled.copy(es =
      pooled.es.copy(
        ls = next.copy[E](utxo = next.utxo.copy[E](deposited = coin(deposits))),
        chainAccount = pooled.es.chainAccount
          .copy(reserves = coin(pooled.es.chainAccount.reserves.value - deposits))
      )
    )

  /** `n` with the UTxO (and the instant stake it makes) of `of`. */
  private def withUtxoOf[E <: EraTag](n: NewEpochState[E], of: NewEpochState[E]): NewEpochState[E] =
    val ls = n.es.ls
    val from = of.es.ls.utxo
    n.copy(es =
      n.es.copy(ls =
        ls.copy[E](utxo = ls.utxo.copy[E](utxo = from.utxo, instantStake = from.instantStake))
      )
    )

  private val rich = 10000 * ada
  private val poolDeposit = 500 * ada

  private def fundedBy(k: Key, coin: BigInt = rich, i: Int = 1) =
    Vector(txIn(i) -> out(k.address(), coin))

  /** A transaction of `k` spending `coinIn`, the change back to it, signed by `k` and `signers`. A
    * time to live, which Shelley's body requires, past the suite's slot.
    */
  private def pay(
      id: String,
      k: Key,
      funds: BigInt = rich,
      fee: BigInt = 200,
      extra: BigInt = 0,
      certificates: Vector[TestLedger.Cert] = Vector.empty,
      withdrawals: Map[RewardAccount, BigInt] = Map.empty,
      update: Option[Update] = None,
      signers: Vector[Key] = Vector.empty,
      ttl: Option[BigInt] = Some(1000)
  ): Signed =
    val b = body(
      id,
      Vector(coinIn),
      Vector(out(k.address(), funds - fee - extra + withdrawals.map(_._2).sum)),
      fee,
      certificates = certificates,
      withdrawals = withdrawals,
      update = update,
      ttl = ttl
    )
    Signed(b, (k +: signers).distinct)

  private def poolParams(operator: Key, cost: BigInt = 0): PoolParams =
    PoolParams(
      operator.hash,
      Blake2b.hash256.hash(operator.hash),
      pledge = 0,
      cost = cost,
      margin = Rational(1, 100),
      rewardAccount = RewardAccount(0, operator.credential),
      owners = Set(operator.hash),
      relays = Bytes.empty,
      metadata = None
    )

  // Held elsewhere: Alonzo's LEDGER not counting the collateral inputs and Babbage's refusing four
  // (`PreConwayUtxoPredicatesSuite` "collateral count is checked from Babbage, without redeemers,
  // either flag"); a payment accepted in every era and the refusals of an unbalanced, underpaid,
  // unsigned, unknown-input, too-small and late transaction in every era (`PreConwayRulesSuite`
  // "a balanced signed transfer is accepted in every era" and "rules reject unbalanced, underpaid,
  // unsigned and mis-timed transactions, as each era says").
  //
  // Not held for Babbage: the comparison of the flat LEDGER on `RuleT` with the reference's stack
  // (`Kleisli` over `StateT` over `Either`) on a registration with a delegation and on an underpaid
  // transaction went with the flat rules. The rules' independence of their interpreter is held for
  // TICK (`TickRulesSuite` "the rule is its own: RuleT and the reference stack (Kleisli over StateT
  // over Either) agree") and for Conway's LEDGER on the era types (`ConwayLedgerSuite` "the rules
  // are not tied to their interpreter: RuleT and the reference stack agree"); the outcomes of the
  // two Babbage transactions are held on `RuleT`: the registration with a delegation here ("a
  // stake key is registered with its pointer, delegated, then deregistered, in every era"), the
  // underpaid transaction in `PreConwayRulesSuite` "rules reject unbalanced, underpaid, unsigned and
  // mis-timed transactions, as each era says".

  // ---- UTXOW and UTXO

  test(
    "the stake of an output follows its address: the credential of a base address, the pointer of a pointer address"
  ) {
    val pointer = Address
      .decode(Bytes(0x40.toByte +: (alice.hash.value ++ Vector(7, 1, 0).map(_.toByte))))
      .fold(e => fail(e.toString), identity)
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = base(c, fundedBy(alice, 100 * ada))
          val t = Signed(
            body(
              "stake",
              Vector(coinIn),
              Vector(
                out(bob.baseAddress(carol), 40 * ada),
                out(pointer, 30 * ada),
                out(alice.address(), 30 * ada - 200)
              ),
              200,
              ttl = Some(1000)
            ),
            Vector(alice)
          )
          val next = stake(c, accepted(c, s, t))
          assertEquals(
            next.credentialStake.get(staking(carol)).map(_.toBigInt),
            Some(40 * ada),
            c.name
          )
          assertEquals(next.ptrStake.get(Ptr(7, 1, 0)).map(_.toBigInt), Some(30 * ada), c.name)
    )
  }

  // ---- DELEGS: registrations, delegations, pointers

  test("a stake key is registered with its pointer, delegated, then deregistered, in every era") {
    val third = TxIx.txIxFromIntegral(3).getOrElse(fail("no position 3"))
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val pool = key()
          val s = base(c, fundedBy(alice), operators = Vector(pool))
          val register = pay(
            "reg",
            alice,
            extra = 2 * ada,
            certificates = Vector(
              TestLedger.Cert.Register(bob.credential, None),
              TestLedger.Cert.Delegate(bob.credential, Some(pool.hash), None, None)
            ),
            signers = Vector(bob)
          )
          val s1 = accepted(c, s, register, txIx = third)
          // the pointer is the slot, the position of the transaction in the block and of the certificate
          val registered = accounts(c, s1)
          assertEquals(registered.ptrs.get(Ptr(550, 3, 0)), Some(staking(bob)), c.name)
          assertEquals(registered.states.get(staking(bob)).map(_.ptr), Some(Ptr(550, 3, 0)))
          assertEquals(registered.states.get(staking(bob)).flatMap(_.pool), Some(poolId(pool)))
          assertEquals(deposited(s1), 2 * ada + 500 * ada, c.name)
          val dereg = pay(
            "dereg",
            alice,
            extra = -2 * ada,
            certificates = Vector(TestLedger.Cert.Unregister(bob.credential, None)),
            signers = Vector(bob)
          )
          val s2 = accepted(c, withUtxoOf(s1, s), dereg)
          assertEquals(accounts(c, s2).states.get(staking(bob)), None, c.name)
          assertEquals(accounts(c, s2).ptrs.get(Ptr(550, 3, 0)), None, c.name)
          assertEquals(deposited(s2), 500 * ada, c.name)
    )
  }

  test(
    "a registered key cannot be registered again, an unknown one cannot delegate or be deregistered"
  ) {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val pool = key()
          val unknownPool = key()
          val s = base(
            c,
            fundedBy(alice),
            held = Map(bob -> Held(0, 2 * ada)),
            operators = Vector(pool)
          )
          def certify(cert: TestLedger.Cert, who: Key, deposit: BigInt = 0) =
            pay("cert", alice, extra = deposit, certificates = Vector(cert), signers = Vector(who))
          assertEquals(
            refused(c, s, certify(TestLedger.Cert.Register(bob.credential, None), bob, 2 * ada)),
            Vector(c.f.deleg(ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG(staking(bob)))),
            c.name
          )
          assertEquals(
            refused(
              c,
              s,
              certify(
                TestLedger.Cert.Delegate(carol.credential, Some(pool.hash), None, None),
                carol
              )
            ),
            Vector(
              c.f.deleg(ShelleyDelegPredFailure.StakeDelegationImpossibleDELEG(staking(carol)))
            ),
            c.name
          )
          assertEquals(
            refused(
              c,
              s,
              certify(
                TestLedger.Cert.Delegate(bob.credential, Some(unknownPool.hash), None, None),
                bob
              )
            ),
            Vector(
              c.f.deleg(ShelleyDelegPredFailure.DelegateeNotRegisteredDELEG(poolId(unknownPool)))
            ),
            c.name
          )
          assertEquals(
            refused(c, s, certify(TestLedger.Cert.Unregister(carol.credential, None), carol)),
            Vector(c.f.deleg(ShelleyDelegPredFailure.StakeKeyNotRegisteredDELEG(staking(carol)))),
            c.name
        )
    )
  }

  test("a key with a reward balance cannot be deregistered; the refund is the deposit held") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = base(
            c,
            fundedBy(alice),
            held = Map(bob -> Held(5, 2 * ada), carol -> Held(0, 3 * ada))
          )
          assertEquals(
            refused(
              c,
              s,
              pay(
                "dereg",
                alice,
                extra = -2 * ada,
                certificates = Vector(TestLedger.Cert.Unregister(bob.credential, None)),
                signers = Vector(bob)
              )
            ),
            Vector(c.f.deleg(ShelleyDelegPredFailure.StakeKeyNonZeroAccountBalanceDELEG(coin(5)))),
            c.name
          )
          // the reference refunds the deposit the account holds (3 ada), not the parameter's (2 ada)
          val dereg = pay(
            "refund",
            alice,
            extra = -3 * ada,
            certificates = Vector(TestLedger.Cert.Unregister(carol.credential, None)),
            signers = Vector(carol)
          )
          val next = accepted(c, s, dereg)
          assertEquals(accounts(c, next).states.get(staking(carol)), None, c.name)
    )
  }

  /** The account of `k` on the test network, as LEDGER's withdrawal failures name it. */
  private def accountOf(k: Key): AccountAddress =
    AccountAddress(Network.Testnet, AccountId(staking(k)))

  test("withdrawals drain the accounts; a partial one is refused as the reference names it") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = base(c, fundedBy(alice), held = Map(bob -> Held(7 * ada, 2 * ada)))
          val account = RewardAccount(0, bob.credential)
          val full =
            pay("full", alice, withdrawals = Map(account -> 7 * ada), signers = Vector(bob))
          val next = accepted(c, s, full)
          assertEquals(
            accounts(c, next).states.get(staking(bob)).map(_.balance.toBigInt),
            Some(BigInt(0)),
            c.name
          )
          val partial =
            pay("partial", alice, withdrawals = Map(account -> 3 * ada), signers = Vector(bob))
          assertEquals(
            refused(c, s, partial),
            Vector(
              ShelleyLedgerPredFailure.ShelleyIncompleteWithdrawals[E](
                NonEmptyMap.one(accountOf(bob), Mismatch(coin(3 * ada), coin(7 * ada)))
              )
            ),
            c.name
          )
          val unknown = pay(
            "unknown",
            alice,
            withdrawals = Map(RewardAccount(0, carol.credential) -> 1),
            signers = Vector(carol)
          )
          assertEquals(
            refused(c, s, unknown),
            Vector(
              ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[E](
                Map(accountOf(carol) -> coin(1))
              )
            ),
            c.name
        )
    )
  }

  // ---- POOL

  test("a pool is registered, re-registered and retired in every era") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val op = key()
          val s = base(c, fundedBy(alice), operators = Vector(op))
          val fresh = key()
          val registered = accepted(
            c,
            s,
            pay(
              "new",
              alice,
              extra = 500 * ada,
              certificates = Vector(TestLedger.Cert.RegisterPool(poolParams(fresh))),
              signers = Vector(fresh)
            )
          )
          assert(pools(c, registered).stakePools.contains(poolId(fresh)), c.name)
          assertEquals(deposited(registered), 1000 * ada, c.name)
          // a re-registration is the future parameters, and pays no deposit
          val again = accepted(
            c,
            s,
            pay(
              "again",
              alice,
              certificates = Vector(TestLedger.Cert.RegisterPool(poolParams(op, cost = 340))),
              signers = Vector(op)
            )
          )
          assertEquals(pools(c, again).future.get(poolId(op)).map(_.cost.value), Some(BigInt(340)))
          val retiring = accepted(
            c,
            s,
            pay(
              "retire",
              alice,
              certificates = Vector(TestLedger.Cert.RetirePool(op.hash, 7)),
              signers = Vector(op)
            )
          )
          assertEquals(pools(c, retiring).retiring.get(poolId(op)).map(_.toBigInt), Some(BigInt(7)))
          // the epoch is 5: a retirement is after it and at most `eMax` past it
          val latest = epoch(5L + paramsOf(c).eMax.toLong)
          assertEquals(
            refused(
              c,
              s,
              pay(
                "far",
                alice,
                certificates = Vector(TestLedger.Cert.RetirePool(op.hash, 100)),
                signers = Vector(op)
              )
            ),
            Vector(
              c.f.pool(
                ShelleyPoolPredFailure.StakePoolRetirementWrongEpochPOOL(
                  Mismatch(epoch(100), epoch(5)),
                  Mismatch(epoch(100), latest)
                )
              )
            ),
            c.name
          )
          assertEquals(
            refused(
              c,
              s,
              pay(
                "none",
                alice,
                certificates = Vector(TestLedger.Cert.RetirePool(fresh.hash, 7)),
                signers = Vector(fresh)
              )
            ),
            Vector(c.f.pool(ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL(poolId(fresh)))),
            c.name
        )
    )
  }

  // ---- MIR and genesis delegation

  private val genesisKeys = Vector(key(), key())
  private val delegates = Vector(key(), key())

  private def genDelegs: Map[Bytes, GenDelegPair] =
    genesisKeys
      .zip(delegates)
      .zipWithIndex
      .map { case ((g, d), i) => g.hash -> GenDelegPair(d.hash, Bytes(Vector.fill(32)(i.toByte))) }
      .toMap

  private def withGenesis[E <: EraTag](c: Case[E]): NewEpochState[E] =
    base(c, fundedBy(alice), held = Map(bob -> Held(0, 2 * ada)), genDelegs = genDelegs)

  private def reserves(r: InstantaneousRewards, k: Key): Option[BigInt] =
    r.reserves.get(staking(k)).map(_.value)

  /** DELEG's failure of a MIR certificate at `slot`, from the slot 588 on (`checkSlotNotTooLate`,
    * the next epoch's first slot 600 less the stability window 12,
    * `Shelley/Rules/Deleg.hs:396-404`, cardano-ledger f649f975).
    */
  private def tooLate[E <: EraTag](slot: Long): ShelleyDelegPredFailure[E] =
    ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG(
      Mismatch(SlotNo.fromUnsigned(slot), SlotNo.fromUnsigned(588L))
    )

  test("MIR needs the genesis quorum's signatures and moves coin at the next boundary") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          val cert = TestLedger.Cert
            .MoveRewards(TestLedger.Pot.Reserves, Right(Map(bob.credential -> 7 * ada)))
          val signed = pay("mir", alice, certificates = Vector(cert), signers = delegates)
          val next = accepted(c, s, signed)
          assertEquals(reserves(iRewards(c, next), bob), Some(7 * ada), c.name)
          // one signature of two: UTXOW refuses it, naming the delegate that signed
          val partial = pay("mir", alice, certificates = Vector(cert), signers = delegates.take(1))
          assertEquals(
            refused(c, s, partial),
            Vector(
              c.f.mirInsufficient((Set(delegates(0).hash)))
            ),
            c.name
          )
          // too late in the epoch: within 3k/f (12) of its end (600)
          assertEquals(
            refused(c, s, signed, at.copy(slot = 590)),
            Vector(c.f.deleg(tooLate(590))),
            c.name
        )
    )
  }

  test("MIR: the quorum is narrowed to an Int, so from 2^63 up no signature is needed (#1540)") {
    // `Set.size genSig >= fromIntegral coreNodeQuorum` (`Shelley/Rules/Utxow.hs:470`,
    // cardano-ledger f649f975): the `Word64` quorum as a 64-bit `Int`, negative from 2^63 up
    val cert =
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Right(Map(bob.credential -> 7 * ada)))
    val unsigned = pay("mir", alice, certificates = Vector(cert))
    def quorum(q: Word64): TxEnv = at.copy(updateQuorum = q)
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          assertEquals(
            refused(c, s, unsigned, quorum(Word64.fromUnsigned(Long.MaxValue))),
            Vector(c.f.mirInsufficient((Set.empty))),
            c.name
          )
          Vector(Word64.fromUnsigned(Long.MinValue), Word64.max).foreach { q =>
            val next = accepted(c, s, unsigned, quorum(q))
            assertEquals(reserves(iRewards(c, next), bob), Some(7 * ada), s"${c.name} ${q.decimal}")
        }
    )
  }

  test("MIR: a bootstrap witness counts towards the genesis quorum by its address root") {
    // `validateMIRInsufficientGenesisSigs` intersects the genesis delegates with
    // `keyHashWitnessesTxWits`, the vkey witnesses' hashes and each bootstrap witness's
    // `bootstrapWitKeyHash` (cardano-ledger f649f975, `Shelley/Rules/Utxow.hs:295,449-471`,
    // `Babbage/Rules/Utxow.hs:302-305`, `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:538-544`)
    val spender = key()
    val unsignedWitness =
      BootstrapWitness(
        spender.vkey,
        Bytes(Vector.fill(64)(0)),
        Bytes(Vector.fill(32)(5)),
        Bytes(Vector(0xa0.toByte))
      )
    val root = unsignedWitness.addressRoot
    val delegs = Map(
      genesisKeys(0).hash -> GenDelegPair(delegates(0).hash, Bytes(Vector.fill(32)(0))),
      genesisKeys(1).hash -> GenDelegPair(root, Bytes(Vector.fill(32)(1)))
    )
    val cert =
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Right(Map(bob.credential -> 7 * ada)))
    def withBootstrap(t: Signed): Signed =
      t.copy(bootstrap = id => Vector(unsignedWitness.copy(signature = spender.sign(id))))
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = base(c, fundedBy(alice), held = Map(bob -> Held(0, 2 * ada)), genDelegs = delegs)
          val vkeyOnly = pay("mir", alice, certificates = Vector(cert), signers = delegates.take(1))
          val next = accepted(c, s, withBootstrap(vkeyOnly))
          assertEquals(reserves(iRewards(c, next), bob), Some(7 * ada), c.name)
          assertEquals(
            refused(c, s, vkeyOnly),
            Vector(
              c.f.mirInsufficient((Set(delegates(0).hash)))
            ),
            c.name
          )
          // the bootstrap witness alone is one signature of two, and it is named among the signers
          val bootstrapOnly = withBootstrap(pay("mir", alice, certificates = Vector(cert)))
          assertEquals(
            refused(c, s, bootstrapOnly),
            Vector(c.f.mirInsufficient((Set(root)))),
            c.name
        )
    )
  }

  test("MIR: transfers between pots and negative entries need protocol 5 (Alonzo)") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          def mir(cert: TestLedger.Cert) =
            pay("mir", alice, certificates = Vector(cert), signers = delegates)
          val transfer = mir(TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Left(3 * ada)))
          val negative =
            mir(
              TestLedger.Cert.MoveRewards(TestLedger.Pot.Treasury, Right(Map(bob.credential -> -1)))
            )
          if c.pv >= 5 then
            val next = iRewards(c, accepted(c, s, transfer))
            assertEquals(next.deltaTreasury.value, 3 * ada, c.name)
            assertEquals(next.deltaReserves.value, -3 * ada, c.name)
            assertEquals(
              refused(c, s, negative),
              Vector(c.f.deleg(ShelleyDelegPredFailure.MIRProducesNegativeUpdate())),
              c.name
            )
          else
            assertEquals(
              refused(c, s, transfer),
              Vector(c.f.deleg(ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed())),
              c.name
            )
            assertEquals(
              refused(c, s, negative),
              Vector(c.f.deleg(ShelleyDelegPredFailure.MIRNegativesNotCurrentlyAllowed())),
              c.name
          )
    )
  }

  test("MIR: a later certificate replaces an earlier one before Alonzo and adds to it after") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          val twice = pay(
            "twice",
            alice,
            certificates = Vector(
              TestLedger.Cert
                .MoveRewards(TestLedger.Pot.Reserves, Right(Map(bob.credential -> 3 * ada))),
              TestLedger.Cert
                .MoveRewards(TestLedger.Pot.Reserves, Right(Map(bob.credential -> 4 * ada)))
            ),
            signers = delegates
          )
          val next = accepted(c, s, twice)
          assertEquals(
            reserves(iRewards(c, next), bob),
            Some(if c.pv >= 5 then 7 * ada else 4 * ada),
            c.name
        )
    )
  }

  test(
    "a genesis delegation is scheduled; the reference refuses a delegate or VRF key already used"
  ) {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          val delegate = key()
          val vrf = Bytes(Vector.fill(32)(0x55))
          def delegation(g: Key, d: Bytes, v: Bytes) =
            pay(
              "gen",
              alice,
              certificates = Vector(TestLedger.Cert.GenesisDelegate(g.hash, d, v)),
              signers = Vector(g)
            )
          val next = accepted(c, s, delegation(genesisKeys(0), delegate.hash, vrf))
          // scheduled a stability window (12) after the slot
          val scheduled = c.certIs(next.es.ls.cert).dState.futureGenDelegs
          assertEquals(
            scheduled.keysIterator.map(d => (d.slot.toBigInt, d.genKeyHash.bytes)).toVector,
            Vector((BigInt(562), genesisKeys(0).hash)),
            c.name
          )
          assertEquals(
            refused(c, s, delegation(carol, delegate.hash, vrf)),
            Vector(
              c.f.deleg(ShelleyDelegPredFailure.GenesisKeyNotInMappingDELEG(genesisId(carol.hash)))
            ),
            c.name
          )
          // the other genesis key's delegate
          val dup = delegation(genesisKeys(0), delegates(1).hash, vrf)
          assertEquals(
            refused(c, s, dup),
            Vector(
              c.f.deleg(
                ShelleyDelegPredFailure.DuplicateGenesisDelegateDELEG(
                  KeyHash
                    .fromBytes[GenesisDelegate](delegates(1).hash)
                    .fold(e => fail(s"$e"), identity)
                )
              )
            ),
            c.name
          )
          val used = Bytes(Vector.fill(32)(1.toByte))
          val dupVrf = delegation(genesisKeys(0), delegate.hash, used)
          assertEquals(
            refused(c, s, dupVrf),
            Vector(
              c.f.deleg(
                ShelleyDelegPredFailure.DuplicateGenesisVRFDELEG(
                  VRFVerKeyHash.fromBytes(used).fold(e => fail(s"$e"), identity)
                )
              )
            ),
            c.name
        )
    )
  }

  // ---- PPUP

  private val newDeposit =
    ParamUpdate(Map(5 -> Bytes(Vector(0x1a, 0x00, 0x2d, 0xc6, 0xc0).map(_.toByte))))

  private def proposers(m: SortedMap[KeyHash[Genesis], ParamUpdate]): Set[Bytes] =
    m.keySet.map(_.bytes)

  test(
    "update proposals: this epoch's make the prediction, next epoch's wait; wrong ones are refused"
  ) {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          val s = withGenesis(c)
          def propose(from: Vector[Int], epoch: BigInt = 5, update: ParamUpdate = newDeposit) =
            pay(
              "up",
              alice,
              update = Some(Update(from.map(i => genesisKeys(i).hash -> update).toMap, epoch)),
              signers = from.map(delegates)
            )
          val both = gov(c, accepted(c, s, propose(Vector(0, 1))))
          assertEquals(proposers(both.curProposals), genesisKeys.map(_.hash).toSet, c.name)
          // two of two voted for the same update: the prediction is the parameters it makes
          both.futurePParams match
            case FuturePParams.PotentialPParamsUpdate(Some(p)) =>
              assertEquals(p.keyDeposit, BigInt(3000000), c.name)
            case other => fail(s"${c.name}: $other")
          gov(c, accepted(c, s, propose(Vector(0)))).futurePParams match
            case FuturePParams.PotentialPParamsUpdate(None) => ()
            case other                                      => fail(s"${c.name}: $other")
          // from the point of no return (600 less two windows, 576) a proposal is for the next epoch
          val late = at.copy(slot = 580)
          val upcoming = gov(c, accepted(c, s, propose(Vector(0), epoch = 6), late))
          assertEquals(proposers(upcoming.futureProposals), Set(genesisKeys(0).hash), c.name)
          assertEquals(proposers(upcoming.curProposals), Set.empty[Bytes], c.name)
          def wrongEpoch(target: Long, period: VotingPeriod) =
            Vector(
              c.f.ppup(ShelleyPpupPredFailure.PPUpdateWrongEpoch(epoch(5), epoch(target), period))
            )
          assertEquals(
            refused(c, s, propose(Vector(0), epoch = 9)),
            wrongEpoch(9, VotingPeriod.VoteForThisEpoch),
            c.name
          )
          assertEquals(
            refused(c, s, propose(Vector(0), epoch = 5), late),
            wrongEpoch(5, VotingPeriod.VoteForNextEpoch),
            c.name
          )
          // a protocol version that cannot follow: the era's own major at minor 5, from minor 0
          // (the era's decoder reads no major past its own and the next's)
          val version = ParamUpdate(Map(14 -> Bytes(Vector(0x82, c.pv, 0x05).map(_.toByte))))
          assertEquals(
            refused(c, s, propose(Vector(0), update = version)),
            Vector(
              c.f.ppup(
                ShelleyPpupPredFailure.PVCannotFollowPPUP(
                  ProtVer(
                    Version.mkVersion(c.pv).getOrElse(fail(s"no version ${c.pv}")),
                    node.Unsigned.from[node.Unsigned.Width.W32](5).getOrElse(fail("no minor 5"))
                  )
                )
              )
            ),
            c.name
          )
          // not a genesis delegate's proposal
          val stranger = pay(
            "up",
            alice,
            update = Some(Update(Map(carol.hash -> newDeposit), 5)),
            signers = Vector.empty
          )
          assertEquals(
            refused(c, s, stranger),
            Vector(
              c.f.ppup(
                ShelleyPpupPredFailure.NonGenesisUpdatePPUP(
                  Mismatch(
                    Set(genesisId(carol.hash)),
                    genesisKeys.map(k => genesisId(k.hash)).toSet
                  )
                )
              )
            ),
            c.name
          )
          // the delegate must sign
          assertEquals(
            refused(
              c,
              s,
              pay("up", alice, update = Some(Update(Map(genesisKeys(0).hash -> newDeposit), 5)))
            ),
            Vector(
              c.f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(delegates(0).hash)))
            ),
            c.name
        )
    )
  }

  // ---- Mary: native scripts and multi-asset values

  private def scriptOf(s: NativeScript): Script =
    def head(major: Int, n: Int): Vector[Byte] = Vector(((major << 5) | n).toByte)
    def go(s: NativeScript): Vector[Byte] = s match
      case NativeScript.Sig(h) =>
        head(4, 2) ++ head(0, 0) ++ Vector(0x58, 28).map(_.toByte) ++ h.value
      case NativeScript.AllOf(xs) => head(4, 2) ++ head(0, 1) ++ head(4, xs.size) ++ xs.flatMap(go)
      case other                  => fail(s"not encoded in this suite: $other")
    xyz.kd5ujc.scarab.codec.Cbor
      .decode(Bytes(go(s)))
      .flatMap(Script.native(_, NativeScript.Form.Timelock))
      .fold(e => fail(e.toString), identity)

  test("from Mary a native script mints: it must be provided, hold and be needed") {
    val signer = key()
    val policyScript = scriptOf(NativeScript.AllOf(Vector(NativeScript.Sig(signer.hash))))
    val policy = policyScript.hash
    val asset = Bytes("coin".getBytes.toVector)
    val minted = TxOut(bob.address(), Value(2 * ada, Map(policy -> Map(asset -> BigInt(100)))))
    val b = body(
      "mint",
      Vector(coinIn),
      Vector(minted, out(alice.address(), rich - 2 * ada - 200)),
      200,
      mint = Map(policy -> Map(asset -> BigInt(100)))
    )
    val provided = TestLedger.Witnesses(Vector.empty, scripts = Vector(policyScript))
    val unneeded = scriptOf(NativeScript.AllOf(Vector.empty))
    val extra = TestLedger.Witnesses(Vector.empty, scripts = Vector(policyScript, unneeded))
    Vector(mary, alonzo, babbage).foreach { case c: Case[e] =>
      val s = base(c, fundedBy(alice))
      val next = accepted(c, s, Signed(b, Vector(alice, signer), provided))
      assertEquals(total(c, next), Supply, c.name)
      assertEquals(
        refused(c, s, Signed(b, Vector(alice, signer))),
        Vector(c.f.utxow(ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(one(policy)))),
        c.name
      )
      assertEquals(
        refused(c, s, Signed(b, Vector(alice), provided)),
        Vector(c.f.utxow(ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(one(policy)))),
        c.name
      )
      assertEquals(
        refused(c, s, Signed(b, Vector(alice, signer), extra)),
        Vector(
          c.f.utxow(ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(one(unneeded.hash)))
        ),
        c.name
      )
    }
  }

  // ---- Alonzo and Babbage: Plutus scripts, collateral, reference inputs

  /** A script-locked output and the transaction that spends it, in the era of `c`. */
  private final class PlutusCase[E <: EraTag](
      c: Case[E],
      genDelegs: Map[Bytes, GenDelegPair] = Map.empty
  ):
    import c.given
    // a script that deserialises, as Babbage requires
    val plutus = Script.plutus(
      ScriptKind.PlutusV1,
      xyz.kd5ujc.scarab.plutus.UplcScripts.compile("(program 1.0.0 (builtin addInteger))")
    )
    private val scriptAddress =
      Address.decode(Bytes(0x70.toByte +: plutus.hash.value)).fold(e => fail(e.toString), identity)
    private val datum = Bytes(Vector(0x01))
    private val locked = TxOut(scriptAddress, Value.coin(50 * ada))
      .copy(datum = Datum.Hash(Blake2b.hash256.hash(datum)))
    val collateralIn: node.TxIn = txIn(2)
    val lockedIn: node.TxIn = txIn(3)
    val s: NewEpochState[E] =
      base(
        c,
        Vector(collateralIn -> out(alice.address(), 100 * ada), lockedIn -> locked),
        genDelegs = genDelegs
      )
    private val params = EraLedger.curPParams(s.es.ls.utxo.gov)
    private val units = ExUnits(1000, 1000000)
    val wits: TestLedger.Witnesses = TestLedger.Witnesses(
      Vector.empty,
      scripts = Vector(plutus),
      datums = Vector(datum),
      redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01)), units)),
      redeemersRaw = Some(
        Bytes(
          Vector(0x81, 0x84, 0x00, 0x00, 0x01, 0x82, 0x19, 0x03, 0xe8, 0x1a, 0x00, 0x0f, 0x42, 0x40)
            .map(_.toByte)
        )
      ),
      datumsRaw = Some(Bytes(Vector(0x81, 0x01).map(_.toByte)))
    )
    private val fee = BigInt(200) + (params.priceMem * Rational(1000) +
      params.priceSteps * Rational(1000000)).ceil
    def bodyWith(hash: Option[Bytes], returned: Option[TxOut]): TestLedger.Body =
      body(
        "plutus",
        Vector(lockedIn),
        Vector(out(bob.address(), 50 * ada - fee)),
        fee,
        collateral = Vector(collateralIn),
        scriptDataHash = hash,
        collateralReturn = returned
      )
    val hash: Option[Bytes] =
      val parts = PreConwayPool.partsOf[E](
        tx(bodyWith(None, None), Vector(alice), wits),
        Vector(alice)
      )(using c.pool)
      c.era match
        case ShelleyBasedEra.SAlonzo =>
          val alonzoTx = xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
            .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .fold(e => fail(e.toString), identity)
          val ep = xyz.kd5ujc.scarab.ledger.era.PParams[Alonzo](
            xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
              .fromStored(params)
              .fold(e => fail(e.toString), identity)
          )
          xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity
            .mkScriptIntegrity[Alonzo, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              ep,
              alonzoTx,
              Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1)
            )(using
              xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo,
              summon,
              summon,
              xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo.bodyOf.top
            )
            .map(xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity.hashScriptIntegrity(_))
        case ShelleyBasedEra.SBabbage =>
          val babbageTx = xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
            .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
            .fold(e => fail(e.toString), identity)
          val ep = xyz.kd5ujc.scarab.ledger.era.PParams[Babbage](
            xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams
              .fromStored(params)
              .fold(e => fail(e.toString), identity)
          )
          xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity
            .mkScriptIntegrity[Babbage, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              ep,
              babbageTx,
              Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1)
            )(using
              xyz.kd5ujc.scarab.ledger.era.EraTx.babbage,
              summon,
              summon,
              xyz.kd5ujc.scarab.ledger.era.EraTx.babbage.bodyOf.top
            )
            .map(xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity.hashScriptIntegrity(_))
        case other => fail(s"unexpected Plutus era: $other")

  /** UTXOS's refusal of a transaction whose flag says `flag` and whose scripts did the other, in
    * the era of `c`.
    */
  private def tagMismatch[E <: EraTag](c: Case[E], flag: IsPhase2Valid, d: TagMismatchDescription) =
    c.f.alonzoUtxos match
      case Some(lift) => lift(AlonzoUtxosPredFailure.ValidationTagMismatch(flag, d))
      case None       => fail(s"${c.name} has no UTXOS")

  test(
    "Plutus: the verdict of the scripts must be the block's flag; a failed transaction collects its collateral"
  ) {
    Vector(alonzo, babbage).foreach { case c: Case[e] =>
      val p = PlutusCase(c)
      val s = p.s
      val b = p.bodyWith(p.hash, None)
      def ctx(counting: TestLedger.Counting) = at.copy(evaluator = counting)
      val passing = TestLedger.Counting(scripted(true))
      val valid = accepted(c, s, Signed(b, Vector(alice), p.wits), ctx(passing))
      assertEquals(passing.counts, (1L, 0L), c.name)
      assert(utxo(valid).contains(p.collateralIn) && !utxo(valid).contains(p.lockedIn), c.name)
      val failing = TestLedger.Counting(scripted(false))
      val failed = accepted(c, s, Signed(b, Vector(alice), p.wits, isValid = false), ctx(failing))
      assertEquals(failing.counts, (0L, 1L), c.name)
      assert(!utxo(failed).contains(p.collateralIn) && utxo(failed).contains(p.lockedIn), c.name)
      assertEquals(fees(failed), 100 * ada, c.name)
      // the script failed where the flag says it passes: UTXOS's mismatch, with the one failure
      refused(
        c,
        s,
        Signed(b, Vector(alice), p.wits),
        ctx(TestLedger.Counting(scripted(false)))
      ).map(c.f.alonzoUtxosOf) match
        case Vector(
              Some(
                AlonzoUtxosPredFailure.ValidationTagMismatch(
                  IsPhase2Valid.Phase2Valid,
                  TagMismatchDescription.FailedUnexpectedly(failures)
                )
              )
            ) =>
          assertEquals(failures.size, 1, c.name)
        case other => fail(s"${c.name}: expected the script's failure against its flag: $other")
      assertEquals(
        refused(
          c,
          s,
          Signed(b, Vector(alice), p.wits, isValid = false),
          ctx(TestLedger.Counting(scripted(true)))
        ),
        Vector(
          tagMismatch(c, IsPhase2Valid.Phase2Invalid, TagMismatchDescription.PassedUnexpectedly)
        ),
        c.name
      )
      val wrong = Some(Bytes(Vector.fill(32)(9)))
      val hashes = refused(
        c,
        s,
        Signed(p.bodyWith(wrong, None), Vector(alice), p.wits),
        ctx(TestLedger.Counting(scripted(true)))
      )
      assertEquals(
        hashes,
        Vector(
          c.f.alonzoUtxow match
            case Some(lift) =>
              lift(AlonzoUtxowPredFailure.PPViewHashesDontMatch(Mismatch(wrong, p.hash)))
            case None => fail(s"${c.name} has no Alonzo UTXOW")
        ),
        c.name
      )
    }
  }

  // LEDGER runs DELEGS on a transaction flagged valid only (`Alonzo/Rules/Ledger.hs:119-130`), and
  // UTXOS runs PPUP for one only (`Alonzo/Rules/Utxos.hs:220-245`, `Babbage/Rules/Utxos.hs:119-126`,
  // cardano-ledger f649f975). UTXO holds the balance to the deposits of the certificates whichever
  // the flag is (`Babbage/Rules/Utxo.hs:378`). The scripts' verdict is injected ([[scripted]]).
  test("Plutus: a transaction that fails phase 2 applies no certificate and no update proposal") {
    val update = Update(Map(genesisKeys(0).hash -> newDeposit), 5)
    Vector(alonzo, babbage).foreach { case c: Case[e] =>
      val p = PlutusCase(c, genDelegs)
      val plain = p.bodyWith(p.hash, None)
      def spending(deposit: BigInt) =
        plain.copy(
          outputs = plain.outputs.map(o => out(bob.address(), o.value.coin - deposit)),
          certificates = Vector(TestLedger.Cert.Register(bob.credential, None)),
          update = Some(update)
        )
      val signers = Vector(alice, bob, delegates(0))
      def signed(deposit: BigInt, isValid: Boolean) =
        Signed(spending(deposit), signers, p.wits, isValid = isValid)
      val valid = accepted(c, p.s, signed(2 * ada, true), at.copy(evaluator = scripted(true)))
      assertEquals(accounts(c, valid).states.keySet.toSet, Set(staking(bob)), c.name)
      assertEquals(gov(c, valid).curProposals.size, 1, c.name)
      assertEquals(deposited(valid), 2 * ada, c.name)
      val failing = at.copy(evaluator = scripted(false))
      val failed = accepted(c, p.s, signed(2 * ada, false), failing)
      assertEquals(c.certIs(failed.es.ls.cert), c.certIs(p.s.es.ls.cert), c.name)
      assertEquals(gov(c, failed), gov(c, p.s), c.name)
      assertEquals(deposited(failed), BigInt(0), c.name)
      assertEquals(fees(failed), 100 * ada, c.name)
      assertEquals(
        refused(c, p.s, signed(0, false), failing),
        Vector(
          c.f.shelleyUtxo(
            ShelleyUtxoPredFailure.ValueNotConservedUTxO(
              Mismatch(c.f.ada(50 * ada), c.f.ada(52 * ada))
            )
          )
        ),
        c.name
      )
    }
  }

  test("Babbage: the collateral return comes back when a transaction fails phase 2") {
    import babbage.given
    val p = PlutusCase(babbage)
    val returned = out(alice.address(), 99 * ada)
    val b = p.bodyWith(p.hash, Some(returned))
    val failed = accepted(
      babbage,
      p.s,
      Signed(b, Vector(alice), p.wits, isValid = false),
      at.copy(evaluator = scripted(false))
    )
    assertEquals(fees(failed), ada, babbage.name)
    assert(!utxo(failed).contains(p.collateralIn))
    // the return as the body carries it, the stored output its bytes
    assertEquals(
      utxo(failed).get(node.TxIn(PreConwayPool.idOf[Babbage](b), 1)),
      Some(xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.stored(returned))
    )
    assertEquals(stake(babbage, failed).credentialStake.get(staking(alice)), None)
  }

  test("Babbage: a reference input is read and not spent") {
    val referenced = txIn(7)
    val s = base(babbage, fundedBy(alice) ++ Vector(referenced -> out(bob.address(), 5 * ada)))
    def reading(ref: node.TxIn) =
      Signed(
        body(
          "ref",
          Vector(coinIn),
          Vector(out(alice.address(), rich - 200)),
          200,
          referenceInputs = Vector(ref)
        ),
        Vector(alice)
      )
    val next = accepted(babbage, s, reading(referenced))
    assert(utxo(next).contains(referenced))
    assertEquals(
      refused(babbage, s, reading(txIn(8))),
      Vector(
        babbage.f.shelleyUtxo(
          ShelleyUtxoPredFailure.BadInputsUTxO(
            NonEmptySet.one(txIn(8))(using cats.Order.fromOrdering)
          )
        )
      )
    )
  }

  // ---- width: ADR 0011

  private def onSmallStack[A](body: => A): A =
    var result: Option[Either[Throwable, A]] = None
    val thread = new Thread(
      null,
      () =>
        result = Some(
          try Right(body)
          catch case t: Throwable => Left(t)
        ),
      "small",
      256 * 1024
    )
    thread.start()
    thread.join()
    result.getOrElse(fail("the thread did not finish")).fold(throw _, identity)

  test("a transaction of thousands of certificates and withdrawals runs on a 256 KiB stack") {
    val pool = key()
    val width = 1500
    val keys = Vector.fill(width)(key())
    // Build the signed fixture once; each era validates it on its own small-stack thread.
    val others = Vector.fill(width)(key())
    val certificates =
      others.map(k => TestLedger.Cert.Register(k.credential, None)) ++
        others.map(k => TestLedger.Cert.Delegate(k.credential, Some(pool.hash), None, None))
    val t = pay(
      "wide",
      alice,
      extra = 2 * ada * width,
      certificates = certificates,
      withdrawals = keys.map(k => RewardAccount(0, k.credential) -> BigInt(1)).toMap,
      signers = keys ++ others
    )
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          // the parameters admit the transaction's size
          val s = base(
            c,
            fundedBy(alice),
            held = keys.map(_ -> Held(1, 2 * ada)).toMap,
            operators = Vector(pool),
            maxTxSize = 10_000_000
          )
          val after = onSmallStack(run(c, s, t)).fold(f => fail(s"${c.name}: $f"), identity)
          assertEquals(accounts(c, after).states.size, 2 * width, c.name)
          assertEquals(accounts(c, after).ptrs.size, width, c.name)
    )
  }
