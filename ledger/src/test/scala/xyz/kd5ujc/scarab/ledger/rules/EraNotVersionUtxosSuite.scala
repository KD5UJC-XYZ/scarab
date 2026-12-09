// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.TestLedger.*
import xyz.kd5ujc.scarab.ledger.era.{IsPhase2Valid, PreConwayPool}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AlonzoUtxoPredFailure,
  AlonzoUtxosPredFailure,
  AlonzoUtxowPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyUtxowPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.{ExUnits, UplcScripts}

/** UTXOS runs in every era from Alonzo whatever the protocol version (cardano-ledger f649f975):
  * Alonzo's `utxosTransition` (`Alonzo/Rules/Utxos.hs:159-216`) and Babbage's
  * (`Babbage/Rules/Utxos.hs:120-220`) evaluate the scripts against the `is_valid` flag, and a
  * transaction that fails phase 2 pays its collateral (`Alonzo/Rules/Utxo.hs:775-784`,
  * `Babbage/Rules/Utxo.hs:474-485`, `collAdaBalance`, `Babbage/Collateral.hs:30-41`). A chain that
  * starts Alonzo by epoch (`TestAlonzoHardForkAtEpoch`) keeps the version of the era before it, so
  * Alonzo is checked here at version 4, through its LEDGER as the pool judges a submitted
  * transaction ([[xyz.kd5ujc.scarab.ledger.era.PreConwayPool]]), the transaction read by Alonzo's
  * decoder.
  */
class EraNotVersionUtxosSuite extends FunSuite:
  private val ada = BigInt(1000000)
  private val alice = key()
  private val bob = key()

  /** Alonzo's LEDGER on `t`, signed by alice, in a state holding `funds`, with the parameters of
    * protocol version `pv` in force: the failures, or the state after it with the number of scripts
    * the admission collected.
    */
  private def run(
      pv: Int,
      funds: Vector[(TxIn, TxOut)],
      t: TestLedger.BuiltTx,
      ctx: TxEnv
  ): Either[Vector[ShelleyLedgerPredFailure[Alonzo]], (LedgerState[Alonzo], Long)] =
    val pp = params(pv)
    PreConwayPool
      .judge[Alonzo](
        Build.funded(Build.nes[Alonzo](5, pp), funds.toMap),
        pp,
        PreConwayPool.partsOf[Alonzo](t, Vector(alice)),
        ctx
      )
      .map((after, validated) => (after, PreConwayPool.alonzo.collected(validated)))

  /** The refusal's one failure, if it is UTXOS's tag mismatch: the flag it names. */
  private def mismatch(r: Either[Vector[ShelleyLedgerPredFailure[Alonzo]], ?]): IsPhase2Valid =
    def utxow(w: AlonzoUtxowPredFailure[Alonzo]) = w match
      case AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(f) => shelley(f)
      case other                                                     => fail(s"not UTXO's: $other")
    def shelley(w: ShelleyUtxowPredFailure[Alonzo]) = w match
      case ShelleyUtxowPredFailure.UtxoFailure(u) => utxo(u)
      case other                                  => fail(s"not UTXO's: $other")
    def utxo(u: AlonzoUtxoPredFailure[Alonzo]) = u match
      case AlonzoUtxoPredFailure.UtxosFailure(AlonzoUtxosPredFailure.ValidationTagMismatch(f, _)) =>
        f
      case other => fail(s"not a validation tag mismatch: $other")
    r match
      case Left(Vector(ShelleyLedgerPredFailure.UtxowFailure(w))) => utxow(w)
      case other => fail(s"not one failure of UTXOW: $other")

  test("Alonzo at version 4 refuses a transaction flagged invalid with no script to fail") {
    // no script: the evaluation of none passes (`Passes []`), against the flag
    val in = txIn(1)
    val b = body("plain", Vector(in), Vector(out(bob.address(), 40 * ada)), 60 * ada)
    val flagged = tx(b, Vector.empty, isValid = false)
    assertEquals(
      mismatch(run(4, Vector(in -> out(alice.address(), 100 * ada)), flagged, env)),
      IsPhase2Valid.Phase2Invalid
    )
  }

  /** A transaction spending an output locked by a Plutus V1 script, with a collateral input of 100
    * ada, and the state holding both.
    */
  private object Locked:
    val plutus =
      Script.plutus(ScriptKind.PlutusV1, UplcScripts.compile("(program 1.0.0 (con integer 1))"))
    private val scriptAddress =
      Address.decode(Bytes(0x70.toByte +: plutus.hash.value)).fold(e => fail(e.toString), identity)
    private val datum = Bytes(Vector(0x01))
    val collateralIn = txIn(2)
    val lockedIn = txIn(3)
    val funds = Vector(
      collateralIn -> out(alice.address(), 100 * ada),
      lockedIn -> TxOut(scriptAddress, Value.coin(50 * ada))
        .copy(datum = Datum.Hash(Blake2b.hash256.hash(datum)))
    )
    private val pp = params(4)
    private val units = ExUnits(1000, 1000000)
    // above the minimum of the encoded transaction (1 per byte and 100) and its scripts' price
    private val fee =
      BigInt(2000) + (pp.priceMem * Rational(1000) + pp.priceSteps * Rational(1000000)).ceil
    private val redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01)), units))
    private val wits = Witnesses(
      Vector.empty,
      scripts = Vector(plutus),
      datums = Vector(datum),
      redeemers = redeemers,
      redeemersRaw = Some(RedeemerIndexCases.listed(redeemers)),
      datumsRaw = Some(Bytes(Vector(0x81, 0x01).map(_.toByte)))
    )
    private def b(hash: Option[Bytes]) = body(
      "plutus",
      Vector(lockedIn),
      Vector(out(bob.address(), 50 * ada - fee)),
      fee,
      collateral = Vector(collateralIn),
      scriptDataHash = hash
    )
    def spending(isValid: Boolean): TestLedger.BuiltTx =
      val parts = PreConwayPool.partsOf[Alonzo](tx(b(None), Vector.empty, wits), Vector(alice))
      val decoded = xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
        .decode(parts, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
        .fold(e => fail(e.toString), identity)
      val ep = xyz.kd5ujc.scarab.ledger.era.PParams[Alonzo](
        xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoPParams
          .fromStored(pp)
          .fold(e => fail(e.toString), identity)
      )
      val hash = xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity
        .mkScriptIntegrity[Alonzo, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
          ep,
          decoded,
          Set(xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1)
        )(using
          xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo,
          summon,
          summon,
          xyz.kd5ujc.scarab.ledger.era.EraTx.alonzo.bodyOf.top
        )
        .map(xyz.kd5ujc.scarab.ledger.era.ScriptIntegrity.hashScriptIntegrity(_))
      tx(b(hash), Vector.empty, wits, isValid = isValid)

  test("Alonzo at version 4 evaluates the scripts against the is_valid flag") {
    val failing = env.copy(evaluator = scripted(false))
    assertEquals(
      mismatch(run(4, Locked.funds, Locked.spending(isValid = true), failing)),
      IsPhase2Valid.Phase2Valid
    )
    val counting = TestLedger.Counting(scripted(true))
    val (_, scripts) =
      run(4, Locked.funds, Locked.spending(isValid = true), env.copy(evaluator = counting))
        .fold(f => fail(f.toString), identity)
    assertEquals(scripts, 1L)
    // the one script ran, and succeeded
    assertEquals(counting.counts, (1L, 0L))
  }

  test("Alonzo at version 4 takes the collateral of a transaction that fails phase 2") {
    // admitted although flagged invalid: its one script failed (a script that passes is a tag
    // mismatch, as above)
    val counting = TestLedger.Counting(scripted(false))
    val (after, scripts) =
      run(4, Locked.funds, Locked.spending(isValid = false), env.copy(evaluator = counting))
        .fold(f => fail(f.toString), identity)
    assertEquals(scripts, 1L)
    // the one script ran, and failed
    assertEquals(counting.counts, (0L, 1L))
    assertEquals(
      mismatch(
        run(4, Locked.funds, Locked.spending(isValid = false), env.copy(evaluator = scripted(true)))
      ),
      IsPhase2Valid.Phase2Invalid
    )
    val utxo = after.utxo.utxo.utxo
    assert(!utxo.contains(Locked.collateralIn) && utxo.contains(Locked.lockedIn))
    // the collateral's 100 ada are the fees (`collAdaBalance`, no collateral return)
    assertEquals(after.utxo.fees.value, 100 * ada)
  }
