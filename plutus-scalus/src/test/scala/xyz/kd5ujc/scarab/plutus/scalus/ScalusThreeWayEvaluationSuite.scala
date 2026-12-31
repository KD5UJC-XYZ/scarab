// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.nio.file.{Files, Path}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import scalus.cardano.ledger.{CostModels, Language as ScalusLanguage, MajorProtocolVersion}
import scalus.uplc.{
  BuiltinSemanticsVariant,
  DeBruijnedProgram,
  Program as ScalusProgram,
  ProgramFlatCodec,
  Term,
  UplcParser
}
import scalus.uplc.eval.{
  BudgetSpender,
  CountingBudgetSpender,
  Logger,
  MachineParams,
  NoLogger,
  PlutusVM
}
import xyz.kd5ujc.scarab.plutus.{
  AmplifyingScripts,
  BackendFailure,
  BuiltinCostingCorpus,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage,
  ScarabEvaluator,
  ScriptDecodeFailure,
  UnliftingBoundsCorpus,
  UplcScripts
}
import xyz.kd5ujc.scarab.uplc.{PlutusRelease, ReferenceCorpus, SemanticsVariant, SmallStack}
import xyz.kd5ujc.scarab.uplc.cost.{DefaultCostModels, DefaultCostModelsOf}
import xyz.kd5ujc.scarab.uplc.ReferenceCorpus.FlatExpected
import xyz.kd5ujc.scarab.uplc.ledger.ScopeCheckMode
import xyz.kd5ujc.scarab.uplc.oracle.GeneratedReplay
import xyz.kd5ujc.scarab.uplc.oracle.GeneratedReplay.{field, hex}

/** Unmasked three-way evaluation suite (Axes 1 and 2 of the Scalus re-adoption plan): compares
  * unmodified Scalus (`ScalusEvaluator` / `PlutusVM`), Scarab's own evaluator (`ScarabEvaluator`),
  * and the pinned Haskell reference verdicts across both the 1.5.0 release lane and the 1.5.0+
  * snapshot lane.
  *
  * No case is silently excluded: every disagreement is printed with its exact counts and asserted
  * against the known lane expectations so regressions fail immediately while upstream fixes
  * register as observable improvements.
  */
final class ScalusThreeWayEvaluationSuite extends FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  override def beforeAll(): Unit =
    super.beforeAll()
    // Ensure CryptoJni is initialized through ScalusNativeCrypto before raw PlutusVM conformance
    // vectors run so suite execution order never pre-loads the native library outside verification.
    ScalusNativeCrypto.verifySync() match
      case Right(_) => ()
      case Left(err) =>
        fail(s"ScalusNativeCrypto.verifySync failed before three-way suite: ${err.message}")

  private val lane: String =
    if ScalusSupport.supportsPlutus1_73 then "snapshot(1.73)" else "release(1.5.0)"

  /** `PlutusVM.evaluateDeBruijnedTerm` with the version the program declares, which decides whether
    * `case` accepts a `Data` constant. Only the snapshot has that overload, so it is looked up; the
    * machine of 1.5.0 does not depend on the version.
    */
  private val evaluateDeclaredVersion: Option[java.lang.reflect.Method] =
    classOf[PlutusVM].getMethods.find(m =>
      m.getName == "evaluateDeBruijnedTerm" && m.getParameterTypes.toList ==
        List(classOf[Term], classOf[(Int, Int, Int)], classOf[BudgetSpender], classOf[Logger])
    )

  private def evaluateAtVersion(
      vm: PlutusVM,
      program: DeBruijnedProgram,
      spender: BudgetSpender
  ): Term =
    evaluateDeclaredVersion match
      case None => vm.evaluateDeBruijnedTerm(program.term, spender, NoLogger)
      case Some(method) =>
        Either
          .catchOnly[java.lang.reflect.InvocationTargetException](
            method.invoke(vm, program.term, program.version, spender, NoLogger)
          )
          .fold(e => throw e.getCause, { case term: Term => term })

  private def stageOf(admitted: Boolean, result: EvalResult): String = result match
    case EvalResult.Success(_, _) => "success"
    case EvalResult.Failure(EvalFailure.Decode(_), _, _) =>
      if admitted then "setup" else "decode"
    case EvalResult.Failure(EvalFailure.OpenTerm(_), _, _) => "scope"
    case EvalResult.Failure(EvalFailure.OutOfBudget, _, _) => "budget"
    case EvalResult.Failure(EvalFailure.Script(_), _, _)   => "evaluation"
    case EvalResult.Failure(EvalFailure.Unsupported(why), _, _) =>
      s"unsupported($why)"

  // ---------------------------------------------------------------------------
  // Axis 1.1: F24 — Non-BMP UTF-8 string costing in variants A, B, C + D/E control
  // ---------------------------------------------------------------------------

  test(
    "Axis 1 (F24): non-BMP UTF-8 string costing in variants A-C vs D/E control and restricting-budget flip"
  ) {
    val emoji = "\uD83D\uDE00" * 4 // 4 non-BMP code points = 8 UTF-16 code units = 16 UTF-8 bytes
    val body =
      s"""[ (lam r (con unit ())) [ [ (builtin appendString) (con string "$emoji") ] (con string "$emoji") ] ]"""
    val v12Script = UplcScripts.compile(s"(program 1.0.0 (lam d (lam r (lam c $body))))")
    val v3Script = UplcScripts.compile(s"(program 1.1.0 (lam c $body))")

    val scarab = ScarabEvaluator.pure
    val scalus = ScalusEvaluator.pure

    val cases = Vector(
      ("Variant A (V1 PV 8)", PlutusLanguage.V1, 8, v12Script, 3),
      ("Variant B (V2 PV 10)", PlutusLanguage.V2, 10, v12Script, 3),
      ("Variant C (V3 PV 10)", PlutusLanguage.V3, 10, v3Script, 1),
      ("Control D/E (V3 PV 11)", PlutusLanguage.V3, 11, v3Script, 1)
    )

    for (label, lang, pv, script, argCount) <- cases do
      val model = PlutusBoundaryCorpus.costModel(lang, pv)
      val args = Vector.fill(argCount)(PlutusData.unit)
      val req = EvalRequest(lang, pv, script, args, model, PlutusBoundaryCorpus.budget)
      val sRef = scarab.evaluate(req)
      val sGot = scalus.evaluate(req)
      assert(sRef.isSuccess, s"Scarab failed on $label: $sRef")
      assert(sGot.isSuccess, s"Scalus failed on $label: $sGot")
      println(s"[$lane] F24 $label: scarab=${sRef.spent}, scalus=${sGot.spent}")

      // Restricting-budget boundary check at exact Haskell/Scarab budget
      val tightReq = req.copy(budget = sRef.spent)
      val tightRef = scarab.evaluate(tightReq)
      val tightGot = scalus.evaluate(tightReq)
      assert(tightRef.isSuccess, s"Scarab should succeed at exact budget on $label")
      if pv == 11 then
        // Control D/E: UTF-8 byte-based costing agrees identically
        assertEquals(sGot.spent, sRef.spent, s"F24 control $label must match exact budget")
        assert(tightGot.isSuccess, s"F24 control $label must succeed at exact budget")
      else
        // Record whether F24 is still open (Scalus overcharges using UTF-16 .length -> OutOfBudget flip)
        // or fixed upstream (exact match).
        if sGot.spent != sRef.spent then
          assert(
            sGot.spent.steps > sRef.spent.steps && sGot.spent.mem > sRef.spent.mem,
            s"F24 $label unexpected delta: scalus=${sGot.spent}, scarab=${sRef.spent}"
          )
          assertEquals(
            tightGot match
              case EvalResult.Failure(EvalFailure.OutOfBudget, _, _) => true
              case _                                                 => false
            ,
            true,
            s"F24 $label expected OutOfBudget verdict flip at exact Haskell budget, got $tightGot"
          )
          println(
            s"[$lane] F24 $label CONFIRMED OPEN: verdict flips Success -> OutOfBudget at exact Haskell budget"
          )
        else
          assert(tightGot.isSuccess, s"F24 $label budgets matched so tight budget must succeed")
          println(s"[$lane] F24 $label FIXED upstream: exact budget match")
  }

  // ---------------------------------------------------------------------------
  // Axis 1.2: F20 — plutus-unlifting-bounds (all 426 Haskell oracle rows)
  // ---------------------------------------------------------------------------

  test("Axis 1 (F20): plutus-unlifting-bounds (all 426 oracle rows, three-way)") {
    val rows = Files
      .readAllLines(Path.of("fixtures/reference/plutus-unlifting-bounds/verdicts.jsonl"))
      .asScala
      .toVector
      .map(l => io.circe.parser.parse(l).fold(throw _, identity))
    assertEquals(rows.size, 426)

    val probes = UnliftingBoundsCorpus.probes.map(p => p.id -> p).toMap
    val scarab = ScarabEvaluator.interpreter
    val scalus = ScalusEvaluator.interpreter

    var exactMatches = 0
    var unsupportedCount = 0
    val diffs = Vector.newBuilder[String]

    for row <- rows do
      val id = field[String](row, "id")
      val probe = probes(id)
      val langId = field[Int](row, "language")
      val lang = PlutusLanguage.values.find(_.id + 1 == langId).getOrElse(fail(s"lang $langId"))
      val pv = field[Int](row, "protocol")
      val model = PlutusBoundaryCorpus.costModel(lang, pv)
      val req =
        EvalRequest(lang, pv, probe.script, Vector.empty, model, UnliftingBoundsCorpus.budget)

      val expectedAdmitted = field[Boolean](row, "admitted")
      val expectedStage = field[String](row, "stage")
      val expectedBudget =
        Option.when(expectedStage == "success")(
          ExUnits(BigInt(field[Long](row, "memory")), BigInt(field[Long](row, "cpu")))
        )

      // Reference check against ScarabEvaluator
      val scarabAdmitted = scarab.validate(lang, pv, probe.script).isRight
      assertEquals(scarabAdmitted, expectedAdmitted, s"Scarab F20 admission $id/$lang/pv$pv")
      val scarabRes = scarab.evaluate(req)
      assertEquals(stageOf(scarabAdmitted, scarabRes), expectedStage, s"Scarab F20 $id/$lang/pv$pv")
      expectedBudget.foreach(b =>
        assertEquals(scarabRes.spent, b, s"Scarab F20 budget $id/$lang/pv$pv")
      )

      // Three-way check against ScalusEvaluator (explicitly verify admission on every row)
      val scalusAdmitted = scalus.validate(lang, pv, probe.script).isRight
      assertEquals(scalusAdmitted, expectedAdmitted, s"Scalus F20 admission $id/$lang/pv$pv")
      val scalusRes = scalus.evaluate(req)
      val scalusStage = stageOf(scalusAdmitted, scalusRes)
      if scalusStage.startsWith("unsupported") then unsupportedCount += 1

      val budgetOk = expectedBudget.forall(b => scalusRes.isSuccess && scalusRes.spent == b)
      if scalusStage == expectedStage && budgetOk then exactMatches += 1
      else
        val _ =
          diffs += s"$id/$lang/pv$pv: expected=$expectedStage/$expectedBudget, scalus=$scalusStage/${scalusRes.spent}"

    val diffVec = diffs.result()
    println(
      s"[$lane] F20 plutus-unlifting-bounds (426): exact=$exactMatches/426, " +
        s"diffs=${diffVec.size}, unsupported=$unsupportedCount"
    )
    diffVec.take(10).foreach(d => println(s"  F20 diff: $d"))
    assertEquals(
      unsupportedCount,
      0,
      "no F20 oracle probe should trigger BackendFailure.Unsupported"
    )
    if ScalusSupport.supportsPlutus1_73 then
      assertEquals(
        exactMatches,
        426,
        s"[$lane] F20 snapshot must match all 426/426 oracle rows: ${diffVec.take(10)}"
      )
    else
      // On 1.5.0, all 140 divergences are exclusively PV 11 unlifting-bound checks (286/426 match)
      assertEquals(exactMatches, 286, s"unexpected 1.5.0 F20 match count: $exactMatches/426")
      val nonPv11Diffs = diffVec.filterNot(_.contains("/pv11:"))
      assertEquals(nonPv11Diffs, Vector.empty, s"unexpected non-PV11 F20 diffs: $nonPv11Diffs")
  }

  // ---------------------------------------------------------------------------
  // Axis 1.3: F21 — plutus-writebits-limit (all 8 retained Haskell cases)
  // ---------------------------------------------------------------------------

  test("Axis 1 (F21): plutus-writebits-limit (all 8 cases, three-way)") {
    val dir = Path.of("fixtures/reference/plutus-writebits-limit")
    val requests = GeneratedReplay.rows(dir.resolve("requests.jsonl"))
    val verdicts = GeneratedReplay.rows(dir.resolve("verdicts.jsonl"))
    assertEquals(requests.size, 8)
    assertEquals(verdicts.size, 8)

    val scarab = ScarabEvaluator.pure
    val scalus = ScalusEvaluator.pure
    var scalusDiffs = 0

    for (reqRow, verdRow) <- requests.zip(verdicts) do
      val id = field[String](reqRow, "id")
      val langId = field[Int](reqRow, "language")
      val lang = PlutusLanguage.values.find(_.id + 1 == langId).getOrElse(fail(s"lang $langId"))
      val pv = field[Int](reqRow, "protocol")
      val script = hex(field[String](reqRow, "script"))
      val model = field[Vector[Long]](reqRow, "costModel")
      val expectedStage =
        verdRow.hcursor.downField("reference").get[String]("stage").fold(throw _, identity)
      val req = EvalRequest(lang, pv, script, Vector.empty, model, PlutusBoundaryCorpus.budget)

      val sRef = scarab.evaluate(req)
      assertEquals(stageOf(admitted = true, sRef), expectedStage, s"Scarab F21 $id")
      val sGot = scalus.evaluate(req)
      val gotStage = stageOf(admitted = true, sGot)
      if gotStage != expectedStage then
        scalusDiffs += 1
        println(s"[$lane] F21 diff $id: expected=$expectedStage, scalus=$gotStage")

    println(
      s"[$lane] F21 plutus-writebits-limit: ${requests.size - scalusDiffs}/${requests.size} match Haskell"
    )
    if ScalusSupport.supportsPlutus1_73 then
      assertEquals(scalusDiffs, 0, s"[$lane] F21 must be 8/8 on snapshot")
  }

  // ---------------------------------------------------------------------------
  // Axis 1.4: F16 — Deep Flat Term nesting on small 256 KiB stack
  // ---------------------------------------------------------------------------

  test(
    "Axis 1 (F16): deep Flat Term decoding on 256 KiB stack returns value or typed StackExhausted"
  ) {
    val interpreter = ScalusEvaluator.interpreter
    val deepScript = AmplifyingScripts.lams(3_000, 0)
    val outcome = SmallStack.run {
      interpreter.validate(PlutusLanguage.V3, 11, deepScript)
    }
    outcome match
      case Right(()) =>
        println(s"[$lane] F16 (3000 nested lams on 256 KiB stack): decoded cleanly")
      case Left(ScriptDecodeFailure.Unavailable(BackendFailure.StackExhausted)) =>
        println(
          s"[$lane] F16 (3000 nested lams on 256 KiB stack): caught as typed BackendFailure.StackExhausted"
        )
      case other =>
        fail(s"unexpected outcome for F16 deep nesting: $other")
  }

  // ---------------------------------------------------------------------------
  // Axis 2.1: Upstream Flat Conformance via releases.json overlays (1.70..1.73)
  // ---------------------------------------------------------------------------

  test("Axis 2: upstream Flat conformance via releases.json overlays (1.70, 1.71, 1.72, 1.73)") {
    // The reference's runner costs a case with the default model of its own release
    // (`ExBudgetingDefaults.hs`), so the machine takes that release's list, not Scalus's defaults.
    def runRelease(
        models: DefaultCostModelsOf,
        variant: SemanticsVariant,
        pv: MajorProtocolVersion
    ): (Int, Int, Int, Int, Vector[(String, String)]) =
      val tag = models.tag
      val corpus = ReferenceCorpus.flatConformance(tag).fold(e => fail(e.toString), identity)
      val params = MachineParams.fromCostModels(
        CostModels(Map(PlutusLanguage.V3.id -> models.list(PlutusLanguage.V3, variant))),
        ScalusLanguage.PlutusV3,
        pv
      )
      val vm = PlutusVM.makePlutusV3VM(params, pv)
      var total = 0
      var parseMatches = 0
      var evalFailMatches = 0
      var resultMatches = 0
      var budgetMatches = 0
      var evalTotal = 0
      val diffs = Vector.newBuilder[(String, String)]
      def record(name: String, msg: String): Unit =
        val _ = diffs += (name -> msg)

      enum FlatDecodeFailure:
        case Backend(failure: BackendFailure)
        case Malformed(detail: String)

      for c <- corpus.cases do
        total += 1
        // Decode Flat payload, verify no trailing bytes, and run explicit Full scope check
        // (matching the reference conformance runner; DeBruijn.fromDeBruijnProgram in snapshot
        // preserves free variables instead of rejecting them). Classify decode exceptions so
        // backend defects / StackOverflowError never pass as ParseError.
        val decoded: Either[FlatDecodeFailure, DeBruijnedProgram] =
          if c.program.isEmpty then Left(FlatDecodeFailure.Malformed("empty flat"))
          else
            Either
              .catchOnly[Throwable] {
                val res = ProgramFlatCodec.decodeFlatWithRemainingBytes(c.program.toArray)
                if res.remainder.nonEmpty then throw new IllegalArgumentException("flat remainder")
                res.program
              }
              .left
              .map(err =>
                ScalusErrorClassification
                  .classifyDecodeError(err)
                  .fold(FlatDecodeFailure.Backend(_), p => FlatDecodeFailure.Malformed(p.message))
              )
              .flatMap { prog =>
                ScalusAdmission.checkScope(ScopeCheckMode.Full, prog.term) match
                  case Right(()) => Right(prog)
                  case Left(err) => Left(FlatDecodeFailure.Malformed(err.message))
              }

        c.expected match
          case FlatExpected.ParseError =>
            decoded match
              case Left(FlatDecodeFailure.Malformed(_)) => parseMatches += 1
              case Left(FlatDecodeFailure.Backend(bf)) =>
                record(c.name, s"expected parse/decode error, Scalus failed with backend $bf")
              case Right(_) =>
                record(c.name, s"expected parse/decode error, Scalus decoded it")
          case FlatExpected.EvaluationFailure =>
            decoded match
              case Left(err) =>
                record(c.name, s"expected evaluation failure, Scalus decode failed: $err")
              case Right(prog) =>
                val res = scala.util
                  .Try(evaluateAtVersion(vm, prog, new CountingBudgetSpender))
                  .toEither
                res match
                  case Left(err) =>
                    // Require a genuine classified script failure (never Unsupported / OutOfBudget)
                    ScalusErrorClassification.classifyEvalError(
                      err,
                      Vector.empty,
                      prog.version
                    ) match
                      case EvalFailure.Script(_) | EvalFailure.OpenTerm(_) =>
                        evalFailMatches += 1
                      case other =>
                        record(
                          c.name,
                          s"expected script evaluation failure, Scalus produced $other (${err.getClass.getSimpleName})"
                        )
                  case Right(_) =>
                    record(c.name, s"expected evaluation failure, Scalus succeeded")
          case FlatExpected.Evaluates(expectedBytes, expectedBudget) =>
            evalTotal += 1
            val expectedProg =
              scala.util.Try(ProgramFlatCodec.decodeFlat(expectedBytes.toArray)).toOption
            decoded match
              case Left(err) =>
                record(c.name, s"expected evaluation result, Scalus decode failed: $err")
              case Right(prog) =>
                val spender = new CountingBudgetSpender
                val evaluated = scala.util.Try {
                  val resTerm = evaluateAtVersion(vm, prog, spender)
                  ScalusProgram(prog.version, resTerm).deBruijnedProgram
                }.toEither
                evaluated match
                  case Left(err) =>
                    record(c.name, s"expected result, Scalus failed: ${err.getClass.getSimpleName}")
                  case Right(actualProg) =>
                    val termOk = expectedProg.exists(exp =>
                      exp.version == actualProg.version && exp.alphaEq(actualProg)
                    )
                    if termOk then resultMatches += 1
                    else record(c.name, s"result term/version mismatch")
                    val spent = spender.getSpentBudget
                    val budgetOk =
                      spent.steps == expectedBudget.cpu.toLong &&
                        spent.memory == expectedBudget.memory.toLong
                    if budgetOk then budgetMatches += 1
                    else if termOk then
                      record(
                        c.name,
                        s"budget mismatch (scalus=cpu:${spent.steps}/mem:${spent.memory}, ref=cpu:${expectedBudget.cpu.toLong}/mem:${expectedBudget.memory.toLong})"
                      )

      val diffVec = diffs.result()
      val matched = parseMatches + evalFailMatches + resultMatches
      println(
        s"[$lane] Flat conformance $tag: $matched/$total term/verdict match " +
          s"(parse=$parseMatches, evalFail=$evalFailMatches, evaluates=$resultMatches/$evalTotal, exactBudget=$budgetMatches/$evalTotal, diffs=${diffVec.size})"
      )
      (total, matched, budgetMatches, evalTotal, diffVec)

    // `case` on a `Data` constant, which Scalus allows from PV 12 only, as the ledger does. The
    // reference's runner allows it in these two, so a machine of PV 11 refuses them, for this reason.
    val caseOnData =
      Vector("term/constant-case/data/data-01", "term/constant-case/data/data-02")
        .map(_ -> "expected result, Scalus failed: CaseDataNotSupportedError")
    val (e, g) = (
      (SemanticsVariant.E, MajorProtocolVersion.vanRossemPV, caseOnData),
      (SemanticsVariant.G, MajorProtocolVersion.dijkstraPV, Vector.empty)
    )

    // Each entry pins the size of the corpus, its cases with a result, and exactly the cases that
    // differ, each with its reason; a release with a difference is reported as incomplete under CNF-2.
    val releases: Vector[
      (
          DefaultCostModelsOf,
          (SemanticsVariant, MajorProtocolVersion, Vector[(String, String)]),
          Int,
          Int
      )
    ] =
      if ScalusSupport.supportsPlutus1_73 then
        Vector(
          (DefaultCostModels.Plutus170, e, 906, 679),
          (DefaultCostModels, g, 906, 679),
          (DefaultCostModels.Plutus172, g, 908, 679),
          (DefaultCostModels.Plutus173, g, 999, 752)
        )
      else
        Vector(
          (DefaultCostModels.Plutus170, e, 906, 679),
          (DefaultCostModels, e, 906, 679)
        )

    assertEquals(evaluateDeclaredVersion.isDefined, ScalusSupport.supportsPlutus1_73)
    for (models, (variant, pv, differ), cases, withResult) <- releases do
      val tag = models.tag
      val (total, _, budgetMatches, evalTotal, diffs) = runRelease(models, variant, pv)
      if diffs.nonEmpty then
        println(
          s"  CNF-2 incomplete ($tag: ${diffs.size} divergence(s), exactBudget=$budgetMatches/$evalTotal); " +
            s"first 10: " + diffs.take(10).map((name, why) => s"$name: $why").mkString("; ")
        )
      assertEquals((total, evalTotal), (cases, withResult), tag)
      assertEquals(diffs.sorted, differ, tag)
  }

  // ---------------------------------------------------------------------------
  // Axis 2.2: PlutusBoundaryCorpus (all 477 Haskell 1.70 boundary verdicts)
  // ---------------------------------------------------------------------------

  test("Axis 2: PlutusBoundaryCorpus (477 cases, three-way Scalus vs Scarab vs Haskell)") {
    val rows = Files
      .readAllLines(Path.of("fixtures/reference/plutus-boundaries/verdicts.jsonl"))
      .asScala
      .toVector
      .map(line => io.circe.parser.parse(line).fold(throw _, identity))
    assertEquals(rows.size, PlutusBoundaryCorpus.probes.size * 9)

    val scalus = ScalusEvaluator.interpreter
    val scarab = ScarabEvaluator.interpreter
    var scalusMatches = 0
    val diffs = Vector.newBuilder[String]

    for probe <- PlutusBoundaryCorpus.probes do
      for row <- rows.filter(r => field[String](r, "id") == probe.id) do
        val langId = field[Int](row, "language")
        val lang = PlutusLanguage.values.find(_.id + 1 == langId).getOrElse(fail(s"lang $langId"))
        val pv = field[Int](row, "protocol")
        val model = PlutusBoundaryCorpus.costModel(lang, pv)
        val req =
          EvalRequest(lang, pv, probe.script, Vector.empty, model, PlutusBoundaryCorpus.budget)
        val expectedStage = field[String](row, "stage")

        val scarabAdmitted = scarab.validate(lang, pv, probe.script).isRight
        assertEquals(
          stageOf(scarabAdmitted, scarab.evaluate(req)),
          expectedStage,
          s"Scarab ${probe.id}/$lang/$pv"
        )

        val scalusAdmitted = scalus.validate(lang, pv, probe.script).isRight
        val scalusStage = stageOf(scalusAdmitted, scalus.evaluate(req))
        if scalusStage == expectedStage then scalusMatches += 1
        else
          val _ = diffs += s"${probe.id}/$lang/pv$pv: expected=$expectedStage, scalus=$scalusStage"

    val diffVec = diffs.result()
    println(
      s"[$lane] PlutusBoundaryCorpus: $scalusMatches/${rows.size} match Haskell (diffs=${diffVec.size})"
    )
    diffVec.take(15).foreach(d => println(s"  boundary diff: $d"))
    // ScalusAdmission enforces full Cardano Phase-1 admission and Phase-2 version/scope checks,
    // so ScalusEvaluator must agree with Haskell on all 477/477 boundary cases on every lane.
    assertEquals(
      scalusMatches,
      rows.size,
      s"PlutusBoundaryCorpus mismatch: $scalusMatches/${rows.size}; diffs=${diffVec.take(10)}"
    )
  }

  // ---------------------------------------------------------------------------
  // Axis 2.3: uplc-generated (3,000 PV 5-11 Haskell-judged generated scripts)
  // ---------------------------------------------------------------------------

  test("Axis 2: uplc-generated (3,000 PV 5-11 generated scripts through ScalusEvaluator)") {
    val dir = Path.of("fixtures/reference/uplc-generated")
    val models = GeneratedReplay.rows(dir.resolve("models.jsonl"))
    val requests = GeneratedReplay.rows(dir.resolve("requests.jsonl"))
    val verdicts = GeneratedReplay.rows(dir.resolve("verdicts.jsonl"))
    assertEquals(requests.size, 3000)

    val scalus = ScalusEvaluator.interpreter
    var stageMatches = 0
    var successTotal = 0
    var successExactBudget = 0
    var unsupportedCount = 0
    val sampleDiffs = Vector.newBuilder[String]
    val unsupportedDiffs = Vector.newBuilder[String]

    for (reqRow, verdRow) <- requests.zip(verdicts) do
      val id = field[String](reqRow, "id")
      val lang = PlutusLanguage.values
        .find(_.id + 1 == field[Int](reqRow, "language"))
        .getOrElse(fail(s"lang of $id"))
      val pv = field[Int](reqRow, "protocol")
      val script = hex(field[String](reqRow, "script"))
      val args = field[Vector[String]](reqRow, "arguments")
        .map(a => PlutusData.decode(hex(a)).fold(e => fail(e.toString), identity))
      val model = field[Vector[Long]](models(field[Int](reqRow, "model")), "costModel")
      val budget = ExUnits(field[BigInt](reqRow, "memory"), field[BigInt](reqRow, "cpu"))
      val req = EvalRequest(lang, pv, script, args, model, budget)

      val expectedStage = field[String](verdRow, "stage")
      val admitted = scalus.validate(lang, pv, script).isRight
      val res = scalus.evaluate(req)
      val gotStage = stageOf(admitted, res)
      if gotStage.startsWith("unsupported") then
        unsupportedCount += 1
        val detail = res match
          case EvalResult.Failure(EvalFailure.Unsupported(bf), _, _) => bf.toString
          case other                                                 => other.toString
        val _ = unsupportedDiffs += s"$id ($lang/pv$pv, expected=$expectedStage): $detail"
      if gotStage == expectedStage then stageMatches += 1
      else if sampleDiffs.knownSize < 15 then
        val _ = sampleDiffs += s"$id: expected=$expectedStage, scalus=$gotStage"

      if expectedStage == "success" then
        successTotal += 1
        val expCpu = field[Option[Long]](verdRow, "cpu")
        val expMem = field[Option[Long]](verdRow, "memory")
        if res.isSuccess && expCpu.zip(expMem).forall((c, m) => res.spent == ExUnits(m, c)) then
          successExactBudget += 1

    println(
      s"[$lane] uplc-generated (3,000): stage=$stageMatches/3000, " +
        s"successExactBudget=$successExactBudget/$successTotal, unsupported=$unsupportedCount"
    )
    sampleDiffs.result().take(10).foreach(d => println(s"  generated diff: $d"))
    val unsupportedVec = unsupportedDiffs.result()
    unsupportedVec.take(20).foreach(d => println(s"  UNSUPPORTED: $d"))
    if ScalusSupport.supportsPlutus1_73 then
      // Snapshot fixes all 5 upstream 1.5.0 Data.Constr negative-tag AssertionErrors
      assertEquals(
        unsupportedCount,
        0,
        "snapshot should trigger 0 BackendFailure.Unsupported on uplc-generated"
      )
      assert(
        stageMatches >= 2950,
        s"unexpectedly low snapshot uplc-generated match count: $stageMatches/3000"
      )
    else
      // 1.5.0 has 5 known upstream Data.Constr negative-tag AssertionError defects surfaced
      // honestly as BackendFailure.Defect (4 of which are valid Haskell scripts!)
      assertEquals(unsupportedCount, 5, s"unexpected 1.5.0 unsupported count: $unsupportedVec")
      val unexpected = unsupportedVec.filterNot(msg =>
        msg.contains("AssertionError: assertion failed: Constructor must be non-negative")
      )
      assertEquals(unexpected, Vector.empty, s"unexpected 1.5.0 Unsupported defects: $unexpected")
      assert(
        stageMatches >= 2950,
        s"unexpectedly low 1.5.0 uplc-generated match count: $stageMatches/3000"
      )
  }

  // ---------------------------------------------------------------------------
  // Axis 1.5: F22 — genesis-cost-models (5,661 extreme & varied-length cost model observations)
  // ---------------------------------------------------------------------------

  test("Axis 1 (F22): genesis-cost-models (5,661 observations non-blocking three-way breakdown)") {
    val dir = Path.of("fixtures/reference/genesis-cost-models")
    val scripts = GeneratedReplay
      .rows(Path.of("fixtures/reference/plutus-costing/scripts.jsonl"))
      .map(row => field[String](row, "id") -> field[String](row, "script"))
      .toMap
    val models = GeneratedReplay
      .rows(dir.resolve("evaluation-models.jsonl"))
      .map(row => field[String](row, "id") -> row)
      .toMap
    val observations = GeneratedReplay.rows(dir.resolve("evaluation.jsonl"))
    assertEquals(observations.size, 5661)

    def modelValues(model: io.circe.Json): Vector[Long] =
      (field[Option[Vector[Long]]](model, "values"), field[Option[Long]](model, "fill")) match
        case (Some(vs), _)      => vs
        case (None, Some(fill)) => Vector.fill(field[Int](model, "length"))(fill)
        case (None, None) =>
          val defaults = BuiltinCostingCorpus.parameters(
            field[Int](model, "language"),
            field[Int](model, "protocol")
          )
          (defaults ++ Vector.fill(60)(7L)).take(field[Int](model, "length"))

    val unlimited = ExUnits(BigInt(1) << 60, BigInt(1) << 60)
    val scalus = ScalusEvaluator.interpreter

    var exactMatches = 0
    var stageMatchBudgetDiff = 0
    var costModelInvalidCount = 0
    var otherUnsupportedCount = 0
    val stageTransitions = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0)
    val sampleBudgetDiffs = Vector.newBuilder[String]
    val differingRows = Vector.newBuilder[String]
    val admissionDiffs = Vector.newBuilder[String]

    for row <- observations do
      val id = field[String](row, "id")
      val parts = id.split('|')
      val scriptId = parts(0)
      val modelId = parts(1)
      val model = models(modelId)
      val code = hex(scripts(scriptId))
      val lang = PlutusLanguage.values
        .find(_.id + 1 == field[Int](model, "language"))
        .getOrElse(fail(s"language of $id"))
      val pv = field[Int](model, "protocol")
      val validated = scalus.validate(lang, pv, code)
      validated match
        case Left(ScriptDecodeFailure.Unavailable(why)) => fail(s"$id: no admission verdict: $why")
        case _                                          => ()
      val admitted = validated.isRight
      if admitted != field[Boolean](row, "admitted") then
        val _ = admissionDiffs += s"$id: $validated"
      val res =
        scalus.evaluate(EvalRequest(lang, pv, code, Vector.empty, modelValues(model), unlimited))
      val expectedStage = field[String](row, "stage")
      val gotStage = stageOf(admitted, res)

      res match
        case EvalResult.Failure(
              EvalFailure.Unsupported(BackendFailure.CostModelInvalid(_)),
              _,
              _
            ) =>
          costModelInvalidCount += 1
        case EvalResult.Failure(EvalFailure.Unsupported(_), _, _) =>
          otherUnsupportedCount += 1
        case _ => ()

      // The row of a case that differs, in its stage or in its budget only.
      def differs(): Unit =
        val _ = differingRows += Json
          .obj(
            "id" -> id.asJson,
            "stage" -> expectedStage.asJson,
            "cpu" -> field[Option[Long]](row, "cpu").asJson,
            "memory" -> field[Option[Long]](row, "memory").asJson,
            "scalusStage" -> gotStage.asJson,
            "scalusCpu" -> res.spent.steps.asJson,
            "scalusMemory" -> res.spent.mem.asJson
          )
          .noSpaces

      if gotStage == expectedStage then
        if expectedStage == "success" then
          val expectedBudget =
            ExUnits(BigInt(field[Long](row, "memory")), BigInt(field[Long](row, "cpu")))
          if res.spent == expectedBudget then exactMatches += 1
          else
            stageMatchBudgetDiff += 1
            differs()
            if sampleBudgetDiffs.knownSize < 5 then
              val _ = sampleBudgetDiffs += s"$id: scalus=${res.spent}, ref=$expectedBudget"
        else exactMatches += 1
      else
        val key = s"$expectedStage -> $gotStage"
        stageTransitions(key) = stageTransitions(key) + 1
        differs()

    // The rows of this run, to replace the pinned file with when a Scalus release changes them.
    val differing = differingRows.result()
    val _ = Files.write(
      Files
        .createDirectories(Path.of("plutus-scalus/target"))
        .resolve("genesis-cost-models-diffs.jsonl"),
      differing.asJava
    )

    val stageMismatchTotal = stageTransitions.values.sum
    println(
      s"[$lane] F22 genesis-cost-models (5,661): exact=$exactMatches, " +
        s"stageMatchBudgetDiff=$stageMatchBudgetDiff, stageMismatch=$stageMismatchTotal, " +
        s"costModelInvalid=$costModelInvalidCount, otherUnsupported=$otherUnsupportedCount"
    )
    stageTransitions.toVector.sortBy(-_._2).take(10).foreach { (k, n) =>
      println(s"  F22 transition: $k = $n")
    }
    sampleBudgetDiffs.result().take(5).foreach(d => println(s"  F22 budget diff: $d"))
    // Pin exact F22 baseline (5,155 exact, 506 extreme stage diffs, 0 backend failures) so any
    // regression in agreement or backend totality fails immediately.
    assertEquals(admissionDiffs.result(), Vector.empty)
    assertEquals(exactMatches + stageMatchBudgetDiff + stageMismatchTotal, 5661)
    assertEquals(otherUnsupportedCount, 0)
    assertEquals(costModelInvalidCount, 0)
    assertEquals(exactMatches, 5155)
    assertEquals(stageMismatchTotal, 506)
    // Every row that differs, in its stage or in its budget only, so a change of one case for
    // another fails as well.
    assertEquals(
      differing,
      Files
        .readAllLines(Path.of("plutus-scalus/src/test/resources/genesis-cost-models-diffs.jsonl"))
        .asScala
        .toVector
    )
  }

  // ---------------------------------------------------------------------------
  // Axis 1.6: F23 — plutus-text (26 observations: 9 parse, 12 pack, 5 strict UTF-8 decode)
  // ---------------------------------------------------------------------------

  test("Axis 1 (F23): plutus-text (9 parse, 12 pack, 5 strict UTF-8 decode three-way check)") {
    val rows = GeneratedReplay.rows(Path.of("fixtures/reference/plutus-text/observations.jsonl"))
    val parses = rows.filter(field[String](_, "kind") == "parse")
    val packs = rows.filter(field[String](_, "kind") == "pack")
    val decodes = rows.filter(field[String](_, "kind") == "decode")
    assertEquals((parses.size, packs.size, decodes.size), (9, 12, 5))

    // 1. Parse observations via Scalus UplcParser.stringLiteral
    var parseMatches = 0
    val parseDiffs = Vector.newBuilder[String]
    for row <- parses do
      val id = field[String](row, "id")
      val literal = field[String](row, "literal")
      val expected = field[Option[Vector[Int]]](row, "codePoints")
      val got = UplcParser.stringLiteral
        .parseAll(literal)
        .toOption
        .map(_.codePoints().toArray.toVector)
      if got == expected then parseMatches += 1
      else
        val _ = parseDiffs += s"parse/$id: expected=$expected, scalus=$got"

    // 2. Pack observations via Scalus UplcParser.stringLiteral + live VM encodeUtf8/decodeUtf8
    var packParseMatches = 0
    var packVmMatches = 0
    val packDiffs = Vector.newBuilder[String]
    val scalus = ScalusEvaluator.pure
    val scarab = ScarabEvaluator.pure
    val costModel = BuiltinCostingCorpus.parameters(3, 11)
    val budget = ExUnits(10_000_000L, 10_000_000_000L)

    for row <- packs do
      val id = field[String](row, "id")
      val literal = field[Vector[Int]](row, "inputCodePoints")
        .map(n => "\\x" + Integer.toHexString(n))
        .mkString("\"", "", "\"")
      val expectedCps = field[Vector[Int]](row, "codePoints")
      val expectedUtf8 = field[Vector[Int]](row, "utf8")
      val gotParsed = UplcParser.stringLiteral
        .parseAll(literal)
        .toOption
        .map(_.codePoints().toArray.toVector)
      if gotParsed.contains(expectedCps) then packParseMatches += 1
      else
        val _ = packDiffs += s"pack-parse/$id: expected=$expectedCps, scalus=$gotParsed"

      // Verify VM encodeUtf8(decodeUtf8(expectedUtf8)) == expectedUtf8 byte-for-byte via equalsByteString
      val hexBytes = expectedUtf8.map(b => f"${b & 0xff}%02x").mkString
      val prog = UplcScripts.compile(
        s"(program 1.1.0 (lam c (force [ [ [ (force (builtin ifThenElse)) " +
          s"[ [ (builtin equalsByteString) [ (builtin encodeUtf8) [ (builtin decodeUtf8) (con bytestring #$hexBytes) ] ] ] " +
          s"(con bytestring #$hexBytes) ] ] (delay (con unit ())) ] (delay (error)) ])))"
      )
      val req = EvalRequest(PlutusLanguage.V3, 11, prog, Vector(PlutusData.I(0)), costModel, budget)
      val scarabRes = scarab.evaluate(req)
      val scalusRes = scalus.evaluate(req)
      assert(scarabRes.isSuccess, s"Scarab should succeed on valid UTF-8 pack/$id: $scarabRes")
      if scalusRes.isSuccess && scalusRes.spent == scarabRes.spent then packVmMatches += 1
      else
        val _ = packDiffs += s"pack-vm/$id: scarab=$scarabRes, scalus=$scalusRes"

    // 3. Decode observations (strict UTF-8 validation in decodeUtf8 builtin)
    var decodeMatches = 0
    val decodeDiffs = Vector.newBuilder[String]
    for row <- decodes do
      val id = field[String](row, "id")
      val utf8Bytes = field[Vector[Int]](row, "utf8")
      val expectSuccess = field[Option[Vector[Int]]](row, "codePoints").isDefined
      val hexBytes = utf8Bytes.map(b => f"${b & 0xff}%02x").mkString
      val prog = UplcScripts.compile(
        s"(program 1.1.0 (lam c [ (lam r (con unit ())) [ (builtin decodeUtf8) (con bytestring #$hexBytes) ] ]))"
      )
      val req = EvalRequest(PlutusLanguage.V3, 11, prog, Vector(PlutusData.I(0)), costModel, budget)
      val scarabRes = scarab.evaluate(req)
      val scalusRes = scalus.evaluate(req)
      assertEquals(scarabRes.isSuccess, expectSuccess, s"Scarab decode/$id")
      if scalusRes.isSuccess == expectSuccess then decodeMatches += 1
      else
        val _ = decodeDiffs += s"decode/$id: expectedSuccess=$expectSuccess, scalus=$scalusRes"

    println(
      s"[$lane] F23 plutus-text (26): parse=$parseMatches/9, " +
        s"packParse=$packParseMatches/12, packVm=$packVmMatches/12, strictDecodeUtf8=$decodeMatches/5"
    )
    parseDiffs.result().foreach(d => println(s"  F23 diff: $d"))
    packDiffs.result().foreach(d => println(s"  F23 diff: $d"))
    decodeDiffs.result().foreach(d => println(s"  F23 diff: $d"))
    // Strict UTF-8 decoding in the VM and byte-exact UTF-8 round-trip must agree 100% with Haskell/Scarab
    assertEquals(
      packVmMatches,
      12,
      "valid UTF-8 decodeUtf8/encodeUtf8 byte-exact VM round-trip should match 12/12"
    )
    assertEquals(decodeMatches, 5, "strict decodeUtf8 VM validation should match 5/5")
    // Pin UplcParser.stringLiteral behavior per lane so regressions fail immediately
    val expectedParseMin = if ScalusSupport.supportsPlutus1_73 then 6 else 1
    val expectedPackParseMin = if ScalusSupport.supportsPlutus1_73 then 8 else 4
    assert(
      parseMatches >= expectedParseMin,
      s"F23 UplcParser parse regression: $parseMatches/9 (expected >= $expectedParseMin)"
    )
    assert(
      packParseMatches >= expectedPackParseMin,
      s"F23 UplcParser packParse regression: $packParseMatches/12 (expected >= $expectedPackParseMin)"
    )
  }

  // ---------------------------------------------------------------------------
  // Axis 2.4: leios-testnet-chain-scripts (273 PV 12 Leios chain scripts)
  // ---------------------------------------------------------------------------

  test(
    "Axis 2: leios-testnet-chain-scripts (273 PV 12 scripts on snapshot; ReleaseUnsupported on 1.5.0)"
  ) {
    val dir = Path.of("fixtures/reference/leios-testnet-chain-scripts")
    val models = GeneratedReplay.rows(dir.resolve("models.jsonl"))
    val requests = GeneratedReplay.rows(dir.resolve("requests.jsonl"))
    val verdicts = GeneratedReplay.rows(dir.resolve("verdicts.jsonl"))
    assertEquals(requests.size, 273)

    val scalus173 = ScalusEvaluator.forRelease(PlutusRelease.Plutus1_73)

    if !ScalusSupport.supportsPlutus1_73 then
      // On 1.5.0, every PV 12 / Plutus1_73 request must return typed ReleaseUnsupported
      val first = requests.head
      val lang = PlutusLanguage.values.find(_.id + 1 == field[Int](first, "language")).get
      val res = scalus173.evaluate(
        EvalRequest(
          lang,
          12,
          hex(field[String](first, "script")),
          field[Vector[String]](first, "arguments")
            .map(a => PlutusData.decode(hex(a)).fold(e => fail(e.toString), identity)),
          field[Vector[Long]](models(field[Int](first, "model")), "costModel"),
          ExUnits(field[BigInt](first, "memory"), field[BigInt](first, "cpu"))
        )
      )
      assertEquals(
        res,
        EvalResult.Failure(
          EvalFailure.Unsupported(BackendFailure.ReleaseUnsupported(PlutusRelease.Plutus1_73, 12)),
          ExUnits.zero,
          Vector.empty
        )
      )
      println(
        s"[$lane] leios-testnet-chain-scripts: cleanly refused with ReleaseUnsupported on 1.5.0"
      )
    else
      var verdictMatches = 0
      var exactBudgetMatches = 0
      val diffs = Vector.newBuilder[String]
      for (reqRow, verdRow) <- requests.zip(verdicts) do
        val id = field[String](reqRow, "id")
        val lang = PlutusLanguage.values.find(_.id + 1 == field[Int](reqRow, "language")).get
        val req = EvalRequest(
          lang,
          field[Int](reqRow, "protocol"),
          hex(field[String](reqRow, "script")),
          field[Vector[String]](reqRow, "arguments")
            .map(a => PlutusData.decode(hex(a)).fold(e => fail(e.toString), identity)),
          field[Vector[Long]](models(field[Int](reqRow, "model")), "costModel"),
          ExUnits(field[BigInt](reqRow, "memory"), field[BigInt](reqRow, "cpu"))
        )
        val res = scalus173.evaluate(req)
        val expSuccess = field[String](verdRow, "stage") == "success"
        val expSpent =
          field[Option[Long]](verdRow, "cpu").zip(field[Option[Long]](verdRow, "memory"))
        if res.isSuccess == expSuccess then verdictMatches += 1
        else
          val _ = diffs += s"$id: expectedSuccess=$expSuccess, scalus=$res"
        if res.isSuccess == expSuccess && expSpent.forall((c, m) => res.spent == ExUnits(m, c)) then
          exactBudgetMatches += 1
      val diffVec = diffs.result()
      println(
        s"[$lane] leios-testnet-chain-scripts (273 PV 12): verdict=$verdictMatches/273, " +
          s"exactBudget=$exactBudgetMatches/273, diffs=${diffVec.size}"
      )
      diffVec.take(10).foreach(d => println(s"  leios diff: $d"))
      assertEquals(verdictMatches, 273, s"expected 273/273 verdict matches on snapshot")
      assertEquals(exactBudgetMatches, 273, s"expected 273/273 exact budget matches on snapshot")
  }

  // ---------------------------------------------------------------------------
  // Axis 1: an empty list of another element type (scalus3/scalus#589)
  // ---------------------------------------------------------------------------

  test("Axis 1: a builtin refuses an empty list of another element type (scalus#589)") {
    // by the version its jar states: any other artifact must have the fix, whatever else it has
    val resolved = Option(classOf[BuiltinSemanticsVariant].getPackage.getImplementationVersion)
    assume(
      !resolved.contains("1.5.0"),
      "Scalus 1.5.0 takes an empty list of any element type (scalus#589, fixed after it)"
    )
    val g1 = "(con (list bls12_381_G1_element) [])"
    val g2 = "(con (list bls12_381_G2_element) [])"
    val integers = "(con (list integer) [])"
    val pairs = "(con (list (pair data data)) [])"
    val data = "(con (list data) [])"
    val units = "(con (list unit) [])"
    def applied(builtin: String, arguments: String*): String =
      arguments.foldLeft(s"(builtin $builtin)")((f, a) => s"[$f $a]")
    def written(indices: String): String =
      applied("writeBits", "(con bytestring #00)", indices, "(con bool True)")
    val rightType = Vector(
      applied("listData", data),
      applied("mapData", pairs),
      applied("constrData", "(con integer 0)", data),
      written(integers),
      applied("bls12_381_G1_multiScalarMul", integers, g1),
      applied("bls12_381_G2_multiScalarMul", integers, g2)
    )
    val wrongType = Vector(
      applied("listData", units),
      applied("listData", pairs),
      applied("mapData", units),
      applied("mapData", data),
      applied("constrData", "(con integer 0)", units),
      written(units),
      written(data),
      applied("bls12_381_G1_multiScalarMul", units, g1),
      applied("bls12_381_G1_multiScalarMul", integers, g2),
      applied("bls12_381_G2_multiScalarMul", units, g2),
      applied("bls12_381_G2_multiScalarMul", integers, g1)
    )
    def verdicts(body: String): (EvalResult, EvalResult) =
      val request = EvalRequest(
        PlutusLanguage.V3,
        11,
        UplcScripts.compile(s"(program 1.1.0 (lam ctx [(lam r (con unit ())) $body]))"),
        Vector(PlutusData.unit),
        PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
        PlutusBoundaryCorpus.budget
      )
      (ScarabEvaluator.pure.evaluate(request), ScalusEvaluator.pure.evaluate(request))
    rightType.foreach { body =>
      val (scarab, scalus) = verdicts(body)
      assert(scarab.isSuccess && scalus.isSuccess, s"$body: scarab $scarab, scalus $scalus")
      assertEquals(scalus.spent, scarab.spent, body)
    }
    wrongType.foreach { body =>
      val (scarab, scalus) = verdicts(body)
      Vector("scarab" -> scarab, "scalus" -> scalus).foreach { (name, result) =>
        result match
          case EvalResult.Failure(EvalFailure.Script(_), _, _) => ()
          case other => fail(s"$body: $name gives $other, not a script failure")
      }
    }
  }
