// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.Path
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.uplc.flat.ScriptDecodeError
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{Build, Coin, Conway, ConwayNewEpochState, NewEpochState}
import xyz.kd5ujc.scarab.protocol.Era

import TestLedger.*

/** Preprod transaction aee75c1c (block 4,045,972, epoch 248, protocol 10): an output carries a
  * Plutus V2 reference script whose bytes are the CBOR-wrapped flat program twice over. The
  * reference `deserialiseScript` decodes the first item and, for V1 and V2, ignores the remainder
  * (V3 raises `RemainderError`). The chain accepted the transaction, so the node must not report
  * `MalformedReferenceScripts` for it.
  */
class PreprodMalformedRefScriptSuite extends FunSuite:
  private val c = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-aee75c1c.json"))
  private val ada = BigInt(1000000)
  private val decoder = ScarabEvaluator.defaultDecoder

  private val script: Bytes =
    c.tx.body.outputs.flatMap(_.referenceScript).head.plutus.get

  private val params: ProtocolParams = TestLedger
    .params(c.protocolMajor)
    .copy(
      minFeeA = 44,
      minFeeB = 155381,
      maxTxSize = 16384,
      maxValueSize = 5000,
      coinsPerUTxOByte = 4310,
      keyDeposit = 2 * ada,
      priceMem = Rational(577, 10000),
      priceSteps = Rational(721, 10000000),
      maxTxExUnits = ExUnits(14000000, BigInt("10000000000")),
      maxBlockExUnits = ExUnits(62000000, BigInt("20000000000")),
      collateralPercentage = 150,
      maxCollateralInputs = 3,
      minFeeRefScriptCostPerByte = Rational(15),
      costModels = c.costModels
    )

  /** A Conway ledger at epoch 248 holding the outputs the transaction spends, the reserves making
    * up the rest of the supply.
    */
  private def world: NewEpochState[Conway] =
    assertEquals(NativeRules.eraOf(c.protocolMajor), Era.Conway, "a Conway transaction")
    val nes = Build.funded(Build.nes[Conway](248, params), c.spent)
    val reserves = Coin(Supply - nes.es.ls.utxo.utxo.utxo.coin)
    ConwayNewEpochState.reserves.replace(reserves)(nes)

  // preprod: the Shelley era starts at slot 86400, 1 s slots, at POSIX time 1655769600
  private def env = TxEnv(
    slot = c.slot,
    epoch = 248,
    network = 0,
    firstSlotNextEpoch = c.slot + 100,
    stabilityWindow = 129600,
    clock = Some(
      xyz.kd5ujc.scarab.ledger.PosixClock.Total(slot => (BigInt(1655769600) + slot - 86400) * 1000)
    ),
    evaluator = ScarabEvaluator.default,
    decoder = decoder
  )

  test("the script is 2156 bytes: one CBOR byte string of 1078 bytes, twice") {
    assertEquals(script.value.length, 2156)
    assertEquals(script.value.take(1078), script.value.drop(1078))
  }

  test("the reference script deserialises as Plutus V2 at protocol 10, remainder ignored") {
    assertEquals(decoder.validate(PlutusLanguage.V2, 10, script), Right(()))
    assertEquals(decoder.validate(PlutusLanguage.V1, 10, script), Right(()))
  }

  test("the same bytes are a RemainderError as Plutus V3") {
    // the second copy is the remainder
    val remainder = Bytes(script.value.drop(1078))
    val expected = ScriptProblem.Uplc(ScriptDecodeError.Remainder(remainder))
    assertEquals(
      decoder.validate(PlutusLanguage.V3, 10, script),
      Left(ScriptDecodeFailure.Malformed(expected))
    )
  }

  test("a script without the remainder is well formed for every language") {
    val single = Bytes(script.value.take(1078))
    List(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3).foreach { l =>
      assertEquals(decoder.validate(l, 10, single), Right(()), l.toString)
    }
  }

  test("a really malformed script is still rejected, with or without a remainder") {
    val item = script.value.take(1078)
    val garbage = item.take(3) ++ Vector.fill(1075)(0xff.toByte)
    List(garbage, garbage ++ garbage, item.take(500), Vector.empty[Byte], Vector(0x01.toByte))
      .foreach { b =>
        assert(
          decoder.validate(PlutusLanguage.V2, 10, Bytes(b)) match {
            case Left(ScriptDecodeFailure.Malformed(_)) => true
            case _                                      => false
          },
          b.length.toString
        )
      }
  }

  test("the Conway rules accept the transaction") {
    assert(c.tx.isValid)
    val after = ConwayTestKit
      .ledger(world, ConwayTestKit.built(c.tx), env)
      .fold(f => fail(s"refused: $f"), identity)
    assertEquals(after.es.ls.utxo.fees.value, c.tx.body.fee)
  }

  test("with the output's script as V3 bytes plus remainder the rules reject it") {
    // the same transaction with a V3 reference script of the same bytes is MalformedReferenceScripts
    val at = c.tx.body.outputs.indexWhere(_.scriptRef.isDefined)
    val out = c.tx.body.outputs(at)
    // the rules re-read the script from the output's encoding: patch the language tag 2 to 3
    val at2 = out.raw.value.indexOfSlice(Vector(0x82, 0x02, 0x59, 0x08, 0x6c).map(_.toByte))
    assert(at2 > 0)
    val raw3 = Bytes(out.raw.value.updated(at2 + 1, 3.toByte))
    val bad = c.tx.copy(body =
      c.tx.body.copy(outputs = c.tx.body.outputs.updated(at, out.copy(raw = raw3)))
    )
    // the body with the patched output, as Conway's decoder reads it
    val body = c.tx.body.raw.value
    val inBody = body.indexOfSlice(out.raw.value)
    assert(inBody > 0)
    val parts = Block.Transaction(
      Bytes(body.patch(inBody, raw3.value, raw3.size)),
      c.tx.witnesses.raw.getOrElse(fail("no original witness bytes")),
      c.tx.auxiliary,
      c.tx.isValid
    )
    // the script as the patched output carries it: its hash is that of a V3 script
    val v3 = bad.body.outputs(at).referenceScript.getOrElse(fail("no reference script"))
    // Conway's UTXOW's `validateScriptsWellFormed`
    assertEquals(
      era.EraTxChecks.wellFormed(
        era.EraTxChecks.eraAt(params.protocolMajor.toInt),
        era.EraTxChecks.Read.Parts(parts),
        params,
        TestLedger.env.decoder,
        c.spent ++ c.references
      ),
      Some(
        Right(
          Vector(
            era.rules.BabbageUtxowPredFailure.MalformedReferenceScripts[Conway](
              cats.data.NonEmptySet.fromSetUnsafe(scala.collection.immutable.SortedSet(v3.hash))
            )
          )
        )
      )
    )
  }
