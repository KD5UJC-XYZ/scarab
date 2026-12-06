// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Id
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Node, Rational, Value as CborValue}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.*

/** Synthetic BBODY controls use newly signed independent funded inputs. They do not turn the
  * API-derived oracle transactions into signed reference-admission evidence.
  *
  * The Plutus V1 and V2 cases run on Babbage blocks at protocol version 8, on the era run the node
  * applies them with (`BabbageBlockRun`), as they ran on the flat body (`EraBlock.Body`) until it
  * was deleted (#85); the Plutus V1, V2 and V3 cases, recorded at protocol version 10, also run on
  * Conway blocks at 10, on Conway's era run (`ConwayBlockRun`). Each transaction is built with real
  * CBOR in its era's forms and signed.
  */
class ScriptResultBlockSuite extends FunSuite:
  import ContextReferenceCases.{field, Recorded}
  private val recordedApi =
    parse(Files.readString(Path.of("fixtures/reference/script-results/aggregation.json")))
      .fold(e => fail(e.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
      .map(Recorded(_))
      .filter(_.name.startsWith("api-"))
  // the cases were recorded at protocol version 10, Conway's
  private val cases = recordedApi

  // ---- the cases on Conway's era run ------------------------------------------------------------

  /** A Conway block of two transactions, each spending a funded input of its own with collateral of
    * its own and minting what `recorded` mints with its scripts and redeemers, flagged `valid`,
    * signed by a key of the test's own; the ledger state that holds their inputs; and the
    * parameters, the recorded case's without fees or a deposit per byte.
    */
  private final case class EraBlockOf(
      raw: Bytes,
      state: LedgerState[Conway],
      params: era.PParams[Conway]
  )

  private def eraBlockOf(recorded: Recorded, valid: Boolean): EraBlockOf =
    import era.conway.ConwayImp
    import ConwayImp.B
    val pp = recorded.params.copy(
      minFeeA = 0,
      minFeeB = 0,
      coinsPerUTxOByte = 0,
      priceMem = Rational.zero,
      priceSteps = Rational.zero
    )
    val params = era.PParams[Conway](
      era.conway.ConwayPParams.fromStored(pp).fold(e => fail(s"parameters: $e"), identity)
    )
    val key = TestLedger.key()
    val address = B.keyAddress(key)
    def fields(raw: Bytes): Vector[(Node, Node)] = era.dijkstra.DijkstraCorpus.node(raw).value match
      case CborValue.Map(entries) => entries
      case other                  => fail(s"not a map: $other")
    def keyed(entries: Vector[(Node, Node)], k: Int): Boolean =
      entries.exists(_._1.value == CborValue.UInt(k))
    val recordedTx = era.dijkstra.DijkstraCorpus.node(recorded.original).value match
      case CborValue.Arr(Vector(b, w, _, _)) => (fields(b.original), fields(w.original))
      case other                             => fail(s"not a transaction: $other")
    val mint = recordedTx._1
      .collectFirst { case (k, v) if k.value == CborValue.UInt(9) => v }
      .getOrElse(fail("no mint"))
    // the recorded witnesses but its signatures: the scripts, the redeemers and any datum
    val more = recordedTx._2.collect {
      case (k, v) if !keyed(Vector(k -> v), 0) =>
        k.value match
          case CborValue.UInt(n) => n.toInt -> v
          case other             => fail(s"a witness key $other")
    }
    val funds = Vector.tabulate(4)(i => TxIn(Bytes(Vector.fill(32)((i + 1).toByte)), 0))
    val utxo = ConwayImp.outputs(funds.map(_ -> ConwayImp.Out(address, 10000000))*)
    val txs = Vector.tabulate(2) { index =>
      def withHash(integrity: Bytes): ConwayImp.Built =
        val body = B.body(
          0 -> B.set(ConwayImp.inNode(funds(index * 2))),
          1 -> B.arr(B.arr(B.bytes(address), B.arr(B.uint(9000000), mint))),
          2 -> B.uint(1000000),
          9 -> mint,
          11 -> B.bytes(integrity),
          13 -> B.set(ConwayImp.inNode(funds(index * 2 + 1)))
        )
        ConwayImp.Built(B.encode(body), B.encode(B.witnesses(body, Vector(key), more*)), valid)
      val integrity = era.ScriptIntegrity
        .mkScriptIntegrity[Conway, era.TxLevel.Top](
          params,
          withHash(Bytes(Vector.fill(32)(0.toByte))).era,
          Set(languageOf(recorded))
        )(using
          era.EraTx.conway,
          era.AlonzoEraPParams.conway,
          era.EraTxWits.conway,
          era.EraTx.conway.bodyOf.top
        )
        .map(era.ScriptIntegrity.hashScriptIntegrity(_))
        .getOrElse(fail("no script integrity"))
      withHash(integrity)
    }
    val nes = Build.funded[Conway](Build.nes[Conway](0L, pp), utxo)
    EraBlockOf(ConwayImp.blockOf(10, txs), nes.es.ls, params)

  /** The node's evaluator, each request's result computed once, so that a prepared plan and the
    * serial run hold the same results (a failure's term compares by identity).
    */
  private def remembering: ScriptEvaluator[Id] =
    val results = scala.collection.concurrent.TrieMap.empty[EvalRequest, EvalResult]
    request => results.getOrElseUpdate(request, ScarabEvaluator.default.evaluate(request))

  private def eraProgram(
      block: EraBlockOf,
      evaluator: ScriptEvaluator[Id],
      seen: era.rules.ConwayPhase2.Observation => Unit
  ): era.rules.ConwayBlockRun.Body =
    era.conway.ConwayImp.program(block.raw, block.state, block.params)(
      evaluator,
      Some(era.rules.ConwayBlockRun.Observing(seen, None))
    )

  private val tagMismatch: era.rules.BbodyPredFailure[Conway] => Boolean =
    case era.rules.ConwayBbodyPredFailure.LedgersFailure(
          era.rules.ShelleyLedgersPredFailure.LedgerFailure(
            era.rules.ConwayLedgerPredFailure.ConwayUtxowFailure(
              era.rules.ConwayUtxowPredFailure.UtxoFailure(
                era.rules.ConwayUtxoPredFailure.UtxosFailure(
                  era.rules.ConwayUtxosPredFailure.ValidationTagMismatch(_, _)
                )
              )
            )
          )
        ) =>
      true
    case _ => false

  cases.foreach { recorded =>
    for valid <- Vector(true, false) do
      test(
        s"${recorded.name}, tag=$valid: Conway's era run, serial and prepared: state, counters and observation order"
      ) {
        val block = eraBlockOf(recorded, valid)
        val evaluator = remembering
        val serialSeen = Vector.newBuilder[era.rules.ConwayPhase2.Observation]
        val preparedSeen = Vector.newBuilder[era.rules.ConwayPhase2.Observation]
        val serial = eraProgram(block, evaluator, o => { serialSeen += o; () }).serial
        val plan = eraProgram(block, evaluator, o => { preparedSeen += o; () }).prepare
        val planned = plan.resolve(plan.jobs.reverse.map(plan.execute))
        (planned, serial) match
          case (Right(Right(Right(p))), Right(Right(s))) =>
            assert(cats.Eq[LedgerState[Conway]].eqv(p.state.ls, s.state.ls))
            assertEquals(p.state.blocksMade, s.state.blocksMade)
            assertEquals(p.plutus, s.plutus)
          case (other, _) => assertEquals(other, Right(serial))
        val observed = serialSeen.result()
        assertEquals(preparedSeen.result(), observed)
        assert(observed.nonEmpty, s"ordinary rules did not reach phase 2: $serial")
        val failed = field[Vector[io.circe.Json]](recorded.oracle, "failures").nonEmpty
        serial match
          case Right(Right(applied)) =>
            assertEquals(valid, !failed)
            assertEquals(applied.plutus.scripts, 6L)
            assertEquals(plan.jobs.size, 2)
          case Right(Left(era.rules.ConwayBlockRun.Refusal.Failed(failures))) =>
            assertEquals(valid, failed)
            assert(failures.toChain.toVector.forall(tagMismatch), s"$failures")
            assertEquals(observed.size, 1)
          case other => fail(s"did not reach a ledger verdict: $other")
      }
  }

  private val mixed = cases.find(_.name == "api-v2-failpassfail").getOrElse(fail("no mixed case"))
  private val limit = EvalFailure.Unsupported(BackendFailure.StackExhausted)

  test("prepared and serial landing preserve a backend outage after an earlier script failure") {
    val evaluator: ScriptEvaluator[Id] = request =>
      val result = ScarabEvaluator.default.evaluate(request)
      if result.isSuccess then EvalResult.Failure(limit, ExUnits.zero, Vector.empty) else result
    for valid <- Vector(true, false) do
      val block = eraBlockOf(mixed, valid)
      val serial = eraProgram(block, evaluator, _ => ()).serial
      val plan = eraProgram(block, evaluator, _ => ()).prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Left(era.rules.ConwayRuleDefect.ScriptUnavailable(_)) => ()
        case other => fail(s"outage became consensus refusal: $other")
  }

  test("a defect after the first script failure is original in serial and prepared landing") {
    val defect = new IllegalStateException("mixed transaction backend defect")
    val evaluator: ScriptEvaluator[Id] = request =>
      val result = ScarabEvaluator.default.evaluate(request)
      if result.isSuccess then throw defect else result
    val block = eraBlockOf(mixed, false)
    assert(intercept[IllegalStateException](eraProgram(block, evaluator, _ => ()).serial) eq defect)
    val plan = eraProgram(block, evaluator, _ => ()).prepare
    assert(plan.resolve(plan.jobs.map(plan.execute)).left.exists(_.cause eq defect))
  }

  /** The Plutus language the case's scripts are of. */
  private def languageOf(recorded: Recorded): PlutusLanguage =
    field[Int](recorded.json, "language") match
      case 1     => PlutusLanguage.V1
      case 2     => PlutusLanguage.V2
      case 3     => PlutusLanguage.V3
      case other => fail(s"${recorded.name}: language $other")

  // ---- the V1 and V2 cases on Babbage's era run, at protocol version 8 ---------------------------

  private val babbageCases =
    recordedApi.filter(r => r.name.startsWith("api-v1-") || r.name.startsWith("api-v2-"))

  /** A Babbage block at version 8 of two transactions, each spending a funded input of its own with
    * collateral of its own and minting what `recorded` mints with its scripts and redeemers,
    * flagged `valid`, signed by a key of the test's own; on the ledger state that holds their
    * inputs, the parameters the recorded case's at version 8 without fees or prices.
    */
  private def babbageBody(
      recorded: Recorded,
      valid: Boolean,
      evaluator: ScriptEvaluator[Id],
      seen: era.rules.EraPhase2.Observation[Babbage] => Unit
  ): era.rules.BabbageBlockRun.Body =
    val stored = recorded.params.copy(
      protocolMajor = 8,
      minFeeA = 0,
      minFeeB = 0,
      coinsPerUTxOByte = 0,
      priceMem = Rational.zero,
      priceSteps = Rational.zero
    )
    val minted =
      era.babbage.BabbageScriptBlocks.minting(recorded.original, recorded.tx, stored, valid)
    era.babbage.BabbageScriptBlocks.program(
      minted.raw,
      minted.state,
      minted.params,
      evaluator,
      observing = Some(era.rules.BabbageBlockRun.Observing(seen, None))
    )

  private val babbageMismatch: era.rules.AlonzoBbodyPredFailure[Babbage] => Boolean =
    case era.rules.AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
          era.rules.ShelleyBbodyPredFailure.LedgersFailure(
            era.rules.ShelleyLedgersPredFailure.LedgerFailure(
              era.rules.ShelleyLedgerPredFailure.UtxowFailure(
                era.rules.BabbageUtxowPredFailure.UtxoFailure(
                  era.rules.BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
                    era.rules.AlonzoUtxoPredFailure.UtxosFailure(
                      era.rules.AlonzoUtxosPredFailure.ValidationTagMismatch(_, _)
                    )
                  )
                )
              )
            )
          )
        ) =>
      true
    case _ => false

  babbageCases.foreach { recorded =>
    for valid <- Vector(true, false) do
      test(
        s"${recorded.name}, tag=$valid: Babbage's era run at 8, serial and prepared: state, counters and observation order"
      ) {
        val evaluator = remembering
        val serialSeen = Vector.newBuilder[era.rules.EraPhase2.Observation[Babbage]]
        val preparedSeen = Vector.newBuilder[era.rules.EraPhase2.Observation[Babbage]]
        val serial = babbageBody(recorded, valid, evaluator, o => { serialSeen += o; () }).serial
        val plan = babbageBody(recorded, valid, evaluator, o => { preparedSeen += o; () }).prepare
        val planned = plan.resolve(plan.jobs.reverse.map(plan.execute))
        (planned, serial) match
          case (Right(Right(Right(p))), Right(Right(s))) =>
            assert(cats.Eq[LedgerState[Babbage]].eqv(p.state.ls, s.state.ls))
            assertEquals(p.state.blocksMade, s.state.blocksMade)
            assertEquals(p.plutus, s.plutus)
          case (other, _) => assertEquals(other, Right(serial))
        val observed = serialSeen.result()
        assertEquals(preparedSeen.result(), observed)
        assert(observed.nonEmpty, s"ordinary rules did not reach phase 2: $serial")
        val failed = field[Vector[io.circe.Json]](recorded.oracle, "failures").nonEmpty
        serial match
          case Right(Right(applied)) =>
            assertEquals(valid, !failed)
            assertEquals(applied.plutus.scripts, 6L)
            assertEquals(plan.jobs.size, 2)
          case Right(Left(era.rules.BabbageBlockRun.Refusal.Failed(failures))) =>
            assertEquals(valid, failed)
            assert(failures.toChain.toVector.forall(babbageMismatch), s"$failures")
            assertEquals(observed.size, 1)
          case other => fail(s"did not reach a ledger verdict: $other")
      }
  }

  private val babbageMixed =
    babbageCases.find(_.name == "api-v2-failpassfail").getOrElse(fail("no mixed case"))

  test(
    "Babbage at 8: prepared and serial landing preserve a backend outage after an earlier script failure"
  ) {
    val evaluator: ScriptEvaluator[Id] = request =>
      val result = ScarabEvaluator.default.evaluate(request)
      if result.isSuccess then EvalResult.Failure(limit, ExUnits.zero, Vector.empty) else result
    for valid <- Vector(true, false) do
      val serial = babbageBody(babbageMixed, valid, evaluator, _ => ()).serial
      val plan = babbageBody(babbageMixed, valid, evaluator, _ => ()).prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Left(era.rules.AlonzoRuleDefect.ScriptUnavailable(_)) => ()
        case other => fail(s"outage became consensus refusal: $other")
  }

  test(
    "Babbage at 8: a defect after the first script failure is original in serial and prepared landing"
  ) {
    val defect = new IllegalStateException("mixed transaction backend defect")
    val evaluator: ScriptEvaluator[Id] = request =>
      val result = ScarabEvaluator.default.evaluate(request)
      if result.isSuccess then throw defect else result
    assert(
      intercept[IllegalStateException](
        babbageBody(babbageMixed, false, evaluator, _ => ()).serial
      ) eq defect
    )
    val plan = babbageBody(babbageMixed, false, evaluator, _ => ()).prepare
    assert(plan.resolve(plan.jobs.map(plan.execute)).left.exists(_.cause eq defect))
  }
