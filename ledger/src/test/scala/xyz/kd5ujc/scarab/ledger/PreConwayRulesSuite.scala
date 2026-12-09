// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.{NonEmptyList, NonEmptySet}
import xyz.kd5ujc.scarab.ledger.state.Network
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.byron.ByronCbor
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  EraTxOut,
  IsPhase2Valid,
  MIRPot,
  Mismatch as EraMismatch,
  PParams,
  PreConwayFailures,
  PreConwayPool,
  ProtVer,
  StoredTxOut,
  TxLevel,
  ValidityInterval,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.TxOut as EraOut
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoPredFailure,
  AlonzoUtxo,
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  BabbageUtxow,
  BabbageUtxowPredFailure,
  ShelleyDelegPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyPpupPredFailure,
  ShelleyUtxo,
  ShelleyUtxoPredFailure,
  ShelleyUtxowPredFailure,
  TagMismatchDescription
}
import xyz.kd5ujc.scarab.ledger.rules.{
  Convert,
  EraLedger,
  EraNes,
  Invariants,
  NativeRules,
  ShelleyInstantStakeOps,
  StakeDistribution,
  Test as RuleTest,
  Upec
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  BlocksMade,
  CertState,
  Coin as NativeCoin,
  CompactCoin,
  Conway,
  DeltaCoin,
  EpochNo,
  EraTag,
  FuturePParams,
  Genesis,
  GovState,
  InstantStake,
  InstantaneousRewards,
  KeyHash,
  Mary,
  NewEpochState,
  PoolBlsKey,
  Shelley,
  ShelleyAccountState,
  ShelleyAccounts,
  ShelleyBasedEra,
  ShelleyCertState,
  ShelleyGovState,
  ShelleyInstantStake,
  SlotNo,
  SnapShots,
  Sorted,
  StakePool,
  Staking,
  VocabError,
  Word64
}
import xyz.kd5ujc.scarab.ledger.state as native
import xyz.kd5ujc.scarab.ledger.state.given
import xyz.kd5ujc.scarab.plutus.ExUnits

import TestLedger.*

/** The transaction and epoch rules of the eras before Conway, on the native state of each era: the
  * era is the one the protocol version names ([[NativeRules.eraOf]]). A transaction is judged by
  * the era's LEDGER as the pool judges a submitted one ([[PreConwayPool.ledger]]), from the bytes
  * its era's decoder reads; a refusal is the era's typed failures, every one, in the reference's
  * order. Every transaction the rules accept leaves a state whose pools list exactly the accounts
  * that delegate to them, whose deposit pot is the obligation, and whose instant stake is the
  * UTxO's.
  *
  * The suite's parameters ask a fee of 200 whatever a transaction's size ([[paramsAt]]), so a
  * transaction's balance stays easy to state; its transactions are judged at slot 550, in epoch 5
  * of the test era history (epochs of 100 slots, a stability window `3k/f` of 12, [[at]]).
  */
class PreConwayRulesSuite extends ScalaCheckSuite:
  private given cats.Order[Bytes] = cats.Order.fromOrdering
  private given cats.Order[TxIn] = cats.Order.fromOrdering
  private val alice = key()
  private val bob = key()
  private val ada = BigInt(1000000)
  private val boundaryGlobals = LedgerGlobals(
    Supply,
    10000,
    Rational(1, 20),
    Network.Testnet,
    systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
    updateQuorum = Word64.fromUnsigned(2L),
    alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
    kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
  )

  /** The slot the suite's transactions are judged at: in epoch 5, before the point of no return of
    * PPUP (600 less two windows, 576) and the MIR deadline (600 less one window, 588).
    */
  private val at: TxEnv = env.copy(slot = 550)

  /** The parameters of protocol version `pv` with a fee of 200 for any transaction. */
  private def paramsAt(pv: Int): ProtocolParams = params(pv).copy(minFeeA = 0, minFeeB = 200)

  /** An era of the suite: its protocol version, and what the pool's run, the expected failures and
    * the reads of its state take of it.
    */
  private final class Case[E <: EraTag](
      val pv: Int,
      witness: ShelleyBasedEra[E],
      ofE: PreConwayPool.Of[E],
      failuresE: PreConwayFailures[E],
      val certIs: CertState[E] =:= ShelleyCertState,
      val stakeIs: InstantStake[E] =:= ShelleyInstantStake,
      val govIs: GovState[E] =:= ShelleyGovState,
      txE: EraTx[E]
  ):
    given era: ShelleyBasedEra[E] = witness
    given pool: PreConwayPool.Of[E] = ofE
    given failures: PreConwayFailures[E] = failuresE
    given eraTx: EraTx[E] = txE
    given cert: (CertState[E] =:= ShelleyCertState) = certIs
    given stake: (InstantStake[E] =:= ShelleyInstantStake) = stakeIs
    given gov: (GovState[E] =:= ShelleyGovState) = govIs

  private def caseOf[E <: EraTag](pv: Int)(using
      era: ShelleyBasedEra[E],
      pool: PreConwayPool.Of[E],
      f: PreConwayFailures[E],
      c: CertState[E] =:= ShelleyCertState,
      s: InstantStake[E] =:= ShelleyInstantStake,
      g: GovState[E] =:= ShelleyGovState,
      t: EraTx[E]
  ): Case[E] = Case[E](pv, era, pool, f, c, s, g, t)

  private val shelleyCase = caseOf[Shelley](2)
  private val allegraCase = caseOf[Allegra](3)
  private val maryCase = caseOf[Mary](4)
  private val alonzoCase = caseOf[Alonzo](5)
  private val babbageCase = caseOf[Babbage](7)
  private val cases: Vector[Case[?]] =
    Vector(shelleyCase, allegraCase, maryCase, alonzoCase, babbageCase)

  /** One test body for every era, at the era's type. */
  private def forEras(f: [E <: EraTag] => Case[E] => Unit): Unit =
    cases.foreach { case c: Case[e] => f[e](c) }

  private def ok[A](v: Either[VocabError, A]): A = v.fold(e => fail(e.toString), identity)
  private def coin(n: BigInt): NativeCoin = NativeCoin(n)
  private def compact(n: BigInt): CompactCoin = ok(CompactCoin.fromBigInt(n))
  private def staking(c: Credential): native.Credential[Staking] =
    ok(Convert.credential[Staking](c))
  private def poolId(k: Key): KeyHash[StakePool] = ok(KeyHash.fromBytes[StakePool](k.hash))
  private def genesisId(k: Key): KeyHash[Genesis] = ok(KeyHash.fromBytes[Genesis](k.hash))
  private def one(b: Bytes): NonEmptySet[Bytes] = NonEmptySet.one(b)

  private def stateIn[E <: EraTag](pv: Int, funds: Vector[(TxIn, TxOut)])(using
      ShelleyBasedEra[E]
  ): NewEpochState[E] = NativeRules.stateUnder[E](paramsAt(pv), funds)

  private def fundedIn[E <: EraTag](pv: Int, coin: BigInt = 100 * ada)(using
      ShelleyBasedEra[E]
  ): (NewEpochState[E], TxIn) =
    val in = txIn(1)
    stateIn[E](pv, Vector(in -> out(alice.address(), coin))) -> in

  // ---- reading the native state

  private def utxo[E <: EraTag](nes: NewEpochState[E]): Utxo = nes.es.ls.utxo.utxo.utxo

  private def accounts[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): Map[native.Credential[Staking], EraLedger.AccountView] = EraLedger.accounts(nes.es.ls).toMap

  private def mir[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): InstantaneousRewards = EraLedger.iRewards(nes.es.ls)

  private def paramsOf[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): ProtocolParams = EraLedger.curPParams(nes.es.ls.utxo.gov)

  private val noInstantRewards: InstantaneousRewards =
    InstantaneousRewards(Sorted.empty, Sorted.empty, DeltaCoin(BigInt(0)), DeltaCoin(BigInt(0)))

  /** Every lovelace of the state: the UTxO, the pots, the deposits and the reward balances. */
  private def total[E <: EraTag](nes: NewEpochState[E])(using ShelleyBasedEra[E]): BigInt =
    val u = nes.es.ls.utxo
    u.utxo.utxo.coin + u.fees.value + u.deposited.value + u.donation.value +
      nes.es.chainAccount.treasury.value + nes.es.chainAccount.reserves.value +
      EraLedger.accounts(nes.es.ls).map(_._2.balance.toBigInt).sum

  /** The state as one of the era `E`, which it must be in. */
  private def as[E <: EraTag](e: EraNes)(using era: ShelleyBasedEra[E]): NewEpochState[E] =
    e match
      case i: EraNes.InEra[x] =>
        NewEpochState.retype(i.era, era)(i.nes).getOrElse(fail(s"the state is in ${i.era}"))

  // ---- building it

  /** `nes` with `deposit` more in the deposit pot and `deposit + balance` less in the reserves. */
  private def paid[E <: EraTag](
      nes: NewEpochState[E],
      deposit: BigInt,
      balance: BigInt
  ): NewEpochState[E] =
    val ls = nes.es.ls
    nes.copy(es =
      nes.es.copy(
        chainAccount = nes.es.chainAccount
          .copy(reserves = coin(nes.es.chainAccount.reserves.value - deposit - balance)),
        ls = ls.copy[E](utxo = ls.utxo.copy[E](deposited = coin(ls.utxo.deposited.value + deposit)))
      )
    )

  /** `nes` with the account of `c` registered (at a pointer of its own), holding `balance` and
    * `deposit` and delegating to `pool`; the deposit pot holds the deposit and the reserves pay for
    * both. The pool's delegators are the caller's.
    */
  private def withAccount[E <: EraTag](
      nes: NewEpochState[E],
      c: Credential,
      balance: BigInt,
      deposit: BigInt,
      pool: Option[KeyHash[StakePool]] = None
  )(using certIs: CertState[E] =:= ShelleyCertState): NewEpochState[E] =
    val credential = staking(c)
    val ls = nes.es.ls
    val cert = ShelleyCertState.dState.modify { d =>
      val ptr = Ptr(0, 0, d.accounts.states.size)
      val account = ShelleyAccountState(ptr, compact(balance), compact(deposit), pool)
      d.copy(accounts =
        ShelleyAccounts(
          d.accounts.states.updated(credential, account),
          d.accounts.ptrs.updated(ptr, credential)
        )
      )
    }(certIs(ls.cert))
    paid(nes.copy(es = nes.es.copy(ls = ls.copy[E](cert = certIs.flip(cert)))), deposit, balance)

  /** `nes` with each genesis key delegating to its delegate (no VRF key). */
  private def withGenesis[E <: EraTag](nes: NewEpochState[E], delegations: Vector[(Key, Key)])(using
      ShelleyBasedEra[E]
  ): NewEpochState[E] =
    val current =
      Sorted.map(delegations.map((g, d) => genesisId(g) -> GenDelegPair(d.hash, Bytes.empty)))
    val ls = nes.es.ls
    nes.copy(es =
      nes.es.copy(ls = EraLedger.withGenDelegs(ls, current, EraLedger.futureGenDelegs(ls)))
    )

  // ---- running the rules

  /** What a state the rules accepted must hold: the pools list the accounts that delegate to them,
    * the deposit pot is the obligation, and the instant stake is the one of the UTxO.
    */
  private def checked[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake
  ): NewEpochState[E] =
    val ls = nes.es.ls
    assertEquals(
      Invariants.poolDelegators(summon[CertState[E] =:= ShelleyCertState](ls.cert)),
      Vector.empty
    )
    assertEquals(ls.utxo.deposited.value, NativeRules.obligation(nes))
    val stake = ShelleyInstantStakeOps.update(
      ShelleyInstantStake(Sorted.empty, Sorted.empty),
      utxo(nes).valuesIterator.toVector,
      Nil
    )
    assertEquals(summon[InstantStake[E] =:= ShelleyInstantStake](ls.utxo.instantStake), ok(stake))
    nes

  /** The era's LEDGER on the body `b` signed by `signers` ([[PreConwayPool.ledger]]): its failures,
    * or the state after it, which must be [[checked]].
    */
  private def run[E <: EraTag](
      nes: NewEpochState[E],
      b: TestLedger.Body,
      signers: Vector[Key],
      witnesses: TestLedger.Witnesses = TestLedger.Witnesses.empty,
      isValid: Boolean = true,
      ctx: TxEnv = at,
      bootstrap: Bytes => Vector[BootstrapWitness] = _ => Vector.empty
  )(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake
  ): Either[Vector[ShelleyLedgerPredFailure[E]], NewEpochState[E]] =
    PreConwayPool.ledger[E](nes, b, signers, witnesses, isValid, ctx, bootstrap).map(checked[E])

  /** [[run]], which must accept the transaction. */
  private def accepted[E <: EraTag](
      nes: NewEpochState[E],
      b: TestLedger.Body,
      signers: Vector[Key],
      witnesses: TestLedger.Witnesses = TestLedger.Witnesses.empty,
      isValid: Boolean = true,
      ctx: TxEnv = at
  )(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake
  ): NewEpochState[E] =
    run[E](nes, b, signers, witnesses, isValid, ctx).fold(f => fail(s"refused: $f"), identity)

  /** The id of `b` as the era `E` reads it, which the outputs it creates are spent by. */
  private def idOf[E <: EraTag](b: TestLedger.Body)(using PreConwayPool.Of[E]): Bytes =
    PreConwayPool.idOf[E](b)

  /** The outputs of `b` as the era's decoder reads them, in their order. */
  private def outputsOf[E <: EraTag](b: TestLedger.Body)(using
      o: PreConwayPool.Of[E],
      t: EraTx[E]
  ): Vector[EraOut[E]] =
    val tx = o
      .decode(PreConwayPool.partsOf[E](TestLedger.tx(b, Vector.empty), Vector.empty))
      .fold(e => fail(s"the era's decoder: $e"), identity)
    t.bodyOf.outputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using t.bodyOf.top)

  private def boundary[E <: EraTag](nes: NewEpochState[E], g: LedgerGlobals)(using
      era: ShelleyBasedEra[E]
  ): NewEpochState[E] = as[E](NativeRules.boundary(EraNes.InEra(era, nes), g))

  /** The state one epoch later, after a block in the last slot of its epoch. The block's TICK is
    * past the point of no return, where the parameters of the next epoch become certain
    * (`solidifyNextEpochPParams`, `Shelley/Rules/Tick.hs`), and past the reward window, where RUPD
    * begins the epoch's reward update, which the boundary applies. A tick from earlier in the epoch
    * straight into the next does neither, so an update proposed in the epoch is adopted only this
    * way.
    */
  private def afterLastBlock[E <: EraTag](nes: NewEpochState[E], g: LedgerGlobals)(using
      era: ShelleyBasedEra[E]
  ): EraNes =
    val last = NativeRules.globals(g).firstSlot(nes.epoch.toBigInt + 1) - 1
    NativeRules.boundary(NativeRules.tick(EraNes.InEra(era, nes), last, g), g)

  /** A payment of `pay` to bob with `change` back to alice. A time to live, which Shelley's body
    * requires, past the suite's slot.
    */
  private def transfer(in: TxIn, pay: BigInt, change: BigInt, fee: BigInt = 200, id: String = "t") =
    body(
      id,
      Vector(in),
      Vector(out(bob.address(), pay), out(alice.address(), change)),
      fee,
      ttl = Some(1000)
    )

  test("a balanced signed transfer is accepted in every era and conserves the supply") {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          import c.given
          val (s, in) = fundedIn[E](c.pv)
          val after = accepted[E](s, transfer(in, 40 * ada, 60 * ada - 200), Vector(alice))
          assertEquals(total(after), Supply, s"era ${c.pv}")
          assertEquals(after.es.ls.utxo.fees.value, BigInt(200))
          assert(!utxo(after).contains(in))
          assertEquals(utxo(after).size, 2)
    )
  }

  test(
    "rules reject unbalanced, underpaid, unsigned and mis-timed transactions, as each era says"
  ) {
    forEras(
      [E <: EraTag] =>
        (c: Case[E]) =>
          import c.given
          val f = PreConwayFailures[E]
          val name = s"era ${c.pv}"
          val (s, in) = fundedIn[E](c.pv)
          def attempt(b: TestLedger.Body, signers: Vector[Key] = Vector(alice)) =
            run[E](s, b, signers).swap.toOption
          def notConserved(consumed: BigInt, produced: BigInt) =
            f.shelleyUtxo(
              ShelleyUtxoPredFailure.ValueNotConservedUTxO(
                EraMismatch(f.ada(consumed), f.ada(produced))
              )
            )
          // one lovelace more out than in
          assertEquals(
            attempt(transfer(in, 40 * ada, 60 * ada - 199)),
            Some(Vector(notConserved(100 * ada, 100 * ada + 1))),
            name
          )
          // a fee of 100 where the parameters ask 200
          assertEquals(
            attempt(transfer(in, 40 * ada, 60 * ada - 100, fee = 100)),
            Some(
              Vector(
                f.shelleyUtxo(
                  ShelleyUtxoPredFailure.FeeTooSmallUTxO(EraMismatch(coin(100), coin(200)))
                )
              )
            ),
            name
          )
          // signed by bob, not by the owner of the input
          assertEquals(
            attempt(transfer(in, 40 * ada, 60 * ada - 200), Vector(bob)),
            Some(
              Vector(f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(alice.hash))))
            ),
            name
          )
          // the slot is 550: Shelley's time to live is inclusive, Allegra's upper bound exclusive
          val paid = transfer(in, 40 * ada, 60 * ada - 200)
          f.allegra match
            case None =>
              assertEquals(attempt(paid.copy(ttl = Some(550))), None, name)
              assertEquals(
                attempt(paid.copy(ttl = Some(549))),
                Some(
                  Vector(f.shelleyUtxo(ShelleyUtxoPredFailure.ExpiredUTxO(EraMismatch(549, 550))))
                ),
                name
              )
            case Some(allegra) =>
              def outside(start: Option[BigInt], end: Option[BigInt]) =
                Some(
                  Vector(
                    allegra(
                      AllegraUtxoPredFailure.OutsideValidityIntervalUTxO(
                        ValidityInterval(start, end),
                        550
                      )
                    )
                  )
                )
              assertEquals(attempt(paid.copy(ttl = Some(550))), outside(None, Some(550)), name)
              assertEquals(
                attempt(paid.copy(validityStart = Some(551))),
                outside(Some(551), Some(1000)),
                name
              )
          // an input the UTxO does not hold: it is not counted as consumed either
          assertEquals(
            attempt(transfer(txIn(9), 40 * ada, 60 * ada - 200)),
            Some(
              Vector(
                notConserved(0, 100 * ada),
                f.shelleyUtxo(ShelleyUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn(9))))
              )
            ),
            name
          )
          // 100 lovelace to bob, below the least an output holds
          val small = transfer(in, 100, 100 * ada - 300)
          val tooSmall = outputsOf[E](small).headOption.getOrElse(fail("no output"))
          assertEquals(
            attempt(small),
            Some(Vector(f.outputTooSmall(NonEmptyList.one(tooSmall -> leastOf[E](c, tooSmall))))),
            name
        )
    )
  }

  /** The least lovelace of `o` in the era of `c`, under the suite's parameters, as the era's
    * failure of a small output states it: Babbage's `(160 + size) * coinsPerUTxOByte` over the
    * output's encoded size, which only Babbage's failure carries (the others' none, given as 0).
    */
  private def leastOf[E <: EraTag](c: Case[E], o: EraOut[E]): NativeCoin =
    c.era match
      case ShelleyBasedEra.SBabbage =>
        val size = StoredTxOut.babbage.toStored(o).raw.size
        coin((160 + size) * paramsAt(c.pv).coinsPerUTxOByte)
      case _ => coin(0)

  test("two failures of one rule are reported last recorded first (`Judgment.flatten`)") {
    // Shelley's UTXO records the bad input before the value it does not conserve
    // (`Shelley/Rules/Utxo.hs:375-387`, cardano-ledger f649f975); the reference prepends each
    // failure and reverses a sub-rule's list at each level (`Extended.hs:708,720-722`): UTXO's,
    // two levels below LEDGER, come out the later first
    import shelleyCase.given
    val (s, _) = fundedIn[Shelley](2)
    val f = PreConwayFailures[Shelley]
    assertEquals(
      run[Shelley](s, transfer(txIn(9), 40 * ada, 60 * ada - 200), Vector(alice)),
      Left(
        Vector(
          f.shelleyUtxo(
            ShelleyUtxoPredFailure.ValueNotConservedUTxO(
              EraMismatch(f.ada(0), f.ada(100 * ada))
            )
          ),
          f.shelleyUtxo(ShelleyUtxoPredFailure.BadInputsUTxO(NonEmptySet.one(txIn(9))))
        )
      )
    )
  }

  property("stake key deposits and refunds keep the supply and the deposit pot exact") {
    forAll(Gen.choose(1, 5), Gen.choose(0, 5), Gen.oneOf(cases)) { (regs, deregs, picked) =>
      picked match
        case c: Case[e] =>
          import c.given
          val cred = (0 until regs).map(_ => key()).toVector
          val (s0, in) = fundedIn[e](c.pv)
          val keyDeposit = params(c.pv).keyDeposit
          val deposit = keyDeposit * regs
          val reg = body(
            "reg",
            Vector(in),
            Vector(out(alice.address(), 100 * ada - deposit - 200)),
            200,
            certificates = cred.map(k => TestLedger.Cert.Register(k.credential, None)),
            ttl = Some(1000)
          )
          val s1 = accepted[e](s0, reg, Vector(alice))
          assertEquals(total(s1), Supply)
          assertEquals(s1.es.ls.utxo.deposited.value, deposit)
          assertEquals(accounts(s1).size, regs)
          val leaving = cred.take(deregs.min(regs))
          val dereg = body(
            "dereg",
            Vector(TxIn(idOf[e](reg), 0)),
            Vector(
              out(
                alice.address(),
                100 * ada - deposit - 200 - 200 + keyDeposit * leaving.size
              )
            ),
            200,
            certificates = leaving.map(k => TestLedger.Cert.Unregister(k.credential, None)),
            ttl = Some(1000)
          )
          val s2 = accepted[e](s1, dereg, Vector(alice) ++ leaving)
          assertEquals(total(s2), Supply)
          assertEquals(s2.es.ls.utxo.deposited.value, keyDeposit * (regs - leaving.size))
          assertEquals(accounts(s2).size, regs - leaving.size)
    }
  }

  test("deregistering needs the stake key's signature and an empty reward balance") {
    import maryCase.given
    val f = PreConwayFailures[Mary]
    val (s0, in) = fundedIn[Mary](4)
    val stake = key()
    val reg = body(
      "reg",
      Vector(in),
      Vector(out(alice.address(), 100 * ada - 2 * ada - 200)),
      200,
      certificates = Vector(TestLedger.Cert.Register(stake.credential, None))
    )
    val s1 = accepted[Mary](s0, reg, Vector(alice))
    val dereg = body(
      "dereg",
      Vector(TxIn(idOf[Mary](reg), 0)),
      Vector(out(alice.address(), 100 * ada - 2 * ada - 400 + 2 * ada)),
      200,
      certificates = Vector(TestLedger.Cert.Unregister(stake.credential, None))
    )
    assertEquals(
      run[Mary](s1, dereg, Vector(alice)),
      Left(Vector(f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(stake.hash)))))
    )
    // five lovelace of rewards in the account, paid from the reserves
    val credited = EraLedger.credit(s1.es.ls, Map(staking(stake.credential) -> compact(5)))
    val funded1 = paid(s1.copy(es = s1.es.copy(ls = credited)), 0, 5)
    assertEquals(
      run[Mary](funded1, dereg, Vector(alice, stake)),
      Left(Vector(f.deleg(ShelleyDelegPredFailure.StakeKeyNonZeroAccountBalanceDELEG(coin(5)))))
    )
  }

  test(
    "pool registration needs operator and owner signatures and one deposit; re-registration none"
  ) {
    import alonzoCase.given
    val f = PreConwayFailures[Alonzo]
    val (rich, in) = fundedIn[Alonzo](5, 1000 * ada)
    val operator = key()
    val owner = key()
    val pool = PoolParams(
      operator.hash,
      Bytes(Vector.fill(32)(2)),
      pledge = 0,
      cost = 0,
      margin = Rational.zero,
      rewardAccount = RewardAccount(0, owner.credential),
      owners = Set(owner.hash),
      relays = Bytes.empty,
      metadata = None
    )
    val poolDeposit = params(5).poolDeposit
    val registration = body(
      "pool",
      Vector(in),
      Vector(out(alice.address(), 1000 * ada - 500 * ada - 200)),
      200,
      certificates = Vector(TestLedger.Cert.RegisterPool(pool))
    )
    assertEquals(
      run[Alonzo](rich, registration, Vector(alice, operator)),
      Left(Vector(f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(owner.hash)))))
    )
    val s1 = accepted[Alonzo](rich, registration, Vector(alice, operator, owner))
    assertEquals(s1.es.ls.utxo.deposited.value, poolDeposit)
    assertEquals(total(s1), Supply)
    val again = body(
      "pool2",
      Vector(TxIn(idOf[Alonzo](registration), 0)),
      Vector(out(alice.address(), 1000 * ada - 500 * ada - 400)),
      200,
      certificates = Vector(TestLedger.Cert.RegisterPool(pool.copy(pledge = 7)))
    )
    val s2 = accepted[Alonzo](s1, again, Vector(alice, operator, owner))
    assertEquals(s2.es.ls.utxo.deposited.value, poolDeposit)
    val pools = s2.es.ls.cert.pState
    assertEquals(pools.future.get(poolId(operator)).map(_.pledge.value), Some(BigInt(7)))
    assertEquals(pools.stakePools.get(poolId(operator)).map(_.pledge.value), Some(BigInt(0)))
  }

  test("native scripts: minting needs the policy script, which must hold and be needed") {
    import maryCase.given
    val f = PreConwayFailures[Mary]
    val signer = key()
    val script = NativeScript.AllOf(Vector(NativeScript.Sig(signer.hash)))
    val policyScript = scriptOf(script)
    val policy = policyScript.hash
    val asset = Bytes("coin".getBytes.toVector)
    val (s, in) = fundedIn[Mary](4)
    val mint = Map(policy -> Map(asset -> BigInt(100)))
    val minted = TxOut(
      bob.address(),
      Value(2 * ada, Map(policy -> Map(asset -> BigInt(100))))
    )
    val b = body(
      "mint",
      Vector(in),
      Vector(minted, out(alice.address(), 100 * ada - 2 * ada - 200)),
      200,
      mint = mint
    )
    val withScript = TestLedger.Witnesses(Vector.empty, scripts = Vector(policyScript))
    val burn = accepted[Mary](s, b, Vector(alice, signer), withScript)
    assertEquals(
      run[Mary](s, b, Vector(alice, signer)),
      Left(Vector(f.utxow(ShelleyUtxowPredFailure.MissingScriptWitnessesUTXOW(one(policy)))))
    )
    assertEquals(
      run[Mary](s, b, Vector(alice), withScript),
      Left(Vector(f.utxow(ShelleyUtxowPredFailure.ScriptWitnessNotValidatingUTXOW(one(policy)))))
    )
    // an extraneous script that holds: before Babbage every native script provided must hold
    // (`validateFailedNativeScripts`, `Shelley/Rules/Utxow.hs:365-373`, cardano-ledger f649f975),
    // and it is not needed
    val unneeded = scriptOf(NativeScript.AllOf(Vector.empty))
    val extra = TestLedger.Witnesses(Vector.empty, scripts = Vector(policyScript, unneeded))
    assertEquals(
      run[Mary](s, b, Vector(alice, signer), extra),
      Left(
        Vector(f.utxow(ShelleyUtxowPredFailure.ExtraneousScriptWitnessesUTXOW(one(unneeded.hash))))
      )
    )
    val burnTx = body(
      "burn",
      Vector(TxIn(idOf[Mary](b), 0)),
      Vector(out(bob.address(), 2 * ada - 200)),
      200,
      mint = Map(policy -> Map(asset -> BigInt(-100)))
    )
    val afterBurn = accepted[Mary](burn, burnTx, Vector(bob, signer), withScript)
    assertEquals(total(afterBurn), Supply)
    assert(utxo(afterBurn).valuesIterator.forall(_.value.assets.isEmpty))
  }

  private def scriptOf(s: NativeScript): Script =
    // The hash is over the CBOR of the script; encode through the ledger's own decoder inputs.
    val encoded = encode(s)
    xyz.kd5ujc.scarab.codec.Cbor
      .decode(encoded)
      .flatMap(Script.native(_, NativeScript.Form.Timelock))
      .fold(e => fail(e.toString), identity)

  private def encode(s: NativeScript): Bytes =
    def head(major: Int, n: Int): Vector[Byte] = Vector(((major << 5) | n).toByte)
    def go(s: NativeScript): Vector[Byte] = s match
      case NativeScript.Sig(h) =>
        head(4, 2) ++ head(0, 0) ++ Vector(0x58, 28).map(_.toByte) ++ h.value
      case NativeScript.AllOf(xs) => head(4, 2) ++ head(0, 1) ++ head(4, xs.size) ++ xs.flatMap(go)
      case NativeScript.AnyOf(xs) => head(4, 2) ++ head(0, 2) ++ head(4, xs.size) ++ xs.flatMap(go)
      case NativeScript.NOfK(n, xs) =>
        head(4, 3) ++ head(0, 3) ++ head(0, n.toInt) ++ head(4, xs.size) ++ xs.flatMap(go)
      case NativeScript.InvalidBefore(n) =>
        head(4, 2) ++ head(0, 4) ++ Vector(0x19, (n >> 8).toByte, n.toByte)
      case NativeScript.InvalidHereafter(n) =>
        head(4, 2) ++ head(0, 5) ++ Vector(0x19, (n >> 8).toByte, n.toByte)
    Bytes(go(s))

  test("timelock scripts follow the transaction's validity interval") {
    val k = Blake2b.hash224.hash(Bytes(Vector(1)))
    val before = NativeScript.InvalidBefore(500)
    val after = NativeScript.InvalidHereafter(2000)
    assert(before.eval(Set.empty, Some(600), None))
    assert(!before.eval(Set.empty, Some(400), None))
    assert(!before.eval(Set.empty, None, None))
    assert(after.eval(Set.empty, None, Some(1500)))
    assert(!after.eval(Set.empty, None, Some(2500)))
    assert(!after.eval(Set.empty, None, None))
    val two = NativeScript.NOfK(2, Vector(NativeScript.Sig(k), before, after))
    assert(two.eval(Set(k), Some(500), None))
    assert(!two.eval(Set.empty, Some(500), None))
    assert(two.eval(Set(k), Some(500), Some(1000)))
    assert(NativeScript.AnyOf(Vector.empty).eval(Set.empty, None, None) == false)
    assert(NativeScript.AllOf(Vector.empty).eval(Set.empty, None, None))
  }

  test("Plutus transactions: the evaluation verdict must equal the is_valid flag") {
    import alonzoCase.given
    val f = PreConwayFailures[Alonzo]
    val plutus = Script.plutus(ScriptKind.PlutusV1, Bytes(Vector.fill(10)(7)))
    val scriptAddress =
      Address.decode(Bytes(0x70.toByte +: plutus.hash.value)).fold(e => fail(e.toString), identity)
    val datum = Bytes(Vector(0x01))
    val datumHash = Blake2b.hash256.hash(datum)
    val locked = TxOut(scriptAddress, Value.coin(50 * ada)).copy(datum = Datum.Hash(datumHash))
    val collateralIn = txIn(2)
    val lockedIn = txIn(3)
    val s = stateIn[Alonzo](
      5,
      Vector(collateralIn -> out(alice.address(), 100 * ada), lockedIn -> locked)
    )
    val pp = paramsOf(s)
    val units = ExUnits(1000, 1000000)
    val redeemer = Redeemer(0, 0, Bytes(Vector(0x01)), units)
    // witness-set encodings, as the era's parts write them: `[ [0, 0, 1, [1000, 1000000]] ]` and
    // `[ 1 ]`
    val wits = TestLedger.Witnesses(
      Vector.empty,
      scripts = Vector(plutus),
      datums = Vector(datum),
      redeemers = Vector(redeemer),
      redeemersRaw =
        Some(
          Bytes(
            Vector(0x81, 0x84, 0x00, 0x00, 0x01, 0x82, 0x19, 0x03, 0xe8, 0x1a, 0x00, 0x0f, 0x42,
              0x40).map(_.toByte)
          )
        ),
      datumsRaw = Some(Bytes(Vector(0x81, 0x01).map(_.toByte)))
    )
    val fee = BigInt(200) + (pp.priceMem * Rational(1000) +
      pp.priceSteps * Rational(1000000)).ceil
    def bodyWith(hash: Option[Bytes]) =
      body(
        "plutus",
        Vector(lockedIn),
        Vector(out(bob.address(), 50 * ada - fee)),
        fee,
        collateral = Vector(collateralIn),
        scriptDataHash = hash
      )
    def integrity(w: TestLedger.Witnesses) =
      val parts = PreConwayPool.parts(
        tx(bodyWith(None), Vector(alice), w),
        Vector(alice),
        legacyOutputs = true
      )
      val alonzo = xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
        .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
        .fold(e => fail(e.toString), identity)
      val ep = PParams[Alonzo](
        xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
          .fromStored(pp)
          .fold(e => fail(e.toString), identity)
      )
      xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity
        .mkScriptIntegrity[Alonzo, TxLevel.Top](
          ep,
          alonzo,
          Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1)
        )(using
          xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo,
          summon,
          summon,
          xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo.bodyOf.top
        )
        .map(xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity.hashScriptIntegrity(_))
    val hash = integrity(wits)
    val b = bodyWith(hash)
    def attempt(
        succeeds: Boolean,
        isValid: Boolean,
        body: TestLedger.Body = b,
        w: TestLedger.Witnesses = wits
    ) =
      run[Alonzo](s, body, Vector(alice), w, isValid, at.copy(evaluator = scripted(succeeds)))
    val valid = attempt(succeeds = true, isValid = true).fold(e => fail(s"$e"), identity)
    assert(utxo(valid).contains(collateralIn) && !utxo(valid).contains(lockedIn))
    assertEquals(total(valid), Supply)
    val failed = attempt(succeeds = false, isValid = false).fold(e => fail(s"$e"), identity)
    assert(!utxo(failed).contains(collateralIn) && utxo(failed).contains(lockedIn))
    assertEquals(failed.es.ls.utxo.fees.value, 100 * ada)
    assertEquals(total(failed), Supply)
    // The flag and the evaluation must agree, in both directions.
    def mismatch(d: TagMismatchDescription, flag: IsPhase2Valid) =
      f.utxo(
        AlonzoUtxoPredFailure.UtxosFailure(AlonzoUtxosPredFailure.ValidationTagMismatch(flag, d))
      )
    attempt(succeeds = false, isValid = true) match
      case Left(
            Vector(
              ShelleyLedgerPredFailure.UtxowFailure(
                AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
                  ShelleyUtxowPredFailure.UtxoFailure(
                    AlonzoUtxoPredFailure.UtxosFailure(
                      AlonzoUtxosPredFailure.ValidationTagMismatch(
                        IsPhase2Valid.Phase2Valid,
                        TagMismatchDescription.FailedUnexpectedly(failures)
                      )
                    )
                  )
                )
              )
            )
          ) =>
        assertEquals(failures.size, 1)
      case other => fail(s"expected the script's failure to mismatch the flag: $other")
    assertEquals(
      attempt(succeeds = true, isValid = false),
      Left(Vector(mismatch(TagMismatchDescription.PassedUnexpectedly, IsPhase2Valid.Phase2Invalid)))
    )
    // A script data hash that is not the recomputed one is rejected.
    val wrong = Some(Bytes(Vector.fill(32)(9)))
    assertEquals(
      attempt(succeeds = true, isValid = true, bodyWith(wrong)),
      Left(
        Vector(
          ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.PPViewHashesDontMatch(EraMismatch(wrong, hash))
          )
        )
      )
    )
    // a missing datum or redeemer is a phase-1 failure, and the hash over the witnesses left is
    // not the body's
    val noDatum = wits.copy(datums = Vector.empty, datumsRaw = None)
    assertEquals(
      attempt(succeeds = true, isValid = true, w = noDatum),
      Left(
        Vector(
          ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.MissingRequiredDatums(one(datumHash), Set.empty)
          ),
          ShelleyLedgerPredFailure.UtxowFailure[Alonzo](
            AlonzoUtxowPredFailure.PPViewHashesDontMatch(EraMismatch(hash, integrity(noDatum)))
          )
        )
      )
    )
    val noRedeemer = wits.copy(redeemers = Vector.empty, redeemersRaw = None)
    attempt(succeeds = true, isValid = true, w = noRedeemer) match
      case Left(
            Vector(
              ShelleyLedgerPredFailure.UtxowFailure(
                AlonzoUtxowPredFailure.MissingRedeemers(missing)
              ),
              ShelleyLedgerPredFailure.UtxowFailure(
                AlonzoUtxowPredFailure.PPViewHashesDontMatch(h)
              ),
              ShelleyLedgerPredFailure.UtxowFailure(
                AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
                  ShelleyUtxowPredFailure.UtxoFailure(
                    AlonzoUtxoPredFailure.UtxosFailure(
                      AlonzoUtxosPredFailure.CollectErrors(collect)
                    )
                  )
                )
              )
            )
          ) =>
        // UTXOW's two, then UTXOS's: the script it cannot collect without its redeemer
        assertEquals(missing.map(_._2), NonEmptyList.one(plutus.hash))
        assertEquals(h, EraMismatch(hash, integrity(noRedeemer)))
        collect.toList match
          case List(xyz.kd5ujc.scarab.ledger.era.CollectError.NoRedeemer(purpose)) =>
            assertEquals[Any, Any](purpose, missing.head._1)
          case other => fail(s"expected the purpose without its redeemer: $other")
      case other => fail(s"expected the missing redeemer: $other")
    // is_valid = false is meaningless when there is no Plutus script that could fail
    val (plain, in) = fundedIn[Alonzo](5)
    assertEquals(
      run[Alonzo](plain, transfer(in, 40 * ada, 60 * ada - 200), Vector(alice), isValid = false),
      Left(Vector(mismatch(TagMismatchDescription.PassedUnexpectedly, IsPhase2Valid.Phase2Invalid)))
    )
  }

  /** What the well-formedness check of the scripts (Babbage's `validateScriptsWellFormedTxOuts`,
    * `Babbage/Rules/Utxow.hs:254-276`, cardano-ledger f649f975, which Conway's UTXOW runs too) says
    * of a transaction that spends the suite's first input and creates outputs holding the
    * `referenced` scripts, with the witness scripts `scripts`, read by the decoder of Babbage (at
    * protocol 7 and 8) or Conway (from 9) under the parameters of protocol version `protocol`: the
    * hashes of the malformed witness scripts (`MalformedScriptWitnesses`) and of the malformed
    * reference scripts (`MalformedReferenceScripts`), none where it holds.
    */
  private def wellFormed(
      protocol: Int,
      scripts: Vector[Script],
      referenced: Vector[Script]
  ): (Set[Bytes], Set[Bytes]) =
    val outputs = referenced.map(r => out(bob.address(), 2 * ada).copy(scriptRef = Some(r)))
    val unsigned = tx(
      body("wf", Vector(txIn(1)), outputs, 200),
      Vector.empty,
      TestLedger.Witnesses(Vector.empty, scripts = scripts)
    )
    def malformed[E <: EraTag](
        failures: Option[cats.data.NonEmptyChain[BabbageUtxow.WellFormedFailure[E]]]
    ): (Set[Bytes], Set[Bytes]) =
      val all = failures.fold(List.empty[BabbageUtxow.WellFormedFailure[E]])(_.toChain.toList)
      val witnesses = all.flatMap {
        case BabbageUtxowPredFailure.MalformedScriptWitnesses(hs) => hs.toSortedSet.toList
        case BabbageUtxowPredFailure.MalformedReferenceScripts(_) => Nil
      }
      val refs = all.flatMap {
        case BabbageUtxowPredFailure.MalformedScriptWitnesses(_)   => Nil
        case BabbageUtxowPredFailure.MalformedReferenceScripts(hs) => hs.toSortedSet.toList
      }
      (witnesses.toSet, refs.toSet)
    def checked[E <: EraTag](tx: era.Tx[TxLevel.Top, E], pp: PParams[E])(using
        t: EraTx[E],
        o: era.BabbageEraTxOut[E],
        s: era.AlonzoEraScript[E],
        p: era.EraPParams[E]
    ) =
      val outs = t.bodyOf.outputs[TxLevel.Top](t.body[TxLevel.Top](tx)(using t.bodyOf.top))(using
        t.bodyOf.top
      )
      val wits = t.witsOf.scriptTxWits(t.wits[TxLevel.Top](tx)(using t.bodyOf.top))
      BabbageUtxow
        .validateScriptsWellFormedTxOuts[E](env.decoder, Map.empty, pp, wits, outs)
        .fold(e => fail(s"no verdict: $e"), test => malformed[E](RuleTest.failures(test)))
    if protocol >= 9 then
      val pp = PParams[Conway](
        era.conway.ConwayPParams.fromStored(params(protocol)).fold(e => fail(s"$e"), identity)
      )
      checked[Conway](era.conway.ConwayTestKit.encode(unsigned, Vector.empty).typed, pp)
    else
      val pp = PParams[Babbage](
        era.babbage.BabbagePParams.fromStored(params(protocol)).fold(e => fail(s"$e"), identity)
      )
      checked[Babbage](
        era.babbage.BabbageTestKit.read(PreConwayPool.parts(unsigned, Vector.empty)).tx,
        pp
      )

  private val none: (Set[Bytes], Set[Bytes]) = (Set.empty, Set.empty)
  private def witnesses(s: Script*): (Set[Bytes], Set[Bytes]) = (s.map(_.hash).toSet, Set.empty)
  private def references(s: Script*): (Set[Bytes], Set[Bytes]) = (Set.empty, s.map(_.hash).toSet)

  test("from Babbage a Plutus script must deserialise: an unavailable builtin is phase-1 invalid") {
    def plutus(kind: ScriptKind, f: String) =
      Script.plutus(
        kind,
        xyz.kd5ujc.scarab.plutus.UplcScripts.compile(s"(program 1.0.0 (builtin $f))")
      )
    val keccakV2 = plutus(ScriptKind.PlutusV2, "keccak_256") // V2: protocol 11
    val ripemdV3 = plutus(ScriptKind.PlutusV3, "ripemd_160") // V3: protocol 10
    val addV2 = plutus(ScriptKind.PlutusV2, "addInteger")
    def check(protocol: Int, scripts: Vector[Script], referenced: Vector[Script]) =
      wellFormed(protocol, scripts, referenced)
    assertEquals(check(8, Vector(keccakV2), Vector.empty), witnesses(keccakV2))
    assertEquals(check(8, Vector.empty, Vector(keccakV2)), references(keccakV2))
    assertEquals(check(8, Vector(addV2), Vector(addV2)), none)
    assertEquals(check(7, Vector.empty, Vector(keccakV2, addV2)), references(keccakV2))
    assertEquals(check(9, Vector(ripemdV3), Vector.empty), witnesses(ripemdV3))
    assertEquals(check(10, Vector(ripemdV3), Vector(ripemdV3)), none)
    assertEquals(check(10, Vector(keccakV2), Vector.empty), witnesses(keccakV2))
    assertEquals(check(11, Vector(keccakV2), Vector(keccakV2)), none)
    // Alonzo has no such rule: its UTXOW (`alonzoStyleWitness`, `Alonzo/Rules/Utxow.hs:294-374`,
    // cardano-ledger f649f975; [[era.rules.AlonzoUtxow.alonzoStyleWitness]]) does not run the
    // check, so an undecodable script fails phase 2 only when it is needed
  }

  test(
    "a malformed value constant and the protocol-11 admission limits are phase-1 invalid (AUD-03, #166)"
  ) {
    import xyz.kd5ujc.scarab.plutus.FlatProgram as F
    val v110 = (1, 1, 0)
    def plutus(kind: ScriptKind, flat: Bytes) = Script.plutus(kind, flat)
    val a = "a".getBytes("US-ASCII")
    // a value constant with a zero quantity: the reference refuses to decode it at every protocol version
    val zeroAsset = plutus(
      ScriptKind.PlutusV2,
      F.script((1, 0, 0), F.value(Vector(a -> Vector(a -> BigInt(0)))))
    )
    val constr1024 = plutus(
      ScriptKind.PlutusV3,
      F.script(v110, F.Ap(F.Lam(F.unit), F.Constr(0, Vector.fill(1024)(F.unit))))
    )
    val constr1025 = plutus(
      ScriptKind.PlutusV3,
      F.script(v110, F.Ap(F.Lam(F.unit), F.Constr(0, Vector.fill(1025)(F.unit))))
    )
    val type31 =
      plutus(ScriptKind.PlutusV3, F.script(v110, F.Ap(F.Lam(F.unit), F.nestedEmptyList(15))))
    val type33 =
      plutus(ScriptKind.PlutusV3, F.script(v110, F.Ap(F.Lam(F.unit), F.nestedEmptyList(16))))
    def check(protocol: Int, scripts: Vector[Script], referenced: Vector[Script]) =
      wellFormed(protocol, scripts, referenced)
    for pv <- Seq(8, 10, 11) do
      assertEquals(check(pv, Vector(zeroAsset), Vector.empty), witnesses(zeroAsset), s"value $pv")
      assertEquals(
        check(pv, Vector.empty, Vector(zeroAsset)),
        references(zeroAsset),
        s"value $pv"
      )
    // the limits apply from protocol 11 only; the boundary values are admitted at 11
    for pv <- Seq(9, 10, 11) do
      assertEquals(
        check(pv, Vector(constr1024, type31), Vector(constr1024, type31)),
        none,
        s"$pv"
      )
    for pv <- Seq(9, 10) do
      assertEquals(
        check(pv, Vector(constr1025, type33), Vector(constr1025, type33)),
        none,
        s"$pv"
      )
    assertEquals(check(11, Vector(constr1025), Vector.empty), witnesses(constr1025))
    assertEquals(check(11, Vector.empty, Vector(constr1025)), references(constr1025))
    assertEquals(check(11, Vector(type33), Vector.empty), witnesses(type33))
    assertEquals(check(11, Vector.empty, Vector(type33)), references(type33))
  }

  test("Byron outputs are spent with bootstrap witnesses whose address root matches") {
    import alonzoCase.given
    val f = PreConwayFailures[Alonzo]
    val spender = key()
    val chainCode = Bytes(Vector.fill(32)(5))
    val attributes = Bytes(Vector(0xa0.toByte))
    val witness = BootstrapWitness(spender.vkey, Bytes(Vector.fill(64)(0)), chainCode, attributes)
    val payload = Vector(0x83, 0x58, 28).map(_.toByte) ++ witness.addressRoot.value ++
      Vector(0xa0, 0x00).map(_.toByte)
    val byron = Bytes(
      Vector(0x82, 0xd8, 0x18, 0x58, payload.size).map(_.toByte) ++ payload ++
        ByronCbor.uint(ByronCbor.crc32(Bytes(payload))).value
    )
    val address = Address.decode(byron).fold(e => fail(e.toString), identity)
    assertEquals(address.kind, Address.Kind.Byron(witness.addressRoot))
    val in = txIn(4)
    val s = stateIn[Alonzo](5, Vector(in -> TxOut(address, Value.coin(100 * ada))))
    val b = transfer(in, 40 * ada, 60 * ada - 200)
    // signed over the id of the body the era reads
    val after = run[Alonzo](
      s,
      b,
      Vector.empty,
      bootstrap = id => Vector(witness.copy(signature = spender.sign(id)))
    ).fold(f => fail(s"refused: $f"), identity)
    assertEquals(total(after), Supply)
    assertEquals(
      run[Alonzo](s, b, Vector.empty),
      Left(
        Vector(
          f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(witness.addressRoot)))
        )
      )
    )
    assertEquals(
      run[Alonzo](s, b, Vector.empty, bootstrap = _ => Vector(witness)),
      Left(
        Vector(
          f.utxow(ShelleyUtxowPredFailure.InvalidWitnessesUTXOW(NonEmptyList.one(spender.vkey)))
        )
      )
    )
  }

  test("MIR needs a genesis quorum and moves coin at the next epoch boundary") {
    import alonzoCase.given
    val f = PreConwayFailures[Alonzo]
    val g1 = key()
    val g2 = key()
    val (s0, in) = fundedIn[Alonzo](5)
    val genesisKeys = Vector(key(), key())
    val withGenesisKeys = withGenesis(s0, genesisKeys.zip(Vector(g1, g2)))
    val stake = key()
    val registered = withAccount(withGenesisKeys, stake.credential, 0, 2 * ada)
    val cert =
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Right(Map(stake.credential -> 7 * ada)))
    val b = body(
      "mir",
      Vector(in),
      Vector(out(alice.address(), 100 * ada - 200)),
      200,
      certificates = Vector(cert)
    )
    // the delegates that signed, one of a quorum of two
    assertEquals(
      run[Alonzo](registered, b, Vector(alice, g1)),
      Left(Vector(f.utxow(ShelleyUtxowPredFailure.MIRInsufficientGenesisSigsUTXOW(Set(g1.hash)))))
    )
    val s1 = accepted[Alonzo](registered, b, Vector(alice, g1, g2))
    assertEquals(mir(s1).reserves.get(staking(stake.credential)).map(_.value), Some(7 * ada))
    val reserves = s1.es.chainAccount.reserves.value
    val s2 = boundary(s1, boundaryGlobals)
    assertEquals(
      accounts(s2).get(staking(stake.credential)).map(_.balance.toBigInt),
      Some(7 * ada)
    )
    assertEquals(s2.es.chainAccount.reserves.value, reserves - 7 * ada)
    assertEquals(mir(s2), noInstantRewards)
    // the account's deposit is in the pot from the start, so the boundary keeps the pot and the supply
    assertEquals(s2.es.ls.utxo.deposited.value, s1.es.ls.utxo.deposited.value)
    assertEquals(total(s2), total(s1))
    assertEquals(total(s2), Supply)
    // too late in the epoch: from 600 less the window of 12
    assertEquals(
      run[Alonzo](registered, b, Vector(alice, g1, g2), ctx = at.copy(slot = 590)),
      Left(Vector(f.deleg(tooLate(590))))
    )
  }

  /** DELEG's failure of a MIR certificate at `slot`, from the slot 588 on (`checkSlotNotTooLate`,
    * the next epoch's first slot 600 less the stability window 12,
    * `Shelley/Rules/Deleg.hs:396-404`, cardano-ledger f649f975).
    */
  private def tooLate[E <: EraTag](slot: Long): ShelleyDelegPredFailure[E] =
    ShelleyDelegPredFailure.MIRCertificateTooLateinEpochDELEG(
      EraMismatch(SlotNo.fromUnsigned(slot), SlotNo.fromUnsigned(588L))
    )

  test("a quorum of identical update proposals changes the parameters at the boundary") {
    import alonzoCase.given
    val f = PreConwayFailures[Alonzo]
    val genesis = Vector(key(), key(), key())
    val delegates = Vector(key(), key(), key())
    val (s0, in) = fundedIn[Alonzo](5)
    val s = withGenesis(s0, genesis.zip(delegates))
    val newDeposit =
      ParamUpdate(Map(5 -> Bytes(Vector(0x1a, 0x00, 0x2d, 0xc6, 0xc0).map(_.toByte))))
    def propose(from: Vector[Int]) =
      val u = Update(from.map(i => genesis(i).hash -> newDeposit).toMap, 5)
      val b =
        body("up", Vector(in), Vector(out(alice.address(), 100 * ada - 200)), 200, update = Some(u))
      accepted[Alonzo](s, b, Vector(alice) ++ from.map(delegates))
    val globals = LedgerGlobals(
      Supply,
      10000,
      Rational(1, 20),
      Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = Word64.fromUnsigned(2L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    )
    val adopted = as[Alonzo](afterLastBlock(propose(Vector(0, 1)), globals))
    assertEquals(paramsOf(adopted).keyDeposit, BigInt(3000000))
    val gov = adopted.es.ls.utxo.gov
    assert(gov.curProposals.isEmpty && gov.futureProposals.isEmpty, gov)
    val notAdopted = as[Alonzo](afterLastBlock(propose(Vector(0)), globals))
    assertEquals(paramsOf(notAdopted).keyDeposit, BigInt(2000000))
    // an unsigned proposal is refused
    val u = Update(Map(genesis(0).hash -> newDeposit), 5)
    val b =
      body("up", Vector(in), Vector(out(alice.address(), 100 * ada - 200)), 200, update = Some(u))
    assertEquals(
      run[Alonzo](s, b, Vector(alice)),
      Left(
        Vector(f.utxow(ShelleyUtxowPredFailure.MissingVKeyWitnessesUTXOW(one(delegates(0).hash))))
      )
    )
    // a proposal for the wrong epoch is refused; that the point of no return is monus (slot 0
    // when two windows are longer than the epoch, `Slot.hs:106-114`, cardano-ledger f649f975) is
    // held by `AlonzoUtxosSuite`'s "two stability windows longer than an epoch" case
    val late = b.copy(update = Some(u.copy(epoch = 9)))
    assertEquals(
      run[Alonzo](s, late, Vector(alice, delegates(0))),
      Left(
        Vector(
          f.ppup(
            ShelleyPpupPredFailure.PPUpdateWrongEpoch(
              EpochNo.fromUnsigned(5L),
              EpochNo.fromUnsigned(9L),
              VotingPeriod.VoteForThisEpoch
            )
          )
        )
      )
    )
  }

  /** The state after two genesis delegates of a quorum of two propose `update` for this epoch in
    * the era `E`, from parameters `pp`: PPUP predicts the parameters of the next epoch
    * (`votedFuturePParams`, `Rules/Ppup.hs:205-225`, cardano-ledger f649f975).
    */
  private def proposedIn[E <: EraTag](pp: ProtocolParams, update: ParamUpdate)(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake,
      GovState[E] =:= ShelleyGovState
  ): NewEpochState[E] = proposingIn[E](pp, update).fold(f => fail(s"refused: $f"), identity)

  /** What PPUP says of the transaction [[proposedIn]] submits: the state after it, or its failures.
    */
  private def proposingIn[E <: EraTag](pp: ProtocolParams, update: ParamUpdate)(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake,
      GovState[E] =:= ShelleyGovState
  ): Either[Vector[ShelleyLedgerPredFailure[E]], NewEpochState[E]] =
    run[E](proposalState[E](pp), proposal(update), Vector(alice) ++ proposers.map(_._2))

  /** The two genesis keys of [[proposedIn]] and their delegates. */
  private val proposers: Vector[(Key, Key)] = Vector(key() -> key(), key() -> key())

  /** The chain [[proposedIn]] proposes in: funded, under `pp` with the suite's fee, the genesis
    * keys of [[proposers]] delegating.
    */
  private def proposalState[E <: EraTag](pp: ProtocolParams)(using
      ShelleyBasedEra[E],
      GovState[E] =:= ShelleyGovState
  ): NewEpochState[E] =
    val govIs = summon[GovState[E] =:= ShelleyGovState]
    val withFee = pp.copy(minFeeA = 0, minFeeB = 200)
    val (funded, _) = fundedIn[E](pp.protocolMajor.toInt)
    val ls = funded.es.ls
    val g = govIs(ls.utxo.gov)
    val withPP = govIs.flip(
      g.copy(
        curPParams = withFee,
        prevPParams = withFee,
        futurePParams = FuturePParams.map(g.futurePParams)(_ => withFee)
      )
    )
    val s0 = funded.copy(es = funded.es.copy(ls = ls.copy[E](utxo = ls.utxo.copy[E](gov = withPP))))
    withGenesis(s0, proposers)

  /** The body that proposes `update` for epoch 5 from every genesis key of [[proposers]]. */
  private def proposal(update: ParamUpdate): TestLedger.Body =
    val u = Update(proposers.map(_._1.hash -> update).toMap, 5)
    body(
      "up",
      Vector(txIn(1)),
      Vector(out(alice.address(), 100 * ada - 200)),
      200,
      update = Some(u)
    )

  private def predicted[E <: EraTag](nes: NewEpochState[E])(using
      ShelleyBasedEra[E]
  ): ProtocolParams =
    EraLedger.futurePParams(nes.es.ls.utxo.gov) match
      case FuturePParams.PotentialPParamsUpdate(Some(p)) => p
      case other                                         => fail(s"no voted parameters: $other")

  private def cbor(bytes: Int*): Bytes = Bytes(bytes.toVector.map(_.toByte))

  // Babbage's parameters at version 6, as the Babbage translation leaves them (no cost per word,
  // `Babbage/PParams.hs:316-345`, cardano-ledger f649f975)
  private val babbageAt6 =
    params(6).copy(coinsPerUTxOByte = 4310, coinsPerUTxOWord = 0, minUTxOValue = 0)

  test(
    "Babbage at version 6 reads update key 17 as coinsPerUTxOByte (Babbage/PParams.hs:405-412)"
  ) {
    val after = proposedIn[Babbage](babbageAt6, ParamUpdate(Map(17 -> cbor(0x19, 0x03, 0xe8))))
    assertEquals(
      (predicted(after).coinsPerUTxOByte, predicted(after).coinsPerUTxOWord),
      (BigInt(1000), BigInt(0))
    )
    val adopted = as[Babbage](afterLastBlock(after, boundaryGlobals))
    assertEquals(paramsOf(adopted).coinsPerUTxOByte, BigInt(1000))
  }

  test("Babbage at version 6 keeps coinsPerUTxOByte when an update moves it to version 7") {
    // Babbage's update has no conversion of its own: only the translation converts
    // (`Babbage/Translation.hs:84-91`, cardano-ledger f649f975)
    val after = proposedIn[Babbage](babbageAt6, ParamUpdate(Map(14 -> cbor(0x82, 0x07, 0x00))))
    assertEquals(predicted(after).coinsPerUTxOByte, BigInt(4310))
    val adopted = paramsOf(as[Babbage](afterLastBlock(after, boundaryGlobals)))
    assertEquals((adopted.protocolMajor, adopted.coinsPerUTxOByte), (BigInt(7), BigInt(4310)))
  }

  test("Alonzo at version 7 reads update key 17 as coinsPerUTxOWord (Alonzo/PParams.hs:658-664)") {
    val pp = params(7)
    val after = proposedIn[Alonzo](pp, ParamUpdate(Map(17 -> cbor(0x19, 0x9c, 0x40))))
    assertEquals(
      (predicted(after).coinsPerUTxOWord, predicted(after).coinsPerUTxOByte),
      (BigInt(40000), pp.coinsPerUTxOByte)
    )
  }

  test("the Babbage translation converts the cost per word an Alonzo update set, rounded down") {
    // `upgradeBabbagePParams True` on the future parameters (`Babbage/Translation.hs:84-91`
    // (cardano-ledger f649f975), `Babbage/PParams.hs:316-345, 390-391`)
    val update = ParamUpdate(Map(14 -> cbor(0x82, 0x07, 0x00), 17 -> cbor(0x19, 0x9c, 0x43)))
    val after = proposedIn[Alonzo](params(6), update)
    val entered = paramsOf(as[Babbage](afterLastBlock(after, boundaryGlobals)))
    assertEquals(
      (entered.protocolMajor, entered.coinsPerUTxOByte, entered.coinsPerUTxOWord),
      (BigInt(7), BigInt(5000), BigInt(0))
    )
  }

  // An update's cost models replace those in force before Conway: Alonzo and Babbage take the class
  // default `applyPPUpdates` (`Alonzo/PParams.hs:314`, `Babbage/PParams.hs:172`), whose generic
  // update sets each field the update names (`Core/PParams.hs:320-358, 379-392`, cardano-ledger
  // f649f975). The parameters in force hold PlutusV1 (0) and PlutusV2 (1).
  private def costModelsUpdate(language: String, count: String, n: Int): ParamUpdate =
    val hex = "a1" + language + "98" + count + "1864" * n
    ParamUpdate(Map(18 -> Bytes.fromHex(hex).fold(e => fail(e.toString), identity)))

  test("an enacted Alonzo update naming only PlutusV1's cost model drops PlutusV2's") {
    val pp = params(6)
    assertEquals(pp.costModels.keySet, Set(0, 1))
    val after = proposedIn[Alonzo](pp, costModelsUpdate("00", "a6", 166))
    assertEquals(predicted(after).costModels.keySet, Set(0))
    assertEquals(predicted(after).costModels, Map(0 -> Vector.fill(166)(BigInt(100))))
    val adopted = paramsOf(as[Alonzo](afterLastBlock(after, boundaryGlobals)))
    assertEquals(adopted.costModels.keySet, Set(0))
    assertEquals(adopted.costModels, Map(0 -> Vector.fill(166)(BigInt(100))))
  }

  test("an enacted Babbage update naming only PlutusV2's cost model drops PlutusV1's") {
    val pp = params(7)
    assertEquals(pp.costModels.keySet, Set(0, 1))
    val after = proposedIn[Babbage](pp, costModelsUpdate("01", "af", 175))
    assertEquals(predicted(after).costModels.keySet, Set(1))
    assertEquals(predicted(after).costModels, Map(1 -> Vector.fill(175)(BigInt(100))))
    val adopted = paramsOf(as[Babbage](afterLastBlock(after, boundaryGlobals)))
    assertEquals(adopted.costModels.keySet, Set(1))
    assertEquals(adopted.costModels, Map(1 -> Vector.fill(175)(BigInt(100))))
  }

  test(
    "an enacted Babbage update naming only PlutusV2's cost model, over PlutusV1's alone, is V2's"
  ) {
    val pp = params(7).copy(costModels = Map(0 -> Vector(1, 2, 3)))
    val after = proposedIn[Babbage](pp, costModelsUpdate("01", "af", 175))
    assertEquals(predicted(after).costModels, Map(1 -> Vector.fill(175)(BigInt(100))))
    val adopted = paramsOf(as[Babbage](afterLastBlock(after, boundaryGlobals)))
    assertEquals(adopted.costModels, Map(1 -> Vector.fill(175)(BigInt(100))))
  }

  test(
    "the boundary that adopts protocol version 9 is a Conway transition and counts a dormant epoch"
  ) {
    val (s0, _) = fundedIn[Babbage](8)
    val pv9 = ParamUpdate(Map(14 -> Bytes(Vector(0x82, 0x09, 0x00).map(_.toByte))))
    val g = Vector(key(), key())
    val ls = s0.es.ls
    // the two proposals and the parameters they vote for, as PPUP leaves them (`Rules/Ppup.hs`)
    val gov = ls.utxo.gov
    val voted = UpdateChecks
      .voted[Babbage](gov.curPParams, g.map(_.hash -> pv9).toMap, Word64.fromUnsigned(2L))
    val proposed = gov.copy(
      curProposals = Sorted.map(g.map(k => genesisId(k) -> pv9)),
      futurePParams = FuturePParams.PotentialPParamsUpdate(voted)
    )
    val s =
      s0.copy(es = s0.es.copy(ls = ls.copy[Babbage](utxo = ls.utxo.copy[Babbage](gov = proposed))))
    val globals = LedgerGlobals(
      Supply,
      10000,
      Rational(1, 20),
      Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      updateQuorum = Word64.fromUnsigned(2L),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    )
    val entered = as[Conway](afterLastBlock(s, globals))
    assertEquals(paramsOf(entered).protocolMajor, BigInt(9))
    assertEquals(entered.es.ls.cert.vState.numDormantEpochs.toBigInt, BigInt(1))
  }

  // ---- `pvCanFollow` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:299-307`,
  // cardano-ledger f649f975): the next major version, by `succVersion`, at minor 0, or the next
  // minor, a `Word32` (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:211`) sum that wraps

  private val word32Max = (BigInt(1) << 32) - 1

  /** An update of the protocol version alone (key 14): `[major, minor]`, each in its shortest form.
    */
  private def versionUpdate(major: Int, minor: BigInt): ParamUpdate =
    def uint(n: BigInt): Vector[Int] =
      def bytes(k: Int) = (k - 1 to 0 by -1).map(i => ((n >> (8 * i)) & 0xff).toInt).toVector
      if n < 24 then Vector(n.toInt)
      else if n <= word32Max then 0x1a +: bytes(4)
      else 0x1b +: bytes(8)
    ParamUpdate(Map(14 -> cbor((Vector(0x82) ++ uint(major) ++ uint(minor))*)))

  /** PPUP's failure when a proposed version cannot follow (`PVCannotFollowPPUP`, `Ppup.hs:170-175`,
    * cardano-ledger f649f975).
    */
  private def cannotFollow(major: Int, minor: BigInt): Vector[ShelleyLedgerPredFailure[Babbage]] =
    val version = Version.mkVersion(BigInt(major)).getOrElse(fail(s"no version $major"))
    val word = Unsigned.from[Unsigned.Width.W32](minor).getOrElse(fail(s"$minor is no Word32"))
    Vector(
      PreConwayFailures[Babbage].ppup(
        ShelleyPpupPredFailure.PVCannotFollowPPUP(ProtVer(version, word))
      )
    )

  private def rejected[E <: EraTag](
      r: Either[Vector[ShelleyLedgerPredFailure[E]], NewEpochState[E]]
  ): Vector[ShelleyLedgerPredFailure[E]] =
    r.swap.getOrElse(fail("expected a refusal"))

  // Babbage at version 7, minor 4294967295: the largest minor a `Word32` holds
  private val atWrap = params(7).copy(protocolMinor = word32Max)

  test("PPUP: (7, 0) follows (7, 4294967295), as the Word32 minor wraps; (7, 1) does not") {
    val wrapped = proposedIn[Babbage](atWrap, versionUpdate(7, 0))
    assertEquals(wrapped.es.ls.utxo.gov.curProposals.size, 2)
    assertEquals(predicted(wrapped).version, (BigInt(7), BigInt(0)), "the vote is for (7, 0)")
    // the next major version at minor 0 follows as well
    assertEquals(
      predicted(proposedIn[Babbage](atWrap, versionUpdate(8, 0))).version,
      (BigInt(8), BigInt(0))
    )
    assertEquals(rejected(proposingIn[Babbage](atWrap, versionUpdate(7, 1))), cannotFollow(7, 1))
    assertEquals(rejected(proposingIn[Babbage](atWrap, versionUpdate(8, 1))), cannotFollow(8, 1))
  }

  test("PPUP: a minor of 4294967296 is no Word32, and the update is unreadable, not a follower") {
    // the body's decoder refuses it (`NumberOutOfRange` of the minor, the oracle's update cases),
    // so no transaction reaches PPUP; PPUP's check cannot read it as a `ProtVer` either
    val parts = PreConwayPool.partsOf[Babbage](
      tx(proposal(versionUpdate(7, word32Max + 1)), Vector.empty),
      Vector.empty
    )
    assertEquals(
      era.babbage.BabbageTx
        .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
        .map(_ => ()),
      Left(
        era.EraTxError.Decode(
          LedgerDecodeError.NumberOutOfRange(DecodeField.Minor, word32Max + 1, 0, word32Max)
        )
      )
    )
    assertEquals(
      UpdateChecks.canFollow(params(7), versionUpdate(7, word32Max + 1)),
      Left(UpdateChecks.Refusal.Unreadable)
    )
  }

  test("PPUP: the ordinary followers of (7, 0) are (7, 1) and (8, 0), and nothing else") {
    val at7 = params(7)
    assertEquals(
      predicted(proposedIn[Babbage](at7, versionUpdate(7, 1))).version,
      (BigInt(7), BigInt(1))
    )
    assertEquals(
      predicted(proposedIn[Babbage](at7, versionUpdate(8, 0))).version,
      (BigInt(8), BigInt(0))
    )
    for (major, minor) <- Vector(7 -> 0, 7 -> 2, 8 -> 1, 9 -> 0, 6 -> 0) do
      assertEquals(
        rejected(proposingIn[Babbage](at7, versionUpdate(major, minor))),
        cannotFollow(major, minor),
        s"($major, $minor)"
      )
  }

  test("pvCanFollow: no major follows 13 (`MaxVersion`), and a major of 14 is no version") {
    // the era decoders cap the major below 13 before Conway, so only the check itself reaches these
    def follows(pp: ProtocolParams, major: Int, minor: BigInt) =
      UpdateChecks.canFollow(pp, versionUpdate(major, minor))
    assertEquals(follows(params(12), 13, 0), Right(()))
    assertEquals(follows(params(12).copy(protocolMinor = word32Max), 13, 0), Right(()))
    assertEquals(follows(params(13), 13, 1), Right(()))
    assertEquals(follows(params(13).copy(protocolMinor = word32Max), 13, 0), Right(()))
    assertEquals(follows(params(13), 14, 0), Left(UpdateChecks.Refusal.Unreadable))
    assertEquals(
      follows(params(13), 13, 2),
      Left(UpdateChecks.Refusal.Failed(PpupFailure.PVCannotFollow(13, 2)))
    )
  }

  /** UPEC (`updatePpup`, `Shelley/Rules/Newpp.hs:97-111`, cardano-ledger f649f975) of a state whose
    * two future proposals are `update`, from the parameters `pp`: the proposals it keeps.
    */
  private def keptAtBoundary(pp: ProtocolParams, update: ParamUpdate): Set[Bytes] =
    val (s0, _) = fundedIn[Babbage](7)
    val g = Vector(key(), key())
    val gov = s0.es.ls.utxo.gov.copy(
      curPParams = pp,
      prevPParams = pp,
      futurePParams = FuturePParams.DefinitePParamsUpdate(pp),
      futureProposals = Sorted.map(g.map(k => genesisId(k) -> update))
    )
    Upec.step[Babbage](Word64.fromUnsigned(2L), gov).curProposals.keySet.map(_.bytes)

  test("UPEC keeps future proposals of (7, 0) over (7, 4294967295), and drops (7, 1)") {
    assertEquals(keptAtBoundary(atWrap, versionUpdate(7, 0)).size, 2)
    assertEquals(keptAtBoundary(atWrap, versionUpdate(8, 0)).size, 2)
    assertEquals(keptAtBoundary(atWrap, versionUpdate(7, 1)), Set.empty[Bytes])
    // the ordinary cases from (7, 0)
    assertEquals(keptAtBoundary(params(7), versionUpdate(7, 1)).size, 2)
    assertEquals(keptAtBoundary(params(7), versionUpdate(7, 2)), Set.empty[Bytes])
  }

  test("a quorum for (7, 0) over (7, 4294967295) is adopted at the boundary") {
    val after = proposedIn[Babbage](atWrap, versionUpdate(7, 0))
    val adopted = as[Babbage](afterLastBlock(after, boundaryGlobals))
    assertEquals(paramsOf(adopted).version, (BigInt(7), BigInt(0)))
  }

  property("epoch boundaries conserve the supply however many blocks pools make") {
    forAll(Gen.choose(0, 40), Gen.choose(0, 40), Gen.choose(1, 4)) { (blocksA, blocksB, epochs) =>
      val a = key()
      val b = key()
      val staker1 = key()
      val staker2 = key()
      def pool(op: Key, owner: Key) = PoolParams(
        op.hash,
        Bytes(Vector.fill(32)(1)),
        pledge = 0,
        cost = 340,
        margin = Rational(1, 10),
        rewardAccount = RewardAccount(0, owner.credential),
        owners = Set(owner.hash),
        relays = Bytes.empty,
        metadata = None
      )
      val funds = Vector(
        txIn(1) -> out(staker1.baseAddress(staker1), 4000 * ada),
        txIn(2) -> out(staker2.baseAddress(staker2), 6000 * ada)
      )
      val s0 = NativeRules.stateIn[Alonzo](5, funds)
      // each pool registered without a deposit, its owner's account delegating to it
      def registered(op: Key, owner: Key) =
        poolId(op) -> ok(
          Convert.poolState(
            pool(op, owner),
            PoolBlsKey.Node11_1,
            compact(0),
            Sorted.set(Seq(staking(owner.credential)))
          )
        )
      val withPools = s0.copy(es =
        s0.es.copy(ls =
          EraLedger.withPState(
            s0.es.ls,
            s0.es.ls.cert.pState
              .copy(stakePools = Sorted.map(Vector(registered(a, staker1), registered(b, staker2))))
          )
        )
      )
      val base = withAccount(
        withAccount(withPools, staker1.credential, 0, 0, Some(poolId(a))),
        staker2.credential,
        0,
        0,
        Some(poolId(b))
      )
      val snap = StakeDistribution.snapshot(
        EraLedger.activeStake(base.es.ls),
        base.es.ls.cert.pState.stakePools
      )
      // a pool that made no block is not in the blocks made, as in the reference
      val blocks = BlocksMade(
        Sorted.map(
          Vector(poolId(a) -> blocksA, poolId(b) -> blocksB).collect {
            case (p, n) if n > 0 => p -> Word64.fromUnsigned(n.toLong)
          }
        )
      )
      val ls = base.es.ls
      val pp = paramsOf(base).copy(d = Rational.zero)
      val start = base.copy(
        bcur = blocks,
        es = base.es.copy(
          chainAccount = base.es.chainAccount
            .copy(reserves = coin(base.es.chainAccount.reserves.value - 1000 * ada)),
          ls = ls.copy[Alonzo](utxo =
            ls.utxo.copy[Alonzo](
              fees = coin(1000 * ada),
              gov = ls.utxo.gov.copy(curPParams = pp, prevPParams = pp)
            )
          ),
          snapshots = SnapShots(snap, snap, snap, coin(1000 * ada), SnapShots.Layout.Node11_1)
        )
      )
      val globals = LedgerGlobals(
        Supply,
        100,
        Rational(1, 2),
        Network.Testnet,
        systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
        alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
        kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
      )
      // each epoch makes its reward update (a block after the start of rewards creates it) and
      // the boundary applies it; the pools make the same blocks in the epoch that follows
      val end =
        (1 to epochs).foldLeft(start) { (st, _) =>
          as[Alonzo](NativeRules.epoch(EraNes.InEra(ShelleyBasedEra.SAlonzo, st), globals))
            .copy(bcur = blocks)
        }
      assertEquals(total(end), Supply)
    }
  }
  // ---------------------------------------------------------------------------------------------
  // B7 / B12: min-UTxO, output value size, MIR rules (cardano-ledger Mary.TxOut, Allegra.Rules.Utxo,
  // Shelley.Rules.Deleg)

  private val policy = Bytes(Vector.fill(28)(0x11))
  private def assetName(s: String) = Bytes(s.getBytes.toVector)
  private def valued(coin: BigInt, assets: Map[Bytes, Map[Bytes, BigInt]]) =
    val v = Value(coin, assets)
    out(bob.address(), 0).copy(value = v)

  /** The era's parameters of `pp`. */
  private def eraParams[E <: EraTag](pp: ProtocolParams)(using o: PreConwayPool.Of[E]): PParams[E] =
    o.params(pp).fold(e => fail(s"parameters: $e"), identity)

  /** The body of the suite's first input and the one output `o`, as the decoder of the era `E`
    * reads it.
    */
  private def bodyWith[E <: EraTag](o: TxOut)(using p: PreConwayPool.Of[E], t: EraTx[E]) =
    val unsigned = tx(body("o", Vector(txIn(1)), Vector(o), 0, ttl = Some(1000)), Vector.empty)
    val read =
      p.decode(PreConwayPool.partsOf[E](unsigned, Vector.empty)).fold(e => fail(s"$e"), identity)
    t.body[TxLevel.Top](read)(using t.bodyOf.top)

  private def failures[A](test: RuleTest[A]): Vector[A] =
    RuleTest.failures(test).fold(Vector.empty[A])(_.toChain.toVector)

  /** The output checks of Shelley's UTXO on the body of `o` under `pp`: its outputs below their
    * least lovelace (`validateOutputTooSmallUTxO`), and the output.
    */
  private def shelleyOutputs(
      pp: ProtocolParams,
      o: TxOut
  ): (Vector[ShelleyUtxoPredFailure[Shelley]], EraOut[Shelley]) =
    val t = EraTx.shelley
    val outs = t.bodyOf.outputs[TxLevel.Top](bodyWith[Shelley](o))(using t.bodyOf.top)
    (
      failures(ShelleyUtxo.validateOutputTooSmallUTxO[Shelley](eraParams[Shelley](pp), outs)),
      outs.headOption.getOrElse(fail("no output"))
    )

  /** The output checks of Allegra's UTXO, which Mary runs, on the body of `o` under `pp`, in the
    * rule's order: the outputs below their least lovelace, then those whose value is too big
    * (`validateOutputTooBigUTxO`, 4000 bytes); and the output.
    */
  private def maryOutputs(
      pp: ProtocolParams,
      o: TxOut
  ): (Vector[AllegraUtxoPredFailure[Mary]], EraOut[Mary]) =
    val b = bodyWith[Mary](o)
    val created = era.UTxOs.txouts[Mary, TxLevel.Top](b)(using
      era.EraTxBody.mary,
      era.EraTxBody.mary.top
    )
    val params = eraParams[Mary](pp)
    (
      failures(AllegraUtxo.validateOutputTooSmallUTxO[Mary](params, created)) ++
        failures(AllegraUtxo.validateOutputTooBigUTxO[Mary](params, created)),
      created.unUTxO.values.headOption.getOrElse(fail("no output"))
    )

  /** [[maryOutputs]] at Allegra, whose outputs hold lovelace alone. */
  private def allegraOutputs(
      pp: ProtocolParams,
      o: TxOut
  ): (Vector[AllegraUtxoPredFailure[Allegra]], EraOut[Allegra]) =
    val b = bodyWith[Allegra](o)
    val created = era.UTxOs.txouts[Allegra, TxLevel.Top](b)(using
      era.EraTxBody.allegra,
      era.EraTxBody.allegra.top
    )
    (
      failures(AllegraUtxo.validateOutputTooSmallUTxO[Allegra](eraParams[Allegra](pp), created)),
      created.unUTxO.values.headOption.getOrElse(fail("no output"))
    )

  /** The output checks of Alonzo's UTXO on the body of `o` under `pp`, in the rule's order: the
    * outputs below their least lovelace, then those whose value is bigger than `maxValSize`; and
    * the output.
    */
  private def alonzoOutputs(
      pp: ProtocolParams,
      o: TxOut
  ): (Vector[AlonzoUtxoPredFailure[Alonzo]], EraOut[Alonzo]) =
    val t = EraTx.alonzo
    val outs = t.bodyOf.outputs[TxLevel.Top](bodyWith[Alonzo](o))(using t.bodyOf.top)
    val params = eraParams[Alonzo](pp)
    (
      failures(AlonzoUtxo.validateOutputTooSmallUTxO[Alonzo](params, outs)) ++
        failures(AlonzoUtxo.validateOutputTooBigUTxO[Alonzo](params, outs)),
      outs.headOption.getOrElse(fail("no output"))
    )

  /** The output checks of Babbage's UTXO on the body of `o` under `pp`, in the rule's order:
    * Babbage's outputs below their least lovelace, then Alonzo's too big; and the output.
    */
  private def babbageOutputs(
      pp: ProtocolParams,
      o: TxOut
  ): (Vector[BabbageUtxoPredFailure[Babbage]], EraOut[Babbage]) =
    val t = EraTx.babbage
    val b = bodyWith[Babbage](o)
    val sized = t.bodyOf.sizedOutputs[TxLevel.Top](b)(using t.bodyOf.top)
    val outs = sized.map(_.value)
    val params = eraParams[Babbage](pp)
    (
      failures(BabbageUtxo.validateOutputTooSmallUTxO[Babbage](params, sized)) ++
        failures(AlonzoUtxo.validateOutputTooBigUTxO[Babbage](params, outs))
          .map(BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(_)),
      outs.headOption.getOrElse(fail("no output"))
    )

  test("Shelley and Allegra require exactly minUTxOValue, Mary scales it for native assets") {
    // ada-only outputs: the flat parameter in every Shelley-based era up to Mary
    val (atShelley, shelleyOut) = shelleyOutputs(paramsAt(2), valued(ada - 1, Map.empty))
    assertEquals(shelleyOutputs(paramsAt(2), valued(ada, Map.empty))._1, Vector.empty)
    assertEquals(
      atShelley,
      Vector(ShelleyUtxoPredFailure.OutputTooSmallUTxO[Shelley](NonEmptyList.one(shelleyOut)))
    )
    val (atAllegra, allegraOut) = allegraOutputs(paramsAt(3), valued(ada - 1, Map.empty))
    assertEquals(allegraOutputs(paramsAt(3), valued(ada, Map.empty))._1, Vector.empty)
    assertEquals(
      atAllegra,
      Vector(AllegraUtxoPredFailure.OutputTooSmallUTxO[Allegra](NonEmptyList.one(allegraOut)))
    )
    val (atMary, maryOut) = maryOutputs(paramsAt(4), valued(ada - 1, Map.empty))
    assertEquals(maryOutputs(paramsAt(4), valued(ada, Map.empty))._1, Vector.empty)
    assertEquals(
      atMary,
      Vector(AllegraUtxoPredFailure.OutputTooSmallUTxO[Mary](NonEmptyList.one(maryOut)))
    )
    // Mary scaledMinDeposit: max(mv, (mv / 27) * (27 + size v)); one 5-byte name: 6 + ceil(45 / 8) = 12 words
    val one = Map(policy -> Map(assetName("abcde") -> BigInt(1)))
    val mv = BigInt(1000000)
    val expected = (mv / 27) * (27 + 12)
    assertEquals(expected, BigInt(1444443))
    def maryLeast(pp: ProtocolParams, o: TxOut) =
      era.mary.MaryTxOut.getMinCoinTxOut(eraParams[Mary](pp), maryOutputs(pp, o)._2).value
    assertEquals(maryLeast(paramsAt(4), valued(0, one)), expected)
    assertEquals(maryOutputs(paramsAt(4), valued(expected, one))._1, Vector.empty)
    // ... but the Allegra/Mary rule tests `pointwise (<) v (inject min)`, which no value with assets
    // satisfies, so only ada-only outputs can be too small (observed on the 11.1.3 reference too)
    assertEquals(maryOutputs(paramsAt(4), valued(expected - 1, one))._1, Vector.empty)
    assertEquals(maryOutputs(paramsAt(4), valued(1, one))._1, Vector.empty)
    val (atAlonzo, alonzoOut) = alonzoOutputs(paramsAt(5), valued(1, one))
    assertEquals(
      atAlonzo,
      Vector(AlonzoUtxoPredFailure.OutputTooSmallUTxO[Alonzo](NonEmptyList.one(alonzoOut)))
    )
    // a small value never goes below the parameter
    assertEquals(maryLeast(paramsAt(4).copy(minUTxOValue = 40), valued(0, one)), BigInt(40))
    // Shelley and Allegra cannot hold assets, and their least lovelace is the parameter whatever
    // the output (`ShelleyPParamsSuite`'s "the least coin of Shelley and Allegra")
    // the same asset name under two policies counts once: 2 triples, 2 policies, 5 name bytes
    val twice = one.updated(Bytes(Vector.fill(28)(0x22)), Map(assetName("abcde") -> BigInt(1)))
    assertEquals(
      TxChecks.valueWords(valued(0, twice).value),
      BigInt(6 + (24 + 5 + 56 + 7) / 8)
    )
    assertEquals(maryLeast(paramsAt(4), valued(0, twice)), (mv / 27) * (27 + 17))
    // Alonzo divides by the 29 words of an ada-only entry instead
    assertEquals(
      era.AlonzoTxOuts
        .getMinCoinTxOut[Alonzo](
          eraParams[Alonzo](paramsAt(5)),
          alonzoOutputs(paramsAt(5), valued(0, Map.empty))._2
        )
        .value,
      BigInt(29 * 34482)
    )
  }

  /** The bytes of `serialize v` as cardano-ledger-binary writes them: minimal heads, and a map of
    * more than 23 entries indefinite-length (`variableMapLenEncoding`), independent of `Value`.
    */
  private def cborValue(v: Value): Int =
    def head(major: Int, n: BigInt): Vector[Byte] =
      def be(len: Int) = (len - 1 to 0 by -1).map(i => (n >> (8 * i)).toByte).toVector
      if n < 24 then Vector(((major << 5) | n.toInt).toByte)
      else if n < 256 then ((major << 5) | 24).toByte +: be(1)
      else if n < 65536 then ((major << 5) | 25).toByte +: be(2)
      else if n < (BigInt(1) << 32) then ((major << 5) | 26).toByte +: be(4)
      else ((major << 5) | 27).toByte +: be(8)
    def bytes(b: Bytes) = head(2, b.size) ++ b.value
    def map(entries: Iterable[(Vector[Byte], Vector[Byte])]) =
      val body = entries.flatMap { case (k, x) => k ++ x }.toVector
      if entries.size <= 23 then head(5, entries.size) ++ body
      else Vector(0xbf.toByte) ++ body :+ 0xff.toByte
    val ada = head(0, v.coin)
    val encoded =
      if v.assets.isEmpty then ada
      else
        head(4, 2) ++ ada ++ map(v.assets.map { case (p, names) =>
          bytes(p) -> map(names.map { case (k, q) => bytes(k) -> head(0, q) })
        })
    encoded.size

  private def bigNames(n: Int): Map[Bytes, BigInt] =
    (0 until n).map(i => assetName(f"$i%08d") -> BigInt(1)).toMap

  test("the serialised value size matches the CBOR encoding") {
    val names = (0 until 30).map(i => Bytes(Vector.fill(i % 33)(i.toByte))).distinct
    // maps of 23, 24, 255 and 256 entries: exact head, then indefinite (2 bytes) whatever the count
    val shapes = List(
      Value.coin(0),
      Value.coin(23),
      Value.coin(24),
      Value.coin(70000),
      Value.coin(BigInt("5000000000")),
      Value(ada, Map(policy -> Map(assetName("a") -> BigInt(1)))),
      Value(
        ada,
        Map(policy -> Map(assetName("") -> BigInt(300), assetName("b" * 32) -> BigInt(70000)))
      ),
      Value(
        1,
        Map(
          policy -> names.map(x => x -> BigInt(5)).toMap,
          Bytes(Vector.fill(28)(0x33)) -> Map(assetName("z") -> BigInt("5000000000"))
        )
      ),
      Value(1, Map(policy -> bigNames(23))),
      Value(1, Map(policy -> bigNames(24))),
      Value(1, Map(policy -> bigNames(255))),
      Value(1, Map(policy -> bigNames(256))),
      Value(1, Map(policy -> bigNames(500)))
    )
    shapes.foreach(v => assertEquals(v.serializedSize, cborValue(v), v.toString))
  }

  test(
    "preprod tx 06869a76 (block 1558703): a 5001-byte definite value is 5000 bytes as the ledger writes it"
  ) {
    import xyz.kd5ujc.scarab.codec.{Cbor, Value as C}
    val hex =
      java.nio.file.Files.readString(java.nio.file.Path.of("fixtures/preprod/tx-06869a76.hex")).trim
    val bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)
    val tx = Cbor.decode(bytes).fold(e => fail(e.toString), identity)
    val body = tx.value match
      case C.Arr(items) =>
        xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTxBody
          .decode(items.head.original, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
          .fold(e => fail(e.toString), identity)
      case other => fail(s"not a transaction: $other")
    assertEquals(
      Blake2b.hash256.hash(body.raw).hex,
      "06869a76132665a0667fd26edbc7adc6cd241a794416777e752829653f4a9c3c"
    )
    val storedOutputs =
      body.outputs.map(s => xyz.kd5ujc.scarab.ledger.era.StoredTxOut.babbage.toStored(s.value))
    val big = storedOutputs.head
    assertEquals(big.value.assets.values.map(_.size).toList.sorted, List(1, 500))
    // 500 names in one map: definite head 3 bytes, the ledger's indefinite form 2 bytes (+ break counted)
    assertEquals(big.value.serializedSize, 5000)
    assertEquals(cborValue(big.value), 5000)
    // Babbage on preprod, maxValueSize 5000: accepted; one byte less allowed and it would be refused
    assertEquals(babbageOutputs(paramsAt(8), big)._1, Vector.empty)
    val (tooBig, read) = babbageOutputs(paramsAt(8).copy(maxValueSize = 4999), big)
    assertEquals(
      tooBig,
      Vector(
        BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
          AlonzoUtxoPredFailure.OutputTooBigUTxO[Babbage](NonEmptyList.one((5000, 4999, read)))
        )
      )
    )
    storedOutputs.foreach(o => assert(o.value.serializedSize <= 5000, o.toString))
  }

  test("output value size: 4000 bytes in Mary, maxValueSize from Alonzo, none in Shelley") {
    def withNames(n: Int) =
      val m = (0 until n).map(i => assetName(f"$i%032d") -> BigInt(1)).toMap
      valued(1000000000, Map(policy -> m))
    // one policy: 1 + 5 (coin) + 1 + 30 (policy) + 2 (inner map head, 113 entries) + n * (2 + 32 + 1)
    assertEquals(withNames(113).value.serializedSize, 3994)
    assertEquals(withNames(114).value.serializedSize, 4029)
    assertEquals(maryOutputs(paramsAt(4), withNames(113))._1, Vector.empty)
    val (tooBig, maryOut) = maryOutputs(paramsAt(4), withNames(114))
    assertEquals(
      tooBig,
      Vector(AllegraUtxoPredFailure.OutputTooBigUTxO[Mary](NonEmptyList.one(maryOut)))
    )
    // Shelley has no value size rule, and a pre-Mary chain cannot carry such a value: Shelley's
    // and Allegra's decoders read lovelace alone
    // Alonzo and later use the maxValueSize parameter (5000 here), the failure carrying the size
    // and the parameter
    def tooBigAlonzo(pp: ProtocolParams, names: Int) =
      val (found, o) = alonzoOutputs(pp, withNames(names))
      found -> Vector(
        AlonzoUtxoPredFailure.OutputTooBigUTxO[Alonzo](
          NonEmptyList.one((withNames(names).value.serializedSize, pp.maxValueSize.toInt, o))
        )
      )
    def tooBigBabbage(pp: ProtocolParams, names: Int) =
      val (found, o) = babbageOutputs(pp, withNames(names))
      found -> Vector(
        BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
          AlonzoUtxoPredFailure.OutputTooBigUTxO[Babbage](
            NonEmptyList.one((withNames(names).value.serializedSize, pp.maxValueSize.toInt, o))
          )
        )
      )
    for names <- Vector(114, 141) do
      assertEquals(alonzoOutputs(paramsAt(5), withNames(names))._1, Vector.empty, s"$names")
      assertEquals(babbageOutputs(paramsAt(7), withNames(names))._1, Vector.empty, s"$names")
    val (alonzo142, alonzoExpected) = tooBigAlonzo(paramsAt(5), 142)
    assertEquals(alonzo142, alonzoExpected)
    val (babbage142, babbageExpected) = tooBigBabbage(paramsAt(7), 142)
    assertEquals(babbage142, babbageExpected)
    val tight = paramsAt(5).copy(maxValueSize = 3994)
    assertEquals(alonzoOutputs(tight, withNames(113))._1, Vector.empty)
    val (tighter, tighterExpected) = tooBigAlonzo(tight.copy(maxValueSize = 3993), 113)
    assertEquals(tighter, tighterExpected)
  }

  /** A state of the era `E` at protocol version `pv` with two genesis keys and their delegates, and
    * a registered stake account; its funding input, the account's key and the delegates.
    */
  private def mirState[E <: EraTag](pv: Int)(using
      ShelleyBasedEra[E],
      CertState[E] =:= ShelleyCertState
  ): (NewEpochState[E], TxIn, Key, Vector[Key]) =
    val g = Vector(key(), key())
    val d = Vector(key(), key())
    val (s0, in) = fundedIn[E](pv)
    val stake = key()
    val s = withAccount(withGenesis(s0, g.zip(d)), stake.credential, 0, 2 * ada)
    (s, in, stake, d)

  private def mirTx[E <: EraTag](
      s: NewEpochState[E],
      in: TxIn,
      signers: Vector[Key],
      certs: Vector[TestLedger.Cert],
      e: TxEnv = at
  )(using
      ShelleyBasedEra[E],
      PreConwayPool.Of[E],
      CertState[E] =:= ShelleyCertState,
      InstantStake[E] =:= ShelleyInstantStake
  ) =
    val b = body(
      "mir",
      Vector(in),
      Vector(out(alice.address(), 100 * ada - 200)),
      200,
      certificates = certs
    )
    run[E](s, b, alice +: signers, ctx = e)

  test("MIR: transfers between pots and negative amounts need protocol 5 (Alonzo)") {
    val (s4, in4, stake4, d4) = mirState[Mary](4)
    val (s5, in5, stake5, d5) = mirState[Alonzo](5)
    val mary = PreConwayFailures[Mary]
    val transfer = TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Left(5 * ada))
    assertEquals(
      mirTx(s4, in4, d4, Vector(transfer)),
      Left(Vector(mary.deleg(ShelleyDelegPredFailure.MIRTransferNotCurrentlyAllowed())))
    )
    val moved = mirTx(s5, in5, d5, Vector(transfer)).fold(f => fail(s"refused: $f"), identity)
    assertEquals(mir(moved).deltaReserves.value, -5 * ada)
    assertEquals(mir(moved).deltaTreasury.value, 5 * ada)
    val negative =
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Right(Map(stake4.credential -> -ada)))
    assertEquals(
      mirTx(s4, in4, d4, Vector(negative)),
      Left(Vector(mary.deleg(ShelleyDelegPredFailure.MIRNegativesNotCurrentlyAllowed())))
    )
    // from Alonzo a negative entry may cancel an earlier one but not go below zero
    val plus =
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Reserves, Right(Map(stake5.credential -> 3 * ada)))
    val minus = TestLedger.Cert.MoveRewards(
      TestLedger.Pot.Reserves,
      Right(Map(stake5.credential -> -(4 * ada)))
    )
    val cancel = TestLedger.Cert.MoveRewards(
      TestLedger.Pot.Reserves,
      Right(Map(stake5.credential -> -(3 * ada)))
    )
    assertEquals(
      mirTx(s5, in5, d5, Vector(plus, minus)),
      Left(
        Vector(
          PreConwayFailures[Alonzo].deleg(ShelleyDelegPredFailure.MIRProducesNegativeUpdate())
        )
      )
    )
    val zero = mirTx(s5, in5, d5, Vector(plus, cancel)).fold(f => fail(s"refused: $f"), identity)
    assertEquals(mir(zero).reserves.get(staking(stake5.credential)).map(_.value), Some(BigInt(0)))
  }

  test("MIR: a later certificate replaces an earlier one before Alonzo and adds to it after") {
    def entry[E <: EraTag](pv: Int)(using
        ShelleyBasedEra[E],
        PreConwayPool.Of[E],
        CertState[E] =:= ShelleyCertState,
        InstantStake[E] =:= ShelleyInstantStake
    ) =
      val (s, in, stake, d) = mirState[E](pv)
      val first = TestLedger.Cert.MoveRewards(
        TestLedger.Pot.Reserves,
        Right(Map(stake.credential -> 7 * ada))
      )
      val second = TestLedger.Cert.MoveRewards(
        TestLedger.Pot.Reserves,
        Right(Map(stake.credential -> 3 * ada))
      )
      mirTx(s, in, d, Vector(first, second))
        .fold(
          f => fail(s"refused: $f"),
          mir(_).reserves.get(staking(stake.credential)).map(_.value)
        )
    assertEquals(entry[Mary](4), Some(3 * ada))
    assertEquals(entry[Alonzo](5), Some(10 * ada))
  }

  test("MIR is refused from the slot 3k/f before the next epoch") {
    val f = PreConwayFailures[Mary]
    val (s, in, stake, d) = mirState[Mary](4)
    val cert = Vector(
      TestLedger.Cert.MoveRewards(TestLedger.Pot.Treasury, Right(Map(stake.credential -> ada)))
    )
    // the treasury must hold the coin
    val pots = s.es.chainAccount
    val holding = s.copy(es =
      s.es.copy(chainAccount =
        pots.copy(treasury = coin(5 * ada), reserves = coin(pots.reserves.value - 5 * ada))
      )
    )
    // the next epoch's first slot 600 less the window 12
    assert(mirTx(holding, in, d, cert, at.copy(slot = 587)).isRight)
    assertEquals(
      mirTx(holding, in, d, cert, at.copy(slot = 588)),
      Left(Vector(f.deleg(tooLate[Mary](588))))
    )
    // more than the pot holds is refused whatever the slot
    val greedy =
      Vector(
        TestLedger.Cert
          .MoveRewards(TestLedger.Pot.Treasury, Right(Map(stake.credential -> 6 * ada)))
      )
    assertEquals(
      mirTx(holding, in, d, greedy),
      Left(
        Vector(
          f.deleg(
            ShelleyDelegPredFailure.InsufficientForInstantaneousRewardsDELEG(
              MIRPot.TreasuryMIR,
              EraMismatch(coin(6 * ada), coin(5 * ada))
            )
          )
        )
      )
    )
    // that the deadline is monus, slot 0 when the window is longer than the epoch, is held by
    // `ShelleyDelegsCases`' "the MIR cutoff is the next epoch's first slot cut to 64 bits, less the
    // window by monus"
  }

  test("MIR entries survive stake key deregistration and are dropped at the boundary") {
    import maryCase.given
    val (s0, in, stake, _) = mirState[Mary](4)
    val ir =
      noInstantRewards.copy(reserves = Sorted.map(Seq(staking(stake.credential) -> coin(7 * ada))))
    val s = s0.copy(es = s0.es.copy(ls = EraLedger.withIRewards(s0.es.ls, ir)))
    val dereg = body(
      "dereg",
      Vector(in),
      Vector(out(alice.address(), 100 * ada - 200 + 2 * ada)),
      200,
      certificates = Vector(TestLedger.Cert.Unregister(stake.credential, None))
    )
    val after = accepted[Mary](s, dereg, Vector(alice, stake))
    assert(!accounts(after).contains(staking(stake.credential)))
    // `Unregister` leaves `dsIRewards` alone: the entry stays until the MIR rule filters it
    assertEquals(mir(after).reserves.get(staking(stake.credential)).map(_.value), Some(7 * ada))
    val paidOut = boundary(after, boundaryGlobals)
    assertEquals(paidOut.es.chainAccount.reserves, after.es.chainAccount.reserves)
    assertEquals(mir(paidOut), noInstantRewards)
  }
