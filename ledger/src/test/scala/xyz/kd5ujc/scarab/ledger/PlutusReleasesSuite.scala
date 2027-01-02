// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqCrypto,
  PqKesScheme,
  PqOpCerts,
  PqPlutusBuiltins,
  VrfParamsSeed
}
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
  test("11.1 and 11.2 evaluate as plutus 1.71.0.0, the Leios build rc-2026w49 as 1.73.0.0") {
    assertEquals(PlutusReleases.of(ReferenceBuild.Release11_1), PlutusRelease.Plutus1_71)
    assertEquals(PlutusReleases.of(ReferenceBuild.Release11_2), PlutusRelease.Plutus1_71)
    assertEquals(PlutusReleases.of(ReferenceBuild.Leios), PlutusRelease.Plutus1_73)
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
      PlutusReleases.backend(build, PqCrypto.Disabled, 1L << 30).evaluator.evaluate(request)
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      verdict(build) match
        case EvalResult.Success(_, _) => ()
        case other                    => fail(s"$build: $other")
    }
    verdict(ReferenceBuild.Leios) match
      case EvalResult.Failure(EvalFailure.OpenTerm(index), _, _) => assertEquals(index, BigInt(9))
      case other                                                 => fail(other.toString)
  }

  test(
    "the node's backend of a build: a script naming batch 7 at protocol 12 is admitted under Leios only"
  ) {
    // `\ctx -> assetCount`, a V3 script at protocol 12: plutus 1.73.0.0 has batch 7 from 12
    val code = script((1, 1, 0), Lam(Builtin(DefaultFun.AssetCount.flatTag)))
    def admitted(build: ReferenceBuild) =
      PlutusReleases
        .backend(build, PqCrypto.Disabled, 1L << 30)
        .decoder
        .validate(PlutusLanguage.V3, 12, code)
    assertEquals(admitted(ReferenceBuild.Leios), Right(()))
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      admitted(build) match
        case Left(ScriptDecodeFailure.Malformed(_)) => ()
        case other                                  => fail(s"$build: $other")
    }
  }

  // dingo 679bebd `plutusEvalContext` (`ledger/eras/plutus_eval_context_cache.go:206-220`) and
  // gouroboros bf8e7766 `ValidatePlutusScriptsWellFormedWithPQ` (`ledger/common/script.go:
  // 1066-1072`): the genesis switch decides which builtins a node's scripts may name
  test("the node's backend of a network: the genesis switch alone opens the CIP-0206 builtins") {
    // `\ctx -> verifyMlDsaSignature`, a V3 script at protocol 11
    val code = script((1, 0, 0), Lam(Builtin(DefaultFun.VerifyMlDsaSignature.flatTag)))
    val seed = VrfParamsSeed.fromBytes(Bytes.wrap(new Array[Byte](32))).getOrElse(fail("seed"))
    def network(builtins: PqPlutusBuiltins): PqCrypto =
      PqCrypto.Enabled(seed, PqKesScheme.Sum6FnDsa512, PqOpCerts.InEveryHeader, builtins)
    def admitted(setting: PqCrypto, language: PlutusLanguage) =
      PlutusReleases
        .backend(ReferenceBuild.Release11_2, setting, 1L << 30)
        .decoder
        .validate(language, 11, code)
    assertEquals(admitted(network(PqPlutusBuiltins.Cip0206), PlutusLanguage.V3), Right(()))
    Vector(
      (PqCrypto.Disabled, PlutusLanguage.V3),
      (network(PqPlutusBuiltins.Closed), PlutusLanguage.V3),
      (network(PqPlutusBuiltins.Cip0206), PlutusLanguage.V2)
    ).foreach { (setting, language) =>
      admitted(setting, language) match
        case Left(ScriptDecodeFailure.Malformed(_)) => ()
        case other                                  => fail(s"$setting $language: $other")
    }
  }
