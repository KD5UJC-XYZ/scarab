// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import munit.FunSuite
import scalus.uplc.ProgramFlatCodec
import xyz.kd5ujc.scarab.plutus.{
  AmplifyingScripts,
  EvalFailure,
  EvalRequest,
  EvalResult,
  FlatProgram,
  Limits,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage,
  Weight
}
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Heap-bound verification for [[ScalusEvaluator]]'s program cache in a forked `-Xmx768m` JVM
  * (`plutusScalus / Test / testGrouping`), mirroring `ProgramCacheMemorySuite`.
  */
final class ScalusProgramCacheMemorySuite extends FunSuite:
  private given PlutusRelease = PlutusRelease.Plutus1_71

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val Size = 16_000
  private val Scripts = 512

  test("the heap is bounded by -Xmx768m in the forked JVM") {
    assert(Runtime.getRuntime.maxMemory <= 800L * 1024 * 1024, "must run in forked -Xmx768m JVM")
  }

  test("phase-1 validate of 512 distinct amplifying programs keeps none in cache") {
    val interpreter = new ScalusEvaluator.Interpreter()
    val refused = (0 until Scripts).iterator
      .map(v =>
        v -> interpreter.validate(PlutusLanguage.V1, 11, AmplifyingScripts.pairTree(Size, v))
      )
      .collect { case (v, Left(failure)) => v -> failure }
      .take(3)
      .toVector
    assertEquals(refused, Vector.empty)
    assertEquals(interpreter.held, (0, Weight.zero))
  }

  test("evaluating 512 distinct amplifying programs stays within the cache weight bound") {
    val interpreter = new ScalusEvaluator.Interpreter()
    val unavailable = (0 until Scripts).iterator
      .map { v =>
        val request = EvalRequest(
          PlutusLanguage.V1,
          11,
          AmplifyingScripts.pairTree(Size, v),
          Vector.fill(3)(PlutusData.unit),
          PlutusBoundaryCorpus.costModel(PlutusLanguage.V1, 11),
          PlutusBoundaryCorpus.budget
        )
        val result = interpreter.evaluate(request)
        val (_, weight) = interpreter.held
        assert(
          !weight.exceeds(ScalusEvaluator.Programs.weight),
          s"after script $v cache weight ${weight.toLong} exceeded ${ScalusEvaluator.Programs.weight.toLong}"
        )
        v -> result
      }
      .collect { case (v, EvalResult.Failure(EvalFailure.Unsupported(why), _, _)) => v -> why }
      .take(3)
      .toVector
    assertEquals(unavailable, Vector.empty)
    val (kept, weight) = interpreter.held
    val first = AmplifyingScripts.pairTree(Size, 0)
    val flat = ScalusScriptBytes.unwrapDefiniteByteString(first.toArray).get._1
    val each = ScalusProgramWeight.entry(first, ProgramFlatCodec.decodeFlat(flat), Weight.unbounded)
    println(
      s"Scalus: $Scripts large programs evaluated: $kept kept, weighing ${weight.toLong} bytes in all, " +
        s"${each.toLong} each"
    )
    assert(kept >= 1, "at least the most recent program is kept")
    assert(kept < Scripts, s"expected eviction below $Scripts, got $kept")
  }

  test("evaluating 512 distinct variable-heavy programs stays within the cache weight bound") {
    import xyz.kd5ujc.scarab.plutus.FlatProgram.*

    // Build a shallow balanced binary tree of Apply nodes whose leaves are Term.Var(1) (bound by
    // the enclosing Lam), producing ~2^14 = 16,384 Term.Var nodes per script with unique variant tag.
    def varTree(depth: Int, variant: Int): Tm =
      def go(d: Int): Tm =
        if d <= 0 then Var(1)
        else
          val sub = go(d - 1)
          Ap(sub, sub)
      // Wrap in 3 Lams (V1 args) + 1 Lam returning unit so evaluation succeeds quickly while the
      // decoded AST retains all Term.Var + NamedDeBruijn + String allocations.
      Lam(Lam(Lam(Ap(Lam(unit), Ap(go(depth), integer(variant.toLong))))))

    val interpreter = new ScalusEvaluator.Interpreter()
    val varScripts = 256
    val unavailable = (0 until varScripts).iterator
      .map { v =>
        val script = FlatProgram.script((1, 0, 0), varTree(13, v))
        val request = EvalRequest(
          PlutusLanguage.V1,
          11,
          script,
          Vector.fill(3)(PlutusData.unit),
          PlutusBoundaryCorpus.costModel(PlutusLanguage.V1, 11),
          PlutusBoundaryCorpus.budget
        )
        val result = interpreter.evaluate(request)
        val (_, weight) = interpreter.held
        assert(
          !weight.exceeds(ScalusEvaluator.Programs.weight),
          s"after var-heavy script $v cache weight ${weight.toLong} exceeded ${ScalusEvaluator.Programs.weight.toLong}"
        )
        v -> result
      }
      .collect { case (v, EvalResult.Failure(EvalFailure.Unsupported(why), _, _)) => v -> why }
      .take(3)
      .toVector
    assertEquals(unavailable, Vector.empty)
    val (kept, weight) = interpreter.held
    val sample = FlatProgram.script((1, 0, 0), varTree(13, 0))
    val flat = ScalusScriptBytes.unwrapDefiniteByteString(sample.toArray).get._1
    val each =
      ScalusProgramWeight.entry(sample, ProgramFlatCodec.decodeFlat(flat), Weight.unbounded)
    // Independent lower bound discriminating the corrected Term.Var allocation charge (88B + name)
    // from the old undercounted 56B charge: 8,192 Term.Var leaves + 8,191 Apply nodes exceed 1.1 MiB
    // under the corrected charge (vs ~910 KiB under the old 56B charge).
    assert(
      each.toLong >= 1_100_000L,
      s"expected variable-heavy entry weight >= 1,100,000 bytes (was ${each.toLong})"
    )
    // With a 3 MiB cap, at most 2 entries (~1.26 MiB each) fit (under the old 56B charge 3 would fit).
    val tight = new ScalusEvaluator.Interpreter(Limits(entries = 64, weight = Weight.mebibytes(3)))
    for v <- 0 until 6 do
      val _ = tight.evaluate(
        EvalRequest(
          PlutusLanguage.V1,
          11,
          FlatProgram.script((1, 0, 0), varTree(13, v)),
          Vector.fill(3)(PlutusData.unit),
          PlutusBoundaryCorpus.costModel(PlutusLanguage.V1, 11),
          PlutusBoundaryCorpus.budget
        )
      )
    assert(
      tight.held._1 <= 2,
      s"expected <= 2 variable-heavy entries in 3 MiB cache, got ${tight.held._1}"
    )
    println(
      s"Scalus var-heavy: $varScripts programs evaluated: $kept kept, weighing ${weight.toLong} bytes in all, " +
        s"${each.toLong} each"
    )
    assert(kept >= 1 && kept < varScripts, s"expected variable-heavy eviction, got kept=$kept")
  }
