// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.{Decoder, Json}
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoPlutusEvaluate,
  AsIxItem,
  EraPlutusTxInfo,
  EraTxBody,
  LedgerLevelTxInfo,
  LedgerTxInfo,
  PParams,
  ProtVer,
  ToData,
  TxLevel,
  UTxOs,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayPlutusPurpose}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.{PlutusData, PlutusLanguage, ScarabEvaluator}

/** Actual reference submissions bind phase-1 datum admission to the independently usable context
  * translation: getSpendingDatum returns Maybe (Alonzo/UTxO.hs:229-240, cardano-ledger f649f975),
  * and Nothing selects two legacy arguments (Alonzo/Plutus/TxInfo.hs:184-194) or V3 SpendingScript
  * ... Nothing.
  */
class SpendingDatumSuite extends FunSuite:
  private enum Mode(val wire: String):
    case Missing extends Mode("missing-witness")
    case Supplied extends Mode("supplied-witness")
    case None extends Mode("no-datum")

  private enum Phase1:
    case MissingRequiredDatums(hashes: Set[Bytes], received: Set[Bytes])
    case UnspendableUTxONoDatumHash(inputs: Set[TxIn])

  private def field[A: Decoder](json: Json, name: String): A =
    json.hcursor.get[A](name).fold(error => fail(error.message), identity)

  private final case class Recorded(json: Json):
    val c = PlutusCase.fromJson(json)
    val tx = c.conwayTx
    val datum = field[Json](json, "datumCase")
    val mode =
      Mode.values.find(_.wire == field[String](datum, "mode")).getOrElse(fail("datum mode"))
    val language = PlutusLanguage.values
      .find(_.id + 1 == field[Int](datum, "language"))
      .getOrElse(fail("datum language"))
    val accepted = field[Boolean](field[Json](json, "reference"), "accepted")
    val redeemerPtr =
      tx.wits.redeemers.entries.headOption.getOrElse(fail("no spending redeemer"))._1
    val redeemerData =
      tx.wits.redeemers.entries.headOption.getOrElse(fail("no spending redeemer"))._2._1
    given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
    val purpose = EraTxBody.conway
      .redeemerPointerInverse[TxLevel.Top](tx.body, redeemerPtr)
      .getOrElse(fail("unresolved spending purpose"))
    val allInputs = c.spent ++ c.collateral

    val phase1: Option[Phase1] = mode match
      case Mode.Missing =>
        val hashes = c.spent.values
          .flatMap(_.datum match
            case Datum.Hash(hash) => Some(hash)
            case _                => Option.empty[Bytes])
          .toSet
        Some(Phase1.MissingRequiredDatums(hashes, Set.empty))
      case Mode.None if language != PlutusLanguage.V3 =>
        purpose match
          case ConwayPlutusPurpose.ConwaySpending(AsIxItem(_, input)) =>
            Some(Phase1.UnspendableUTxONoDatumHash(Set(input)))
          case _ => fail("not spending")
      case _ => scala.None

  private val cases =
    parse(Files.readString(Path.of("fixtures/reference/spending-datum/conway-pv10.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
      .map(Recorded(_))

  test("actual reference coverage includes every language, datum mode and validity flag") {
    assertEquals(cases.size, 18)
    assertEquals(
      cases.map(r => (r.language, r.mode, r.c.parts.isValid)).toSet,
      (for
        l <- PlutusLanguage.values.filterNot(_ == PlutusLanguage.V4)
        m <- Mode.values
        flag <- Vector(true, false)
      yield (l, m, flag)).toSet
    )
  }

  /** The refusal of a case, as Conway's era LEDGER gives it (alone, or in a block's LEDGERS): its
    * failures in the reference's order, the recorded phase-1 failure or else the validation tag's.
    */
  private def eraRefusal(r: Recorded, failures: Vector[era.rules.LedgerPredFailure[Conway]]): Unit =
    import era.rules.{
      ConwayLedgerPredFailure as L,
      ConwayUtxoPredFailure as U,
      ConwayUtxosPredFailure as S,
      ConwayUtxowPredFailure as W,
      TagMismatchDescription
    }
    (r.phase1, failures) match
      case (
            Some(Phase1.MissingRequiredDatums(hashes, received)),
            Vector(L.ConwayUtxowFailure(W.MissingRequiredDatums(missing, supplied)))
          ) =>
        assertEquals((missing.toSortedSet.toSet, supplied), (hashes, received))
      case (
            Some(Phase1.UnspendableUTxONoDatumHash(inputs)),
            Vector(L.ConwayUtxowFailure(W.UnspendableUTxONoDatumHash(unspendable)))
          ) =>
        assertEquals(unspendable.toSortedSet.toSet, inputs)
      case (
            None,
            Vector(
              L.ConwayUtxowFailure(
                W.UtxoFailure(
                  U.UtxosFailure(
                    S.ValidationTagMismatch(
                      era.IsPhase2Valid.Phase2Invalid,
                      TagMismatchDescription.PassedUnexpectedly
                    )
                  )
                )
              )
            )
          ) =>
        ()
      case (expected, other) => fail(s"not the reference's refusal ($expected): $other")

  private def disposition(r: Recorded, after: Utxo): Unit =
    r.c.spent.keys.foreach(in => assertEquals(!after.contains(in), r.accepted))
    r.c.collateral.keys.foreach(in => assert(after.contains(in)))

  cases.foreach { r =>
    val c = r.c
    test(s"${c.name}: original signed bytes, optional datum and phase-1 admission") {
      val original = "84" + field[String](r.json, "body") + field[String](r.json, "witnesses") +
        (if c.parts.isValid then "f5" else "f4") + "f6"
      assertEquals(field[String](r.datum, "transaction"), original)
      given EraTxBody.conway.Level[TxLevel.Top] = EraTxBody.conway.top
      assertEquals(
        field[String](r.json, "txId"),
        EraTxBody.conway.id[TxLevel.Top](r.tx.body).hex
      )
      assertEquals(
        r.tx.wits.scripts.values
          .flatMap(era.EraScript.conway.toPlutusScript(_).map(_.binary))
          .toVector
          .map(_.hex),
        Vector(field[String](r.datum, "script"))
      )
      val pv = ProtVer(Version.mkVersion(10).get, Unsigned.lit[Unsigned.Width.W32](0))
      val utxo = UTxOs.fromStored[Conway](c.spent ++ c.references).fold(e => fail(s"$e"), identity)
      val lti = LedgerTxInfo[TxLevel.Top, Conway](
        pv,
        c.posix,
        utxo,
        r.tx,
        Nil,
        LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
      )
      val args = r.language match
        case PlutusLanguage.V1 =>
          val t = EraPlutusTxInfo.conwayPlutusV1
          t.toPlutusTxInfo(lti)
            .unPlutusTxInfoResult
            .flatMap(info => t.toPlutusArgs(lti, info, r.purpose, r.redeemerData))
            .map(a =>
              era.LegacyPlutusArgs.legacyPlutusArgsToData(a.unPlutusV1Args)(using
                ToData[era.PV1.ScriptContext]
              )
            )
            .fold(e => fail(e.toString), identity)
        case PlutusLanguage.V2 =>
          val t = EraPlutusTxInfo.conwayPlutusV2
          t.toPlutusTxInfo(lti)
            .unPlutusTxInfoResult
            .flatMap(info => t.toPlutusArgs(lti, info, r.purpose, r.redeemerData))
            .map(a =>
              era.LegacyPlutusArgs.legacyPlutusArgsToData(a.unPlutusV2Args)(using
                ToData[era.PV2.ScriptContext]
              )
            )
            .fold(e => fail(e.toString), identity)
        case PlutusLanguage.V3 =>
          val t = EraPlutusTxInfo.conwayPlutusV3
          t.toPlutusTxInfo(lti)
            .unPlutusTxInfoResult
            .flatMap(info => t.toPlutusArgs(lti, info, r.purpose, r.redeemerData))
            .map(a => Vector(ToData[era.PV3.ScriptContext].toBuiltinData(a.unPlutusV3Args)))
            .fold(e => fail(e.toString), identity)
        case PlutusLanguage.V4 => fail("unexpected PlutusV4")
      val datum = Option.when(r.mode == Mode.Supplied)(PlutusData.I(42))
      if r.language == PlutusLanguage.V3 then
        args match
          case Vector(
                PlutusData.Constr(_, Vector(_, _, PlutusData.Constr(tag, Vector(_, found))))
              ) =>
            assertEquals(tag, BigInt(1))
            assertEquals(found, PlutusData.maybe(datum))
          case other => fail(s"not a V3 spending script info: $other")
      else
        assertEquals(args.size, if datum.isDefined then 3 else 2)
        datum.foreach(d => assertEquals(args.headOption, Some(d)))
      val pp = PParams[Conway](
        ConwayPParams.fromStored(c.params).fold(e => fail(s"$e"), identity)
      )
      val collected = AlonzoPlutusEvaluate
        .collectPlutusScriptsWithContext[Conway](c.posix, pp, r.tx, utxo)
        .fold(e => fail(s"$e"), identity)
      val results = collected.map(pwc =>
        ScarabEvaluator.default.evaluate(era.PlutusWithContext.evalRequest(pwc))
      )
      assertEquals(results.size, 1)
      assert(results.headOption.exists(_.isInstanceOf[xyz.kd5ujc.scarab.plutus.EvalResult.Success]))
    }

    // the source's required-hash check is language- and flag-independent across the versions
    // Conway's LEDGER runs at: the case's refusal at each (Alonzo's and Babbage's UTXOW refuse a
    // missing required datum alike: AlonzoUtxowSuite's "datums-spent-plutus", BabbageUtxowSuite's
    // "refusal-corpora-babbage")
    if r.mode == Mode.Missing then
      test(s"${c.name}: Conway's LEDGER refuses the missing datum at every version it runs at") {
        (9 to 11).foreach { protocol =>
          val params = c.params.copy(protocolMajor = BigInt(protocol))
          era.conway.ConwayTestKit.eraVerdict(
            Build.funded(Build.nes[Conway](5, params), r.allInputs),
            r.tx,
            TestLedger.env
          ) match
            case Left(failures) => eraRefusal(r, failures)
            case Right(_)       => fail(s"protocol $protocol: admitted")
        }
      }

    test(s"${c.name}: complete LEDGER and BBODY verdicts preserve funding and collateral") {
      def nes = Build.funded(Build.nes[Conway](5, c.params), r.allInputs)
      era.conway.ConwayTestKit.eraVerdict(
        nes,
        r.tx,
        TestLedger.env
      ) match
        case Right(after)   => assert(r.accepted); disposition(r, after.utxo.utxo.utxo)
        case Left(failures) => assert(!r.accepted); eraRefusal(r, failures)
      // a block of the transaction on Conway's era run, as the node applies Conway blocks
      era.conway.ConwayTestKit.eraBbody(nes, r.tx, TestLedger.env) match
        case Right(after) => assert(r.accepted); disposition(r, after.utxo.utxo.utxo)
        case Left(failures) =>
          assert(!r.accepted); eraRefusal(r, era.conway.ConwayTestKit.ledgersFailures(failures))
    }
  }

  // ---- Alonzo's and Babbage's UTXOW, which the reference's Conway cases cannot reach

  test(
    "Alonzo's and Babbage's UTXOW refuse a missing required datum alone, of a V1 script at 5 to 8 or a V2 at 7 and 8, either flag"
  ) {
    // a spent output locked by a Plutus script, the script a witness and its spending redeemer
    // given, its datum hash not among the witness datums: the datum and redeemer predicates of the
    // era of the version on the one transaction give `MissingRequiredDatums` of that hash, no datum
    // received, and nothing else (the old sweep's matrix: V1 at 5 to 8, V2 at 7 and 8)
    val datum = Bytes(Vector(0x01.toByte))
    val hash = xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(datum)
    val spent = TestLedger.txIn(3)
    val redeemer = xyz.kd5ujc.scarab.ledger
      .Redeemer(0, 0, Bytes(Vector(0x00.toByte)), xyz.kd5ujc.scarab.plutus.ExUnits(1000, 1000))
    for
      (major, kind) <- Vector(5, 6, 7, 8).map(_ -> xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV1) ++
        Vector(7, 8).map(_ -> xyz.kd5ujc.scarab.ledger.ScriptKind.PlutusV2)
      valid <- Vector(true, false)
    do
      val at = era.EraTxChecks.eraAt(major)
      val script = xyz.kd5ujc.scarab.ledger.Script.plutus(kind, Bytes(Vector.fill(10)(7.toByte)))
      val address =
        xyz.kd5ujc.scarab.ledger.Address
          .decode(Bytes(0x70.toByte +: script.hash.value))
          .fold(e => fail(e.toString), identity)
      val locked = xyz.kd5ujc.scarab.ledger
        .TxOut(address, xyz.kd5ujc.scarab.ledger.Value.coin(50000000))
        .copy(datum = xyz.kd5ujc.scarab.ledger.Datum.Hash(hash))
      val tx = TestLedger.tx(
        era.babbage.BabbageTestKit.flatBody(Vector(spent), Vector.empty, 0),
        Vector.empty,
        TestLedger.Witnesses.empty.copy(scripts = Vector(script), redeemers = Vector(redeemer)),
        isValid = valid
      )
      val parts = era.PreConwayPool.parts(
        tx,
        Vector.empty,
        legacyOutputs = at == xyz.kd5ujc.scarab.protocol.Era.Alonzo
      )
      val read = era.EraTxChecks.Read.Parts(parts)
      val outputs = Map(spent -> locked)
      era.EraTxChecks
        .datums(at, read, outputs) ++ era.EraTxChecks.redeemers(at, read, outputs) match
        case Vector(era.rules.AlonzoUtxowPredFailure.MissingRequiredDatums(missing, received)) =>
          assertEquals((missing.toSortedSet.toSet, received), (Set(hash), Set.empty[Bytes]))
        case other => fail(s"$major, $kind, valid $valid: not the missing datum alone: $other")
  }
