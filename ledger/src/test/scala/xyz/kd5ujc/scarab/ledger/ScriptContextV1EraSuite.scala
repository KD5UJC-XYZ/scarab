// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraPlutusTxInfo,
  LedgerLevelTxInfo,
  LedgerTxInfo,
  PV1,
  ProtVer,
  ToData,
  TxLevel,
  UTxOs,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayContextError, ConwayTestKit}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway}
import xyz.kd5ujc.scarab.plutus.PlutusData

/** What each era's Plutus V1 context translation (`transTxOutV1`, `transTxInInfoV1`, the V1
  * `toPlutusTxInfo`) does with reference inputs, reference scripts, inline datums and Byron
  * addresses, at every protocol version, against the ledger source at f649f975:
  *
  *   - Alonzo (protocol 5, 6): a Byron output is left out of the context
  *     (`Alonzo/Plutus/TxInfo.hs:146-149`);
  *   - Babbage (7, 8): a transaction with a reference input is refused, and so is an input or
  *     output with a reference script, an inline datum or a Byron address
  *     (`Babbage/TxInfo.hs:119-126`, `:324-329`), in that order;
  *   - Conway (9 on): the reference script field is no longer refused, and each reference input is
  *     translated like an input although the V1 context does not show it
  *     (`Conway/TxInfo.hs:315-320`, `:410-411`), so an inline datum or a Byron address in one is
  *     still refused. The behaviour is the same at 9, 10 and 11.
  *
  * The reference node's own verdicts for the same situations are `V1ContextSuite` 's.
  */
class ScriptContextV1EraSuite extends FunSuite:
  // ---- a minimal CBOR writer ----------------------------------------------------------------
  private def head(major: Int, n: Int): String =
    if n < 24 then f"${(major << 5) | n}%02x"
    else if n < 256 then f"${(major << 5) | 24}%02x$n%02x"
    else if n < 65536 then f"${(major << 5) | 25}%02x${n >> 8}%02x${n & 0xff}%02x"
    else f"${(major << 5) | 26}%02x$n%08x"
  private def bytes(hex: String): String = head(2, hex.length / 2) + hex

  private def hash(seed: Int, length: Int): String =
    (0 until length).map(i => f"${(seed * 31 + i * 7 + 1) & 0xff}%02x").mkString

  private val keyAddress = "60" + hash(1, 28)
  // a bootstrap address, which has no payment key; the decoder reads it in full, checksum included
  private val byronAddress =
    xyz.kd5ujc.scarab.ledger.byron.ByronAddress
      .make(
        xyz.kd5ujc.scarab.ledger.byron.ByronAddress.VerKey,
        Bytes.fromHex(hash(2, 64)).toOption.get,
        None
      )
      .hex

  private def out(
      address: String,
      coin: Int = 2000000,
      inline: Boolean = false,
      script: Boolean = false,
      datumHash: Boolean = false
  ): TxOut =
    val fields = Vector(
      Some("00" + bytes(address)),
      Some("01" + head(0, coin)),
      Option.when(inline)("02" + "8201" + "d818" + bytes("01")),
      Option.when(datumHash)("02" + "8200" + bytes(hash(5, 32))),
      Option.when(script)("03" + "d818" + bytes("8202" + bytes("4e4d01000033222220051200120011")))
    ).flatten
    TxOut.fromBytes(Bytes.fromHex(head(5, fields.size) + fields.mkString).toOption.get) match
      case Right(o) => o
      case Left(e)  => fail(e.toString)

  private def in(n: Int) = TxIn(Bytes.fromHex(hash(10 + n, 32)).toOption.get, n)

  private val plain = out(keyAddress)
  private val inline = out(keyAddress, inline = true)
  private val withScript = out(keyAddress, script = true)
  private val byron = out(byronAddress)

  private def pvOf(major: Int): ProtVer =
    ProtVer(
      Version.mkVersion(BigInt(major)).getOrElse(fail(s"major $major")),
      Unsigned.lit[Unsigned.Width.W32](0)
    )

  private def conwayAsFlat(e: ConwayContextError[Conway]): TranslationError = e match
    case ConwayContextError.BabbageContextError(b) =>
      b match
        case era.BabbageContextError.AlonzoContextError(a) =>
          a match
            case era.AlonzoContextError.TranslationLogicMissingInput(in) =>
              TranslationError.UnresolvedInput(in)
            case era.AlonzoContextError.TimeTranslationPastHorizon(cause) => cause
            case era.AlonzoContextError.Undecodable(site, _) => TranslationError.Undecodable(site)
            case era.AlonzoContextError.CertificateNotSupported(_) |
                era.AlonzoContextError.PlutusPurposeNotSupported(_) |
                era.AlonzoContextError.ImpossibleContextError(_) =>
              fail(s"no Babbage translation fails with $a")
        case era.BabbageContextError.ByronTxOutInContext(source) =>
          TranslationError.ByronTxOutInContext(source)
        case era.BabbageContextError.RedeemerPointerPointsToNothing(ptr) =>
          TranslationError.RedeemerPointerPointsToNothing(ptr.tag, ptr.ix.value)
        case era.BabbageContextError.InlineDatumsNotSupported(source) =>
          TranslationError.InlineDatumsNotSupported(source)
        case era.BabbageContextError.ReferenceScriptsNotSupported(source) =>
          TranslationError.ReferenceScriptsNotSupported(source)
        case era.BabbageContextError.ReferenceInputsNotSupported(ins) =>
          TranslationError.ReferenceInputsNotSupported(ins)
    case ConwayContextError.ReferenceInputsNotDisjointFromInputs(common) =>
      TranslationError.ReferenceInputsNotDisjointFromInputs(common)
    case other => fail(s"unexpected ConwayContextError: $other")

  private def info(
      protocol: Int,
      spent: Vector[TxOut] = Vector(plain),
      references: Vector[TxOut] = Vector.empty,
      outputs: Vector[TxOut] = Vector(plain),
      range: (Option[BigInt], Option[BigInt]) = (None, None),
      clock: BigInt => Either[TranslationError, BigInt] = s => Right(s * 1000)
  ): Either[TranslationError, PlutusData] =
    val inputs = spent.indices.map(i => in(i)).toVector
    val refs = references.indices.map(i => in(100 + i)).toVector
    val body = TestLedger.body(
      "era",
      inputs,
      outputs,
      1,
      referenceInputs = refs,
      validityStart = range._1,
      ttl = range._2
    )
    val storedUtxo = inputs.zip(spent).toMap ++ refs.zip(references).toMap
    val pv = pvOf(protocol)
    TestLedger.usualEra(protocol) match
      case state.ShelleyBasedEra.SAlonzo =>
        val tx = AlonzoTestKit.encode(body).tx
        val utxo = UTxOs.fromStored[Alonzo](storedUtxo).fold(e => fail(s"$e"), identity)
        val lti = LedgerTxInfo[TxLevel.Top, Alonzo](
          pv,
          clock,
          utxo,
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        EraPlutusTxInfo.alonzoPlutusV1
          .toPlutusTxInfo(lti)
          .unPlutusTxInfoResult
          .left
          .map(AlonzoTestKit.flatContextError)
          .map(ToData[PV1.TxInfo].toBuiltinData)
      case state.ShelleyBasedEra.SBabbage =>
        val tx = BabbageTestKit.encode(body).tx
        val utxo = UTxOs.fromStored[Babbage](storedUtxo).fold(e => fail(s"$e"), identity)
        val lti = LedgerTxInfo[TxLevel.Top, Babbage](
          pv,
          clock,
          utxo,
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        EraPlutusTxInfo.babbagePlutusV1
          .toPlutusTxInfo(lti)
          .unPlutusTxInfoResult
          .left
          .map(BabbageTestKit.flatContextError)
          .map(ToData[PV1.TxInfo].toBuiltinData)
      case state.ShelleyBasedEra.SConway =>
        val tx = ConwayTestKit.encode(TestLedger.tx(body, Vector.empty), Vector.empty).typed
        val utxo = UTxOs.fromStored[Conway](storedUtxo).fold(e => fail(s"$e"), identity)
        val lti = LedgerTxInfo[TxLevel.Top, Conway](
          pv,
          clock,
          utxo,
          tx,
          Nil,
          LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
        )
        EraPlutusTxInfo.conwayPlutusV1
          .toPlutusTxInfo(lti)
          .unPlutusTxInfoResult
          .left
          .map(conwayAsFlat)
          .map(ToData[PV1.TxInfo].toBuiltinData)
      case other => fail(s"unexpected era: $other")

  /** The V1 `TxInfo` is a constructor of ten fields; the outputs are its second. */
  private def outputsOf(data: Either[TranslationError, PlutusData]): Vector[PlutusData] =
    data match
      case Right(PlutusData.Constr(_, fields)) =>
        assertEquals(fields.size, 10, "a V1 TxInfo has no reference inputs")
        fields(1) match
          case PlutusData.List(xs) => xs
          case other               => fail(other.toString)
      case other => fail(other.toString)

  private val babbage = Vector(7, 8)
  private val conway = Vector(9, 10, 11)

  // ---- Alonzo -----------------------------------------------------------------------------------
  test("Alonzo (5, 6): a Byron output is left out of the V1 context, a plain one is shown") {
    for pv <- Vector(5, 6) do
      assertEquals(outputsOf(info(pv, outputs = Vector(byron, plain))).size, 1, s"pv $pv")
  }

  // ---- Babbage ----------------------------------------------------------------------------------
  test("Babbage (7, 8): a reference input is refused, before anything else is translated") {
    for pv <- babbage do
      assertEquals(
        info(pv, references = Vector(plain), spent = Vector(byron)),
        Left(TranslationError.ReferenceInputsNotSupported(Set(in(100)))),
        s"pv $pv"
      )
  }

  test("Babbage (7, 8): a reference script on an input or an output is refused") {
    for pv <- babbage do
      assertEquals(
        info(pv, spent = Vector(withScript)),
        Left(TranslationError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromInput(in(0)))),
        s"input, pv $pv"
      )
      assertEquals(
        info(pv, outputs = Vector(withScript)),
        Left(TranslationError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromOutput(0))),
        s"output, pv $pv"
      )
  }

  test("Babbage (7, 8): the reference script is looked at before the inline datum") {
    val both = out(keyAddress, inline = true, script = true)
    for pv <- babbage do
      assertEquals(
        info(pv, outputs = Vector(both)),
        Left(TranslationError.ReferenceScriptsNotSupported(TxOutSource.TxOutFromOutput(0))),
        s"pv $pv"
      )
  }

  test("Babbage (7, 8): an inline datum and a Byron address are refused") {
    for pv <- babbage do
      assertEquals(
        info(pv, spent = Vector(inline)),
        Left(TranslationError.InlineDatumsNotSupported(TxOutSource.TxOutFromInput(in(0)))),
        s"pv $pv"
      )
      assertEquals(
        info(pv, outputs = Vector(byron)),
        Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromOutput(0))),
        s"pv $pv"
      )
  }

  // ---- Conway -------------------------------------------------------------------------------------
  test(
    "Conway (9, 10, 11): a reference input that can be shown is accepted and not in the context"
  ) {
    for pv <- conway do
      assertEquals(outputsOf(info(pv, references = Vector(plain))).size, 1, s"pv $pv")
  }

  test(
    "Conway (9, 10, 11): a reference input holding an inline datum or a Byron address is refused"
  ) {
    for pv <- conway do
      assertEquals(
        info(pv, references = Vector(inline)),
        Left(TranslationError.InlineDatumsNotSupported(TxOutSource.TxOutFromInput(in(100)))),
        s"pv $pv"
      )
      assertEquals(
        info(pv, references = Vector(byron)),
        Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromInput(in(100)))),
        s"pv $pv"
      )
  }

  test(
    "Conway (9, 10, 11): a reference script is accepted wherever it is: reference input, input, output"
  ) {
    for pv <- conway do
      assert(info(pv, references = Vector(withScript)).isRight, s"reference input, pv $pv")
      assert(info(pv, spent = Vector(withScript)).isRight, s"input, pv $pv")
      val shown = outputsOf(info(pv, outputs = Vector(withScript, plain)))
      // the V1 output has no field for it: three fields, address, value and datum hash
      assertEquals(shown.size, 2)
      shown.foreach {
        case PlutusData.Constr(_, fields) => assertEquals(fields.size, 3)
        case other                        => fail(other.toString)
      }
      assertEquals(shown.head, shown(1), s"the reference script does not change the output, pv $pv")
  }

  test("Conway (9, 10, 11): inline datums and Byron addresses stay refused in inputs and outputs") {
    for pv <- conway do
      assertEquals(
        info(pv, spent = Vector(inline)),
        Left(TranslationError.InlineDatumsNotSupported(TxOutSource.TxOutFromInput(in(0))))
      )
      assertEquals(
        info(pv, outputs = Vector(inline)),
        Left(TranslationError.InlineDatumsNotSupported(TxOutSource.TxOutFromOutput(0)))
      )
      assertEquals(
        info(pv, spent = Vector(byron)),
        Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromInput(in(0))))
      )
      assertEquals(
        info(pv, outputs = Vector(byron)),
        Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromOutput(0)))
      )
  }

  test(
    "Conway: the output holding a datum hash is shown with it, with or without a reference script"
  ) {
    val hashed = out(keyAddress, datumHash = true)
    val hashedWithScript = out(keyAddress, datumHash = true, script = true)
    assertEquals(
      outputsOf(info(10, outputs = Vector(hashed))),
      outputsOf(info(10, outputs = Vector(hashedWithScript)))
    )
  }

  test("Conway: a reference input that is not among the resolved outputs is refused") {
    val body =
      TestLedger.body("missing", Vector(in(0)), Vector(plain), 1, referenceInputs = Vector(in(9)))
    val tx = ConwayTestKit.encode(TestLedger.tx(body, Vector.empty), Vector.empty).typed
    val utxo = UTxOs.fromStored[Conway](Map(in(0) -> plain)).fold(e => fail(s"$e"), identity)
    val lti = LedgerTxInfo[TxLevel.Top, Conway](
      pvOf(10),
      s => Right(s),
      utxo,
      tx,
      Nil,
      LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
    )
    assertEquals(
      EraPlutusTxInfo.conwayPlutusV1
        .toPlutusTxInfo(lti)
        .unPlutusTxInfoResult
        .left
        .map(conwayAsFlat),
      Left(TranslationError.UnresolvedInput(in(9)))
    )
  }

  // ---- the order in which the reference translates -------------------------------------------------
  test(
    "the validity range comes before the inputs, the inputs before the reference inputs before the outputs"
  ) {
    val horizon: BigInt => Either[TranslationError, BigInt] =
      s => Left(TranslationError.NoClockSample(s))
    // a range past the horizon is the first error, whatever the inputs hold
    assertEquals(
      info(10, spent = Vector(inline), range = (Some(5), None), clock = horizon),
      Left(TranslationError.NoClockSample(5))
    )
    // an input before a reference input before an output
    assertEquals(
      info(10, spent = Vector(byron), references = Vector(inline), outputs = Vector(inline)),
      Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromInput(in(0))))
    )
    assertEquals(
      info(10, references = Vector(byron), outputs = Vector(inline)),
      Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromInput(in(100))))
    )
  }

  test("the other languages translate reference inputs as they always did") {
    val body =
      TestLedger.body("v2", Vector(in(0)), Vector(plain), 1, referenceInputs = Vector(in(100)))
    val babbageTx = BabbageTestKit.encode(body).tx
    val babbageUtxo =
      UTxOs
        .fromStored[Babbage](Map(in(0) -> plain, in(100) -> inline))
        .fold(e => fail(s"$e"), identity)
    val babbageLti = LedgerTxInfo[TxLevel.Top, Babbage](
      pvOf(8),
      s => Right(s),
      babbageUtxo,
      babbageTx,
      Nil,
      LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
    )
    assert(
      EraPlutusTxInfo.babbagePlutusV2.toPlutusTxInfo(babbageLti).unPlutusTxInfoResult.isRight,
      "V2, pv 8"
    )
    val conwayTx = ConwayTestKit.encode(TestLedger.tx(body, Vector.empty), Vector.empty).typed
    val conwayUtxo =
      UTxOs
        .fromStored[Conway](Map(in(0) -> plain, in(100) -> inline))
        .fold(e => fail(s"$e"), identity)
    val conwayLti = LedgerTxInfo[TxLevel.Top, Conway](
      pvOf(10),
      s => Right(s),
      conwayUtxo,
      conwayTx,
      Nil,
      LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
    )
    assert(
      EraPlutusTxInfo.conwayPlutusV2.toPlutusTxInfo(conwayLti).unPlutusTxInfoResult.isRight,
      "V2, pv 10"
    )
    val byronUtxo =
      UTxOs
        .fromStored[Conway](Map(in(0) -> plain, in(100) -> byron))
        .fold(e => fail(s"$e"), identity)
    val byronRef = LedgerTxInfo[TxLevel.Top, Conway](
      pvOf(10),
      s => Right(s),
      byronUtxo,
      conwayTx,
      Nil,
      LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
    )
    assertEquals(
      EraPlutusTxInfo.conwayPlutusV2
        .toPlutusTxInfo(byronRef)
        .unPlutusTxInfoResult
        .left
        .map(conwayAsFlat),
      Left(TranslationError.ByronTxOutInContext(TxOutSource.TxOutFromInput(in(100))))
    )
  }
