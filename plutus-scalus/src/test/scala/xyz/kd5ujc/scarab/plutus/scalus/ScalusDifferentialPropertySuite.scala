// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{
  EvalRequest,
  EvalResult,
  PlutusBoundaryCorpus,
  PlutusData,
  PlutusLanguage,
  ScarabEvaluator,
  UplcScripts
}

/** Axis 3 differential property & fuzzing suite comparing [[ScalusEvaluator]] against
  * [[ScarabEvaluator]] across random `PlutusData` trees, arbitrary fuzzed byte payloads, and
  * generated V3 PV 11 UPLC programs.
  */
final class ScalusDifferentialPropertySuite extends ScalaCheckSuite:

  private val scalus = ScalusEvaluator.interpreter
  private val scarab = ScarabEvaluator.interpreter
  private val v3Pv11Model = PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11)

  private def genPlutusData(maxDepth: Int): Gen[PlutusData] =
    val leaf: Gen[PlutusData] = Gen.oneOf(
      Gen.chooseNum(Long.MinValue, Long.MaxValue).map(n => PlutusData.I(BigInt(n))),
      Gen
        .listOfN(8, Gen.choose(0, 255).map(_.toByte))
        .map(bs => PlutusData.B(Bytes.fromArray(bs.toArray)))
    )
    if maxDepth <= 0 then leaf
    else
      val sub = Gen.lzy(genPlutusData(maxDepth - 1))
      Gen.oneOf(
        leaf,
        Gen
          .chooseNum(0, 5)
          .flatMap(t =>
            Gen.resize(3, Gen.listOf(sub)).map(fs => PlutusData.Constr(BigInt(t), fs.toVector))
          ),
        Gen.resize(3, Gen.listOf(sub)).map(xs => PlutusData.List(xs.toVector)),
        Gen.resize(3, Gen.listOf(Gen.zip(sub, sub))).map(es => PlutusData.Map(es.toVector))
      )

  property("ScalusDataBridge.fromScalus(toScalus(d)) == d for arbitrary PlutusData") {
    Prop.forAll(genPlutusData(4)) { data =>
      ScalusDataBridge.fromScalus(ScalusDataBridge.toScalus(data)) == data
    }
  }

  property(
    "arbitrary fuzzed bytes never throw uncaught exceptions from ScalusEvaluator.validate or evaluate"
  ) {
    val genBytes =
      Gen.resize(128, Gen.containerOf[Array, Byte](Gen.choose(Byte.MinValue, Byte.MaxValue)))
    Prop.forAll(genBytes) { raw =>
      val bytes = Bytes.fromArray(raw)
      val dec = scalus.validate(PlutusLanguage.V3, 11, bytes)
      val ev = scalus.evaluate(
        EvalRequest(
          PlutusLanguage.V3,
          11,
          bytes,
          Vector(PlutusData.unit),
          v3Pv11Model,
          PlutusBoundaryCorpus.budget
        )
      )
      dec.isLeft || dec.isRight && (ev.isSuccess || !ev.isSuccess)
    }
  }

  property(
    "generated V3 PV 11 arithmetic and bytestring scripts match ScarabEvaluator in verdict and exact success budget"
  ) {
    val genCase = for
      a <- Gen.chooseNum(-1_000_000L, 1_000_000L)
      b <- Gen.chooseNum(-1_000_000L, 1_000_000L)
      op <- Gen.oneOf(
        "addInteger",
        "subtractInteger",
        "multiplyInteger",
        "divideInteger",
        "modInteger"
      )
      arg <- genPlutusData(2)
    yield (a, b, op, arg)

    Prop.forAll(genCase) { case (a, b, op, arg) =>
      val script = UplcScripts.compile(
        s"(program 1.1.0 (lam ctx [ (lam r (con unit ())) [ [ (builtin $op) (con integer $a) ] (con integer $b) ] ]))"
      )
      val req = EvalRequest(
        PlutusLanguage.V3,
        11,
        script,
        Vector(arg),
        v3Pv11Model,
        PlutusBoundaryCorpus.budget
      )
      val rScarab = scarab.evaluate(req)
      val rScalus = scalus.evaluate(req)
      (rScarab, rScalus) match
        case (EvalResult.Success(b1, l1), EvalResult.Success(b2, l2)) =>
          b1 == b2 && l1 == l2
        case (EvalResult.Failure(_, _, _), EvalResult.Failure(_, _, _)) =>
          true
        case _ =>
          false
    }
  }
