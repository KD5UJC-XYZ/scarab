// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import io.circe.{Json, parser}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  ReferenceCorpus,
  TxEnvelope
}
import xyz.kd5ujc.scarab.ledger.ReferenceCorpus.{Corpus, Kind, Refusal}
import xyz.kd5ujc.scarab.ledger.era.{
  EraCorpus,
  EraTx,
  EraTxBody,
  EraTxCert,
  EraTxError,
  PParamsDecodeError,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayOnePassCodes
import xyz.kd5ujc.scarab.ledger.state.PoolParamsBlsKey
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Babbage's era decoders ([[BabbageTxBody.decode]], [[BabbageTxWits.decode]],
  * [[BabbageTxAuxData.decode]], [[BabbageTx.decode]] and [[BabbageTx.fromEnvelope]]) at every
  * layout: on every Babbage transaction the repository holds (the recorded blocks, the reference's
  * refusal, v1-context and Plutus admission corpora), byte mutants of them, the Babbage rows of the
  * reference's decoder corpora (those recorded at a version of Babbage's, read at it), and the
  * reference's verdicts on Babbage auxiliary data. Accepted transactions are verified across all
  * layouts, between block and envelope forms, and against pinned per-field digests; refused rows
  * are checked against the reference's refusal cases and recorded verdicts.
  */
class BabbageTxDifferentialSuite extends FunSuite:
  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  /** A transaction of a block read at every layout. */
  private def sameParts(t: Block.Transaction, what: String): Unit =
    val whole = TxEnvelope.envelope(t)
    layouts.foreach { l =>
      val era = BabbageTx.decode(t, l).fold(e => fail(s"$what at $l: $e"), identity)
      assertEquals(BabbageTx.fromEnvelope(whole, l), Right(era), what)
    }

  // ---- the recorded transactions

  private def babbageTxs(file: String): Vector[Block.Transaction] =
    EraCorpus
      .shelleyBlocks(Vector(file))
      .filter(_.era == Era.Babbage)
      .flatMap(_.transactions)

  test(
    "every recorded Babbage transaction reads alike both ways, and projects to the flat values"
  ) {
    val counts = Vector(
      "fixtures/eras/blocks.hex",
      "fixtures/chain-dep/blocks.hex",
      "fixtures/preview/babbage-mint.hex",
      "fixtures/preview/babbage-transition.hex",
      "fixtures/preview/empty-redeemers.hex",
      "fixtures/preview/deeply-nested-datum.hex"
    ).map { f =>
      val txs = babbageTxs(f)
      txs.zipWithIndex.foreach((t, i) => sameParts(t, s"$f transaction $i"))
      f -> txs.size
    }.toMap
    // every Babbage transaction the repository's blocks hold, thirteen distinct ones (the Preview
    // chunks of `fixtures/haskell-immutable` hold Alonzo blocks only, and the Babbage blocks of the
    // era transition none)
    assertEquals(
      counts,
      Map(
        "fixtures/eras/blocks.hex" -> 2,
        "fixtures/chain-dep/blocks.hex" -> 2,
        "fixtures/preview/babbage-mint.hex" -> 1,
        "fixtures/preview/babbage-transition.hex" -> 0,
        "fixtures/preview/empty-redeemers.hex" -> 6,
        "fixtures/preview/deeply-nested-datum.hex" -> 2
      )
    )
    assertEquals(counts.keys.toVector.flatMap(babbageTxs).map(_.id).distinct.size, 13)
  }

  /** The transactions of the reference's Babbage refusal corpora, `[era, #6.24(bytes .cbor tx)]`:
    * refused by the rules, so each decodes.
    */
  private lazy val refusalTxs: Vector[(String, Bytes)] =
    val corpora = Files
      .list(Path.of("fixtures/reference/refusals"))
      .iterator()
      .asScala
      .map(_.getFileName.toString)
      .filter(_.startsWith("babbage"))
      .toVector
      .sorted
    val txs = corpora.flatMap(d =>
      lines(s"fixtures/reference/refusals/$d/cases/cases.jsonl").map(j =>
        Cbor.decode(hex(str(j, "item"))).toOption.map(_.value) match
          case Some(Value.Arr(Vector(_, tagged))) =>
            tagged.value match
              case Value.Tag(_, inner) =>
                inner.value match
                  case Value.ByteString(b) => (d, b)
                  case other               => fail(s"not a byte string: $other")
              case other => fail(s"not tagged: $other")
          case other => fail(s"not a submitted transaction: $other")
      )
    )
    txs

  /** A whole transaction read at every layout. */
  private def sameWhole(raw: Bytes, what: String): Unit =
    val results = layouts.map(BabbageTx.fromEnvelope(raw, _))
    assert(results.forall(_.isRight), s"$what: $results")
    assertEquals(results.distinct.size, 1, s"$what: layouts differ")

  test("the Babbage transactions of the reference's refusal corpora read alike both ways") {
    val txs = refusalTxs
    txs.foreach((d, raw) => sameWhole(raw, d))
    assertEquals(
      txs.groupMapReduce(_._1)(_ => 1)(_ + _),
      Map(
        "babbage-bootstrap-attributes" -> 1,
        "babbage-certificate-order" -> 3,
        "babbage-collateral" -> 3,
        "babbage-devnet" -> 24,
        "babbage-ppup" -> 1
      )
    )
  }

  /** The Babbage transactions of the v1-context corpus (`fixtures/reference/v1-context`), their
    * parts with their flags, at protocol versions 7 and 8, three of each marked invalid.
    */
  private lazy val contextTxs: Vector[Block.Transaction] =
    Vector("babbage-pv7", "babbage-pv8").flatMap { f =>
      val rows = parser
        .parse(Files.readString(Path.of(s"fixtures/reference/v1-context/$f.json")))
        .fold(e => fail(e.message), identity)
        .asArray
        .getOrElse(fail(s"$f: not an array"))
      rows.map(j =>
        Block.Transaction(
          hex(str(j, "body")),
          hex(str(j, "witnesses")),
          j.hcursor.get[Option[String]]("auxiliary").fold(e => fail(e.message), identity).map(hex),
          j.hcursor.get[Boolean]("isValid").fold(e => fail(e.message), identity)
        )
      )
    }

  /** The whole Babbage transactions the Plutus admission corpora submitted
    * (`fixtures/reference/plutus-admission`), each once.
    */
  private lazy val admissionTxs: Vector[Bytes] =
    Vector("admissions", "rebased-admissions")
      .flatMap(f =>
        parser
          .parse(Files.readString(Path.of(s"fixtures/reference/plutus-admission/$f.json")))
          .fold(e => fail(e.message), identity)
          .hcursor
          .downField("observations")
          .as[Vector[Json]]
          .fold(e => fail(e.message), identity)
          .filter(j => str(j, "era") == "babbage")
          .map(j => hex(str(j, "tx")))
      )
      .distinct

  test(
    "the Babbage transactions of the v1-context and Plutus admission corpora read alike both ways"
  ) {
    contextTxs.zipWithIndex.foreach((t, i) => sameParts(t, s"v1-context transaction $i"))
    admissionTxs.zipWithIndex.foreach((raw, i) => sameWhole(raw, s"admission transaction $i"))
    assertEquals(
      (contextTxs.size, contextTxs.count(!_.isValid), admissionTxs.size),
      (22, 6, 32)
    )
  }

  /** The reference's verdicts on Babbage auxiliary data (`fixtures/reference/auxiliary-scripts`,
    * the `oracle` 's `decoded`), 70 at each of Babbage's protocol versions, 7 and 8: Babbage's
    * decoder and the flat reader, each at the row's version, agree with them, and an accepted one
    * is the flat readers' reading of its bytes at that version.
    */
  test("every Babbage row of the auxiliary-data corpus is read as the reference reads it") {
    val rows = parser
      .parse(Files.readString(Path.of("fixtures/reference/auxiliary-scripts/auxiliary.json")))
      .fold(e => fail(e.message), identity)
      .asArray
      .getOrElse(fail("not an array"))
      .filter(j => str(j, "era") == "Babbage")
    val verdicts = rows.map { j =>
      val raw = hex(str(j, "auxiliary"))
      val decoded =
        j.hcursor.downField("oracle").get[Boolean]("decoded").fold(e => fail(e.message), identity)
      val major = j.hcursor.get[Int]("protocolMajor").fold(e => fail(e.message), identity)
      val version =
        DecoderVersion.at(Era.Babbage, major).fold(e => fail(s"version $major: $e"), identity)
      val era = BabbageTxAuxData.decodeAt(raw, version)
      val what = str(j, "name")
      assertEquals(era.isRight, decoded, s"$what: $era")
      version -> decoded
    }
    // the rows at each of Babbage's versions, and those the reference decodes
    assertEquals(
      verdicts.groupMapReduce(_._1)(_ => 1)(_ + _),
      Map(DecoderVersion.of(Era.Babbage) -> 70, DecoderVersion.high(Era.Babbage) -> 70)
    )
    assertEquals(verdicts.count(_._2), 46)
  }

  // ---- the decoder corpora

  private def lines(path: String): Vector[Json] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))

  private def str(j: Json, name: String): String =
    j.hcursor.get[String](name).fold(e => fail(s"$name: ${e.message}"), identity)

  /** What a part of a transaction is read as. */
  private enum Part derives CanEqual:
    case Body, Witnesses, Transaction, Auxiliary

  /** A Babbage row of a corpus: what it is read as, its bytes, the reference's verdict, the case a
    * refusal must be where the corpus names one, and the reference's failure.
    */
  private final case class Row(
      corpus: String,
      name: String,
      part: Part,
      raw: Bytes,
      accepted: Boolean,
      expect: Option[Refusal],
      failure: Option[String],
      version: DecoderVersion
  )

  private val typed: Vector[Corpus] = Corpus.values.toVector

  private def typedRows: Vector[Row] =
    typed.flatMap(c =>
      ReferenceCorpus
        .load(c)
        .fold(e => fail(s"${c.directory}: $e"), identity)
        .filter(_.era == Era.Babbage)
        .map(r =>
          val part = r.kind match
            case Kind.Body        => Part.Body
            case Kind.Witnesses   => Part.Witnesses
            case Kind.Transaction => Part.Transaction
          Row(
            c.directory,
            r.name,
            part,
            r.raw,
            r.accepted,
            r.expect,
            r.failure.map(_.toString),
            DecoderVersion.of(Era.Babbage)
          )
        )
    )

  // the corpora the typed loader does not read, each a `cases.jsonl` of rows with a verdict
  private val untyped: Vector[String] = Vector(
    "recd-detached",
    "tx-envelope",
    "bootstrap-duplicates",
    "bootstrap-chain-codes",
    "plutus-data-places",
    "address-headers",
    "era-decoders"
  )

  private def untypedRows: Vector[Row] =
    untyped.flatMap(c =>
      lines(s"fixtures/reference/$c/cases.jsonl")
        .filter(j => j.hcursor.get[String]("era").toOption.contains("babbage"))
        // a row recorded at a decoder version of Babbage's (7 or 8) is read at it; one recorded
        // at a later era's version (9 to 12) is not Babbage's to read
        .flatMap(j => recorded(j).map(j -> _))
        .flatMap((j, version) =>
          j.hcursor
            .get[String]("kind")
            .toOption
            .collect {
              case "body"        => Part.Body
              case "witnesses"   => Part.Witnesses
              case "transaction" => Part.Transaction
              case "auxiliary"   => Part.Auxiliary
            }
            .map(part =>
              Row(
                c,
                str(j, "name"),
                part,
                hex(str(j, "bytes")),
                j.hcursor.get[Boolean]("accepted").fold(e => fail(e.message), identity),
                None,
                j.hcursor.get[String]("failure").toOption,
                version
              )
            )
        )
    )

  /** The decoder version a row was recorded at, Babbage's blocks' when it names none; none when it
    * is a later era's. A version that is not a number fails the test.
    */
  private def recorded(j: Json): Option[DecoderVersion] =
    j.hcursor.downField("version").success match
      case None => Some(DecoderVersion.of(Era.Babbage))
      case Some(c) =>
        val major = c.as[Int].fold(e => fail(s"${str(j, "name")}: version ${e.message}"), identity)
        DecoderVersion.at(Era.Babbage, major) match
          case Right(v) => Some(v)
          case Left(_) =>
            assert(major > 8 && major <= 12, s"${str(j, "name")}: version $major")
            None

  /** The refusal of each layout, or none. */
  private def refusals(row: Row): Vector[Option[EraTxError]] =
    row.part match
      case Part.Body =>
        layouts.map(BabbageTxBody.decode(row.raw, _).left.toOption)
      case Part.Witnesses =>
        Vector(BabbageTxWits.decodeAt(row.raw, row.version).left.toOption)
      case Part.Transaction =>
        layouts.map(BabbageTx.fromEnvelope(row.raw, _).left.toOption)
      case Part.Auxiliary =>
        val era = BabbageTxAuxData.decode(row.raw)
        era.foreach(a => assertEquals(a.raw, row.raw, row.name))
        Vector(era.left.toOption)

  private def cause(e: EraTxError): Option[LedgerDecodeError] = e match
    case EraTxError.Decode(c) => Some(c)
    case _                    => None

  test("every Babbage row of the reference's decoder corpora matches the reference") {
    val rows = typedRows ++ untypedRows
    val results = rows.map(r => r -> refusals(r))
    results.foreach { case (r, era) =>
      val what = s"${r.corpus}: ${r.name}"
      assert(era.forall(_ == era.head), s"$what: $era")
      assertEquals(era.head.isEmpty, r.accepted, s"$what: era ${era.head}")
      era.head.foreach(e => assert(cause(e).isDefined, s"$what: $e"))
    }
    results.foreach { case (r, era) =>
      if !updateKeys.contains(r.name) then
        r.expect.foreach(x =>
          assertEquals(
            era.head.flatMap(cause).flatMap(Refusal.of),
            Some(x),
            s"${r.corpus}: ${r.name}"
          )
        )
    }
    results.foreach { case (r, era) =>
      if r.corpus == "tx-envelope" && !r.accepted then
        assertEquals(era.head.flatMap(cause), Some(envelopes(r.name)), r.name)
    }
    val byName = results.map((r, era) => r.name -> era.head.flatMap(cause)).toMap
    assertEquals(
      byName("babbage update: repeated key, same value"),
      Some(
        LedgerDecodeError.PParamsCodec(
          PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, 0)
        )
      )
    )
    assertEquals(
      byName("babbage update: repeated key, other value, written wide"),
      Some(
        LedgerDecodeError.PParamsCodec(
          PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, 16)
        )
      )
    )
    assertEquals(
      byName(countedUnits),
      Some(LedgerDecodeError.IndefiniteLength(DecodeField.ExUnits))
    )
    // the rows recorded at Babbage's protocol version 8, read at it: three witness sets
    assertEquals(
      rows.filter(_.version != DecoderVersion.of(Era.Babbage)).map(_.part),
      Vector.fill(3)(Part.Witnesses)
    )
    // the rows read, by part and verdict
    assertEquals(
      rows.groupMapReduce(r => (r.part, r.accepted))(_ => 1)(_ + _),
      Map(
        (Part.Body, true) -> 190,
        (Part.Body, false) -> 216,
        (Part.Witnesses, true) -> 63,
        (Part.Witnesses, false) -> 41,
        (Part.Transaction, true) -> 49,
        (Part.Transaction, false) -> 14,
        (Part.Auxiliary, true) -> 2,
        (Part.Auxiliary, false) -> 1
      )
    )
  }

  /** The refusal of each refused Babbage envelope of `tx-envelope`, read as the reference's
    * `AlonzoTx` record is (`Alonzo/Tx.hs:538-553`, and `decodeListLikeT`,
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:691-709`,
    * cardano-ledger f649f975), against the cause the reference recorded for it:
    *   - "end of input" where an item is read past a definite list's end: the auxiliary data after
    *     the flag, the third item of two, the body of none;
    *   - "Failed to decode AlonzoTxAuxData" where the auxiliary data's reader meets an indefinite
    *     list's break, which the refusal names as the token it is (`Simple(31)`);
    *   - "Size mismatch when decoding Record AlonzoTx" where a definite list is longer than the
    *     record ("Expected 4, but found 3": the third item read as the auxiliary data; "Expected 5,
    *     but found 4");
    *   - "Excess terms in array" where the break is looked for after an indefinite list's third
    *     item;
    *   - the last three refused as the flat decoder refuses them, by the parse of the whole item
    *     before the record is read, where the reference reads the record from the stream: a head of
    *     four over three items ("Size mismatch ... Expected 4, but found 3") ends the input inside
    *     the list, and a head of three over four items ("Expected 3, but found 4") and a detached
    *     record ("expected map len or indef") leave bytes after it.
    */
  private val envelopes: Map[String, LedgerDecodeError] =
    import LedgerDecodeError.*
    val end = Syntax(xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd)
    val trailing = Syntax(xyz.kd5ujc.scarab.codec.Cbor.Error.TrailingBytes)
    val noFlag = ArrayLength(DecodeField.Transaction, 3, 4)
    val break = Expected(DecodeField.AuxiliaryData, Shape.ArrayOrMap, Value.Simple(31))
    Map(
      "babbage transaction a flag and no auxiliary data" -> end,
      "babbage transaction indefinite with a flag and no auxiliary data" -> break,
      "babbage transaction four items with null third" -> noFlag,
      "babbage transaction four items with auxiliary data third" -> noFlag,
      "babbage transaction indefinite four items with null third" ->
        IndefiniteLength(DecodeField.Transaction),
      "babbage transaction two items" -> end,
      "babbage transaction five items" -> ArrayLength(DecodeField.Transaction, 4, 5),
      "babbage transaction empty" -> end,
      "babbage transaction head of four over three items" -> end,
      "babbage transaction head of three over four items" -> trailing,
      "babbage transaction detached" -> trailing
    )

  private val updateKeys: Set[String] = Set(
    "babbage update: repeated key, same value",
    "babbage update: repeated key, other value, written wide"
  )

  private val countedUnits: String =
    "babbage witnesses redeemer units in a witness set that counts their fields"

  // ---- what the comparison sees

  /** Three faults of a decoder that the parts' comparison alone (the body and the witness set)
    * passes, each made by reading bytes that differ from the recorded ones only where the fault is,
    * verifying that the decoded transaction reflects the difference.
    */
  test(
    "dropping auxiliary data, flipping the phase-two flag, or dropping a metadata label changes the decoded tx"
  ) {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    def envelope(name: String): Bytes =
      lines("fixtures/reference/tx-envelope/cases.jsonl")
        .find(j => str(j, "name") == name)
        .map(j => hex(str(j, "bytes")))
        .getOrElse(fail(s"no row $name"))
    def items(raw: Bytes): Vector[Node] =
      Cbor.decode(raw).toOption.map(_.value) match
        case Some(Value.Arr(xs)) => xs
        case other               => fail(s"not a list: $other")
    val tagged = envelope("babbage transaction without its flag with tagged auxiliary data")
    val xs = items(tagged)
    assert(xs(2).value.isInstanceOf[Value.Tag], xs(2).value.toString)
    val a1 =
      BabbageTx.fromEnvelope(tagged, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    val a2 = BabbageTx
      .fromEnvelope(arr(xs(0).original, xs(1).original, `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertEquals(a1.body, a2.body)
    assertEquals(a1.wits, a2.wits)
    assertNotEquals(a1.auxData.map(_.raw), a2.auxData.map(_.raw))

    val invalid = envelope("babbage transaction with its flag false")
    val ys = items(invalid)
    assertEquals(ys(2).value, Value.Bool(false))
    val b1 =
      BabbageTx.fromEnvelope(invalid, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    val b2 = BabbageTx
      .fromEnvelope(
        arr(ys(0).original, ys(1).original, `true`, ys(3).original),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    assertEquals(b1.body, b2.body)
    assertEquals(b1.wits, b2.wits)
    assertNotEquals(b1.isValid, b2.isValid)

    val withMetadata = (recordedFiles.flatMap(babbageTxs) ++ contextTxs)
      .find(t =>
        BabbageTx.decode(t, StateLayout.Node11_1).exists(_.auxData.exists(_.metadata.nonEmpty))
      )
      .getOrElse(fail("no recorded transaction with metadata"))
    val aux = Cbor.decode(withMetadata.auxiliaryData.get).toOption.get
    def dropFirst(m: Node): Bytes = m.value match
      case Value.Map(kvs) => map(kvs.tail.map((k, v) => k.original -> v.original)*)
      case other          => fail(s"not a metadata map: $other")
    val lost = aux.value match
      case Value.Map(_)            => dropFirst(aux)
      case Value.Arr(Vector(m, n)) => arr(dropFirst(m), n.original)
      case Value.Tag(t, inner) =>
        inner.value match
          case Value.Map(kvs) =>
            tag(
              t.toInt,
              map(
                kvs.map((k, v) =>
                  k.original -> (if k.value == Value.UInt(0) then dropFirst(v) else v.original)
                )*
              )
            )
          case other => fail(s"not a map: $other")
      case other => fail(s"not auxiliary data: $other")
    val c1 =
      BabbageTx.decode(withMetadata, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    val c2 = BabbageTx
      .decode(withMetadata.copy(auxiliaryData = Some(lost)), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertNotEquals(c1.auxData.map(_.metadata), c2.auxData.map(_.metadata))
  }

  test("repeated Plutus scripts in auxiliary data keep arrival order") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    val repeated = tag(259, map(uint(2) -> arr(bytes(hash(1)), bytes(hash(1)))))
    val aux = BabbageTxAuxData.decode(repeated).fold(e => fail(e.toString), identity)
    assertEquals(aux.plutusArrival.size, 2)
  }

  private def hash(n: Int): Bytes = Bytes(Vector.fill(4)(n.toByte))

  // ---- mutants

  private val recordedFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/preview/babbage-mint.hex",
    "fixtures/preview/empty-redeemers.hex",
    "fixtures/preview/deeply-nested-datum.hex"
  )

  private val babbageBody = EraTxBody.babbage
  private given babbageBodyTop: babbageBody.Level[TxLevel.Top] = babbageBody.top
  private val babbageWits = EraTx.babbage.witsOf

  private def txFields(tx: BabbageTx, layout: StateLayout): Any =
    val b = tx.body
    val w = tx.wits
    val certs = babbageBody.certs[TxLevel.Top](b).map { c =>
      EraTxCert.babbage.getRegPoolTxCert(c) match
        case Some(p) =>
          assertEquals(p.blsKey, PoolParamsBlsKey.certified(layout))
          Left(p.copy(blsKey = PoolParamsBlsKey.Node11_1))
        case None => Right(c)
    }
    val bodyPart = (
      b.raw,
      babbageBody.id[TxLevel.Top](b),
      babbageBody.inputs[TxLevel.Top](b),
      babbageBody.outputs[TxLevel.Top](b),
      babbageBody.sizedOutputs[TxLevel.Top](b),
      babbageBody.fee(b),
      babbageBody.vldt[TxLevel.Top](b),
      certs,
      babbageBody.withdrawals[TxLevel.Top](b),
      babbageBody.keptUpdate(b),
      babbageBody.auxDataHash[TxLevel.Top](b),
      babbageBody.mint[TxLevel.Top](b),
      babbageBody.collateralInputs(b),
      babbageBody.reqSignerHashesField[TxLevel.Top](b),
      babbageBody.scriptIntegrityHash[TxLevel.Top](b),
      babbageBody.networkId[TxLevel.Top](b),
      babbageBody.collateralReturn(b),
      babbageBody.sizedCollateralReturn(b),
      babbageBody.totalCollateral(b),
      babbageBody.referenceInputs[TxLevel.Top](b)
    )
    val witsPart = (
      w.raw,
      babbageWits.addrTxWits(w),
      babbageWits.bootAddrTxWits(w),
      babbageWits.scriptTxWits(w),
      babbageWits.scriptTxWitsArrival(w),
      babbageWits.datsTxWits(w),
      babbageWits.rdmrsTxWits(w)
    )
    val auxPart =
      tx.auxData.map(a => (a.raw, a.metadata, a.nativeScripts, a.plutusScripts, a.plutusArrival))
    (bodyPart, witsPart, tx.isValid, auxPart)

  /** Every whole transaction above, cut short, with a byte flipped, a byte deleted and a byte
    * doubled at each of up to 64 places spread over its bytes: every layout gives the same decoded
    * transaction or refusal, a refusal of the era's decoder is a decoder's, and the sequence of
    * per-mutant outcomes matches the pinned SHA-256 digest.
    */
  test("mutants of every Babbage transaction decode consistently across layouts") {
    val seeds = (recordedFiles.flatMap(babbageTxs) ++ contextTxs).map(TxEnvelope.envelope) ++
      refusalTxs.map(_._2) ++ admissionTxs
    def mutants(raw: Bytes): Vector[Bytes] =
      val bytes = raw.value
      val step = math.max(1, bytes.size / 64)
      (0 until bytes.size by step).toVector.flatMap { i =>
        Vector(
          bytes.take(i),
          bytes.updated(i, (bytes(i) ^ 0x01).toByte),
          bytes.patch(i, Nil, 1),
          bytes.patch(i, Vector(bytes(i)), 0)
        ).map(Bytes(_))
      }
    val digest = MessageDigest.getInstance("SHA-256")
    val outcomes = seeds.flatMap(mutants).map { raw =>
      val era = layouts.map(l => BabbageTx.fromEnvelope(raw, l).map(txFields(_, l)))
      val what = raw.hex
      assert(era.forall(_ == era.head), what)
      era.head.left.foreach(e => assert(cause(e).isDefined, s"$what: $e"))
      val encoded = era.head match
        case Right(v) => s"R:${ConwayOnePassCodes.canonical(v)}\n"
        case Left(e)  => s"L:${ConwayOnePassCodes.canonical(e)}\n"
      digest.update(encoded.getBytes(StandardCharsets.UTF_8))
      era.head.isRight
    }
    assertEquals(seeds.size, 99)
    // the mutants, and those accepted
    assertEquals((outcomes.size, outcomes.count(identity)), (27712, 5990))
    val hexDigest = digest.digest().map(b => f"${b & 0xff}%02x").mkString
    assertEquals(hexDigest, "e6391ea6985961c7d9a7342b8c3ee6b0e5fb0ef53ab3c19069d74e4a3b8c6e42")
  }
