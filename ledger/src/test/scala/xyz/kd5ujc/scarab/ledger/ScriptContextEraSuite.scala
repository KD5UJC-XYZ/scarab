// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.data.NonEmptyList
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraPParams,
  AlonzoEraScript,
  AlonzoEraTx,
  AlonzoEraUTxO,
  AlonzoPlutusEvaluate,
  AlonzoScriptsNeeded,
  BabbageContextError,
  CollectError,
  EraPlutusContext,
  PParams,
  PlutusEvaluation,
  PreConwayPool,
  ScriptResult,
  ScriptVerdictUnavailable,
  ScriptsNeeded,
  StoredTxOut,
  Tx as EraTx,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway, EraTag}
import xyz.kd5ujc.scarab.plutus.*

/** Each era's collection of the scripts a transaction runs with their contexts
  * (`collectPlutusScriptsWithContext`, `Alonzo/Plutus/Evaluate.hs:83-118`, cardano-ledger f649f975)
  * and their evaluation (`evalPlutusScripts`) pass the era to each script's context, on chains
  * whose epoch-triggered hard fork kept the previous protocol version: each era is put here at a
  * version it does not usually run at. The evaluator receives what the collection built and checks
  * it, independently of CEK costs. A body that repeats a certificate is no Conway body: its decoder
  * refuses it (`CertificateRedeemerIndexSuite`).
  */
class ScriptContextEraSuite extends FunSuite:
  private val script = Script.plutus(
    ScriptKind.PlutusV1,
    UplcScripts.compile("(program 1.0.0 (con integer 1))")
  )
  private val key = TestLedger.key()
  private val input = TestLedger.txIn(40)
  private val reference = TestLedger.txIn(41)
  private val plain = TestLedger.out(key.address(), 2000000)
  private val bootstrap = xyz.kd5ujc.scarab.ledger.byron.ByronAddress.make(
    xyz.kd5ujc.scarab.ledger.byron.ByronAddress.VerKey,
    Bytes(Vector.fill(64)(7.toByte)),
    None
  )
  private val byron = TxOut(
    Address.decode(bootstrap).fold(e => fail(e.toString), identity),
    Value.coin(2000000)
  )
  private val redeemer = Redeemer(1, 0, Bytes(Vector(1.toByte)), ExUnits(10, 10))
  private val passing = TestLedger.scripted(succeeds = true)

  /** The transaction spending `input` and minting with the script (or certifying with it, when it
    * has certificates), with the script and `redeemers` among its witnesses.
    */
  private def tx(
      outputs: Vector[TxOut] = Vector(plain),
      refs: Vector[TxIn] = Vector.empty,
      ttl: Option[BigInt] = None,
      certs: Vector[TestLedger.Cert] = Vector.empty,
      redeemers: Vector[Redeemer] = Vector(redeemer)
  ): TestLedger.BuiltTx =
    val body = TestLedger.body(
      "context-era",
      Vector(input),
      outputs,
      1,
      referenceInputs = refs,
      ttl = ttl,
      certificates = certs,
      mint = if certs.isEmpty then Map(script.hash -> Map(Bytes.empty -> BigInt(1))) else Map.empty
    )
    TestLedger.tx(
      body,
      Vector.empty,
      TestLedger.Witnesses.empty.copy(scripts = Vector(script), redeemers = redeemers)
    )

  /** The era's collection of `transaction` 's scripts, read by its decoder, from the UTxO of
    * `input` and `reference` under the parameters of version `pv`, then their evaluation by
    * `evaluator`: the collection's failures, or what the evaluation gave.
    */
  private def run[E <: EraTag](
      read: TestLedger.BuiltTx => EraTx[TxLevel.Top, E],
      eraParams: ProtocolParams => PParams[E],
      pv: Int,
      transaction: TestLedger.BuiltTx,
      evaluator: ScriptEvaluator[cats.Id] = passing
  )(using
      AlonzoEraPParams[E],
      AlonzoEraTx[E],
      AlonzoEraUTxO[E],
      AlonzoEraScript[E],
      EraPlutusContext[E],
      ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E],
      StoredTxOut[E]
  ): Either[NonEmptyList[CollectError[E]], ScriptResult] =
    val utxo = UTxOs
      .fromStored[E](Map(input -> plain, reference -> plain))
      .fold(e => fail(s"$e"), identity)
    AlonzoPlutusEvaluate
      .collectPlutusScriptsWithContext[E](
        slot => Right(slot * 1000),
        eraParams(TestLedger.params(pv)),
        read(transaction),
        utxo
      )
      .map { scripts =>
        given ScriptEvaluator[[A] =>> Either[ScriptVerdictUnavailable, A]] =
          request => Right(evaluator.evaluate(request))
        PlutusEvaluation
          .evalPlutusScripts[[A] =>> Either[ScriptVerdictUnavailable, A]](scripts)
          .fold(e => fail(s"no verdict: $e"), identity)
      }

  private def conway(
      pv: Int,
      transaction: TestLedger.BuiltTx,
      evaluator: ScriptEvaluator[cats.Id] = passing
  ) =
    run[Conway](
      ConwayTestKit.encode(_, Vector.empty).typed,
      pp =>
        PParams[Conway](era.conway.ConwayPParams.fromStored(pp).fold(e => fail(s"$e"), identity)),
      pv,
      transaction,
      evaluator
    )

  private def babbage(
      pv: Int,
      transaction: TestLedger.BuiltTx,
      evaluator: ScriptEvaluator[cats.Id] = passing
  ) =
    val o = summon[PreConwayPool.Of[Babbage]]
    run[Babbage](
      t => o.decode(PreConwayPool.parts(t, Vector.empty)).fold(e => fail(s"$e"), identity),
      pp => o.params(pp).fold(e => fail(s"$e"), identity),
      pv,
      transaction,
      evaluator
    )

  private def alonzo(pv: Int, transaction: TestLedger.BuiltTx) =
    val o = summon[PreConwayPool.Of[Alonzo]]
    run[Alonzo](
      t =>
        o.decode(PreConwayPool.parts(t, Vector.empty, legacyOutputs = true))
          .fold(e => fail(s"$e"), identity),
      pp => o.params(pp).fold(e => fail(s"$e"), identity),
      pv,
      transaction
    )

  /** The number of scripts that passed, none failing. */
  private def passed[E <: EraTag](r: Either[NonEmptyList[CollectError[E]], ScriptResult]) =
    r match
      case Right(ScriptResult.Passes(ps)) => ps.size
      case other                          => fail(s"expected every script to pass: $other")

  test("Conway at version 8 collects V1 reference inputs (Conway/TxInfo.hs:410-411)") {
    assertEquals(passed(conway(8, tx(refs = Vector(reference)))), 1)
  }

  test("Conway at version 8 ignores a V1 output's reference script (Conway/TxInfo.hs:315-320)") {
    assertEquals(passed(conway(8, tx(outputs = Vector(plain.copy(scriptRef = Some(script)))))), 1)
  }

  test("Babbage at version 6 refuses a bootstrap output (Babbage/TxInfo.hs:125)") {
    assertEquals(
      babbage(6, tx(outputs = Vector(byron, plain))),
      Left(
        NonEmptyList.one(
          CollectError.BadTranslation[Babbage](
            BabbageContextError.ByronTxOutInContext[Babbage](TxOutSource.TxOutFromOutput(0))
          )
        )
      )
    )
  }

  test("Alonzo at version 7 drops bootstrap outputs (Alonzo/Plutus/TxInfo.hs:148-149)") {
    assertEquals(passed(alonzo(7, tx(outputs = Vector(byron, plain)))), 1)
  }

  /** An evaluator that checks the protocol version given to it and the closure of the V1 context's
    * upper bound, and passes the script.
    */
  private def upperBound(inclusive: Boolean, pv: Int): ScriptEvaluator[cats.Id] = request =>
    assertEquals(request.protocolMajor, pv)
    val interval = request.args.last match
      case PlutusData.Constr(_, Vector(PlutusData.Constr(_, fields), _)) => fields(6)
      case other => fail(s"not a V1 context: $other")
    val upper = interval match
      case PlutusData.Constr(_, Vector(_, PlutusData.Constr(_, Vector(_, closed)))) => closed
      case other => fail(s"not an interval: $other")
    assertEquals(upper, PlutusData.bool(inclusive))
    EvalResult.Success(ExUnits(1, 1), Vector.empty)

  test("Conway at version 8 has an exclusive open-lower upper bound (Conway/TxInfo.hs:798-803)") {
    assertEquals(passed(conway(8, tx(ttl = Some(1200)), upperBound(false, 8))), 1)
  }

  test(
    "Babbage at version 9 keeps its inclusive open-lower upper bound (Alonzo/Plutus/TxInfo.hs:260-263)"
  ) {
    assertEquals(passed(babbage(9, tx(ttl = Some(1200)), upperBound(true, 9))), 1)
  }

  private val cert = TestLedger.Cert.Unregister(Credential.Script(script.hash), None)
  private val certRedeemer = redeemer.copy(tag = 2)

  test(
    "Babbage at version 9 reuses a duplicate certificate's first pointer (Alonzo/UTxO.hs:341-357)"
  ) {
    // both certificates are purposes at index 0, run on the one redeemer
    assertEquals(
      passed(babbage(9, tx(certs = Vector(cert, cert), redeemers = Vector(certRedeemer)))),
      2
    )
  }
