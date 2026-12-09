// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.uplc.flat.{
  Checks,
  FlatDecoder,
  FlatError,
  ScriptDecodeError,
  SerialisedScript
}

/** The end of a script's flat program as the ledger meets it, with the real decoder and evaluator:
  * bits or bytes after the program's filler are a malformed script (the reference's strict
  * `unflatWith`), at Babbage's phase 1 (`MalformedScriptWitnesses`, `MalformedReferenceScripts`)
  * and as a failed script in Alonzo's phase 2. Bytes after the script's CBOR byte string are a
  * separate layer: V1 and V2 keep them as a remainder, V3 refuses them (`deserialiseScript`). The
  * reference's verdicts for the same endings: `fixtures/reference/plutus-flat-decode` (`filler-*`,
  * `cbor-remainder*`).
  */
class FlatEndingSuite extends FunSuite:
  private val c = PlutusCase.load(Path.of("fixtures/preprod/plutus/tx-c70243bb.json"))
  private val scripts: Map[Bytes, Script] =
    (c.spent.values ++ c.references.values)
      .flatMap(_.referenceScript)
      .map(script => script.hash -> script)
      .toMap ++ c.babbageTx.wits.scripts.map { (h, s) =>
      val converted = s.rep match
        case era.AlonzoScriptRep.PlutusScript(p) => Script.plutus(p.kind, p.binary)
        case era.AlonzoScriptRep.NativeScript(n) => Script.nativeOf(n.rep.raw, n.rep.script)
      h -> converted
    }
  private val code =
    scripts.values
      .collectFirst { case Script(ScriptKind.PlutusV2, _, _, Some(bytes), _) => bytes }
      .getOrElse(fail("fixture has no Plutus V2 script with its bytes"))
  private val flat =
    SerialisedScript
      .byteString(code)
      .fold(_ => fail("fixture script is not a byte string"), _._1.toArray)

  private def wrapped(content: Array[Byte]): Bytes =
    Bytes.fromArray(FlatProgram.cborByteString(content))

  /** The fixture's program with one byte after its filler, inside the CBOR byte string. */
  private val trailing = wrapped(flat :+ 0x00.toByte)

  /** The fixture's program, unchanged, with one byte after its CBOR byte string. */
  private val remainder = Bytes.fromArray(code.toArray :+ 0x00.toByte)

  private def params(protocol: Int) = c.params.copy(protocolMajor = BigInt(protocol))

  /** The case's transaction as its era's decoder reads it, its Plutus witness scripts `witnesses`
    * alone.
    */
  private def withScripts(witnesses: Script*): Block.Transaction =
    era.EraTxChecks.withWitnesses(
      c.parts,
      Vector(ScriptKind.PlutusV1, ScriptKind.PlutusV2, ScriptKind.PlutusV3).map(kind =>
        era.EraTxChecks.witnessKey(kind) -> Option
          .when(witnesses.exists(_.kind == kind))(
            era.EraTxChecks.scriptList(
              witnesses.filter(_.kind == kind).map(_.plutus.getOrElse(fail("no script bytes")))*
            )
          )
      )*
    )

  /** The phase-1 script checks of the era of `protocol` (`validateScriptsWellFormed`:
    * `MalformedScriptWitnesses`, `MalformedReferenceScripts`) on `parts`, which that era's UTXOW
    * runs.
    */
  private def wellFormed(protocol: Int, parts: Block.Transaction) =
    era.EraTxChecks
      .wellFormed(
        era.EraTxChecks.eraAt(protocol),
        era.EraTxChecks.Read.Parts(parts),
        params(protocol),
        ScarabEvaluator.defaultDecoder,
        c.spent ++ c.references
      )
      .getOrElse(fail(s"no well-formedness check at $protocol"))

  /** The one failure of the witness script of the hash `h`, malformed. */
  private def witnessMalformed(
      h: Bytes
  ): Either[LedgerDefect, Vector[era.rules.BabbageUtxowPredFailure[?]]] =
    Right(
      Vector(
        era.rules.BabbageUtxowPredFailure.MalformedScriptWitnesses[state.Babbage](
          cats.data.NonEmptySet.fromSetUnsafe(scala.collection.immutable.SortedSet(h))
        )
      )
    )

  /** The one failure of the reference script of the hash `h`, malformed. */
  private def referenceMalformed(
      h: Bytes
  ): Either[LedgerDefect, Vector[era.rules.BabbageUtxowPredFailure[?]]] =
    Right(
      Vector(
        era.rules.BabbageUtxowPredFailure.MalformedReferenceScripts[state.Babbage](
          cats.data.NonEmptySet.fromSetUnsafe(scala.collection.immutable.SortedSet(h))
        )
      )
    )

  test("the fixture's own script ends exactly behind its filler") {
    assert(FlatDecoder.program(Bytes.fromArray(flat), Checks.unrestricted).isRight)
    assertEquals(
      FlatDecoder.program(Bytes.fromArray(flat :+ 0x00.toByte), Checks.unrestricted).map(_ => ()),
      Left(FlatError.TooMuchSpace(flat.length.toLong * 8))
    )
  }

  test("Babbage phase 1: a byte after the filler makes a witness or reference script malformed") {
    val bad = Script.plutus(ScriptKind.PlutusV2, trailing)
    for protocol <- Vector(7, 8) do
      assertEquals(
        wellFormed(protocol, withScripts(bad)),
        witnessMalformed(bad.hash),
        s"protocol $protocol"
      )
      // the script as the only output's reference script, no Plutus witness
      val address = EraDecodeRef
        .bodyOutputs(c.parts.body, xyz.kd5ujc.scarab.protocol.Era.Babbage)
        .fold(e => fail(e.toString), _._3)
        .headOption
        .getOrElse(fail("fixture has no output"))
        .address
      val referenced = era.EraTxChecks.withBody(
        withScripts(),
        1 -> Some(
          xyz.kd5ujc.scarab.codec.Value.Arr(
            Vector(
              xyz.kd5ujc.scarab.codec.Node(
                era.EraTxChecks.outputWithScript(address.raw, 2, trailing),
                Bytes.empty
              )
            )
          )
        )
      )
      assertEquals(
        wellFormed(protocol, referenced),
        referenceMalformed(bad.hash),
        s"protocol $protocol"
      )
  }

  test("Babbage phase 1: a byte after the CBOR item is a V2 remainder, a V3 refusal") {
    for protocol <- Vector(7, 8) do
      val kept = Script.plutus(ScriptKind.PlutusV2, remainder)
      assertEquals(wellFormed(protocol, withScripts(kept)), Right(Vector.empty))
    val v3 = Script.plutus(ScriptKind.PlutusV3, remainder)
    assertEquals(wellFormed(9, withScripts(v3)), witnessMalformed(v3.hash))
  }

  test("Alonzo phase 2: a byte after the filler fails a V1 script; a remainder does not") {
    import FlatProgram.{Lam, unit}
    // a V1 validator that ignores its datum, redeemer and context
    val validator = FlatProgram.flat((1, 0, 0), Lam(Lam(Lam(unit))))
    val redeemer = Redeemer(0, 0, Bytes.empty, ExUnits.zero)
    def run(script: Bytes, protocol: Int) =
      Phase2.run(
        Vector(
          redeemer -> EvalRequest(
            PlutusLanguage.V1,
            protocol,
            script,
            Vector.fill(3)(PlutusData.unit),
            FlatDecodeCorpus.costModel(PlutusLanguage.V1, protocol),
            FlatDecodeCorpus.budget
          )
        ),
        ScarabEvaluator.default
      )
    for protocol <- Vector(5, 6) do
      assert(run(wrapped(validator), protocol).passed, s"control at protocol $protocol")
      assert(
        run(Bytes.fromArray(wrapped(validator).toArray :+ 0x00.toByte), protocol).passed,
        s"remainder at protocol $protocol"
      )
      // the decoder names the reference's `tooMuchSpace` by where the filler ends
      val expected =
        ScriptProblem.Uplc(
          ScriptDecodeError.Flat(FlatError.TooMuchSpace(validator.length.toLong * 8))
        )
      run(wrapped(validator :+ 0x00.toByte), protocol) match
        case Phase2.Outcome.Failed(_, failures) =>
          assertEquals(failures.map(_.reason).toVector, Vector(EvalFailure.Decode(expected)))
        case other => fail(s"protocol $protocol: unexpected $other")
  }
