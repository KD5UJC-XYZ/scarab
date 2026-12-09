// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BootstrapWitness,
  ProtocolParams,
  ScriptKind,
  TestLedger,
  TxEnv
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoPParams, AlonzoTx}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTestKit, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  LedgerMempoolEra,
  LedgerMempoolRun,
  LedgerValidatedTx,
  ShelleyLedgerPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, Globals}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyPParams, ShelleyTx}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  ChainAccountState,
  EraTag,
  LedgerState,
  Mary,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  TxIx
}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** A transaction of an era from Shelley to Babbage put to the era's LEDGER as the node's pool
  * judges a submitted one (`LedgerMempoolRun.applyTxWithValidation`, every check; `applyTx`,
  * `Shelley/API/Mempool.hs:406-413`, cardano-ledger f649f975): read by the era's decoder from its
  * parts, from a chain's ledger state, under a test environment. A transaction the flat test
  * vocabulary builds ([[TestLedger.body]], whose body bytes are a name) is given its parts first
  * ([[parts]]): its body encoded, signed by its signers under that body's id.
  */
object PreConwayPool:
  /** What the pool's run takes of an era: its witness, its decoder of a transaction's parts at the
    * 11.1 build's layout, its parameters' form, and the number of Plutus scripts an admission's
    * annotation collected with their contexts (each run once at admission; none before Alonzo), and
    * whether its outputs take the array form of the eras before Babbage.
    */
  final class Of[E <: EraTag](
      val era: LedgerMempoolEra[E],
      val decode: Block.Transaction => Either[?, Tx[TxLevel.Top, E]],
      val params: ProtocolParams => Either[?, PParams[E]],
      val collected: LedgerValidatedTx[E] => Long,
      val legacyOutputs: Boolean
  )

  given shelley: Of[Shelley] = Of[Shelley](
    LedgerMempoolEra.SShelley,
    ShelleyTx.decode(_, StateLayout.Node11_1),
    p => ShelleyPParams.fromStored(p).map(PParams[Shelley](_)),
    _ => 0L,
    true
  )

  given allegra: Of[Allegra] = Of[Allegra](
    LedgerMempoolEra.SAllegra,
    AllegraTx.decode(_, StateLayout.Node11_1),
    p => ShelleyPParams.fromStored(p).map(PParams[Allegra](_)),
    _ => 0L,
    true
  )

  given mary: Of[Mary] = Of[Mary](
    LedgerMempoolEra.SMary,
    MaryTx.decode(_, StateLayout.Node11_1),
    p => ShelleyPParams.fromStored(p).map(PParams[Mary](_)),
    _ => 0L,
    true
  )

  given alonzo: Of[Alonzo] = Of[Alonzo](
    LedgerMempoolEra.SAlonzo,
    AlonzoTx.decode(_, StateLayout.Node11_1),
    p => AlonzoPParams.fromStored(p).map(PParams[Alonzo](_)),
    _.stAnnTx.asatPlutusScriptsWithContext.fold(_ => 0L, _.size.toLong),
    true
  )

  given babbage: Of[Babbage] = Of[Babbage](
    LedgerMempoolEra.SBabbage,
    BabbageTx.decode(_, StateLayout.Node11_1),
    p => BabbagePParams.fromStored(p).map(PParams[Babbage](_)),
    _.stAnnTx.asatPlutusScriptsWithContext.fold(_ => 0L, _.size.toLong),
    false
  )

  /** The rules' globals under `ctx`: the test ledger's, at the network and update quorum of `ctx`.
    */
  def globalsOf(ctx: TxEnv): Globals =
    TestLedger.globals.copy(ledger =
      TestLedger.globals.ledger.copy(
        network = Network.of(BigInt(ctx.network)).getOrElse(fail(s"network ${ctx.network}")),
        updateQuorum = ctx.updateQuorum,
        referenceBuild = ctx.referenceBuild
      )
    )

  /** What the era's LEDGER is judged with under `ctx`: the rules' globals, the network, its
    * evaluator, verifiers and decoder, the system start its clock gives at slot 0, and one era with
    * no end over the test geometry ([[ConwayTestKit.contextOf]]). A bounded clock's horizon is not
    * kept, as the node's pool keeps a forecast's (`EarlierPool`): a test of the horizon judges by
    * the pool itself (`PastHorizonReferenceSuite`). The rules' globals and that era's geometry are
    * `globals` where given, a chain's own, rather than the test ledger's.
    */
  def judging(ctx: TxEnv, globals: Option[Globals] = None): LedgerMempoolRun.Judging =
    val context = ConwayTestKit.contextOf(ctx)
    LedgerMempoolRun.Judging(
      globals.getOrElse(globalsOf(ctx)),
      context.netId,
      context.systemStart,
      globals.fold(context.epochInfo)(ConwayTestKit.epochInfo),
      ctx.evaluator,
      ctx.verdicts,
      ctx.decoder
    )

  /** The pool's verdict on the transaction of `parts` in the chain `nes` under `pp` and `ctx`, at
    * the slot of `ctx`: its failures in the reference's order, or the ledger state after it with
    * what it was validated with. A defect, or parts the era's decoder refuses, fails the test. The
    * transaction's index is the pool's, the least (`mkMempoolEnv`), unless `txIx` names the one a
    * block would give it, which the pointers of its registrations hold.
    */
  def judge[E <: EraTag](
      nes: NewEpochState[E],
      pp: ProtocolParams,
      parts: Block.Transaction,
      ctx: TxEnv = TestLedger.env,
      txIx: TxIx = TxIx.minBound,
      globals: Option[Globals] = None
  )(using
      o: Of[E]
  ): Either[Vector[ShelleyLedgerPredFailure[E]], (LedgerState[E], LedgerValidatedTx[E])] =
    judgeIn[E](nes.es.ls, nes.es.chainAccount, pp, parts, ctx, txIx, globals)

  /** [[judge]] from the ledger state `state`, the treasury and reserves `account`. */
  def judgeIn[E <: EraTag](
      state: LedgerState[E],
      account: ChainAccountState,
      pp: ProtocolParams,
      parts: Block.Transaction,
      ctx: TxEnv = TestLedger.env,
      txIx: TxIx = TxIx.minBound,
      globals: Option[Globals] = None
  )(using
      o: Of[E]
  ): Either[Vector[ShelleyLedgerPredFailure[E]], (LedgerState[E], LedgerValidatedTx[E])] =
    val tx = o.decode(parts).fold(e => fail(s"the era's decoder: $e"), identity)
    val params = o.params(pp).fold(e => fail(s"parameters: $e"), identity)
    val run = o.era.run
    run.applyTxWithValidation(
      judging(ctx, globals),
      run.mkMempoolEnv(ctx.slot, params, account).copy(ledgerIx = txIx),
      state,
      tx,
      TxEnv.Validation.All
    ) match
      case Left(defect)           => fail(s"the era LEDGER: $defect")
      case Right(Left(refused))   => Left(refused.failures.toChain.toVector)
      case Right(Right(admitted)) => Right(admitted)

  /** The era LEDGER as the pool judges it ([[judge]]) on the flat test body `body` signed by
    * `signers`, with the scripts, datums and redeemers of `witnesses` and the bootstrap witnesses
    * `bootstrap` makes of the encoded body's id, from the chain `nes` under the parameters in force
    * in it: its failures in the reference's order, or the chain after it.
    */
  def ledger[E <: EraTag](
      nes: NewEpochState[E],
      body: TestLedger.Body,
      signers: Vector[TestLedger.Key],
      witnesses: TestLedger.Witnesses = TestLedger.Witnesses.empty,
      isValid: Boolean = true,
      ctx: TxEnv = TestLedger.env,
      bootstrap: Bytes => Vector[BootstrapWitness] = _ => Vector.empty,
      txIx: TxIx = TxIx.minBound,
      globals: Option[Globals] = None
  )(using
      o: Of[E],
      era: ShelleyBasedEra[E]
  ): Either[Vector[ShelleyLedgerPredFailure[E]], NewEpochState[E]] =
    val tx = TestLedger.BuiltTx(body, witnesses, 100, isValid, None)
    judge[E](
      nes,
      EraLedger.curPParams(nes.es.ls.utxo.gov),
      parts(tx, signers, o.legacyOutputs, bootstrap),
      ctx,
      txIx,
      globals
    ).map((ls, _) => nes.copy(es = nes.es.copy(ls = ls)))

  /** The id of the test body `body` as the era `E` reads it: the hash of its encoding. */
  def idOf[E <: EraTag](body: TestLedger.Body)(using o: Of[E]): Bytes =
    Blake2b.hash256.hash(BabbageTestKit.body(body, legacy = o.legacyOutputs))

  /** [[parts]] in the output form of the era `E`. */
  def partsOf[E <: EraTag](tx: TestLedger.BuiltTx, signers: Vector[TestLedger.Key])(using
      o: Of[E]
  ): Block.Transaction = parts(tx, signers, o.legacyOutputs)

  /** The parts of the test transaction `tx`: its body encoded ([[BabbageTestKit.body]]), the key
    * witnesses of `signers` over that body's id in place of its own, the bootstrap witnesses
    * `bootstrap` makes of that id in place of its own, and its scripts, datums and redeemers. Its
    * native scripts must keep their encoding. A field these eras' forms cannot carry (a Plutus V3
    * or V4 script, votes, proposals, a donation or the treasury's amount) fails the test, rather
    * than leaving a different transaction for the decoder.
    */
  def parts(
      tx: TestLedger.BuiltTx,
      signers: Vector[TestLedger.Key],
      legacyOutputs: Boolean = false,
      bootstrap: Bytes => Vector[BootstrapWitness] = _ => Vector.empty
  ): Block.Transaction =
    val body = BabbageTestKit.body(tx.body, legacy = legacyOutputs)
    val id = Blake2b.hash256.hash(body)
    val w = tx.witnesses
    if w.bootstrap.nonEmpty then fail("a bootstrap witness is made of the encoded body's id here")
    val carried = Set(ScriptKind.Native, ScriptKind.PlutusV1, ScriptKind.PlutusV2)
    w.scripts
      .find(s => !carried.contains(s.kind))
      .foreach(s => fail(s"a ${s.kind} script has no form before Conway"))
    val b = tx.body
    if b.votes.nonEmpty || b.proposals.nonEmpty || b.donation != 0 ||
      b.currentTreasury.nonEmpty
    then fail("a governance field has no form before Conway")
    def plutus(kind: ScriptKind) =
      w.scripts.filter(_.kind == kind).map(_.plutus.getOrElse(fail(s"a $kind script's bytes")))
    val wits = BabbageTestKit.witnessSet(
      signers.map(_.witness(id)),
      native = w.scripts
        .filter(_.kind == ScriptKind.Native)
        .map(_.encoding.getOrElse(fail("a native script's encoding"))),
      datums = w.datums,
      redeemers = w.redeemers,
      plutusV1 = plutus(ScriptKind.PlutusV1),
      plutusV2 = plutus(ScriptKind.PlutusV2),
      bootstrap = bootstrap(id)
    )
    Block.Transaction(body, wits, tx.auxiliary, tx.isValid)
