// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.{EvalFailure, ScarabEvaluator, ScriptEvaluator}

/** Complete reference submissions, including phase-1 refusals that never enter evaluation. Unlike
  * the context-only harness, decode refusals cannot supply an invalid-tag collateral verdict.
  */
class BoundaryTransactionsSuite extends FunSuite:
  private enum Stage(val wire: String):
    case Decode extends Stage("decode")
    case Scope extends Stage("scope")
    case Evaluation extends Stage("evaluation")
    case Success extends Stage("success")

  private def field[A: io.circe.Decoder](json: Json, name: String): A =
    json.hcursor.get[A](name).fold(error => fail(error.message), identity)
  private def obj(json: Json, name: String): Json = field[Json](json, name)
  private def bytes(hex: String): Bytes = Bytes.fromHex(hex).fold(e => fail(e.toString), identity)

  private final case class Recorded(json: Json):
    val c: PlutusCase = PlutusCase.fromJson(json)
    val boundary: Json = obj(json, "boundary")
    val id: String = field[String](boundary, "id")
    val accepted: Boolean = field[Boolean](obj(json, "reference"), "accepted")
    val stage: Stage = Stage.values
      .find(_.wire == field[String](boundary, "stage"))
      .getOrElse(fail(s"unknown stage: $id"))
    val allInputs: Map[TxIn, TxOut] = c.spent ++ c.references ++ c.collateral

  private val directory = Path.of("fixtures/reference/plutus-boundary-transactions/transactions")
  private val scripts = Files
    .readAllLines(directory.getParent.resolve("scripts.jsonl"))
    .asScala
    .toVector
    .map { line =>
      val json = parse(line).fold(error => fail(error.message), identity)
      field[String](json, "id") -> json
    }
    .toMap
  private val recorded: Vector[Recorded] =
    // committed fixtures: a missing directory fails rather than leaving no cases to run
    if !Files.isDirectory(directory) then fail(s"missing committed fixture directory $directory")
    else
      val paths = Files.list(directory)
      try
        paths.iterator.asScala
          .filter(_.toString.endsWith(".json"))
          .toVector
          .sortBy(_.toString)
          .flatMap { path =>
            val json = parse(Files.readString(path)).fold(error => fail(error.message), identity)
            json.asArray.getOrElse(fail(s"not a case array: $path")).map(Recorded(_))
          }
      finally paths.close()

  test("each observed protocol covers every generated probe and both validity flags") {
    assert(recorded.nonEmpty, "no actual complete reference boundary submissions")
    assertEquals(recorded.map(_.c.protocolMajor).toSet, Set(10, 11))
    val ids = scripts.keySet
    recorded.groupBy(_.c.protocolMajor).foreach { (protocol, cases) =>
      assertEquals(
        cases.map(r => (r.id, r.c.parts.isValid)).toSet,
        (for id <- ids; valid <- Set(true, false) yield (id, valid))
      )
      assertEquals(cases.size, ids.size * 2, s"duplicate cases at protocol $protocol")
    }
  }

  /** The witness scripts of `c`, malformed, as Babbage's UTXOW reports them. */
  private def malformed(c: PlutusCase): era.rules.BabbageUtxowPredFailure[?] =
    era.rules.BabbageUtxowPredFailure.MalformedScriptWitnesses(
      cats.data.NonEmptySet
        .fromSet(scala.collection.immutable.SortedSet.from(c.conwayTx.wits.scripts.keySet))
        .getOrElse(fail("no witness script"))
    )

  /** The refusal of a case, as Conway's era LEDGER gives it (alone, or in a block's LEDGERS): its
    * failures in the reference's order, the malformed scripts' at decoding and otherwise the
    * validation tag's.
    */
  private def eraRefusal(r: Recorded, failures: Vector[era.rules.LedgerPredFailure[Conway]]): Unit =
    import era.rules.{
      ConwayLedgerPredFailure as L,
      ConwayUtxoPredFailure as U,
      ConwayUtxosPredFailure as S,
      ConwayUtxowPredFailure as W
    }
    r.stage match
      case Stage.Decode =>
        failures match
          case Vector(L.ConwayUtxowFailure(W.MalformedScriptWitnesses(hashes))) =>
            assertEquals(hashes.toSortedSet.toSet, r.c.conwayTx.wits.scripts.keySet)
          case other => fail(s"not the malformed scripts' refusal: $other")
      case _ =>
        failures match
          case Vector(
                L.ConwayUtxowFailure(
                  W.UtxoFailure(U.UtxosFailure(S.ValidationTagMismatch(flag, _)))
                )
              ) =>
            assertEquals(flag == era.IsPhase2Valid.Phase2Valid, r.c.parts.isValid)
          case other => fail(s"not a validation-tag refusal: $other")

  private def disposition(r: Recorded, after: Utxo): Unit =
    val spent = obj(r.boundary, "spentAfter")
    r.c.spent.keys.foreach { in =>
      assertEquals(!after.contains(in), field[Boolean](spent, "funding"))
    }
    r.c.collateral.keys.foreach { in =>
      assertEquals(!after.contains(in), field[Boolean](spent, "collateral"))
    }

  recorded.foreach { r =>
    val c = r.c
    val tx = c.conwayTx
    test(s"${c.name}: original witness bytes, admission and applied evaluation stage") {
      val original = scripts.getOrElse(r.id, fail(s"unknown boundary probe ${r.id}"))
      for name <- Vector("script", "sourceScript", "sourceIndices") do
        assertEquals(obj(r.boundary, name), obj(original, name), s"${r.id}/$name")
      assertEquals(field[String](obj(original, "stages"), c.protocolMajor.toString), r.stage.wire)
      for role <- Vector("funding", "collateral") do
        assert(field[Boolean](obj(r.boundary, "before"), role), s"missing $role before submission")
      assertEquals(field[Int](r.boundary, "observedProtocolMajor"), c.protocolMajor)
      assertEquals(field[Boolean](r.boundary, "included"), r.accepted)
      val confirmation = r.boundary.hcursor
        .get[Option[Json]]("setupConfirmation")
        .fold(error => fail(error.message), identity)
      assert(!r.id.startsWith("scope-depth-two-") || confirmation.nonEmpty)
      confirmation.foreach { proof =>
        assert(field[Int](proof, "securityParam") > 0)
        assert(
          field[Int](proof, "confirmedBlock") - field[Int](proof, "firstSharedBlock") >=
            field[Int](proof, "securityParam") + 1
        )
        assert(c.spent.keys.forall(_.id.hex == field[String](proof, "txId")))
      }
      val accepted = r.stage match
        case Stage.Decode                   => false
        case Stage.Success                  => c.parts.isValid
        case Stage.Scope | Stage.Evaluation => !c.parts.isValid
      assertEquals(r.accepted, accepted)
      assertEquals(
        tx.wits.scripts.values
          .flatMap(era.EraScript.conway.toPlutusScript(_).map(_.binary))
          .toVector,
        Vector(bytes(field[String](r.boundary, "script")))
      )
      // the era's UTXOW of the case's version, Conway's, whose `validateScriptsWellFormed` reads
      // the witness scripts
      val phase1 = era.EraTxChecks
        .wellFormed(
          era.EraTxChecks.eraAt(c.params.protocolMajor.toInt),
          era.EraTxChecks.Read.Parts(c.parts),
          c.params,
          TestLedger.env.decoder,
          c.spent ++ c.references
        )
        .getOrElse(fail("no well-formedness check"))
      r.stage match
        case Stage.Decode => assertEquals(phase1, Right(Vector(malformed(c))))
        case stage =>
          assertEquals(phase1, Right(Vector.empty))
          val pp = era.PParams[Conway](
            era.conway.ConwayPParams.fromStored(c.params).fold(e => fail(e.toString), identity)
          )
          val utxo = era.UTxOs
            .fromStored[Conway](c.spent ++ c.references)
            .fold(e => fail(s"$e"), identity)
          val collected = era.AlonzoPlutusEvaluate
            .collectPlutusScriptsWithContext[Conway](c.posix, pp, tx, utxo)
            .fold(e => fail(s"$e"), identity)
          given ScriptEvaluator[cats.Id] = ScarabEvaluator.default
          given cats.mtl.Raise[cats.Id, era.ScriptVerdictUnavailable] =
            new cats.mtl.Raise[cats.Id, era.ScriptVerdictUnavailable]:
              def functor: cats.Functor[cats.Id] = cats.Functor[cats.Id]
              def raise[E2 <: era.ScriptVerdictUnavailable, A](e: E2): cats.Id[A] =
                fail(s"unavailable: $e")
          val outcome = era.PlutusEvaluation.evalPlutusScripts[cats.Id](collected)
          (stage, outcome) match
            case (Stage.Success, era.ScriptResult.Passes(_)) => ()
            case (Stage.Scope, era.ScriptResult.Fails(_, failures)) =>
              val index = failures.head.scriptFailureCause match
                case EvalFailure.OpenTerm(value) => value
                case other                       => fail(s"not an open term: $other")
              assert(
                field[Vector[String]](r.boundary, "sourceIndices").map(BigInt(_)).contains(index)
              )
            case (Stage.Evaluation, era.ScriptResult.Fails(_, failures)) =>
              assert(
                failures.toList.forall(_.scriptFailureCause.isInstanceOf[EvalFailure.Script])
              )
            case other => fail(s"not the reference evaluation stage: $other")
      val spent = obj(r.boundary, "spentAfter")
      assertEquals(field[Boolean](spent, "funding"), r.accepted && c.parts.isValid)
      assertEquals(field[Boolean](spent, "collateral"), r.accepted && !c.parts.isValid)
    }

    test(s"${c.name}: LEDGER admission and both input roles match the reference") {
      val nes = Build.funded(Build.nes[Conway](5, c.params), r.allInputs)
      era.conway.ConwayTestKit.eraVerdict(
        nes,
        tx,
        TestLedger.env
      ) match
        case Right(after) =>
          assert(r.accepted, "accepted a transaction the reference refused")
          disposition(r, after.utxo.utxo.utxo)
        case Left(failures) =>
          assert(!r.accepted, s"refused a reference-accepted transaction: $failures")
          eraRefusal(r, failures)
    }

    test(s"${c.name}: BBODY admission and both input roles match the reference") {
      val nes = Build.funded(Build.nes[Conway](5, c.params), r.allInputs)
      // a block of the transaction on Conway's era run, as the node applies Conway blocks
      era.conway.ConwayTestKit.eraBbody(nes, tx, TestLedger.env) match
        case Right(after) =>
          assert(r.accepted, "accepted a block transaction the reference refused")
          disposition(r, after.utxo.utxo.utxo)
        case Left(failures) =>
          assert(!r.accepted, s"refused a reference-accepted block transaction: $failures")
          eraRefusal(r, era.conway.ConwayTestKit.ledgersFailures(failures))
    }
  }
