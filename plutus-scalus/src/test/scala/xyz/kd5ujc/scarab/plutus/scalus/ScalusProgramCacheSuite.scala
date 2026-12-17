// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{
  AmplifyingScripts,
  EvalFailure,
  EvalRequest,
  EvalResult,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage,
  Weight
}
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** Cache invariant parity suite for [[ScalusEvaluator]], mirroring `ProgramCacheSuite`:
  *   - `validate` reuses cached admissions without populating on a miss;
  *   - refused scripts are never cached;
  *   - cached keys own `Bytes.compact` copies independent of larger backing buffers;
  *   - LRU eviction keeps estimated heap weight within [[ScalusEvaluator.Programs]].
  */
final class ScalusProgramCacheSuite extends FunSuite:
  private given PlutusRelease = PlutusRelease.Plutus1_71

  private def request(script: Bytes): EvalRequest =
    EvalRequest(
      PlutusLanguage.V1,
      11,
      script,
      Vector.fill(3)(PlutusData.unit),
      PlutusBoundaryCorpus.costModel(PlutusLanguage.V1, 11),
      PlutusBoundaryCorpus.budget
    )

  test("validate keeps no program on miss; evaluate caches admission and validate reuses it") {
    val interpreter = new ScalusEvaluator.Interpreter()
    val script = AmplifyingScripts.lams(200, 0)
    assertEquals(interpreter.validate(PlutusLanguage.V1, 11, script), Right(()))
    assertEquals(interpreter.held, (0, Weight.zero))

    val malformed = Bytes.fromArray(Array[Byte](0x41, 0x01))
    assert(interpreter.validate(PlutusLanguage.V1, 11, malformed).isLeft)
    assertEquals(interpreter.held, (0, Weight.zero))

    val res = interpreter.evaluate(request(script))
    assert(
      res match
        case EvalResult.Failure(EvalFailure.Unsupported(_), _, _) => false
        case _                                                    => true
      ,
      s"$res"
    )
    val kept = interpreter.held
    assertEquals(kept._1, 1)
    assert(kept._2.toLong > 0L)
    assert(interpreter.holds(PlutusLanguage.V1, 11, script))
    assertEquals(interpreter.validate(PlutusLanguage.V1, 11, script), Right(()))
    assertEquals(interpreter.held, kept)
  }

  test("refused scripts are never cached") {
    val interpreter = new ScalusEvaluator.Interpreter()
    val malformed = Bytes.fromArray(Array[Byte](0x41, 0x01))
    val res = interpreter.evaluate(request(malformed))
    assert(
      res match
        case EvalResult.Failure(EvalFailure.Decode(_), _, _) => true
        case _                                               => false
    )
    assertEquals(interpreter.held, (0, Weight.zero))
    assertEquals(interpreter.evaluate(request(malformed)), res)
  }

  test("cached script key owns compact bytes independent of a larger backing buffer") {
    val interpreter = new ScalusEvaluator.Interpreter()
    val script = AmplifyingScripts.lams(200, 0)
    val buffer = Array.fill[Byte](4096)(0) ++ script.toArray ++ Array.fill[Byte](4096)(0)
    val window = Bytes.wrap(buffer, 4096, script.size)
    assertEquals(window, script)
    val _ = interpreter.evaluate(request(window))
    assertEquals(interpreter.held._1, 1)
    buffer(4096 + 10) = (buffer(4096 + 10) ^ 0xff).toByte
    assertEquals(interpreter.scripts, Vector(script))
    assertEquals(interpreter.validate(PlutusLanguage.V1, 11, script), Right(()))
    assertEquals(interpreter.held._1, 1)
  }

  test("ScalusProgramWeight stops early when exceeding a small limit") {
    val interpreter = new ScalusEvaluator.Interpreter(
      limits = xyz.kd5ujc.scarab.plutus.Limits(entries = 64, weight = Weight.bytes(512))
    )
    val script = AmplifyingScripts.lams(200, 0)
    val _ = interpreter.evaluate(request(script))
    assertEquals(interpreter.held, (0, Weight.zero))
  }

  test("ScalusProgramWeight charges retained arbitrary-precision version metadata and evicts") {
    import xyz.kd5ujc.scarab.plutus.FlatProgram.*
    // A 32 KiB-magnitude BigInt major version (~262,144 bits) produces ~37 KiB of wire bytes +
    // ~32 KiB of retained BigInt magnitude (~70 KiB total), exceeding a 60 KiB cache bound.
    val hugeMajor = BigInt(1) << 262_144
    val script = Bytes.fromArray(
      cborByteString(flatOf((hugeMajor, BigInt(0), BigInt(0)), unit))
    )
    val wire = ScalusAdmission
      .checkWireAdmission(PlutusLanguage.V3, 11, script)
      .fold(e => fail(e.message), identity)
    val entryWeight = ScalusProgramWeight.admittedEntry(
      script,
      ScalusEvaluator.AdmittedProgram.RejectedAtSetup(wire),
      Weight.unbounded
    )
    // Entry weight must include BOTH the script bytes AND the retained BigInt version magnitude
    assert(
      entryWeight.toLong > script.size.toLong + 32_000L,
      s"expected weight > script(${script.size}) + 32,000, got ${entryWeight.toLong}"
    )
    // A tight cache whose bound sits between script.size + 4 KiB and script.size + 32 KiB must
    // refuse to retain the huge-version entry (it would retain it if wire metadata were uncharged).
    val tightLimit = Weight.bytes(script.size.toLong + 4_096L)
    val interpreter = new ScalusEvaluator.Interpreter(
      limits = xyz.kd5ujc.scarab.plutus.Limits(entries = 64, weight = tightLimit)
    )
    val res = interpreter.evaluate(
      EvalRequest(
        PlutusLanguage.V3,
        11,
        script,
        Vector.empty,
        PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
        PlutusBoundaryCorpus.budget
      )
    )
    assert(
      res match
        case EvalResult.Failure(EvalFailure.Decode(_), _, _) => true
        case _                                               => false
    )
    assertEquals(interpreter.held, (0, Weight.zero))
  }
