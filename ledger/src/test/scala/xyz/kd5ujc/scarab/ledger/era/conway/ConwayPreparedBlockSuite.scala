// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import cats.Id
import munit.FunSuite
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.ledger.{PlutusStats, TestLedger, TxIn}
import xyz.kd5ujc.scarab.ledger.era.PlutusLoop
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayImp.Out
import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayBlockRun, ConwayPhase2}
import xyz.kd5ujc.scarab.plutus.*

/** An era run's preparation (`EraBlockRun.Body`, the runs of Alonzo to Conway) on Conway blocks of
  * three script transactions ([[ConwayScriptedBlocks]]): the prepared plan lands the serial run's
  * state, counters and observations, whatever its scripts give, and in its transactions' order. The
  * flat body's preparation (`EraBlock.Body`, #85) had these checks on Babbage blocks before it was
  * deleted; the era runs of Alonzo and Babbage, the same body, are prepared on their blocks in the
  * node's `AlonzoBbodySuite` and `BabbageBbodySuite` (two transactions, the later spending what the
  * earlier makes), Conway's on the reference's cases in `ConwayBbodyImpSuite`; the order of a
  * collection error behind an earlier script's verdict, both ways, observed and through four
  * workers, is `ConwayBbodySuite` 's (node).
  */
class ConwayPreparedBlockSuite extends FunSuite:
  private val passing = TestLedger.scripted(true)
  private val failure: ScriptEvaluator[Id] = _ =>
    EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits.zero, Vector.empty)

  private lazy val script = PlutusLoop.script(2)
  private lazy val units = ConwayScriptedBlocks.spent(script)

  /** The block of three script transactions, each as `change` changes its spec. */
  private def block(
      unfunded: Set[TxIn] = Set.empty,
      declared: ExUnits = units
  )(change: (Int, Vector[ConwayImp.Built], ConwayImp.Spec) => ConwayImp.Spec) =
    ConwayScriptedBlocks.shaped(3, script, declared, unfunded = unfunded)(change)

  private val plain = (_: Int, _: Vector[ConwayImp.Built], s: ConwayImp.Spec) => s

  /** Every transaction flagged invalid. */
  private val invalid = (_: Int, _: Vector[ConwayImp.Built], s: ConwayImp.Spec) =>
    s.copy(valid = false)

  private def program(
      scripted: ConwayScriptedBlocks.Scripted,
      evaluator: ScriptEvaluator[Id],
      seen: ConwayPhase2.Observation => Unit = _ => ()
  ): ConwayBlockRun.Body =
    ConwayImp.program(scripted.raw, scripted.state, ConwayScriptedBlocks.params)(
      evaluator,
      Some(ConwayBlockRun.Observing(seen, None))
    )

  /** The serial run and the plan of `scripted`, its jobs run last batch first: the same result and
    * the same observations.
    */
  private def check(evaluator: ScriptEvaluator[Id], scripted: ConwayScriptedBlocks.Scripted) =
    val serialSeen = Vector.newBuilder[ConwayPhase2.Observation]
    val parallelSeen = Vector.newBuilder[ConwayPhase2.Observation]
    val serial = program(scripted, evaluator, o => { serialSeen += o; () }).serial
    val plan = program(scripted, evaluator, o => { parallelSeen += o; () }).prepare
    val landed = plan.resolve(plan.batches.flatten.reverse.map(plan.execute))
    assertEquals(landed, Right(serial))
    assertEquals(parallelSeen.result(), serialSeen.result())
    (serial, plan)

  private def applied(r: ConwayBlockRun.Result): PlutusStats = r match
    case Right(Right(a)) => a.plutus
    case other           => fail(s"not admitted: $other")

  private def refused(r: ConwayBlockRun.Result): Boolean = r match
    case Right(Left(_)) => true
    case _              => false

  test("a prepared full BBODY yields identical state, counters and ordered observations") {
    val (result, plan) = check(passing, block()(plain))
    val stats = applied(result)
    assertEquals(stats.succeeded, 3L)
    assertEquals(stats.scripts, 3L)
    assertEquals(plan.jobs.size, 3)
    assertEquals(plan.batches.map(_.size), Vector(3))
  }

  test("earlier script refusal precedes a later ordinary-rule refusal") {
    // the second transaction spends an input the state does not hold
    val (result, _) = check(failure, block(Set(ConwayScriptedBlocks.funding(1)))(plain))
    assert(refused(result), s"$result")
  }

  test("a later ordinary refusal is retained when earlier scripts succeed") {
    val (result, _) = check(passing, block(Set(ConwayScriptedBlocks.funding(1)))(plain))
    assert(refused(result), s"$result")
  }

  test("typed evaluator unavailability stays distinct for both validity flags") {
    val unsupported: ScriptEvaluator[Id] = _ =>
      EvalResult.Failure(
        EvalFailure.Unsupported(BackendFailure.StackExhausted),
        ExUnits.zero,
        Vector.empty
      )
    for scripted <- Vector(block()(plain), block()(invalid)) do
      val (result, _) = check(unsupported, scripted)
      assert(result.isLeft, s"an outage became a verdict: $result")
  }

  test("collateral effects of validly invalid transactions and their counters match") {
    val (result, _) = check(failure, block()(invalid))
    assertEquals(applied(result).failed, 3L)
  }

  test("missing and foreign completions are never accepted as successful verdicts") {
    val body = program(block()(plain), passing)
    val own = body.prepare
    val foreign = body.prepare
    assertEquals(own.resolve(Vector.empty), Right(body.serial))
    // another plan's completions, executed by its own evaluator, are not this plan's
    assert(foreign.jobs.nonEmpty)
    assertEquals(compileErrors("own.resolve(own.jobs.map(own.execute))"), "")
    assert(compileErrors("own.resolve(own.jobs.map(foreign.execute))").nonEmpty)
    assert(compileErrors("own.resolve(foreign.jobs.map(foreign.execute))").nonEmpty)
  }

  test("raw evaluator defects land as the original defect") {
    val defect = new IllegalStateException("test backend defect")
    val evaluator: ScriptEvaluator[Id] = _ => throw defect
    val plan = program(block()(plain), evaluator).prepare
    val results = plan.jobs.reverse.map(plan.execute)
    assert(plan.resolve(results).left.exists(_.cause eq defect))
  }

  test("block execution-unit limits reject before any machine starts") {
    // each redeemer declares the block's limit: together past it
    val limit = xyz.kd5ujc.scarab.ledger.era.AlonzoEraPParams
      .ppMaxBlockExUnitsL[xyz.kd5ujc.scarab.ledger.state.Conway]
      .get(ConwayScriptedBlocks.params)
      .units
    val scripted = block(declared = limit)(plain)
    val body = program(scripted, passing)
    val plan = body.prepare
    assertEquals(plan.jobs.size, 0)
    assertEquals(plan.resolve(Vector.empty), Right(program(scripted, passing).serial))
  }

  test("a dependent spend sees its producer's tentative output and lands the same state") {
    // the second transaction spends the first's output (17 ada and its token), minting another
    val dependent = block() { (i, made, spec) =>
      if i != 1 then spec
      else
        spec.copy(
          inputs = SortedSet(made(0).in(0)),
          outputs = Vector(
            Out(
              ConwayScriptedBlocks.payerAddress,
              14000000,
              assets = Some(ConwayScriptedBlocks.held(script, 2))
            )
          )
        )
    }
    val (result, plan) = check(passing, dependent)
    assertEquals(applied(result).succeeded, 3L)
    assertEquals(plan.batches.map(_.map(_.index)), Vector(Vector(0, 2), Vector(1)))
  }

  /** Whether `id` is among the bytes of `data`, walked with a stack of its own. */
  private def mentions(data: Vector[PlutusData], id: xyz.kd5ujc.scarab.codec.Bytes): Boolean =
    @scala.annotation.tailrec
    def go(stack: List[PlutusData]): Boolean = stack match
      case Nil                              => false
      case PlutusData.B(b) :: _ if b == id  => true
      case PlutusData.Constr(_, fs) :: rest => go(fs.toList ++ rest)
      case PlutusData.List(xs) :: rest      => go(xs.toList ++ rest)
      case PlutusData.Map(kvs) :: rest      => go(kvs.toList.flatMap((k, v) => List(k, v)) ++ rest)
      case _ :: rest                        => go(rest)
    go(data.toList)

  test("later worker defects cannot overtake an earlier actual script refusal") {
    val scripted = block()(plain)
    val defect = new IllegalArgumentException("later worker defect")
    // the first transaction's script fails; any other's is a raw defect
    val evaluator: ScriptEvaluator[Id] = request =>
      if mentions(request.args, scripted.ids(0)) then
        EvalResult.Failure(EvalFailure.OutOfBudget, ExUnits.zero, Vector.empty)
      else throw defect
    val body = program(scripted, evaluator)
    val plan = body.prepare
    assertEquals(plan.jobs.map(_.index), Vector(0, 1, 2))
    assertEquals(plan.resolve(plan.jobs.reverse.map(plan.execute)), Right(body.serial))
  }
