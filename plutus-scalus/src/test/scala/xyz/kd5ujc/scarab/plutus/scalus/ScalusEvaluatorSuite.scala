// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import munit.FunSuite
import scalus.uplc.DefaultFun
import scalus.uplc.eval.{BuiltinError, UnknownBuiltin}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  ExternalScriptFailure,
  FlatDecodeCorpus,
  FlatProgram,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage,
  ScarabEvaluator,
  ScriptDecodeFailure,
  ScriptFailure,
  ScriptProblem
}
import xyz.kd5ujc.scarab.plutus.FlatProgram.*
import xyz.kd5ujc.scarab.uplc.{Availability, DefaultFun as UplcFun, PlutusRelease, SmallStack}
import xyz.kd5ujc.scarab.uplc.flat.{FlatError, ScriptDecodeError, TypeHeader}

/** Contract suite for [[ScalusEvaluator]], mirroring `ScarabEvaluatorSuite`: verifies outcome
  * mapping, decode refusals, budget parity, `BuiltinError.cause` defect isolation, release
  * eligibility guards, and stack-safe `Data` bridging.
  */
final class ScalusEvaluatorSuite extends FunSuite:
  private given PlutusRelease = PlutusRelease.Plutus1_71

  private val scalusEval = ScalusEvaluator.interpreter
  private val scarabEval = ScarabEvaluator.interpreter

  private def request(
      body: Tm,
      language: PlutusLanguage = PlutusLanguage.V3,
      protocol: Int = 10,
      version: (Int, Int, Int) = (1, 1, 0),
      budget: ExUnits = PlutusBoundaryCorpus.budget
  ): EvalRequest =
    val arguments = if language.evaluatedAs == PlutusLanguage.V3 then 1 else 3
    val script = (0 until arguments).foldLeft(body)((t, _) => Lam(t))
    EvalRequest(
      language,
      protocol,
      FlatProgram.script(version, script),
      Vector.fill(arguments)(PlutusData.unit),
      PlutusBoundaryCorpus.costModel(language, protocol.min(11)),
      budget
    )

  test("unit script succeeds with exact budget parity against ScarabEvaluator") {
    val req = request(unit)
    val got = scalusEval.evaluate(req)
    val ref = scarabEval.evaluate(req)
    assertEquals(got, ref)
  }

  test("decode refusals map to Malformed from validate and Decode from evaluate") {
    // Non-CBOR byte string -> typed ScriptDecodeError.ExpectedBytes
    val notBytes = Bytes.fromArray(Array(0x01.toByte))
    assertEquals(
      scalusEval.validate(PlutusLanguage.V3, 10, notBytes),
      Left(ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.ExpectedBytes)))
    )
    assertEquals(
      scalusEval.evaluate(request(unit).copy(script = notBytes)),
      EvalResult.Failure(
        EvalFailure.Decode(ScriptProblem.Uplc(ScriptDecodeError.ExpectedBytes)),
        ExUnits.zero,
        Vector.empty
      )
    )

    // Empty input -> distinct typed ScriptDecodeError.EndOfInput
    assertEquals(
      scalusEval.validate(PlutusLanguage.V3, 10, Bytes.empty),
      Left(ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.EndOfInput)))
    )

    // Indefinite-length CBOR byte string refused (ExpectedBytes)
    val indef = Bytes.fromArray(Array(0x5f.toByte, 0xff.toByte))
    assertEquals(
      scalusEval.validate(PlutusLanguage.V3, 10, indef),
      Left(ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.ExpectedBytes)))
    )

    // Malformed Flat payload -> typed ScriptDecodeError.Flat
    val badFlat = Bytes.fromArray(Array(0x41.toByte, 0x01.toByte))
    assert(
      scalusEval.validate(PlutusLanguage.V3, 10, badFlat) match
        case Left(ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.Flat(_)))) =>
          true
        case _ => false
    )

    // Trailing bytes after CBOR item: ignored for V1/V2, refused for V3/V4 with typed Remainder
    val v1WithTrailing =
      Bytes.fromArray(request(unit, PlutusLanguage.V1, 10, (1, 0, 0)).script.toArray :+ 0x00.toByte)
    assertEquals(scalusEval.validate(PlutusLanguage.V1, 10, v1WithTrailing), Right(()))
    val v3WithTrailing =
      Bytes.fromArray(request(unit, PlutusLanguage.V3, 10, (1, 1, 0)).script.toArray :+ 0x00.toByte)
    assertEquals(
      scalusEval.validate(PlutusLanguage.V3, 10, v3WithTrailing),
      Left(
        ScriptDecodeFailure.Malformed(
          ScriptProblem.Uplc(ScriptDecodeError.Remainder(Bytes.fromArray(Array(0x00.toByte))))
        )
      )
    )
  }

  test("explicit error, V3 non-unit return, open term, and out-of-budget map to closed cases") {
    // Explicit error (Scalus charges steps eagerly on failure rather than batching by slippage=200;
    // exact budget parity is asserted on Success above and tracked on failure in the three-way suite)
    scalusEval.evaluate(request(Error)) match
      case EvalResult.Failure(
            EvalFailure.Script(ScriptFailure.External(ExternalScriptFailure.ExplicitError, _, _)),
            spent,
            _
          ) =>
        assert(spent.mem > 0 && spent.steps > 0, s"expected positive failure budget, got $spent")
      case other => fail(s"expected ExplicitError, got $other")

    // V3 non-unit return -> InvalidReturnValue
    scalusEval.evaluate(request(integer(42))) match
      case EvalResult.Failure(
            EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.InvalidReturnValue, _, _)
            ),
            _,
            _
          ) =>
        ()
      case other => fail(s"expected InvalidReturnValue, got $other")

    // Open term -> OpenTerm preserving exact offending index (body is wrapped in 1 Lam, so Var(5) is free)
    scalusEval.evaluate(request(Var(5))) match
      case EvalResult.Failure(EvalFailure.OpenTerm(idx), ExUnits.zero, Vector()) =>
        assertEquals(idx, BigInt(5))
      case other => fail(s"expected OpenTerm(5), got $other")

    // Delayed free variable (scope-free-delay) -> caught in Phase-2 setup before CEK runs
    scalusEval.evaluate(request(Delay(Var(2)))) match
      case EvalResult.Failure(EvalFailure.OpenTerm(idx), ExUnits.zero, Vector()) =>
        assertEquals(idx, BigInt(2))
      case other => fail(s"expected OpenTerm(2) on delayed free variable, got $other")

    // De Bruijn index 0 -> OpenTerm(0) with zero budget spent
    scalusEval.evaluate(request(Var(0))) match
      case EvalResult.Failure(EvalFailure.OpenTerm(idx), ExUnits.zero, Vector()) =>
        assertEquals(idx, BigInt(0))
      case other => fail(s"expected OpenTerm(0), got $other")

    // Out of budget -> OutOfBudget
    scalusEval.evaluate(request(unit, budget = ExUnits(1, 1))) match
      case EvalResult.Failure(EvalFailure.OutOfBudget, _, _) => ()
      case other => fail(s"expected OutOfBudget, got $other")
  }

  test("Phase-1 admission and Phase-2 setup enforce builtins, bounds, versions, and scope modes") {
    val interp = new ScalusEvaluator.Interpreter()

    // Unavailable builtin (SerialiseData tag 51 is Batch 2, not in V1 at PV 5) refused identically by validate and evaluate
    val v1SerialiseData = request(Builtin(51), PlutusLanguage.V1, protocol = 5, version = (1, 0, 0))
    assert(interp.validate(PlutusLanguage.V1, 5, v1SerialiseData.script).isLeft)
    assert(!interp.holds(PlutusLanguage.V1, 5, v1SerialiseData.script))
    interp.evaluate(v1SerialiseData) match
      case EvalResult.Failure(
            EvalFailure.Decode(
              ScriptProblem.Uplc(
                ScriptDecodeError.Flat(
                  FlatError.Refused(
                    Availability.Refusal.BuiltinNotAvailable(UplcFun.SerialiseData, _, _)
                  )
                )
              )
            ),
            ExUnits.zero,
            Vector()
          ) =>
        assert(!interp.holds(PlutusLanguage.V1, 5, v1SerialiseData.script))
      case other => fail(s"expected BuiltinNotAvailable(SerialiseData), got $other")

    // constr-1025 at V3 PV 11 exceeds maxConstrFields (1024): refused by both validate and evaluate, never cached
    val constr1025 = PlutusBoundaryCorpus.probes
      .find(_.id == "constr-1025")
      .getOrElse(fail("missing constr-1025 probe"))
    assert(interp.validate(PlutusLanguage.V3, 11, constr1025.script).isLeft)
    interp.evaluate(
      EvalRequest(
        PlutusLanguage.V3,
        11,
        constr1025.script,
        Vector.empty,
        PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
        PlutusBoundaryCorpus.budget
      )
    ) match
      case EvalResult.Failure(
            EvalFailure.Decode(
              ScriptProblem.Uplc(
                ScriptDecodeError.Flat(
                  FlatError.Refused(Availability.Refusal.ConstrTooManyFields(1025, 1024, _))
                )
              )
            ),
            ExUnits.zero,
            Vector()
          ) =>
        assert(!interp.holds(PlutusLanguage.V3, 11, constr1025.script))
      case other => fail(s"expected ConstrTooManyFields(1025, 1024), got $other")

    // Program version unavailable (1.1.0 in V1 PV 8): admitted in Phase 1, refused in Phase-2 setup
    val v1BadVersion = request(unit, PlutusLanguage.V1, protocol = 8, version = (1, 1, 0))
    assertEquals(interp.validate(PlutusLanguage.V1, 8, v1BadVersion.script), Right(()))
    interp.evaluate(v1BadVersion) match
      case EvalResult.Failure(
            EvalFailure.Decode(
              ScriptProblem.UplcVersion(
                Availability.Refusal.ProgramVersionNotAvailable(ver, _, _)
              )
            ),
            ExUnits.zero,
            Vector()
          ) =>
        assertEquals((ver.major, ver.minor, ver.patch), (BigInt(1), BigInt(1), BigInt(0)))
      case other => fail(s"expected ProgramVersionNotAvailable(1,1,0), got $other")

    // Trailing tag in Flat constant type header (Unit tag 3 followed by extra Integer tag 0):
    // refused with typed TrailingTags(1) by both validate and evaluate and never cached
    val trailingTypeTag = FlatProgram.script((1, 1, 0), Lam(Const(Vector(3, 0), _ => ())))
    val expectedTrailing = ScriptProblem.Uplc(
      ScriptDecodeError.Flat(
        FlatError.UndecodableType(Vector(3, 0), TypeHeader.Failure.TrailingTags(1))
      )
    )
    assertEquals(
      interp.validate(PlutusLanguage.V3, 11, trailingTypeTag),
      Left(ScriptDecodeFailure.Malformed(expectedTrailing))
    )
    assert(!interp.holds(PlutusLanguage.V3, 11, trailingTypeTag))
    assertEquals(
      interp.evaluate(
        EvalRequest(
          PlutusLanguage.V3,
          11,
          trailingTypeTag,
          Vector(PlutusData.unit),
          PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
          PlutusBoundaryCorpus.budget
        )
      ),
      EvalResult.Failure(EvalFailure.Decode(expectedTrailing), ExUnits.zero, Vector.empty)
    )
    assert(!interp.holds(PlutusLanguage.V3, 11, trailingTypeTag))

    // Wide program versions (version-major-wide = 4294967297.0.0, version-minor-wide = 1.4294967297.0,
    // AND 4294967297.0.0 with an empty Constr(0, Nil) which Scalus 1.5.0 would narrow to 1.0.0 and
    // reject at Flat decode): admitted in Phase 1, refused at Phase-2 setup preserving full BigInt version
    val wideVal = BigInt(1) + (BigInt(1) << 32)
    val wideConstrScript = Bytes.fromArray(
      cborByteString(flatOf((wideVal, BigInt(0), BigInt(0)), Constr(0, Vector.empty)))
    )
    assertEquals(interp.validate(PlutusLanguage.V3, 11, wideConstrScript), Right(()))
    interp.evaluate(
      EvalRequest(
        PlutusLanguage.V3,
        11,
        wideConstrScript,
        Vector.empty,
        PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
        PlutusBoundaryCorpus.budget
      )
    ) match
      case EvalResult.Failure(
            EvalFailure.Decode(
              ScriptProblem.UplcVersion(
                Availability.Refusal.ProgramVersionNotAvailable(ver, _, _)
              )
            ),
            ExUnits.zero,
            Vector()
          ) =>
        assertEquals((ver.major, ver.minor, ver.patch), (wideVal, BigInt(0), BigInt(0)))
      case other =>
        fail(s"expected ProgramVersionNotAvailable($wideVal,0,0) for wide+constr, got $other")
    for (probeId, expVer) <- Vector(
        ("version-major-wide", (wideVal, BigInt(0), BigInt(0))),
        ("version-minor-wide", (BigInt(1), wideVal, BigInt(0)))
      )
    do
      val probe = FlatDecodeCorpus.probes.find(_.id == probeId).getOrElse(fail(s"missing $probeId"))
      for
        lang <- Vector(PlutusLanguage.V1, PlutusLanguage.V2, PlutusLanguage.V3)
        pv <- Vector(9, 10, 11)
      do
        assertEquals(interp.validate(lang, pv, probe.script), Right(()), s"$probeId/$lang/pv$pv")
        interp.evaluate(
          EvalRequest(
            lang,
            pv,
            probe.script,
            Vector.empty,
            PlutusBoundaryCorpus.costModel(lang, pv),
            FlatDecodeCorpus.budget
          )
        ) match
          case EvalResult.Failure(
                EvalFailure.Decode(
                  ScriptProblem.UplcVersion(
                    Availability.Refusal.ProgramVersionNotAvailable(ver, _, _)
                  )
                ),
                ExUnits.zero,
                Vector()
              ) =>
            assertEquals((ver.major, ver.minor, ver.patch), expVer, s"$probeId/$lang/pv$pv")
          case other =>
            fail(
              s"expected ProgramVersionNotAvailable($expVer) for $probeId/$lang/pv$pv, got $other"
            )

    // Wide 64-bit free De Bruijn index (scope-wide = 4294967298): preserves exact wire index
    val scopeWide = PlutusBoundaryCorpus.probes
      .find(_.id == "scope-wide")
      .getOrElse(fail("missing scope-wide probe"))
    assertEquals(
      interp.evaluate(
        EvalRequest(
          PlutusLanguage.V3,
          11,
          scopeWide.script,
          Vector.empty,
          PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
          PlutusBoundaryCorpus.budget
        )
      ),
      EvalResult.Failure(EvalFailure.OpenTerm(BigInt(4294967298L)), ExUnits.zero, Vector.empty)
    )
  }

  test(
    "injected provider defects and unavailable native crypto yield Unsupported, never a verdict"
  ) {
    val req = request(unit)

    // Decode StackOverflowError -> StackExhausted
    val soDecode = ScalusEvaluator.injected(decode = _ => throw new StackOverflowError("deep"))
    assertEquals(
      soDecode.validate(PlutusLanguage.V3, 10, req.script),
      Left(ScriptDecodeFailure.Unavailable(BackendFailure.StackExhausted))
    )
    assertEquals(
      soDecode.evaluate(req),
      EvalResult.Failure(
        EvalFailure.Unsupported(BackendFailure.StackExhausted),
        ExUnits.zero,
        Vector.empty
      )
    )

    // BuiltinError wrapping NullPointerException -> Unsupported(Defect), never ScriptFailure
    val npeEval = ScalusEvaluator.injected(eval =
      (_, _, _, _) =>
        throw new BuiltinError(
          DefaultFun.AddInteger,
          scalus.uplc.Term.Const(scalus.uplc.Constant.Unit),
          new NullPointerException("provider bug"),
          Seq.empty
        )
    )
    npeEval.evaluate(req) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.Defect(_)),
            ExUnits.zero,
            Vector()
          ) =>
        ()
      case other => fail(s"expected Unsupported(Defect), got $other")

    // Bare IllegalArgumentException from Scalus's second decoder after wire admission succeeds ->
    // Unavailable(Defect), never Malformed (must not cause false phase-1 ledger rejection)
    val bareDecodeDisagreement = ScalusEvaluator.injected(decode =
      _ => throw new IllegalArgumentException("decoder disagreed on admitted script")
    )
    assert(
      bareDecodeDisagreement.validate(PlutusLanguage.V3, 10, req.script) match
        case Left(ScriptDecodeFailure.Unavailable(BackendFailure.Defect(_))) => true
        case _                                                               => false
    )
    assert(
      bareDecodeDisagreement.evaluate(req) match
        case EvalResult.Failure(
              EvalFailure.Unsupported(BackendFailure.Defect(_)),
              ExUnits.zero,
              Vector()
            ) =>
          true
        case _ => false
    )

    // Decode IllegalArgumentException wrapping a defect -> Unavailable(Defect), never Malformed
    val wrappedDecodeDefect = ScalusEvaluator.injected(decode =
      _ => throw new IllegalArgumentException("bad", new AssertionError("decoder bug"))
    )
    assert(
      wrappedDecodeDefect.validate(PlutusLanguage.V3, 10, req.script) match
        case Left(ScriptDecodeFailure.Unavailable(BackendFailure.Defect(_))) => true
        case _                                                               => false
    )
    assert(
      wrappedDecodeDefect.evaluate(req) match
        case EvalResult.Failure(
              EvalFailure.Unsupported(BackendFailure.Defect(_)),
              ExUnits.zero,
              Vector()
            ) =>
          true
        case _ => false
    )

    // Ambiguous UnknownBuiltin from CekMachine -> Unsupported(Defect), never ScriptFailure
    val unknownBuiltinEval = ScalusEvaluator.injected(eval =
      (_, _, _, _) => throw new UnknownBuiltin(DefaultFun.AddInteger, Seq.empty)
    )
    unknownBuiltinEval.evaluate(req) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.Defect(_)),
            ExUnits.zero,
            Vector()
          ) =>
        ()
      case other => fail(s"expected Unsupported(Defect), got $other")

    // BuiltinError wrapping IllegalArgumentException -> AssertionError -> Unsupported(Defect), never ScriptFailure
    val wrappedAssertionEval = ScalusEvaluator.injected(eval =
      (_, _, _, _) =>
        throw new BuiltinError(
          DefaultFun.AddInteger,
          scalus.uplc.Term.Const(scalus.uplc.Constant.Unit),
          new IllegalArgumentException("outer", new AssertionError("inner defect")),
          Seq.empty
        )
    )
    wrappedAssertionEval.evaluate(req) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.Defect(_)),
            ExUnits.zero,
            Vector()
          ) =>
        ()
      case other => fail(s"expected Unsupported(Defect), got $other")

    // Native crypto verification failure blocks scripts using native builtins before entering CekMachine
    def bsConst(bs: Array[Byte]): Tm = Const(Vector(1), _.byteString(bs))
    val cryptoScript = request(
      Ap(
        Ap(Ap(Builtin(21), bsConst(Array.fill(32)(0.toByte))), bsConst(Array.empty)),
        bsConst(Array.fill(64)(0.toByte))
      )
    )
    val noNative = ScalusEvaluator.injected(verifyNativeCrypto =
      () => Left(NativeCryptoProblem.Missing(CryptoPlatform.Linux64))
    )
    noNative.evaluate(cryptoScript) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.NativeCryptoUnavailable(_)),
            ExUnits.zero,
            Vector()
          ) =>
        ()
      case other => fail(s"expected NativeCryptoUnavailable, got $other")
  }

  test("Plutus1_73 release guard refuses evaluation on 1.5.0 and allows evaluation on snapshot") {
    val eval173 = ScalusEvaluator.forRelease(PlutusRelease.Plutus1_73)
    val req12 = request(unit, PlutusLanguage.V3, protocol = 12, version = (1, 1, 0))
    if !ScalusSupport.supportsPlutus1_73 then
      assertEquals(
        eval173.validate(PlutusLanguage.V3, 12, req12.script),
        Left(
          ScriptDecodeFailure.Unavailable(
            BackendFailure.ReleaseUnsupported(PlutusRelease.Plutus1_73, 12)
          )
        )
      )
      assertEquals(
        eval173.evaluate(req12),
        EvalResult.Failure(
          EvalFailure.Unsupported(BackendFailure.ReleaseUnsupported(PlutusRelease.Plutus1_73, 12)),
          ExUnits.zero,
          Vector.empty
        )
      )
    else
      assertEquals(eval173.validate(PlutusLanguage.V3, 12, req12.script), Right(()))
      assert(eval173.evaluate(req12).isSuccess)
  }

  test("ScalusDataBridge round-trips deeply nested PlutusData on a 256 KiB stack") {
    val depth = 5_000
    val deep = (0 until depth).foldLeft[PlutusData](PlutusData.I(BigInt(42))) { (acc, i) =>
      if i % 3 == 0 then PlutusData.List(Vector(acc))
      else if i % 3 == 1 then PlutusData.Constr(BigInt(i % 5), Vector(acc))
      else PlutusData.Map(Vector(PlutusData.B(Bytes.fromArray(Array(i.toByte))) -> acc))
    }
    val roundTripped = SmallStack.run {
      ScalusDataBridge.fromScalus(ScalusDataBridge.toScalus(deep))
    }
    assertEquals(roundTripped, deep)
  }
