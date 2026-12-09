// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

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

/** Alonzo's era decoders ([[AlonzoTxBody.decode]], [[AlonzoTxWits.decode]],
  * [[AlonzoTxAuxData.decode]], [[AlonzoTx.decode]] and [[AlonzoTx.fromEnvelope]]) at every layout:
  * on every Alonzo transaction the repository holds (the era walk, the chain-dependent capture, the
  * Preview Alonzo blocks and ImmutableDB chunks, and the reference's refusal, v1-context,
  * context-matrix and Plutus admission corpora), byte mutants of their distinct bodies, witness
  * sets and whole transactions, the Alonzo rows of the reference's decoder corpora (those recorded
  * at a version of Alonzo's, read at it), and the reference's verdicts on Alonzo auxiliary data.
  * Accepted transactions are verified across all layouts, between block and envelope forms, and
  * against pinned per-field digests; refused rows are checked against the reference's refusal cases
  * and recorded verdicts.
  */
class AlonzoTxDifferentialSuite extends FunSuite:
  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def lines(path: String): Vector[Json] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))

  private def json(path: String): Json =
    parser.parse(Files.readString(Path.of(path))).fold(e => fail(e.message), identity)

  private def str(j: Json, name: String): String =
    j.hcursor.get[String](name).fold(e => fail(s"$name: ${e.message}"), identity)

  private def items(raw: Bytes): Vector[Node] =
    Cbor.decode(raw).toOption.map(_.value) match
      case Some(Value.Arr(xs)) => xs
      case other               => fail(s"not a list: $other")

  // ---- the recorded transactions: those of blocks as their parts, the others whole

  private val blockFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/preview/alonzo-first-20.hex",
    "fixtures/preview/alonzo-txs.hex"
  )

  private def alonzoTxs(file: String): Vector[Block.Transaction] =
    EraCorpus
      .shelleyBlocks(Vector(file))
      .filter(_.era == Era.Alonzo)
      .flatMap(_.transactions)

  private lazy val immutableTxs: Vector[Block.Transaction] = AlonzoTestKit.immutablePreviewTxs

  /** The Alonzo transactions of the v1-context corpus, their parts with their flags, at protocol
    * versions 5 and 6.
    */
  private lazy val contextTxs: Vector[Block.Transaction] =
    Vector("alonzo-pv5", "alonzo-pv6").flatMap { f =>
      json(s"fixtures/reference/v1-context/$f.json").asArray
        .getOrElse(fail(s"$f: not an array"))
        .map(j =>
          Block.Transaction(
            hex(str(j, "body")),
            hex(str(j, "witnesses")),
            j.hcursor
              .get[Option[String]]("auxiliary")
              .fold(e => fail(e.message), identity)
              .map(hex),
            j.hcursor.get[Boolean]("isValid").fold(e => fail(e.message), identity)
          )
        )
    }

  /** The transactions of the reference's Alonzo refusal corpora, `[era, #6.24(bytes .cbor tx)]`:
    * refused by the rules, so each decodes.
    */
  private lazy val refusalTxs: Vector[(String, Bytes)] =
    Files
      .list(Path.of("fixtures/reference/refusals"))
      .iterator()
      .asScala
      .map(_.getFileName.toString)
      .filter(_.startsWith("alonzo"))
      .toVector
      .sorted
      .flatMap(d =>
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

  /** The whole transactions of the Alonzo rows of the reference's context matrix. */
  private lazy val matrixTxs: Vector[Bytes] =
    json("fixtures/reference/context-matrix/matrix.json").asArray
      .getOrElse(fail("matrix: not an array"))
      .filter(j => str(j, "era") == "Alonzo")
      .map(j => hex(str(j, "transaction")))

  /** The whole Alonzo transactions the Plutus admission corpora submitted, each once. */
  private lazy val admissionTxs: Vector[Bytes] =
    Vector("admissions", "rebased-admissions")
      .flatMap(f =>
        json(s"fixtures/reference/plutus-admission/$f.json").hcursor
          .downField("observations")
          .as[Vector[Json]]
          .fold(e => fail(e.message), identity)
          .filter(j => str(j, "era") == "alonzo")
          .map(j => hex(str(j, "tx")))
      )
      .distinct

  /** Every recorded Alonzo transaction as its parts (a block's), or whole (a submission), by
    * source.
    */
  private lazy val partTxs: Vector[(String, Block.Transaction)] =
    blockFiles.flatMap(f => alonzoTxs(f).map(f -> _)) ++
      immutableTxs.map("fixtures/haskell-immutable/preview" -> _) ++
      contextTxs.map("v1-context" -> _)

  private lazy val wholeTxs: Vector[(String, Bytes)] =
    refusalTxs ++ matrixTxs.map("context-matrix" -> _) ++ admissionTxs.map("plutus-admission" -> _)

  /** A transaction of a block read both ways, at every layout, and the same transaction submitted
    * whole.
    */
  private def sameParts(t: Block.Transaction, what: String): Unit =
    val whole = TxEnvelope.envelope(t)
    layouts.foreach { l =>
      val era = AlonzoTx.decode(t, l).fold(e => fail(s"$what at $l: $e"), identity)
      assertEquals(AlonzoTx.fromEnvelope(whole, l), Right(era), what)
    }

  /** A whole transaction read at every layout. */
  private def sameWhole(raw: Bytes, what: String): Unit =
    layouts.foreach { l =>
      val era = AlonzoTx.fromEnvelope(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
      // its parts, read alone as a block's are
      val xs = items(raw)
      assertEquals(AlonzoTxBody.decode(xs(0).original, l), Right(era.body), what)
    }

  test("every recorded Alonzo transaction reads alike both ways, and projects to the flat values") {
    partTxs.zipWithIndex.foreach { case ((source, t), i) => sameParts(t, s"$source #$i") }
    wholeTxs.zipWithIndex.foreach { case ((source, raw), i) => sameWhole(raw, s"$source #$i") }
    // A6's sixty-nine rows, by source (`fixtures/preprod` and `fixtures/mainnet` hold no Alonzo
    // block)
    assertEquals(
      (partTxs.map(_._1) ++ wholeTxs.map(_._1)).groupMapReduce(identity)(_ => 1)(_ + _),
      Map(
        "fixtures/eras/blocks.hex" -> 2,
        "fixtures/chain-dep/blocks.hex" -> 2,
        "fixtures/preview/alonzo-first-20.hex" -> 2,
        "fixtures/preview/alonzo-txs.hex" -> 2,
        "fixtures/haskell-immutable/preview" -> 2,
        "alonzo-bootstrap-attributes" -> 1,
        "alonzo-collateral" -> 4,
        "alonzo-families" -> 8,
        "v1-context" -> 10,
        "context-matrix" -> 20,
        "plutus-admission" -> 16
      )
    )
    // of them, the distinct transactions, those marked invalid and those with auxiliary data
    val all = wholeEnvelopes
    assertEquals(
      (
        all.distinct.size,
        all.count(raw => items(raw).lift(2).exists(_.value == Value.Bool(false))),
        all.count(raw => items(raw).lastOption.exists(_.value != Value.Null))
      ),
      (57, 15, 8)
    )
  }

  /** Every recorded transaction, whole. */
  private lazy val wholeEnvelopes: Vector[Bytes] =
    partTxs.map((_, t) => TxEnvelope.envelope(t)) ++ wholeTxs.map(_._2)

  // ---- envelope / witness / aux fidelity

  test(
    "dropping auxiliary data, flipping the phase-two flag, or dropping a metadata label changes the decoded tx"
  ) {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    def envelope(name: String): Bytes =
      lines("fixtures/reference/tx-envelope/cases.jsonl")
        .find(j => str(j, "name") == name)
        .map(j => hex(str(j, "bytes")))
        .getOrElse(fail(s"no row $name"))
    val tagged = envelope("alonzo transaction without its flag with tagged auxiliary data")
    val xs = items(tagged)
    assert(xs(2).value.isInstanceOf[Value.Tag], xs(2).value.toString)
    val a1 =
      AlonzoTx.fromEnvelope(tagged, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    val a2 = AlonzoTx
      .fromEnvelope(arr(xs(0).original, xs(1).original, `null`), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertEquals(a1.body, a2.body)
    assertEquals(a1.wits, a2.wits)
    assertNotEquals(a1.auxData.map(_.raw), a2.auxData.map(_.raw))

    val invalid = envelope("alonzo transaction with its flag false")
    val ys = items(invalid)
    assertEquals(ys(2).value, Value.Bool(false))
    val b1 =
      AlonzoTx.fromEnvelope(invalid, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    val b2 = AlonzoTx
      .fromEnvelope(
        arr(ys(0).original, ys(1).original, `true`, ys(3).original),
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    assertEquals(b1.body, b2.body)
    assertEquals(b1.wits, b2.wits)
    assertNotEquals(b1.isValid, b2.isValid)

    def hasMetadata(raw: Bytes) =
      AlonzoTx
        .fromEnvelope(raw, StateLayout.Node11_1)
        .exists(_.auxData.exists(_.metadata.nonEmpty))
    assert(!wholeEnvelopes.exists(hasMetadata))
    val withMetadata = envelope("alonzo transaction with its flag and auxiliary data")
    assert(hasMetadata(withMetadata))
    val parts = items(withMetadata)
    val aux = parts.last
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
    val c1 = AlonzoTx
      .fromEnvelope(withMetadata, StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    val c2 = AlonzoTx
      .fromEnvelope(arr((parts.init.map(_.original) :+ lost)*), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertNotEquals(c1.auxData.map(_.metadata), c2.auxData.map(_.metadata))
  }

  test("repeated Plutus scripts in auxiliary data keep arrival order") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    val repeated = tag(259, map(uint(2) -> arr(bytes(hash(1)), bytes(hash(1)))))
    val aux = AlonzoTxAuxData.decode(repeated).fold(e => fail(e.toString), identity)
    assertEquals(aux.plutusArrival.size, 2)
  }

  private def hash(n: Int): Bytes = Bytes(Vector.fill(4)(n.toByte))

  // ---- mutants

  /** The bytes cut short, with a byte flipped, a byte deleted and a byte doubled at each of up to
    * 64 places spread over them.
    */
  private def mutants(raw: Bytes): Vector[Bytes] =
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

  private def cause(e: EraTxError): Option[LedgerDecodeError] = e match
    case EraTxError.Decode(c) => Some(c)
    case _                    => None

  private val alonzoBody = EraTxBody.alonzo
  private given alonzoBodyTop: alonzoBody.Level[TxLevel.Top] = alonzoBody.top
  private val alonzoWits = EraTx.alonzo.witsOf

  private def bodyFields(body: AlonzoTxBody, layout: StateLayout): Any =
    val certs = alonzoBody.certs[TxLevel.Top](body).map { c =>
      EraTxCert.alonzo.getRegPoolTxCert(c) match
        case Some(p) =>
          assertEquals(p.blsKey, PoolParamsBlsKey.certified(layout))
          Left(p.copy(blsKey = PoolParamsBlsKey.Node11_1))
        case None => Right(c)
    }
    (
      body.raw,
      alonzoBody.id[TxLevel.Top](body),
      alonzoBody.inputs[TxLevel.Top](body),
      alonzoBody.outputs[TxLevel.Top](body),
      alonzoBody.fee(body),
      alonzoBody.vldt[TxLevel.Top](body),
      certs,
      alonzoBody.withdrawals[TxLevel.Top](body),
      alonzoBody.keptUpdate(body),
      alonzoBody.auxDataHash[TxLevel.Top](body),
      alonzoBody.mint[TxLevel.Top](body),
      alonzoBody.collateralInputs(body),
      alonzoBody.reqSignerHashesField[TxLevel.Top](body),
      alonzoBody.scriptIntegrityHash[TxLevel.Top](body),
      alonzoBody.networkId[TxLevel.Top](body)
    )

  private def witsFields(wits: AlonzoTxWits, @scala.annotation.unused layout: StateLayout): Any =
    (
      wits.raw,
      alonzoWits.addrTxWits(wits),
      alonzoWits.bootAddrTxWits(wits),
      alonzoWits.scriptTxWits(wits),
      alonzoWits.scriptTxWitsArrival(wits),
      alonzoWits.datsTxWits(wits),
      alonzoWits.rdmrsTxWits(wits)
    )

  private def auxFields(aux: AlonzoTxAuxData): Any =
    (aux.raw, aux.metadata, aux.nativeScripts, aux.plutusScripts, aux.plutusArrival)

  private def txFields(tx: AlonzoTx, layout: StateLayout): Any =
    (
      bodyFields(tx.body, layout),
      witsFields(tx.wits, layout),
      tx.isValid,
      tx.auxData.map(auxFields)
    )

  private def digestHex(md: MessageDigest): String =
    md.digest().map(b => f"${b & 0xff}%02x").mkString

  /** A mutant's decoded value and refusal consistency across layouts, recorded in the digest. */
  private def alike[A](raw: Bytes, digest: MessageDigest)(
      era: (Bytes, StateLayout) => Either[EraTxError, A],
      fields: (A, StateLayout) => Any
  ): Boolean =
    val e = layouts.map(l => era(raw, l).map(fields(_, l)))
    val what = raw.hex
    assert(e.forall(_ == e.head), what)
    e.head.left.foreach(x => assert(cause(x).isDefined, s"$what: $x"))
    val encoded = e.head match
      case Right(v) => s"R:${ConwayOnePassCodes.canonical(v)}\n"
      case Left(x)  => s"L:${ConwayOnePassCodes.canonical(x)}\n"
    digest.update(encoded.getBytes(StandardCharsets.UTF_8))
    e.head.isRight

  test("mutants of every distinct Alonzo body, witness set and transaction decode consistently") {
    val parts = wholeEnvelopes.map(items)
    val bodies = parts.map(_(0).original).distinct
    val wits = parts.map(_(1).original).distinct
    val txs = wholeEnvelopes.distinct
    val bodyDigest = MessageDigest.getInstance("SHA-256")
    val witsDigest = MessageDigest.getInstance("SHA-256")
    val txDigest = MessageDigest.getInstance("SHA-256")
    val bodyOutcomes = bodies
      .flatMap(mutants)
      .map(alike(_, bodyDigest)(AlonzoTxBody.decode, bodyFields))
    val witsOutcomes = wits
      .flatMap(mutants)
      .map(alike(_, witsDigest)((raw, _) => AlonzoTxWits.decode(raw), witsFields))
    val txOutcomes = txs
      .flatMap(mutants)
      .map(alike(_, txDigest)(AlonzoTx.fromEnvelope, txFields))
    // the distinct parts, the mutants of each, and those accepted
    assertEquals((bodies.size, wits.size, txs.size), (50, 51, 57))
    assertEquals(
      Vector(bodyOutcomes, witsOutcomes, txOutcomes).map(o => (o.size, o.count(identity))),
      Vector((15296, 3309), (16156, 3649), (15848, 3384))
    )
    assertEquals(
      Vector(digestHex(bodyDigest), digestHex(witsDigest), digestHex(txDigest)),
      Vector(
        "0a1b74c858b9609267c2d40531455536693e98b0e2118d24b00be48ab05b8bce",
        "0c64a667745502e6452cb712dc1c4ddfbc5278689aef1e6ec79b29415d4ef6bd",
        "29e9de885d230f3539c2344320ceb81a6a67acd81fa97e5cb74194c777810daf"
      )
    )
  }

  // ---- the auxiliary data corpus

  /** The reference's verdicts on Alonzo auxiliary data (`fixtures/reference/auxiliary-scripts`, the
    * `oracle` 's `decoded`), 70 at each of Alonzo's protocol versions, 5 and 6: Alonzo's decoder
    * agrees with them at each row's version.
    */
  test("every Alonzo row of the auxiliary-data corpus is read as the reference reads it") {
    val rows = json("fixtures/reference/auxiliary-scripts/auxiliary.json").asArray
      .getOrElse(fail("not an array"))
      .filter(j => str(j, "era") == "Alonzo")
    val verdicts = rows.map { j =>
      val raw = hex(str(j, "auxiliary"))
      val decoded =
        j.hcursor.downField("oracle").get[Boolean]("decoded").fold(e => fail(e.message), identity)
      val major = j.hcursor.get[Int]("protocolMajor").fold(e => fail(e.message), identity)
      val version =
        DecoderVersion.at(Era.Alonzo, major).fold(e => fail(s"version $major: $e"), identity)
      val era = AlonzoTxAuxData.decodeAt(raw, version)
      val what = str(j, "name")
      assertEquals(era.isRight, decoded, s"$what: $era")
      version -> decoded
    }
    assertEquals(
      verdicts.groupMapReduce(_._1)(_ => 1)(_ + _),
      Map(DecoderVersion.of(Era.Alonzo) -> 70, DecoderVersion.high(Era.Alonzo) -> 70)
    )
    assertEquals(verdicts.count(_._2), 36)
  }

  // ---- the decoder corpora

  /** What a part of a transaction is read as. */
  private enum Part derives CanEqual:
    case Body, Witnesses, Transaction, Auxiliary

  /** An Alonzo row of a corpus: what it is read as, its bytes, the reference's verdict, the case a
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

  private def typedRows: Vector[Row] =
    Corpus.values.toVector.flatMap(c =>
      ReferenceCorpus
        .load(c)
        .fold(e => fail(s"${c.directory}: $e"), identity)
        .filter(_.era == Era.Alonzo)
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
            DecoderVersion.of(Era.Alonzo)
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
        .filter(j => j.hcursor.get[String]("era").toOption.contains("alonzo"))
        // a row recorded at a decoder version of Alonzo's (5 or 6) is read at it; one recorded at
        // a later era's version (7 to 12) is not Alonzo's to read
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

  /** The decoder version a row was recorded at, Alonzo's blocks' when it names none; none when it
    * is a later era's. A version that is not a number fails the test.
    */
  private def recorded(j: Json): Option[DecoderVersion] =
    j.hcursor.downField("version").success match
      case None => Some(DecoderVersion.of(Era.Alonzo))
      case Some(c) =>
        val major = c.as[Int].fold(e => fail(s"${str(j, "name")}: version ${e.message}"), identity)
        DecoderVersion.at(Era.Alonzo, major) match
          case Right(v) => Some(v)
          case Left(_) =>
            assert(major > 6 && major <= 12, s"${str(j, "name")}: version $major")
            None

  /** The refusal of each layout, or none. */
  private def refusals(row: Row): Vector[Option[EraTxError]] =
    row.part match
      case Part.Body =>
        layouts.map(AlonzoTxBody.decode(row.raw, _).left.toOption)
      case Part.Witnesses =>
        Vector(AlonzoTxWits.decodeAt(row.raw, row.version).left.toOption)
      case Part.Transaction =>
        layouts.map(AlonzoTx.fromEnvelope(row.raw, _).left.toOption)
      case Part.Auxiliary =>
        val era = AlonzoTxAuxData.decodeAt(row.raw, row.version)
        era.foreach(a => assertEquals(a.raw, row.raw, row.name))
        Vector(era.left.toOption)

  test("every Alonzo row of the reference's decoder corpora matches the reference") {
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
      byName("alonzo update: repeated key, same value"),
      Some(
        LedgerDecodeError.PParamsCodec(
          PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, 0)
        )
      )
    )
    assertEquals(
      byName("alonzo update: repeated key, other value, written wide"),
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
    // the rows recorded at Alonzo's protocol version 6, read at it: three witness sets
    assertEquals(
      rows.filter(_.version != DecoderVersion.of(Era.Alonzo)).map(_.part),
      Vector.fill(3)(Part.Witnesses)
    )
    // the rows read, by part and verdict
    assertEquals(
      rows.groupMapReduce(r => (r.part, r.accepted))(_ => 1)(_ + _),
      Map(
        (Part.Body, true) -> 137,
        (Part.Body, false) -> 174,
        (Part.Witnesses, true) -> 61,
        (Part.Witnesses, false) -> 41,
        (Part.Transaction, true) -> 49,
        (Part.Transaction, false) -> 14,
        (Part.Auxiliary, true) -> 2,
        (Part.Auxiliary, false) -> 1
      )
    )
  }

  /** The refusal of each refused Alonzo envelope of `tx-envelope`, read as the reference's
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
      "alonzo transaction a flag and no auxiliary data" -> end,
      "alonzo transaction indefinite with a flag and no auxiliary data" -> break,
      "alonzo transaction four items with null third" -> noFlag,
      "alonzo transaction four items with auxiliary data third" -> noFlag,
      "alonzo transaction indefinite four items with null third" ->
        IndefiniteLength(DecodeField.Transaction),
      "alonzo transaction two items" -> end,
      "alonzo transaction five items" -> ArrayLength(DecodeField.Transaction, 4, 5),
      "alonzo transaction empty" -> end,
      "alonzo transaction head of four over three items" -> end,
      "alonzo transaction head of three over four items" -> trailing,
      "alonzo transaction detached" -> trailing
    )

  private val updateKeys: Set[String] = Set(
    "alonzo update: repeated key, same value",
    "alonzo update: repeated key, other value, written wide"
  )

  private val countedUnits: String =
    "alonzo witnesses redeemer units in a witness set that counts their fields"
