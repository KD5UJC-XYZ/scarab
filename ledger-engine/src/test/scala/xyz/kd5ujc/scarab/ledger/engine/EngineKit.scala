// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Datum,
  Horizon,
  Redeemer,
  Script,
  ScriptKind,
  TestLedger,
  TxEnvelope,
  TxIn,
  TxOut,
  Value
}
import xyz.kd5ujc.scarab.ledger.TestLedger.{Key, key, txIn}
import xyz.kd5ujc.scarab.ledger.era.{EraTx, PParams, ScriptIntegrity, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTestKit}
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  Build,
  Conway,
  EraTag,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo
}
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.plutus.{
  ExUnits,
  PlutusBackend,
  PlutusLanguage,
  ScriptDecoder,
  ScriptEvaluator
}

/** Sessions over the rule tests' ledger ([[TestLedger.globals]]: epochs of 100 slots of a second,
  * from slot 0), and the transactions the engine's suites put to them.
  */
object EngineKit:
  def ok[A](r: Either[Any, A]): A = r.fold(e => fail(s"$e"), identity)

  def slotNo(slot: BigInt): SlotNo = ok(SlotNo.fromBigInt(slot))

  /** One era from slot 0 without an end. */
  val history: Horizon = ConwayTestKit.epochInfo(TestLedger.globals)

  val context: LedgerContext = LedgerContext.of(TestLedger.globals, history)

  /** [[context]] under the Leios build, whose layout the history has. */
  val leios: LedgerContext = LedgerContext.of(
    TestLedger.globals
      .copy(ledger = TestLedger.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios)),
    history.copy(layout = StateLayout.Leios)
  )

  /** A context with parts of another, among them a backend that no caller outside the package
    * gives.
    */
  extension (c: LedgerContext)
    def copy(
        globals: Globals = c.globals,
        history: Horizon = c.history,
        backend: PlutusBackend = c.backend
    ): LedgerContext = LedgerContext(globals, history, c.verdicts, backend)

  /** A backend whose evaluator is `evaluator` and which takes any bytes for a script. */
  def backend(evaluator: ScriptEvaluator[cats.Id]): PlutusBackend =
    PlutusBackend(evaluator, ScriptDecoder.lenient, evaluator)

  val Slot: BigInt = 1000
  val Epoch: Long = 10

  /** The empty chain at [[Slot]] with the parameters of protocol version `major`, holding `funds`.
    */
  def state[E <: EraTag](major: Int, funds: Map[TxIn, TxOut])(using
      ShelleyBasedEra[E]
  ): NewEpochState[E] =
    Build.funded(Build.nes[E](Epoch, TestLedger.params(major)), funds)

  def session[E <: EraTag](
      era: EngineEra[E],
      state: NewEpochState[E],
      context: LedgerContext = context
  ): Session = ok(Session.at(era, state, slotNo(Slot), context))

  val ada: BigInt = 1000000

  /** A Conway transaction that spends an output a Plutus V2 script locks, refers to another and
    * offers a third as collateral, with a return: every input is used once.
    */
  final class ScriptCase(
      lockedDatum: Bytes = Bytes(Vector(0x01)),
      ttl: Option[BigInt] = None,
      referenceScript: Option[Script] = None
  ):
    val alice: Key = key(1)
    private val pp = TestLedger.params(9)
    private val plutus = Script.plutus(ScriptKind.PlutusV2, Bytes(Vector.fill(10)(7)))
    private val lockedBy = ok(Address.decode(Bytes(0x70.toByte +: plutus.hash.value)))
    val lockedIn: TxIn = txIn(1)
    val collateralIn: TxIn = txIn(2)
    val referenceIn: TxIn = txIn(3)
    val returned: TxOut = TestLedger.out(alice.address(), 90 * ada)

    private val outputs = Map(
      lockedIn -> TxOut(lockedBy, Value.coin(50 * ada)).copy(datum = Datum.Inline(lockedDatum)),
      collateralIn -> TestLedger.out(alice.address(), 100 * ada),
      referenceIn -> TestLedger.out(alice.address(), 20 * ada).copy(scriptRef = referenceScript)
    )
    val before: NewEpochState[Conway] = state[Conway](
      9,
      outputs.view.mapValues(ConwayTestKit.stored).toMap
    )

    private val units = ExUnits(1000, 1000000)
    private val witnesses = TestLedger.Witnesses(
      scripts = Vector(plutus),
      redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01)), units))
    )
    private val fee = BigInt(1000) + (pp.priceMem * Rational(1000) +
      pp.priceSteps * Rational(1000000)).ceil
    private def body(hash: Option[Bytes]) = TestLedger.body(
      "script",
      Vector(lockedIn),
      Vector(TestLedger.out(alice.address(), 50 * ada - fee)),
      fee,
      ttl = ttl,
      collateral = Vector(collateralIn),
      collateralReturn = Some(returned),
      referenceInputs = Vector(referenceIn),
      scriptDataHash = hash
    )
    private def built(hash: Option[Bytes], isValid: Boolean) =
      ConwayTestKit.encode(
        TestLedger.tx(body(hash), Vector.empty, witnesses, isValid),
        Vector(alice)
      )
    // over the parameters, the redeemers and the datums: the body is not part of it
    private val hash = ScriptIntegrity
      .mkScriptIntegrity[Conway, TxLevel.Top](
        PParams[Conway](ok(ConwayPParams.fromStored(pp))),
        built(None, isValid = true).typed,
        Set(PlutusLanguage.V2)
      )(using EraTx.conway, summon, summon, EraTx.conway.bodyOf.top)
      .map(ScriptIntegrity.hashScriptIntegrity(_))

    /** The transaction's bytes, and the output its collateral return makes. */
    def transaction(isValid: Boolean): (Bytes, TxIn) =
      val tx = built(hash, isValid)
      TxEnvelope.envelope(tx.parts) -> TxIn(tx.id, 1)
