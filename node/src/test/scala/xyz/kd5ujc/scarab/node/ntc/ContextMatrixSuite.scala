// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.ledger.testByteStrings
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.util.chaining.*
import xyz.kd5ujc.scarab.codec.{Cbor, Value}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.{AlonzoPlutusEvaluate, PParams, PlutusWithContext, UTxOs}
import xyz.kd5ujc.scarab.ledger.era.alonzo.{AlonzoPParams, AlonzoTx}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTx, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoUtxosPredFailure, ConwayUtxosPredFailure}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway}
import xyz.kd5ujc.scarab.plutus.ScarabEvaluator
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Independent Haskell era-specific API evidence. API derivations are not signed admissions. A
  * refused collection's bytes are written by the era's encoder from its era collection
  * (`collectPlutusScriptsWithContext`, `Alonzo/Plutus/Evaluate.hs:83-118`, cardano-ledger
  * f649f975), on the same outputs, parameters and clock: Alonzo's and Babbage's by
  * [[LedgerFailureCbor]] and Conway's by [[ConwayFailureCbor]].
  */
class ContextMatrixSuite extends FunSuite:
  import ContextReferenceCases.{field, hex}
  private val rows = parse(
    Files.readString(Path.of("fixtures/reference/context-matrix/matrix.json"))
  ).fold(error => fail(error.message), identity).asArray.getOrElse(fail("not an array"))

  test("the matrix's rows by era and outcome: every refused one reaches the byte comparison") {
    val counts = rows
      .groupBy(row =>
        (field[String](row, "era"), field[Boolean](field[Json](row, "oracle"), "collected"))
      )
      .view
      .mapValues(_.size)
      .toMap
    assertEquals(
      counts,
      Map(
        ("Alonzo", true) -> 20,
        ("Babbage", true) -> 34,
        ("Babbage", false) -> 20,
        ("Conway", true) -> 120,
        ("Conway", false) -> 115
      )
    )
  }

  rows.foreach { row =>
    val name = field[String](row, "name")
    test(s"$name: pinned Haskell collection, complete argument bytes, order and outcomes") {
      val era = field[String](row, "era") match
        case "Alonzo"  => Era.Alonzo
        case "Babbage" => Era.Babbage
        case "Conway"  => Era.Conway
        case other     => fail(s"unsupported era: $other")
      val parts = Cbor
        .decode(hex(field[String](row, "transaction")))
        .fold(error => fail(error.toString), identity)
        .value match
        case Value.Arr(Vector(body, witnesses, flag, auxiliary)) =>
          val valid = flag.value match
            case Value.Bool(value) => value
            case _                 => fail("not a validity flag")
          Block.Transaction(
            body.original,
            witnesses.original,
            Option.unless(auxiliary.value == Value.Null)(auxiliary.original),
            valid
          )
        case _ => fail("not a complete transaction")
      val known = field[Vector[Json]](row, "utxo").map { entry =>
        val input = Cbor
          .decode(hex(field[String](entry, "input")))
          .fold(error => fail(error.toString), identity)
          .pipe(TxIn.decode)
          .fold(error => fail(error.toString), identity)
        input -> TxOut
          .fromBytes(hex(field[String](entry, "output")))
          .fold(error => fail(error.toString), identity)
      }.toMap
      val major = field[Int](row, "protocolMajor")
      val models = field[Map[String, Vector[String]]](row, "costModels")
        .map((language, values) => language.toInt -> values.map(BigInt(_)))
      val params = TestLedger.params(major).copy(costModels = models)
      val start = BigInt(field[Int](row, "systemStartSeconds")) * 1000
      val length = BigInt(field[Int](row, "slotLengthMilliseconds"))
      val clock: BigInt => Either[TranslationError, BigInt] = slot => Right(start + slot * length)
      val expected = field[Json](row, "oracle")
      val collected = field[Boolean](expected, "collected")
      era match
        case Era.Alonzo =>
          val pp =
            PParams[Alonzo](
              AlonzoPParams.fromStored(params).fold(e => fail(s"$name: $e"), identity)
            )
          val utxo = UTxOs.fromStored[Alonzo](known).fold(e => fail(s"$name: $e"), identity)
          val eraTx =
            AlonzoTx.decode(parts, StateLayout.Node11_1).fold(e => fail(s"$name: $e"), identity)
          val actual =
            AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Alonzo](clock, pp, eraTx, utxo)
          assertEquals(actual.isRight, collected)
          actual match
            case Left(eraErrors) =>
              val reference = CborOut.build(w =>
                w.array(2).uint(1).raw(hex(field[String](expected, "collectErrorsCbor")))
              )
              val encoded = LedgerFailureCbor
                .utxosAlonzo(AlonzoUtxosPredFailure.CollectErrors[Alonzo](eraErrors))
                .fold(e => fail(s"$name: $e"), identity)
              assertEquals(encoded, reference)
            case Right(pwcs) =>
              val expectedRequests = field[Vector[Json]](expected, "scripts")
              assertEquals(pwcs.size, expectedRequests.size)
              pwcs.zip(expectedRequests).foreach { case (pwc, reference) =>
                val request = PlutusWithContext.evalRequest(pwc)
                assertEquals(
                  PlutusFailureCbor.context(request),
                  hex(field[String](reference, "contextCbor"))
                )
                val result = ScarabEvaluator.default.evaluate(request)
                assertEquals(result.isSuccess, field[Boolean](reference, "success"))
                if result.isSuccess then
                  val used = field[Json](reference, "used")
                  assertEquals(result.spent.mem, field[BigInt](used, "mem"))
                  assertEquals(result.spent.steps, field[BigInt](used, "steps"))
                else assertEquals(field[Json](reference, "used"), Json.Null)
              }
        case Era.Babbage =>
          val pp = PParams[Babbage](
            BabbagePParams.fromStored(params).fold(e => fail(s"$name: $e"), identity)
          )
          val utxo = UTxOs.fromStored[Babbage](known).fold(e => fail(s"$name: $e"), identity)
          val eraTx =
            BabbageTx.decode(parts, StateLayout.Node11_1).fold(e => fail(s"$name: $e"), identity)
          val actual =
            AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Babbage](clock, pp, eraTx, utxo)
          assertEquals(actual.isRight, collected)
          actual match
            case Left(eraErrors) =>
              val reference = CborOut.build(w =>
                w.array(2).uint(1).raw(hex(field[String](expected, "collectErrorsCbor")))
              )
              val encoded = LedgerFailureCbor
                .utxosBabbage(AlonzoUtxosPredFailure.CollectErrors[Babbage](eraErrors))
                .fold(e => fail(s"$name: $e"), identity)
              assertEquals(encoded, reference)
            case Right(pwcs) =>
              val expectedRequests = field[Vector[Json]](expected, "scripts")
              assertEquals(pwcs.size, expectedRequests.size)
              pwcs.zip(expectedRequests).foreach { case (pwc, reference) =>
                val request = PlutusWithContext.evalRequest(pwc)
                assertEquals(
                  PlutusFailureCbor.context(request),
                  hex(field[String](reference, "contextCbor"))
                )
                val result = ScarabEvaluator.default.evaluate(request)
                assertEquals(result.isSuccess, field[Boolean](reference, "success"))
                if result.isSuccess then
                  val used = field[Json](reference, "used")
                  assertEquals(result.spent.mem, field[BigInt](used, "mem"))
                  assertEquals(result.spent.steps, field[BigInt](used, "steps"))
                else assertEquals(field[Json](reference, "used"), Json.Null)
              }
        case Era.Conway =>
          val pp =
            PParams[Conway](
              ConwayPParams.fromStored(params).fold(e => fail(s"$name: $e"), identity)
            )
          val utxo = ConwayUTxO.fromStored(known).fold(e => fail(s"$name: $e"), identity)
          val eraTx =
            ConwayTx.decode(parts, StateLayout.Node11_1).fold(e => fail(s"$name: $e"), identity)
          val actual =
            AlonzoPlutusEvaluate.collectPlutusScriptsWithContext[Conway](clock, pp, eraTx, utxo)
          assertEquals(actual.isRight, collected)
          actual match
            case Left(eraErrors) =>
              val reference = CborOut.build(w =>
                w.array(2).uint(1).raw(hex(field[String](expected, "collectErrorsCbor")))
              )
              val encoded = ConwayFailureCbor
                .utxos(ConwayUtxosPredFailure.CollectErrors[Conway](eraErrors))
                .fold(e => fail(s"$name: $e"), identity)
              assertEquals(encoded, reference)
            case Right(pwcs) =>
              val expectedRequests = field[Vector[Json]](expected, "scripts")
              assertEquals(pwcs.size, expectedRequests.size)
              pwcs.zip(expectedRequests).foreach { case (pwc, reference) =>
                val request = PlutusWithContext.evalRequest(pwc)
                assertEquals(
                  PlutusFailureCbor.context(request),
                  hex(field[String](reference, "contextCbor"))
                )
                val result = ScarabEvaluator.default.evaluate(request)
                assertEquals(result.isSuccess, field[Boolean](reference, "success"))
                if result.isSuccess then
                  val used = field[Json](reference, "used")
                  assertEquals(result.spent.mem, field[BigInt](used, "mem"))
                  assertEquals(result.spent.steps, field[BigInt](used, "steps"))
                else assertEquals(field[Json](reference, "used"), Json.Null)
              }
        case other => fail(s"no context era for $other")
    }
  }
