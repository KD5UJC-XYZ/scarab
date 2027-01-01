// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptySet
import cats.effect.IO
import cats.kernel.Order
import cats.syntax.all.*
import java.nio.file.Path
import munit.CatsEffectSuite
import scala.collection.concurrent.TrieMap
import xyz.kd5ujc.scarab.ledger.Verdicts
import xyz.kd5ujc.scarab.ledger.{
  LedgerRulesContext,
  LedgerRulesFixture,
  LedgerRulesMain,
  LedgerRulesRun,
  LedgerRulesState,
  LedgerRulesSuite,
  LedgerRulesVerdict,
  MempoolProblem,
  Selection,
  TxEnv,
  TxIn
}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{Mismatch, MultiAssetValue, SubmittedEra, SubmittedTx}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayApplyTxError,
  ConwayLedgerPredFailure,
  ConwayLedgerRun,
  ConwayMempoolRun,
  ConwayUtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Build, Conway, LedgerState, NewEpochState}
import xyz.kd5ujc.scarab.plutus.{EvalRequest, EvalResult, PlutusBackend, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The engine against the ledger-rules report's own judgment ([[LedgerRulesRun]]) and against the
  * mempool's rule ([[ConwayMempoolRun]]), on the fixtures of the report. Both sides are callers of
  * the same rules: this holds the surface to them, and says nothing of the reference. The corpus
  * (Amaru's `crates/amaru-ledger/tests/data/transaction` at 163af01f, as node-diversity-conformance
  * publishes it) is not tracked: its test runs where [[Scenarios]] and [[Documents]] name it. Three
  * fixtures of it always run.
  */
class LedgerEngineCorpusSuite extends CatsEffectSuite:
  import LedgerEngineCorpusSuite.*

  override val munitIOTimeout = scala.concurrent.duration.Duration(5, "min")

  /** Both comparisons on one fixture. */
  private def compare(file: String, text: String, document: String => Option[String]): Compared =
    val fixture = EngineKit.ok(LedgerRulesFixture.read(file, text, document))
    val backend = once()
    val c = EngineKit.ok(LedgerRulesState.build(fixture, backend))
    val s = session(c, backend)
    val report = LedgerRulesRun.judge(file, text, document, backend)
    val submitted = ofSubmission(file, c, fixture, s)
    val inBlock = LedgerEngine.inBlock(s, fixture.transaction, c.index)
    inBlock match
      case Right(TxVerdict.Accepted(next, _)) =>
        // MEMPOOL's state is LEDGER's; where MEMPOOL alone refuses it has none
        val expected = submitted.getOrElse(
          byLedger(c, fixture).valueOr(f => fail(s"$file: LEDGER refuses: $f"))
        )
        checkAfter(file, s, expected, next)
      case _ => ()
    ofBlock(file, report, inBlock)

  /** Conway's LEDGER alone on the fixture's transaction, in the environment of the fixture's block
    * and not through the engine: its failures, or the state after.
    */
  private def byLedger(
      c: LedgerRulesContext,
      fixture: LedgerRulesFixture
  ): Either[Vector[Failure], LedgerState[Conway]] =
    val (_, tx) = EngineKit.ok(read(fixture))
    val utxo = EngineKit.ok(ConwayMempoolRun.utxoOf(c.ledger, tx))
    val judging = c.judging
    EngineKit
      .ok(
        ConwayLedgerRun.ledger(
          judging.globals,
          c.env,
          judging.annotation(judging.slotToPOSIXTime, c.pp, utxo, tx),
          judging.context(TxEnv.Validation.All),
          c.ledger,
          judging.evaluator,
          judging.verdicts,
          judging.decoder
        )
      )
      .leftMap(_.toChain.toVector)

  private def checkAfter(
      file: String,
      before: Session,
      expected: LedgerState[Conway],
      next: Session
  ): Unit =
    assertEquals(
      Successor.differences(stateOf(before), expected, stateOf(next)),
      Vector.empty,
      file
    )
    assertEquals(next.slot, before.slot, file)

  private def read(fixture: LedgerRulesFixture) =
    SubmittedTx.read(SubmittedEra.InConway, fixture.transaction, StateLayout.Node11_1)

  private def refused(verdict: Either[NoVerdict, TxVerdict]): Option[Vector[Failure]] =
    verdict match
      case Right(TxVerdict.Refused(Failures.InConway(failures))) => Some(failures.toChain.toVector)
      case _                                                     => None

  /** A block's judgment is the report's. The report judges by MEMPOOL, and by LEDGER only where
    * MEMPOOL had failures of its own to leave out. MEMPOOL is one rule above LEDGER and the
    * reference's list is inverted at each depth (`FailureOrder.Inverted`), so a list MEMPOOL gave
    * is LEDGER's from its end, and one LEDGER gave is the same list.
    */
  private def ofBlock(
      file: String,
      report: LedgerRulesVerdict,
      engine: Either[NoVerdict, TxVerdict]
  ): Compared =
    def accepted(): Unit = engine match
      case Right(TxVerdict.Accepted(_, _)) => ()
      case other                           => fail(s"$file: the report accepts, the engine $other")
    report match
      case LedgerRulesVerdict.Accepted =>
        accepted()
        Compared.Accepted
      case LedgerRulesVerdict.Malformed(cause) =>
        assertEquals(
          engine,
          Right(TxVerdict.Malformed(MalformedTx.Undecodable(cause))),
          file
        )
        Compared.Malformed
      case LedgerRulesVerdict.Inadmissible(defect) =>
        engine match
          case Right(TxVerdict.Malformed(MalformedTx.Inadmissible(_, found))) =>
            assertEquals(found, defect, file)
          case other => fail(s"$file: the report has $defect, the engine $other")
        Compared.Malformed
      case LedgerRulesVerdict.Refused(Vector(), dropped, _) =>
        assert(dropped.nonEmpty, file)
        accepted()
        Compared.MempoolAlone
      case LedgerRulesVerdict.Refused(Vector(AllInputsSpent()), Vector(), _) =>
        // MEMPOOL ends there, before it runs LEDGER: no input is in the outputs, or there is none
        val expected = ByLedgerAlone.getOrElse(file, fail(s"$file: no failures are stated for it"))
        assertEquals(refused(engine), Some(expected), file)
        Compared.InputsSpent
      case LedgerRulesVerdict.Refused(failures, Vector(), _) =>
        assertEquals(refused(engine), Some(failures.reverse), file)
        Compared.Refused
      case LedgerRulesVerdict.Refused(failures, _, _) =>
        assertEquals(refused(engine), Some(failures), file)
        Compared.RefusedWithout
      case LedgerRulesVerdict.Unjudged(cause) => fail(s"$file: the report has no verdict: $cause")

  /** A submission's judgment is `applyTx` 's in `mkMempoolEnv`, with every failure, MEMPOOL's own
    * among them, or the state after, which is returned.
    */
  private def ofSubmission(
      file: String,
      c: LedgerRulesContext,
      fixture: LedgerRulesFixture,
      s: Session
  ): Option[LedgerState[Conway]] =
    val engine = LedgerEngine.submit(s, fixture.transaction)
    read(fixture) match
      case Left(unread) =>
        assertEquals(engine, Reading.unread(unread), file)
        None
      case Right((_, tx)) =>
        val env = ConwayMempoolRun.mkMempoolEnv(c.slot, c.pp, c.account)
        ConwayMempoolRun.applyTx(c.judging, env, c.ledger, tx) match
          case Right(Right((after, _))) =>
            engine match
              case Right(TxVerdict.Accepted(next, _)) =>
                checkAfter(file, s, after, next)
                Some(after)
              case other => fail(s"$file: MEMPOOL accepts, the engine $other")
          case Right(Left(ConwayApplyTxError(failures))) =>
            assertEquals(refused(engine), Some(failures.toChain.toVector), file)
            None
          case Left(defect) => fail(s"$file: MEMPOOL has no verdict: $defect")

  test("three fixtures of the corpus: accepted, refused by MEMPOOL alone, refused in both") {
    val (state, vote) = LedgerRulesSuite.UnelectedVote
    // it claims that its scripts fail, and it has none
    val flagged = vote.stripSuffix("f5f6") + "f4f6"
    val cases = Vector(
      "00036-pass-simple-transfer.json" -> LedgerRulesSuite.SimpleTransfer,
      "00154-unelected.json" -> LedgerRulesSuite.fixture(state, vote),
      "00154-invalid.json" -> LedgerRulesSuite.fixture(state, flagged)
    )
    assertEquals(
      cases.map((file, json) => compare(file, json.noSpaces, LedgerRulesSuite.Documents.get)),
      Vector(Compared.Accepted, Compared.MempoolAlone, Compared.RefusedWithout)
    )
  }

  test("LEDGER's own state after tells an engine that changed nothing") {
    val (state, vote) = LedgerRulesSuite.UnelectedVote
    val fixture = EngineKit.ok(
      LedgerRulesFixture.read(
        "00154-unelected.json",
        LedgerRulesSuite.fixture(state, vote).noSpaces,
        LedgerRulesSuite.Documents.get
      )
    )
    val c = EngineKit.ok(LedgerRulesState.build(fixture, PlutusBackend.default))
    val before = stateOf(session(c, PlutusBackend.default))
    val expected = byLedger(c, fixture).valueOr(f => fail(s"$f"))
    assertEquals(
      Successor.differences(before, expected, before),
      Vector(Successor.Part.Outputs, Successor.Part.TotalCoin, Successor.Part.Ledger)
    )
  }

  test("the comparison finds each part of the state after that is wrong") {
    val fixture = EngineKit.ok(
      LedgerRulesFixture.read(
        "00036-pass-simple-transfer.json",
        LedgerRulesSuite.SimpleTransfer.noSpaces,
        LedgerRulesSuite.Documents.get
      )
    )
    val c = EngineKit.ok(LedgerRulesState.build(fixture, PlutusBackend.default))
    val before = session(c, PlutusBackend.default)
    Vector(
      LedgerEngine.submit(before, fixture.transaction),
      LedgerEngine.inBlock(before, fixture.transaction, c.index)
    ).foreach {
      case Right(TxVerdict.Accepted(next, _)) =>
        val expected = stateOf(next).es.ls
        Successor
          .corrupted(stateOf(next))
          .foreach((part, wrong) =>
            assertEquals(Successor.differences(stateOf(before), expected, wrong), Vector(part))
          )
      case other => fail(s"$other")
    }
  }

  test("the 408 fixtures of the ledger-rules corpus") {
    val named = (sys.env.get(Scenarios), sys.env.get(Documents)).tupled
    assume(named.isDefined, s"$Scenarios and $Documents name the corpus")
    val (scenarios, documents) = named.getOrElse(fail("the corpus"))
    val config = LedgerRulesMain.Config(
      Path.of(scenarios),
      Path.of(documents),
      Path.of("report.json"),
      None,
      None,
      Selection.Default
    )
    LedgerRulesMain.corpus[IO](config).map { read =>
      val corpus = EngineKit.ok(read)
      assertEquals(corpus.fixtures.size, 408)
      val compared =
        corpus.fixtures.map((_, file, text) => compare(file, text, corpus.documents.get))
      assertEquals(
        compared.groupMapReduce(identity)(_ => 1)(_ + _),
        Map(
          Compared.Accepted -> 140,
          Compared.Refused -> 253,
          Compared.InputsSpent -> 2,
          Compared.Malformed -> 5,
          Compared.MempoolAlone -> 3,
          Compared.RefusedWithout -> 5
        )
      )
    }
  }

object LedgerEngineCorpusSuite:
  private type Failure = ConwayLedgerPredFailure[Conway]

  private object AllInputsSpent:
    def unapply(f: Failure): Boolean = f match
      case ConwayLedgerPredFailure.ConwayMempoolFailure(MempoolProblem.AllInputsSpent) => true
      case _                                                                           => false

  /** Every failure of LEDGER, in its order, for the fixtures MEMPOOL refuses before it runs LEDGER:
    * the first spends one output that is not there, for an output of 4.8 ada and a fee of 0.2, and
    * the second has no input and is otherwise in order.
    */
  private val ByLedgerAlone: Map[String, Vector[Failure]] = Map(
    "00050-fail-unknown-spent-input.json" -> Vector(
      ConwayTestKit.Fails.utxo(
        ConwayUtxoPredFailure.ValueNotConservedUTxO(
          Mismatch(supplied = MultiAssetValue.ofAda(0), expected = MultiAssetValue.ofAda(5000000))
        )
      ),
      ConwayTestKit.Fails.utxo(
        ConwayUtxoPredFailure.BadInputsUTxO(
          NonEmptySet.one(
            TxIn(
              EngineKit.ok(
                Bytes.fromHex("3991376bb5e6b438faa7f87150cd52e1b84c36b116180b30cdb03b3f0ae406a9")
              ),
              0
            )
          )(using Order.fromOrdering)
        )
      )
    ),
    "00074-fail-empty-input-set.json" -> Vector(
      ConwayTestKit.Fails.utxo(ConwayUtxoPredFailure.InputSetEmptyUTxO[Conway]())
    )
  )

  /** The environment variables that name the corpus: the directory of its scenarios, and the root
    * their `$ref` s are read from.
    */
  val Scenarios = "SCARAB_LEDGER_RULES_SCENARIOS"
  val Documents = "SCARAB_LEDGER_RULES_DOCUMENTS"

  /** What the report and the engine agreed on for a fixture. */
  private enum Compared derives CanEqual:
    case Accepted, Refused, Malformed

    /** MEMPOOL refuses it because no input of its is unspent, and LEDGER as [[ByLedgerAlone]] has
      * it.
      */
    case InputsSpent

    /** MEMPOOL refuses it for a failure of its own, and LEDGER accepts it. */
    case MempoolAlone

    /** MEMPOOL refuses it for a failure of its own, and LEDGER for others. */
    case RefusedWithout

  private def stateOf(s: Session): NewEpochState[Conway] =
    EngineKit.ok(s.state(EngineEra.InConway).toRight(s.era))

  /** Scarab's backend, which answers a request it has answered with the same value: a machine error
    * carries its term unread and equals itself only. Two judgments of one transaction then have
    * equal failures where they asked for the same evaluation.
    */
  private def once(): PlutusBackend =
    val answers = TrieMap.empty[EvalRequest, EvalResult]
    val evaluator: ScriptEvaluator[cats.Id] =
      r => answers.getOrElseUpdate(r, PlutusBackend.default.evaluator.evaluate(r))
    PlutusBackend(evaluator, PlutusBackend.default.decoder, evaluator)

  /** The session at the fixture's point, of the state and the context the report judges it with. */
  private def session(c: LedgerRulesContext, backend: PlutusBackend): Session =
    val empty = Build.nesAt[Conway](c.epoch, c.ledger.utxo.gov.curPParams)
    EngineKit.ok(
      Session.at(
        EngineEra.InConway,
        Successor.marked(empty.copy(es = empty.es.copy(chainAccount = c.account, ls = c.ledger))),
        EngineKit.slotNo(c.slot),
        LedgerContext(c.judging.globals, c.judging.epochInfo, Verdicts.Direct, backend)
      )
    )
