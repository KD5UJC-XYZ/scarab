// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.Path
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.era.{
  EraScript,
  EraTxBody,
  PParams,
  PreConwayPool,
  ScriptIntegrity,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Independent, funded script spends of Babbage's test transactions, with their state and a Babbage
  * header, for the suites of the scripts made ahead of the rules and of the node's tools. The flat
  * body these were a block of (`EraBlock.Body`) was deleted (#85); the era runs' blocks of scripts
  * are `ConwayScriptedBlocks`.
  */
object PreparedBlockFixture:
  private val recorded = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-2edd684f.json"))
  val script: Script = recorded.conwayTx.wits.scripts.values
    .flatMap(EraScript.conway.toPlutusScript)
    .headOption
    .map(p => Script.plutus(p.kind, p.binary))
    .orElse(
      (recorded.spent.values ++ recorded.references.values)
        .flatMap(_.referenceScript)
        .find(_.kind.isPlutus)
    )
    .getOrElse(sys.error("fixture script absent"))
  private val owner = TestLedger.key()
  private val address = Address
    .decode(Bytes(Vector(0x70.toByte)) ++ script.hash)
    .fold(e => sys.error(e.toString), identity)
  private val scriptOutput = TestLedger
    .out(address, 10000000)
    .copy(datum = Datum.Inline(Bytes(Vector(0))))
  val params = recorded.params.copy(
    protocolMajor = 8,
    minFeeA = 0,
    minFeeB = 0,
    coinsPerUTxOByte = 0,
    priceMem = Rational.zero,
    priceSteps = Rational.zero
  )
  private val babbagePp = PParams[Babbage](
    BabbagePParams.fromStored(params).fold(e => sys.error(e.toString), identity)
  )
  private val scriptLang = script.kind match
    case ScriptKind.PlutusV1 => xyz.kd5ujc.scarab.plutus.PlutusLanguage.V1
    case ScriptKind.PlutusV2 => xyz.kd5ujc.scarab.plutus.PlutusLanguage.V2
    case ScriptKind.PlutusV3 => xyz.kd5ujc.scarab.plutus.PlutusLanguage.V3
    case other               => sys.error(s"not a Plutus script: $other")

  private def integrityHash(tx: TestLedger.BuiltTx): Option[Bytes] =
    val parts = PreConwayPool.parts(tx, Vector.empty, legacyOutputs = false)
    val decoded =
      BabbageTx.decode(parts, StateLayout.Node11_1).fold(e => sys.error(e.toString), identity)
    given EraTxBody.babbage.Level[TxLevel.Top] = EraTxBody.babbage.top
    ScriptIntegrity
      .mkScriptIntegrity[Babbage, TxLevel.Top](babbagePp, decoded, Set(scriptLang))
      .map(ScriptIntegrity.hashScriptIntegrity(_))

  val txs: Vector[TestLedger.BuiltTx] = Vector.tabulate(3) { i =>
    val witnesses = TestLedger.Witnesses.empty.copy(
      scripts = Vector(script),
      redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0)), ExUnits(10000, 10000000)))
    )
    val b = TestLedger.body(
      s"prepared-$i",
      Vector(TestLedger.txIn(i * 2)),
      Vector(TestLedger.out(owner.address(), 9000000)),
      1000000,
      collateral = Vector(TestLedger.txIn(i * 2 + 1))
    )
    val unsigned = TestLedger.tx(b, Vector.empty, witnesses)
    TestLedger.tx(b.copy(scriptDataHash = integrityHash(unsigned)), Vector(owner), witnesses)
  }
  private def resign(tx: TestLedger.BuiltTx): TestLedger.BuiltTx =
    val b = tx.body.copy(scriptDataHash = integrityHash(tx))
    TestLedger.tx(
      b,
      Vector(owner),
      tx.witnesses.copy(vkeys = Vector.empty),
      tx.isValid
    )

  /** [[txs]] with a validity interval ending at slot 5,000 (the block is at 1,000), so that their
    * contexts read the clock.
    */
  val bounded: Vector[TestLedger.BuiltTx] =
    txs.map(tx => resign(tx.copy(body = tx.body.copy(ttl = Some(5000)))))

  private val utxo = Utxo.empty ++ txs.flatMap(tx =>
    tx.body.inputs.map(_ -> scriptOutput) ++
      tx.body.collateral.map(_ -> TestLedger.out(owner.address(), 10000000))
  )

  /** The fixture's Babbage state, its parameters `pp`. */
  private def babbageState(pp: ProtocolParams): NewEpochState[Babbage] =
    val initial = NewEpochState.empty[Babbage](EpochNo.fromBigInt(5).toOption.get, pp)
    initial.copy[Babbage](es =
      initial.es.copy[Babbage](ls =
        initial.es.ls
          .copy[Babbage](utxo = initial.es.ls.utxo.copy[Babbage](utxo = UtxoTables(utxo)))
      )
    )
  val state: NewEpochState[Babbage] = babbageState(params)
  private val empty = Bytes.empty
  val header = Header.Shelley(
    Era.Conway,
    empty,
    empty,
    empty,
    1,
    1000,
    None,
    owner.vkey,
    empty,
    HeaderVrf.Praos(VrfCert(empty, empty)),
    100,
    empty,
    Header.OpCert(empty, 0, 0, empty),
    (10, 0),
    empty
  )

  /** A Babbage block's header, of the fixture's version. */
  val babbageHeader: Header.Shelley = header.copy(era = Era.Babbage, protocolVersion = (8, 0))
