// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.plutus.{
  EvalFailure,
  EvalRequest,
  EvalResult,
  PlutusData,
  PlutusLanguage,
  ScriptDecodeFailure
}
import xyz.kd5ujc.scarab.plutus.FlatProgram.*
import xyz.kd5ujc.scarab.plutus.PlutusBoundaryCorpus
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.uplc.{DefaultFun, PlutusRelease}

/** The plutus release of each reference build ([[PlutusReleases]]), and the node's backend of a
  * build evaluating as that release does.
  */
class PlutusReleasesSuite extends munit.FunSuite:
  test(
    "11.1 and 11.2 evaluate as plutus 1.71.0.0, the Leios build rc-2026w49 and 12.0 as 1.73.0.0"
  ) {
    assertEquals(PlutusReleases.of(ReferenceBuild.Release11_1), PlutusRelease.Plutus1_71)
    assertEquals(PlutusReleases.of(ReferenceBuild.Release11_2), PlutusRelease.Plutus1_71)
    assertEquals(PlutusReleases.of(ReferenceBuild.Leios), PlutusRelease.Plutus1_73)
    assertEquals(PlutusReleases.of(ReferenceBuild.Release12_0), PlutusRelease.Plutus1_73)
  }

  test("the node's backend of a build: a free variable in a branch never taken, at protocol 12") {
    // `\ctx -> case (constr 0 []) [(), x9]`, a V3 script at protocol 12
    val term = Lam(Case(Constr(0, Vector.empty), Vector(unit, Var(9))))
    val request = EvalRequest(
      PlutusLanguage.V3,
      12,
      script((1, 1, 0), term),
      Vector(PlutusData.unit),
      PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11),
      PlutusBoundaryCorpus.budget
    )
    def verdict(build: ReferenceBuild): EvalResult =
      PlutusReleases.backend(build, 1L << 30).evaluator.evaluate(request)
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      verdict(build) match
        case EvalResult.Success(_, _) => ()
        case other                    => fail(s"$build: $other")
    }
    Vector(ReferenceBuild.Leios, ReferenceBuild.Release12_0).foreach { build =>
      verdict(build) match
        case EvalResult.Failure(EvalFailure.OpenTerm(index), _, _) =>
          assertEquals(index, BigInt(9), build.name)
        case other => fail(s"$build: $other")
    }
  }

  test(
    "the node's backend of a build: a script naming batch 7 at protocol 12 is admitted under Leios and 12.0 only"
  ) {
    // `\ctx -> assetCount`, a V3 script at protocol 12: plutus 1.73.0.0 has batch 7 from 12
    val code = script((1, 1, 0), Lam(Builtin(DefaultFun.AssetCount.flatTag)))
    def admitted(build: ReferenceBuild) =
      PlutusReleases.backend(build, 1L << 30).decoder.validate(PlutusLanguage.V3, 12, code)
    assertEquals(admitted(ReferenceBuild.Leios), Right(()))
    assertEquals(admitted(ReferenceBuild.Release12_0), Right(()))
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      admitted(build) match
        case Left(ScriptDecodeFailure.Malformed(_)) => ()
        case other                                  => fail(s"$build: $other")
    }
  }
