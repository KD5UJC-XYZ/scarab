// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Id
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxowPredFailure as UtxowF
import xyz.kd5ujc.scarab.plutus.*
import xyz.kd5ujc.scarab.protocol.Era

class AuxiliaryScriptsSuite extends FunSuite:
  import ContextReferenceCases.{field, hex}
  private val rows =
    parse(Files.readString(Path.of("fixtures/reference/auxiliary-scripts/auxiliary.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
  private val base: Map[String, Block.Transaction] = Vector(5, 7, 9).map { pv =>
    val era = if pv == 5 then "alonzo" else if pv == 7 then "babbage" else "conway"
    val json = parse(Files.readString(Path.of(s"fixtures/reference/v1-context/$era-pv$pv.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .flatMap(_.headOption)
      .getOrElse(fail("no base"))
    era -> PlutusCase.fromJson(json).parts
  }.toMap

  private final case class AuxTx(
      auxHash: Option[Bytes],
      auxiliary: Option[Bytes],
      isValid: Boolean
  )

  private def bodyBytes(auxHash: Option[Bytes]): Bytes =
    val entries = Vector("0080", "0180", "0200") ++ auxHash.map(h => "075820" + h.hex).toVector
    val head = f"${0xa0 + entries.size}%02x"
    hex(head + entries.mkString)

  private def withAuxiliary(tx: AuxTx, bytes: Bytes): AuxTx =
    tx.copy(
      auxHash = Some(Blake2b.hash256.hash(bytes)),
      auxiliary = Some(bytes)
    )

  private def auxiliary(kind: String): Bytes =
    hex(
      field[String](
        rows
          .find(row => field[String](row, "name") == s"conway-pv10-$kind")
          .getOrElse(fail(s"missing $kind")),
        "auxiliary"
      )
    )

  private def synthetic(bytes: Bytes, valid: Boolean): AuxTx =
    withAuxiliary(AuxTx(None, None, valid), bytes)

  /** The transaction `tx` as its era's decoder reads it (minimal valid body + empty witnesses). */
  private def parts(tx: AuxTx): era.EraTxChecks.Read =
    era.EraTxChecks.Read.Parts(
      Block.Transaction(bodyBytes(tx.auxHash), hex("a0"), tx.auxiliary, tx.isValid)
    )

  /** `validateMetadata` of the era of `major` on `tx` ([[era.EraTxChecks.metadata]]). */
  private def metadata(
      major: Int,
      tx: AuxTx,
      decoder: ScriptDecoder[Id] = TestLedger.env.decoder
  ): Either[LedgerDefect, Vector[UtxowF[?]]] =
    era.EraTxChecks.metadata(
      era.EraTxChecks.eraAt(major),
      parts(tx),
      TestLedger.params(major),
      decoder
    )

  /** The auxiliary data of `tx` does not read: its era's decoder refuses the transaction, and reads
    * the same transaction (identical body including its auxiliary-data hash, and witnesses) without
    * the auxiliary bytes, so that the refusal is strictly the auxiliary data's.
    */
  private def undecodable(major: Int, tx: AuxTx): Unit =
    val at = era.EraTxChecks.eraAt(major)
    val without = tx.copy(auxiliary = None)
    assertEquals(
      era.EraTxChecks.decoded(at, parts(without)),
      Right(()),
      "without the auxiliary data"
    )
    era.EraTxChecks.decoded(at, parts(tx)) match
      case Left(_: era.EraTxError.Decode) => ()
      case other                          => fail(s"not refused by the decoder: $other")

  rows.foreach { row =>
    test(s"${field[String](row, "name")}: independent auxiliary decoder and validity predicate") {
      val major = field[Int](row, "protocolMajor")
      val era = if major < 7 then Era.Alonzo else if major < 9 then Era.Babbage else Era.Conway
      val bytes = hex(field[String](row, "auxiliary"))
      val reference = field[Json](row, "oracle")
      val decoded = field[Boolean](reference, "decoded")
      assertEquals(AuxiliaryScripts.read(bytes, era, major).isRight, decoded)
      val original = base(era.toString.toLowerCase)
      assertEquals(
        EraDecodeRef
          .fromBlock(Block.Transaction(original.body, original.witnesses, Some(bytes), true), era)
          .isRight,
        decoded
      )
      // the era's UTXOW of the major, whose `validateMetadata` reads the data; data that does not
      // read is refused by the era's decoder, before any rule
      for valid <- Vector(true, false) do
        val tx = synthetic(bytes, valid)
        if !decoded then undecodable(major, tx)
        else if field[Boolean](reference, "valid") then
          assertEquals(metadata(major, tx), Right(Vector.empty))
        else
          metadata(major, tx) match
            case Right(Vector(_: UtxowF.InvalidMetadata[?])) => ()
            case other                                       => fail(s"not InvalidMetadata: $other")
    }
  }

  // `validateMetadata` (`Shelley/Rules/Utxow.hs:427-443`, cardano-ledger f649f975): with the hash
  // and the data, the hash and the well-formed scripts are both checked and both reported, the hash
  // first
  test(
    "structural decoder failures are refusals; a wrong hash and a malformed script are both reported"
  ) {
    // a hash of the right length that is not the data's
    val wrong = Bytes(Vector.fill(32)(0.toByte))
    for valid <- Vector(true, false) do
      val malformedEnvelope = synthetic(auxiliary("v1-script-not-bytes"), valid)
      val badHash = malformedEnvelope.copy(auxHash = Some(wrong))
      undecodable(10, badHash)
      val malformedFlat = synthetic(auxiliary("v1-malformed"), valid)
      val wrongHash = malformedFlat.copy(auxHash = Some(wrong))
      metadata(10, wrongHash) match
        case Right(
              Vector(
                _: UtxowF.ConflictingMetadataHash[?],
                _: UtxowF.InvalidMetadata[?]
              )
            ) =>
          ()
        case other => fail(s"not the hash and then the scripts: $other")
  }

  private val unavailable: ScriptDecoder[Id] = (_, _, _) =>
    Left(ScriptDecodeFailure.Unavailable(BackendFailure.StackExhausted))
  test("an auxiliary backend outage is unavailable for either validity tag") {
    for valid <- Vector(true, false) do
      metadata(10, synthetic(auxiliary("v1-wellformed"), valid), unavailable) match
        case Left(
              LedgerFailure.Unavailable(
                _,
                _: ScriptLocation.Phase1,
                EvalFailure.Unsupported(BackendFailure.StackExhausted)
              )
            ) =>
          ()
        case other => fail(s"backend outage became a script verdict: $other")
  }

  test("deep metadata decodes and validates on a 256KiB stack") {
    val bytes =
      Bytes(Vector(0xa1.toByte, 0.toByte) ++ Vector.fill(20000)(0x81.toByte) ++ Vector(0.toByte))
    assertEquals(
      PreprodDeepTx.onSmallStack(AuxiliaryScripts.read(bytes, Era.Conway, 10)),
      Right(Vector.empty)
    )
  }

  // ---- the auxiliary data in a block --------------------------------------------------------

  /** The second transaction's auxiliary data, refused or giving no verdict, through a whole block's
    * BBODY, serially and prepared, on Babbage's era run at protocol version 8 (as the flat body ran
    * these checks until it was deleted, #85) and on Conway's at 11
    * ([[era.conway.ConwayScriptedBlocks]] builds its blocks at 11; the auxiliary data's cases are
    * recorded at 10).
    */
  private val passing = ContextReferenceCases
    .Recorded(
      parse(Files.readString(Path.of("fixtures/reference/script-results/aggregation.json")))
        .fold(e => fail(e.message), identity)
        .asArray
        .flatMap(_.find(j => field[String](j, "name") == "api-v1-passpasspass"))
        .getOrElse(fail("no api-v1-passpasspass"))
    )

  /** The parameters of the Babbage blocks: the recorded case's at version 8, without fees. */
  private val babbageParams = passing.params.copy(
    protocolMajor = 8,
    minFeeA = 0,
    minFeeB = 0,
    coinsPerUTxOByte = 0,
    priceMem = xyz.kd5ujc.scarab.codec.Rational.zero,
    priceSteps = xyz.kd5ujc.scarab.codec.Rational.zero
  )

  /** A Babbage block at 8 of two V1 minting transactions flagged `valid`, the second's auxiliary
    * data `supplied`.
    */
  private def babbageBlock(supplied: Option[Bytes], valid: Boolean) =
    era.babbage.BabbageScriptBlocks.minting(
      passing.original,
      passing.tx,
      babbageParams,
      valid,
      supplied.fold(Map.empty[Int, Bytes])(a => Map(1 -> a))
    )

  private def babbageBody(
      minted: era.babbage.BabbageScriptBlocks.Minted,
      valid: Boolean,
      decoder: ScriptDecoder[Id],
      on: Option[state.LedgerState[state.Babbage]] = None
  ): era.rules.BabbageBlockRun.Body =
    era.babbage.BabbageScriptBlocks.program(
      minted.raw,
      on.getOrElse(minted.state),
      minted.params,
      TestLedger.scripted(valid),
      decoder
    )

  /** A Conway block at 11 of three script transactions, each flagged `valid`, the second's
    * auxiliary data `supplied`.
    */
  private def conwayBlock(supplied: Option[Bytes], valid: Boolean) =
    import era.conway.ConwayScriptedBlocks
    val script = era.PlutusLoop.script(2)
    ConwayScriptedBlocks.shaped(
      3,
      script,
      ConwayScriptedBlocks.spent(script),
      auxiliary = supplied.fold(Map.empty[Int, Bytes])(a => Map(1 -> a))
    )((i, _, spec) =>
      spec.copy(
        valid = valid,
        auxiliaryHash = supplied.filter(_ => i == 1).map(Blake2b.hash256.hash(_))
      )
    )

  private val babbageMetadataRefused: era.rules.AlonzoBbodyPredFailure[state.Babbage] => Boolean =
    case era.rules.AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(
          era.rules.ShelleyBbodyPredFailure.LedgersFailure(
            era.rules.ShelleyLedgersPredFailure.LedgerFailure(
              era.rules.ShelleyLedgerPredFailure.UtxowFailure(
                era.rules.BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
                  era.rules.AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
                    UtxowF.InvalidMetadata()
                  )
                )
              )
            )
          )
        ) =>
      true
    case _ => false

  private val metadataRefused: era.rules.BbodyPredFailure[state.Conway] => Boolean =
    case era.rules.ConwayBbodyPredFailure.LedgersFailure(
          era.rules.ShelleyLedgersPredFailure.LedgerFailure(
            era.rules.ConwayLedgerPredFailure.ConwayUtxowFailure(
              era.rules.ConwayUtxowPredFailure.InvalidMetadata()
            )
          )
        ) =>
      true
    case _ => false

  /** The decoder that has no verdict on the well-formed auxiliary script, the default's on any
    * other.
    */
  private val auxiliaryOutage: ScriptDecoder[Id] =
    val code = AuxiliaryScripts
      .read(auxiliary("v1-wellformed"), Era.Conway, 10)
      .fold(error => fail(error.toString), identity)
      .headOption
      .getOrElse(fail("no auxiliary script"))
      .code
    (language, major, script) =>
      if script == code then unavailable.validate(language, major, script)
      else ScarabEvaluator.defaultDecoder.validate(language, major, script)

  /** The decoder's outage on the auxiliary script, named as phase 1 names it. */
  private def auxiliaryUnavailable(failure: LedgerFailure): Boolean = failure match
    case LedgerFailure.Unavailable(
          _,
          _: ScriptLocation.Phase1,
          EvalFailure.Unsupported(BackendFailure.StackExhausted)
        ) =>
      true
    case _ => false

  test(
    "Babbage at 8: late auxiliary failure refuses full BBODY in serial/prepared paths without publishing its prefix"
  ) {
    for valid <- Vector(true, false) do
      val minted = babbageBlock(Some(auxiliary("v1-malformed")), valid)
      val initial = minted.state
      val program = babbageBody(minted, valid, ScarabEvaluator.defaultDecoder)
      val serial = program.serial
      val plan = program.prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Right(Left(era.rules.BabbageBlockRun.Refusal.Failed(failures))) =>
          assert(failures.toChain.toVector.exists(babbageMetadataRefused), s"$failures")
        case other => fail(s"late auxiliary failure did not refuse BBODY: $other")
      // the same block without the auxiliary data, on the state the refused block was judged on
      val good = babbageBlock(None, valid)
      babbageBody(good, valid, ScarabEvaluator.defaultDecoder, Some(initial)).serial match
        case Right(Right(_)) => ()
        case other           => fail(s"refused block contaminated the reusable state: $other")
  }

  test(
    "Babbage at 8: late auxiliary backend outage remains unavailable through full BBODY and prepared landing"
  ) {
    for valid <- Vector(true, false) do
      val program =
        babbageBody(babbageBlock(Some(auxiliary("v1-wellformed")), valid), valid, auxiliaryOutage)
      val serial = program.serial
      val plan = program.prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Left(era.rules.AlonzoRuleDefect.Ledger(failure: LedgerFailure))
            if auxiliaryUnavailable(failure) =>
          ()
        case other => fail(s"BBODY backend outage became consensus failure: $other")
  }

  test(
    "Conway at 11: late auxiliary failure refuses full BBODY in serial/prepared paths without publishing its prefix"
  ) {
    for valid <- Vector(true, false) do
      val scripted = conwayBlock(Some(auxiliary("v1-malformed")), valid)
      val initial = scripted.state
      val program = scripted.programWith(TestLedger.scripted(valid))
      val serial = program.serial
      val plan = program.prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Right(Left(era.rules.ConwayBlockRun.Refusal.Failed(failures))) =>
          assert(failures.toChain.toVector.exists(metadataRefused), s"$failures")
        case other => fail(s"late auxiliary failure did not refuse BBODY: $other")
      // the same block without the auxiliary data, on the state the refused block was judged on
      conwayBlock(None, valid)
        .copy(state = initial)
        .programWith(TestLedger.scripted(valid))
        .serial match
        case Right(Right(_)) => ()
        case other           => fail(s"refused block contaminated the reusable state: $other")
  }

  test(
    "Conway at 11: late auxiliary backend outage remains unavailable through full BBODY and prepared landing"
  ) {
    for valid <- Vector(true, false) do
      val program = conwayBlock(Some(auxiliary("v1-wellformed")), valid)
        .programWith(TestLedger.scripted(valid), auxiliaryOutage)
      val serial = program.serial
      val plan = program.prepare
      assertEquals(plan.resolve(plan.jobs.map(plan.execute)), Right(serial))
      serial match
        case Left(era.rules.ConwayRuleDefect.Ledger(failure: LedgerFailure))
            if auxiliaryUnavailable(failure) =>
          ()
        case other => fail(s"BBODY backend outage became consensus failure: $other")
  }

  test("an unavailable auxiliary decode dominates malformed Flat flags in either script order") {
    val good = AuxiliaryScripts
      .read(auxiliary("v1-wellformed"), Era.Conway, 10)
      .fold(error => fail(error.toString), identity)
      .headOption
      .getOrElse(fail("no script"))
      .code
    val shortBytes = f"${0x40 + good.size}%02x" + good.hex
    val decoder: ScriptDecoder[Id] = (language, major, script) =>
      if script == good then unavailable.validate(language, major, script)
      else ScarabEvaluator.defaultDecoder.validate(language, major, script)
    for scripts <- Vector("41ff" + shortBytes, shortBytes + "41ff"); valid <- Vector(true, false) do
      val supplied = hex("d90103a10282" + scripts)
      metadata(10, synthetic(supplied, valid), decoder) match
        case Left(_: LedgerFailure.Unavailable) => ()
        case other => fail(s"incomplete auxiliary result became a predicate: $other")
  }
