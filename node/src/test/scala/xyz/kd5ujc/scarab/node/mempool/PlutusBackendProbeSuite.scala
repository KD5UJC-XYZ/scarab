// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import io.circe.parser.parse
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.state.{Build, Conway}
import xyz.kd5ujc.scarab.plutus.*

/** The backend the node is given is the one its paths evaluate and admit scripts with: a probe
  * backend that has no verdict on anything, and counts what it is asked, put where the node puts
  * its backend. A path that kept another evaluator would admit the transaction, which the node's
  * evaluator passes, and leave the probe unasked.
  *
  * The paths: the mempool's admission ([[MempoolEnv]], built by `Main` from the run's one
  * [[PlutusBackend]]) and an era's run on a block (Conway's, given the evaluator and decoder
  * `MirrorRules` gives it from the same backend), serial and prepared for parallel evaluation;
  * `MirrorRules` itself is probed by [[xyz.kd5ujc.scarab.node.forge.PlutusBackendBlockProbeSuite]].
  * The forger's snapshot applies held transactions again without their static checks, so no script
  * reaches its backend there (`MempoolInterventionSuite`), except where 11.2's and the Leios
  * build's `reapplyValidatedTx` validates a transaction again in full after a change of the
  * protocol's major version; its backend is the pool environment's, like the others'.
  */
class PlutusBackendProbeSuite extends FunSuite:
  /** @param admits
    *   whether the decoder admits every script, so that the evaluator is reached; otherwise it has
    *   no verdict either
    */
  private final class Probe(admits: Boolean = false):
    val evaluated = AtomicInteger(0)
    val decoded = AtomicInteger(0)
    private val why = BackendFailure.StackExhausted
    private val evaluator: ScriptEvaluator[cats.Id] = _ =>
      evaluated.incrementAndGet()
      EvalResult.Failure(EvalFailure.Unsupported(why), ExUnits.zero, Vector.empty)
    val backend: PlutusBackend = PlutusBackend(
      evaluator,
      (_, _, _) =>
        decoded.incrementAndGet()
        if admits then Right(()) else Left(ScriptDecodeFailure.Unavailable(why))
      ,
      evaluator
    )

  private def hex(j: io.circe.Json, field: String): Bytes =
    j.hcursor
      .get[String](field)
      .flatMap(h => Bytes.fromHex(h).left.map(e => io.circe.DecodingFailure(e.message, Nil)))
      .fold(e => fail(e.getMessage), identity)

  /** The boundary case whose script passes and whose transaction says so. */
  private val (plutus, raw) =
    val all = parse(
      Files.readString(
        Path.of("fixtures/reference/plutus-boundaries/transactions/conway-pv10.json")
      )
    ).fold(e => fail(e.message), identity).asArray.getOrElse(fail("not an array"))
    val j = all
      .find(_.hcursor.get[String]("name").contains("raw-dst-pass-valid-true"))
      .getOrElse(fail("no case raw-dst-pass-valid-true"))
    val c = PlutusCase.fromJson(j)
    val aux = j.hcursor.get[String]("auxiliary").toOption.map(_ => hex(j, "auxiliary"))
    c -> xyz.kd5ujc.scarab.ledger.TxEnvelope.envelope(
      Block.Transaction(hex(j, "body"), hex(j, "witnesses"), aux, c.parts.isValid)
    )

  private val ledger: ConwayPoolLedger =
    ConwayPools.of(
      Build.funded(
        Build.nes[Conway](5, plutus.params),
        plutus.spent ++ plutus.references ++ plutus.collateral
      )
    )

  private def admit(backend: PlutusBackend): Either[Rejection, (MempoolState, Entry)] =
    MempoolState
      .empty(Right(ledger), plutus.slot - 1, None)
      .add(
        raw,
        TxKit.env.copy(evaluator = backend.interruptible, decoder = backend.decoder),
        Source.Local
      )

  test("the mempool admits the transaction with the node's backend") {
    assert(admit(PlutusBackend.default).isRight, s"${admit(PlutusBackend.default)}")
  }

  test("the mempool asks the backend it is given, and nothing else") {
    val probe = Probe()
    admit(probe.backend) match
      case Left(Rejection.Ledger(LedgerFailure.Unavailable(_, _, EvalFailure.Unsupported(_)))) =>
        assert(probe.decoded.get + probe.evaluated.get > 0, "the probe was not asked")
      case other => fail(s"a path kept another backend: $other")
  }

  test("the rules of a block ask the backend of their context, serial and prepared") {
    val probe = Probe(admits = true)
    // a Conway block of three script transactions on Conway's era run, as the node applies it
    val scripted = xyz.kd5ujc.scarab.ledger.era.conway.ConwayScriptedBlocks.honest(3, 2)
    val ctx = (backend: PlutusBackend) => scripted.programWith(backend.evaluator, backend.decoder)
    def noVerdict(outcome: xyz.kd5ujc.scarab.ledger.era.rules.ConwayBlockRun.Result): Boolean =
      outcome match
        case Left(xyz.kd5ujc.scarab.ledger.era.rules.ConwayRuleDefect.ScriptUnavailable(_)) => true
        case _                                                                              => false
    val reference = ctx(PlutusBackend.default).serial
    assert(!noVerdict(reference), s"the fixture block has a verdict: $reference")
    val serial = ctx(probe.backend).serial
    assert(noVerdict(serial), s"serial: $serial")
    assert(probe.evaluated.get > 0, "serial: the probe's evaluator was not asked")
    val before = probe.evaluated.get
    val plan = ctx(probe.backend).prepare
    val completed = plan.batches.flatten.map(plan.execute)
    plan.resolve(completed) match
      case Right(outcome) => assert(noVerdict(outcome), s"prepared: $outcome")
      case Left(defect)   => fail(s"prepared: $defect")
    assert(probe.evaluated.get > before, "prepared: the probe was not asked")
  }
