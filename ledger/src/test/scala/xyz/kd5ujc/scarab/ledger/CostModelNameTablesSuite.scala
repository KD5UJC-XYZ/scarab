// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Json, JsonObject}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The PlutusV3 cost-model parameter names of plutus 1.70.0.0 (361, the reference node 11.1.3's)
  * and of 1.71.0.0 (369, the Leios testnet build's; `PlutusLedgerApi/V3/ParamName.hs` at
  * `261766ad`, recorded in the 1.71.0.0 view of the test resources `plutus-reference`) differ only
  * in eight names after the 361st, those of `keepPolicies` and `dropPolicies`. The ledger names
  * PlutusV3 and PlutusV4 cost models with them alike (`plutusVXParamNames`, `CostModels.hs:262-266`
  * at cardano-ledger 9df9f98c).
  *
  * The owner decided (2026-11-04) that the networks of the mainnet lineage read cost models by the
  * 1.70.0.0 names and the Leios testnet by the 1.71.0.0 names. This suite pins that no reader of
  * this node depends on which: a genesis cost model given by name is read by the first 251 names
  * only (`costModelFromMap` of `costModelInitParamNames`, `CostModels.hs:205-228`), every other
  * list by position at any length (`CostModelDecode`), and an evaluation reads the list by
  * position, where the values after the 361st cost only builtins of batch 7, which no protocol
  * version enables (`builtinsIntroducedIn`, `futurePV`). A reader that names parameters past the
  * 251st (such as `costModelToMap`, the JSON of a cost model) must select the table by the network
  * and extend this suite.
  *
  * The Leios build's PlutusV4 genesis model is such a reader since cardano-ledger fa5547e6: it is
  * read by the first 369 names (`costModelInitParamCount`, `CostModels.hs:234-242`) of plutus
  * 1.73.0.0's PlutusV4 table, which is its PlutusV3 table, the 1.71.0.0 one
  * ([[GenesisCostModels.initialNames]]); the last test pins it.
  */
class CostModelNameTablesSuite extends FunSuite:
  private val v170: Vector[String] = ParamNames.v3

  private val v171: Vector[String] =
    PlutusReference
      .view(ReferenceRelease.Plutus1_71)
      .read("ledger-api/V3-param-names.txt")
      .linesIterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .map(ParamNames.show)
      .toVector

  private val lengths = Vector(361, 362, 365, 369)

  test("the 1.71.0.0 table is the 1.70.0.0 table and eight names of batch 7") {
    assertEquals(v170.size, 361)
    assertEquals(v171.size, 369)
    assertEquals(v171.take(361), v170)
    assert(v171.drop(361).forall(n => n.startsWith("keepPolicies") || n.startsWith("dropPolicies")))
  }

  /** A genesis cost model of `language` given by the first `length` of `names`, valued by position.
    */
  private def byName(language: CostModelLanguage, names: Vector[String], length: Int): Json =
    Json.obj(
      language.key -> Json.fromJsonObject(
        JsonObject.fromIterable(
          names.take(length).zipWithIndex.map((n, i) => n -> Json.fromLong(i.toLong))
        )
      )
    )

  /** The languages whose genesis model the build reads by the first 251 names. */
  private def firstNames(build: ReferenceBuild): Vector[CostModelLanguage] = build match
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0 => Vector(CostModelLanguage.PlutusV3)
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
      Vector(CostModelLanguage.PlutusV3, CostModelLanguage.PlutusV4)

  test("a genesis cost model given by name reads the same under either table, at every length") {
    for
      build <- ReferenceBuild.values.toVector
      language <- firstNames(build)
      length <- lengths
    do
      given ReferenceBuild = build
      val old =
        GenesisCostModels.parse(lenient = true, Vector.empty, byName(language, v170, length))
      val newer =
        GenesisCostModels.parse(lenient = true, Vector.empty, byName(language, v171, length))
      assertEquals(newer, old, s"$build, $language, $length names")
      assertEquals(
        old.map(_.valid.get(language).map(_.size)),
        Right(Some(language.initialCount)),
        s"$build, $language: the first ${language.initialCount} names are read"
      )
  }

  test(
    "the Leios build reads a PlutusV4 genesis model given by name by the 369 names of plutus 1.73.0.0 (cardano-ledger fa5547e6)"
  ) {
    given ReferenceBuild = ReferenceBuild.Leios
    val language = CostModelLanguage.PlutusV4
    assertEquals(GenesisCostModels.initialNames(language), v171)
    assertEquals(GenesisCostModels.initialCount(language), 369)
    // every name given: the values in the table's order
    assertEquals(
      GenesisCostModels
        .parse(lenient = true, Vector.empty, byName(language, v171, 369))
        .map(_.valid.get(language)),
      Right(Some(Vector.range(0L, 369L)))
    )
    // the 1.70.0.0 table lacks the eight names of the policy filters, which are missing
    for length <- lengths do
      assertEquals(
        GenesisCostModels.parse(lenient = true, Vector.empty, byName(language, v170, length)),
        Left(CostModelProblem.MissingParameters(language, v171.drop(361))),
        s"$length names"
      )
    // not lenient, the object has exactly 369 keys
    val extra = byName(language, v171, 369).mapObject(o =>
      o.add(
        language.key,
        o(language.key)
          .flatMap(_.asObject)
          .fold(Json.Null)(m => Json.fromJsonObject(m.add("unknown-name", Json.fromLong(0L))))
      )
    )
    assertEquals(
      GenesisCostModels.parse(lenient = false, Vector(language), extra),
      Left(CostModelProblem.ParameterCount(language, 370, 369))
    )
  }

  private def head(major: Int, n: Int): String =
    if n < 24 then f"${(major << 5) | n}%02x"
    else if n < 256 then f"${(major << 5) | 24}%02x$n%02x"
    else f"${(major << 5) | 25}%02x$n%04x"

  test("an update's cost model is kept at every length, by position") {
    for
      language <- Vector(2, 3)
      length <- lengths
    do
      val raw = head(5, 1) + head(0, language) + head(4, length) + (0 until length)
        .map(i => head(0, i % 24))
        .mkString
      val node = (Bytes.fromHex(raw): Either[Bytes.HexError | Cbor.Error, Bytes])
        .flatMap(Cbor.decode(_))
        .fold(e => fail(e.toString), identity)
      assertEquals(
        CostModelDecode.decode(node, CostModelDecode.Format.Open).map(_.get(language).map(_.size)),
        Right(Some(length)),
        s"language $language, $length values"
      )
  }

  test("an evaluation gives the same verdict and budget for a list of 361 values or more") {
    val script = UplcScripts.compile(
      "(program 1.1.0 [ (lam r (con unit ())) " +
        "[ [ (builtin appendByteString) (con bytestring #0102) ] (con bytestring #03) ] ])"
    )
    // the reference's default PlutusV3 parameters at protocol 11, as many as the list has names
    val base = PlutusBoundaryCorpus.costModel(PlutusLanguage.V3, 11)
    def model(length: Int): Vector[Long] = base.padTo(length, 1000L).take(length)
    for
      (language, protocol) <- Vector(PlutusLanguage.V3 -> 11)
      length <- lengths
    do
      def run(m: Vector[Long]) = ScarabEvaluator.pure.evaluate(
        EvalRequest(
          language,
          protocol,
          script,
          Vector.empty,
          m,
          ExUnits(BigInt(1) << 30, BigInt(1) << 40)
        )
      )
      val truncated = run(model(361))
      assert(truncated.isSuccess, truncated.toString)
      assertEquals(run(model(length)), truncated, s"$language at $protocol, $length values")
  }
