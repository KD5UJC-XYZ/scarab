// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import io.circe.{Json, parser}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  AuxiliaryScripts,
  Block,
  ByteStrings,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  Metadatum,
  ReferenceCorpus,
  Tx as FlatTx,
  TxIn,
  TxBody as FlatTxBody,
  Unsigned,
  Witnesses as FlatWitnesses
}
import xyz.kd5ujc.scarab.ledger.ReferenceCorpus.{Corpus, Kind, Refusal}
import xyz.kd5ujc.scarab.ledger.era.{
  DecodedBlock,
  EraBlockBody,
  EraTx,
  EraTxError,
  EraTxWits,
  PParamsDecodeError,
  ProtVer,
  ShelleyBlockBody,
  TxLevel,
  Version
}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Shelley's era decoders ([[ShelleyTxBody.decode]], [[ShelleyTxWits.decode]],
  * [[ShelleyTxAuxData.decode]], [[ShelleyTx.decode]], [[ShelleyTx.fromEnvelope]] and the block
  * body's reader, [[ShelleyBlockBody]]) against the flat decoder at Shelley (`Tx.fromBlock`,
  * `TxBody.decode`, `Witnesses.decode`, `AuxiliaryScripts.read`, `Tx.fromEnvelope`), the path the
  * node runs for Shelley, at every layout: on every Shelley transaction the repository holds (the
  * era walk, the chain-dependent capture, the recorded mainnet block, the reference's refusal
  * corpora and the bodies of the early-era predicate captures) and byte mutants of their distinct
  * bodies, witness sets and whole transactions, and on the Shelley rows of the reference's decoder
  * corpora, the two accept and refuse alike. An accepted transaction is compared whole
  * ([[ShelleyTestKit.txDifferences]]); a refused mutant by its verdict alone. A refused row is
  * refused with the case the reference's recording names, where it names one, and the refusals that
  * differ from the flat decoder's are listed with their cause.
  */
class ShelleyTxDifferentialSuite extends FunSuite:
  import ShelleyTestKit.{sameAux, sameBody, sameTx, sameWits}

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

  /** The whole transaction `[body, witnesses, auxiliary data / null]` of a block's parts: the
    * record Shelley's transactions are submitted as.
    */
  private def envelope(t: Block.Transaction): Bytes =
    Bytes(Vector(0x83.toByte)) ++ t.body ++ t.witnesses ++
      t.auxiliaryData.getOrElse(Bytes(Vector(0xf6.toByte)))

  // ---- the recorded transactions and blocks

  private val blockFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/mainnet/shelley-pool-network-block.hex"
  )

  /** Every Shelley block of the block files, its bytes and the flat decoder's reading of them. */
  private lazy val shelleyBlocks: Vector[(String, Bytes, Block.Shelley)] =
    blockFiles.flatMap { f =>
      Files
        .readString(Path.of(f))
        .linesIterator
        .zipWithIndex
        .map((l, i) => (s"$f:${i + 1}", l.trim.split("\\s+").last))
        .filter((_, h) => h.nonEmpty && !h.startsWith("8200") && !h.startsWith("8201"))
        .map((at, h) => (at, hex(h)))
        .flatMap { (at, raw) =>
          Block.decodeShelley(raw) match
            case Right(b: Block.Shelley) => Option.when(b.era == Era.Shelley)((at, raw, b))
            case other                   => fail(s"$at: not a Shelley-based block: $other")
        }
    }

  /** The transactions of the reference's Shelley refusal corpora, `[era, #6.24(bytes .cbor tx)]`:
    * refused by the rules, so each decodes.
    */
  private lazy val refusalTxs: Vector[(String, Bytes)] =
    Vector("shelley-families", "shelley-bootstrap-attributes").flatMap(d =>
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

  /** The Shelley bodies of the early-era predicate captures (protocol version 2), and the two
    * decoder seeds of the same corpus, pool registrations with 32- and 33-byte metadata hashes.
    */
  private lazy val predicateBodies: Vector[Bytes] =
    json("fixtures/reference/remaining-predicates/outputs.json").asArray
      .getOrElse(fail("outputs: not an array"))
      .filter(j => j.hcursor.get[Int]("protocolMajor").toOption.contains(2))
      .map(j => hex(str(j, "body"))) ++
      Files
        .readString(Path.of("fixtures/reference/remaining-predicates/metadata-bodies.hex"))
        .split("\\s+")
        .toVector
        .filter(_.nonEmpty)
        .map(hex)

  private lazy val partTxs: Vector[(String, Block.Transaction)] =
    shelleyBlocks.flatMap((at, _, b) => b.transactions.map(at.takeWhile(_ != ':') -> _))

  /** Every recorded transaction, whole. */
  private lazy val wholeEnvelopes: Vector[Bytes] =
    partTxs.map((_, t) => envelope(t)) ++ refusalTxs.map(_._2)

  /** A transaction of a block read both ways, at every layout, and the same transaction submitted
    * whole.
    */
  private def sameParts(t: Block.Transaction, what: String): Unit =
    val flat = FlatTx.fromBlock(t, Era.Shelley).fold(e => fail(s"$what: flat $e"), identity)
    layouts.foreach { l =>
      val era = ShelleyTx.decode(t, l).fold(e => fail(s"$what at $l: $e"), identity)
      sameTx(era, flat, s"$what at $l", l)
      val whole = envelope(t)
      assert(FlatTx.fromEnvelope(whole, Era.Shelley).isRight, what)
      assertEquals(ShelleyTx.fromEnvelope(whole, l), Right(era), what)
    }

  /** A whole transaction read both ways, at every layout. */
  private def sameWhole(raw: Bytes, what: String): Unit =
    val flat = FlatTx.fromEnvelope(raw, Era.Shelley).fold(e => fail(s"$what: $e"), identity)
    layouts.foreach { l =>
      val era = ShelleyTx.fromEnvelope(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
      sameTx(era, flat, s"$what at $l", l)
      val xs = items(raw)
      assertEquals(ShelleyTxBody.decode(xs(0).original, l), Right(era.body), what)
    }

  test(
    "every recorded Shelley transaction reads alike both ways, and projects to the flat values"
  ) {
    partTxs.zipWithIndex.foreach { case ((source, t), i) => sameParts(t, s"$source #$i") }
    refusalTxs.zipWithIndex.foreach { case ((source, raw), i) => sameWhole(raw, s"$source #$i") }
    predicateBodies.zipWithIndex.foreach { (raw, i) =>
      val flat = FlatTxBody.decode(raw, Era.Shelley).fold(e => fail(s"#$i: $e"), identity)
      layouts.foreach(l =>
        sameBody(
          ShelleyTxBody.decode(raw, l).fold(e => fail(s"#$i at $l: $e"), identity),
          flat,
          s"predicate body #$i at $l",
          l
        )
      )
    }
    assertEquals(
      (partTxs.map(_._1) ++ refusalTxs.map(_._1)).groupMapReduce(identity)(_ => 1)(_ + _),
      Map(
        "fixtures/eras/blocks.hex" -> 2,
        "fixtures/chain-dep/blocks.hex" -> 2,
        "fixtures/mainnet/shelley-pool-network-block.hex" -> 10,
        "shelley-families" -> 7,
        "shelley-bootstrap-attributes" -> 1
      )
    )
    assertEquals(predicateBodies.size, 14)
    // of them, those with auxiliary data, certificates, an update and withdrawals
    val read = wholeEnvelopes.map(raw =>
      ShelleyTx.fromEnvelope(raw, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
    )
    assertEquals(
      (
        read.size,
        read.count(_.auxData.isDefined),
        read.count(_.body.certs.nonEmpty),
        read.count(_.body.update.isDefined),
        read.count(_.body.withdrawals.unWithdrawals.nonEmpty)
      ),
      (22, 0, 7, 3, 1)
    )
  }

  /** Every Shelley block body read as the reference reads it ([[ShelleyBlockBody.shelleyOf]]): its
    * hash and size the flat decoder's and the header's, and each transaction's id, body bytes, fee
    * size and witnesses' key hashes the flat transaction's.
    */
  test("every recorded Shelley block body is read with the flat path's ids, sizes and key hashes") {
    val bb = EraBlockBody.shelley
    val t = EraTx.shelley
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    val counts = shelleyBlocks.map { (at, raw, flat) =>
      val decoded = DecodedBlock.decode(raw) match
        case Right(Right(d)) => d
        case other           => fail(s"$at: $other")
      layouts.foreach { l =>
        val body =
          ShelleyBlockBody.shelleyOf(decoded, l).fold(e => fail(s"$at at $l: $e"), identity)
        val txs = bb.txSeqBlockBody(body)
        assertEquals(bb.hashBlockBody(body).bytes, flat.bodyHash, at)
        assertEquals(bb.hashBlockBody(body).bytes, flat.header.bodyHash, at)
        assertEquals(
          bb.blockBodySize(
            ProtVer(
              Version.lit(2),
              Unsigned.from[Unsigned.Width.W32](0).getOrElse(fail("minor 0"))
            ),
            body
          ),
          flat.bodySize,
          at
        )
        assertEquals(BigInt(flat.bodySize), flat.header.bodySize, at)
        assertEquals(txs.size, flat.transactions.size, at)
        txs.zip(flat.transactions).foreach { (tx, ft) =>
          val txBody = t.body[TxLevel.Top](tx)
          assertEquals(t.bodyOf.id[TxLevel.Top](txBody), ft.id, at)
          assertEquals(txBody.raw, ft.body, at)
          assertEquals(t.sizeTxF[TxLevel.Top](tx), ft.size, at)
          val flatWits =
            FlatWitnesses.decode(ft.witnesses, Era.Shelley).fold(e => fail(e.toString), identity)
          assertEquals(
            EraTxWits.keyHashWitnessesTxWits[Shelley](t.wits[TxLevel.Top](tx)),
            flatWits.vkeys.map((vk, _) => Blake2b.hash224.hash(vk)).toSet ++
              flatWits.bootstrap.map(_.addressRoot),
            at
          )
        }
      }
      flat.transactions.size
    }
    assertEquals((counts.size, counts.sum, partTxs.size), (201, 14, 14))
  }

  /** The reference's recorded Shelley block bodies (the `blockbody` rows of `recd-detached` and
    * `bootstrap-chain-codes`, each its three segments), put after a recorded Shelley header as a
    * block the block decoder reads: the era's body reads them, with the flat decoder's hash and
    * transaction ids, and, where the row records them, the reference's.
    */
  test(
    "the reference's recorded Shelley block bodies are read with the flat and the reference's hashes"
  ) {
    val (_, raw, _) = shelleyBlocks.headOption.getOrElse(fail("no recorded Shelley block"))
    val header = items(items(raw)(1).original)(0).original
    val rows = Vector("recd-detached", "bootstrap-chain-codes").flatMap(c =>
      lines(s"fixtures/reference/$c/cases.jsonl")
        .filter(j => j.hcursor.get[String]("era").toOption.contains("shelley"))
        .filter(j => j.hcursor.get[String]("kind").toOption.contains("blockbody"))
    )
    val t = EraTx.shelley
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    rows.foreach { j =>
      val what = str(j, "name")
      val block = Bytes(Vector(0x82, 0x02, 0x84).map(_.toByte)) ++ header ++ hex(str(j, "bytes"))
      val flat = Block.decodeShelley(block) match
        case Right(b: Block.Shelley) => b
        case other                   => fail(s"$what: $other")
      val decoded = DecodedBlock.decode(block) match
        case Right(Right(d)) => d
        case other           => fail(s"$what: $other")
      layouts.foreach { l =>
        val body = ShelleyBlockBody.shelleyOf(decoded, l).fold(e => fail(s"$what: $e"), identity)
        val ids = body.txs.map(tx => t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx)))
        assertEquals(body.hash.bytes, flat.bodyHash, what)
        assertEquals(ids, flat.transactions.map(_.id), what)
        j.hcursor
          .get[String]("bodyHash")
          .toOption
          .foreach(h => assertEquals(body.hash.bytes, hex(h), what))
        j.hcursor
          .get[Vector[String]]("txids")
          .toOption
          .foreach(xs => assertEquals(ids, xs.map(hex), what))
      }
    }
    assertEquals(rows.size, 8)
  }

  /** The block body's reader reads every body before any witness set (`Internal.hs:257-264`,
    * cardano-ledger f649f975): of a block whose first transaction's witness set and second
    * transaction's body are each refused, the refusal is the body's, which a reading transaction by
    * transaction would not give.
    */
  test("a Shelley block body is read a segment at a time, every body before any witness set") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    val (at, raw, flat) = shelleyBlocks
      .find(_._3.transactions.sizeIs >= 2)
      .getOrElse(fail("no recorded Shelley block of two transactions"))
    val block = items(raw)(1)
    val parts = block.value match
      case Value.Arr(xs) => xs
      case other         => fail(s"$at: $other")
    def list(n: Node): Vector[Bytes] = n.value match
      case Value.Arr(xs) => xs.map(_.original)
      case other         => fail(s"$at: $other")
    val bodies = list(parts(1))
    val wits = list(parts(2))
    // a witness set of a key Shelley does not know, and a body of no input
    val badWits = map(uint(3) -> arr())
    val badBody = map()
    val rebuilt = arr(
      uint(2),
      arr(
        parts(0).original,
        arr(bodies.updated(1, badBody)*),
        arr(wits.updated(0, badWits)*),
        parts(3).original
      )
    )
    val decoded = DecodedBlock.decode(rebuilt) match
      case Right(Right(d)) => d
      case other           => fail(s"$at: $other")
    assertEquals(
      ShelleyBlockBody.shelleyOf(decoded, StateLayout.Node11_1).left.map(cause),
      Left(
        Some(
          LedgerDecodeError.MissingField(DecodeField.TransactionBody, DecodeField.Inputs)
        )
      )
    )
    // each part refused alone as the block's reader refuses it
    assert(ShelleyTxWits.decode(badWits).isLeft)
    assert(ShelleyTxBody.decode(bodies(0), StateLayout.Node11_1).isRight)
    assertEquals(flat.era, Era.Shelley)
  }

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

  /** A mutant's verdicts both ways, at every layout: alike, a refusal of the era's decoder a
    * decoder's, and an accepted one compared whole. Whether it was accepted.
    */
  private def alike[F, A](raw: Bytes)(
      flat: Bytes => Either[LedgerDecodeError, F],
      era: (Bytes, StateLayout) => Either[EraTxError, A]
  )(same: (A, F, String, StateLayout) => Unit): Boolean =
    val f = flat(raw)
    val e = layouts.map(era(raw, _))
    val what = raw.hex
    assert(e.forall(_.isRight == e.head.isRight), what)
    assertEquals(e.head.isRight, f.isRight, s"$what: flat $f, era ${e.head}")
    e.head.left.foreach(x => assert(cause(x).isDefined, s"$what: $x"))
    f.foreach(fv => layouts.zip(e).foreach((l, x) => x.foreach(same(_, fv, what, l))))
    f.isRight

  test("mutants of every distinct Shelley body, witness set and transaction are judged alike") {
    val parts = wholeEnvelopes.map(items)
    val bodies = (parts.map(_(0).original) ++ predicateBodies).distinct
    val wits = parts.map(_(1).original).distinct
    val txs = wholeEnvelopes.distinct
    val bodyOutcomes = bodies
      .flatMap(mutants)
      .map(alike(_)(FlatTxBody.decode(_, Era.Shelley), ShelleyTxBody.decode)(sameBody))
    val witsOutcomes = wits
      .flatMap(mutants)
      .map(
        alike(_)(FlatWitnesses.decode(_, Era.Shelley), (raw, _) => ShelleyTxWits.decode(raw))(
          (w, f, what, _) => sameWits(w, f, what)
        )
      )
    val txOutcomes = txs
      .flatMap(mutants)
      .map(alike(_)(FlatTx.fromEnvelope(_, Era.Shelley), ShelleyTx.fromEnvelope)(sameTx))
    // the distinct parts, the mutants of each, and those both ways accept
    assertEquals((bodies.size, wits.size, txs.size), (36, 22, 22))
    assertEquals(
      Vector(bodyOutcomes, witsOutcomes, txOutcomes).map(o => (o.size, o.count(identity))),
      Vector((12100, 1974), (7424, 1726), (6164, 1329))
    )
  }

  // ---- the decoder corpora

  /** What a part of a transaction is read as. */
  private enum Part derives CanEqual:
    case Body, Witnesses, Transaction, Auxiliary

  /** A Shelley row of a corpus: what it is read as, its bytes, the reference's verdict, the case a
    * refusal must be where the corpus names one, and the reference's failure.
    */
  private final case class Row(
      corpus: String,
      name: String,
      part: Part,
      raw: Bytes,
      accepted: Boolean,
      expect: Option[Refusal],
      failure: Option[String]
  )

  private def typedRows: Vector[Row] =
    Corpus.values.toVector.flatMap(c =>
      ReferenceCorpus
        .load(c)
        .fold(e => fail(s"${c.directory}: $e"), identity)
        .filter(_.era == Era.Shelley)
        .map(r =>
          val part = r.kind match
            case Kind.Body        => Part.Body
            case Kind.Witnesses   => Part.Witnesses
            case Kind.Transaction => Part.Transaction
          Row(c.directory, r.name, part, r.raw, r.accepted, r.expect, r.failure.map(_.toString))
        )
    )

  // the corpora the typed loader does not read, each a `cases.jsonl` of rows with a verdict
  private val untyped: Vector[String] = Vector(
    "address-headers",
    "recd-detached",
    "tx-envelope",
    "bootstrap-duplicates",
    "bootstrap-chain-codes",
    "era-decoders"
  )

  private def untypedRows: Vector[Row] =
    untyped.flatMap(c =>
      lines(s"fixtures/reference/$c/cases.jsonl")
        .filter(j => j.hcursor.get[String]("era").toOption.contains("shelley"))
        // a row recorded at a later era's decoder version (3 to 12) is not Shelley's to read
        .filter(j => j.hcursor.get[Int]("version").toOption.forall(_ == 2))
        .flatMap(j =>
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
                j.hcursor.get[String]("failure").toOption
              )
            )
        )
    )

  /** What the accepted values hold, over the recorded transactions and the accepted rows of the
    * corpora: the comparisons above reach every kind of certificate, witness and update.
    */
  test("the accepted Shelley values hold every certificate kind, every witness kind and updates") {
    val l = StateLayout.Node11_1
    def ok[A](e: Either[EraTxError, A]): A = e.fold(x => fail(x.toString), identity)
    val rows = (typedRows ++ untypedRows).filter(_.accepted)
    val txs = wholeEnvelopes.map(raw => ok(ShelleyTx.fromEnvelope(raw, l))) ++
      rows.filter(_.part == Part.Transaction).map(r => ok(ShelleyTx.fromEnvelope(r.raw, l)))
    val bodies = txs.map(_.body) ++ predicateBodies.map(raw => ok(ShelleyTxBody.decode(raw, l))) ++
      rows.filter(_.part == Part.Body).map(r => ok(ShelleyTxBody.decode(r.raw, l)))
    val wits = txs.map(_.wits) ++
      rows.filter(_.part == Part.Witnesses).map(r => ok(ShelleyTxWits.decode(r.raw)))
    val c = ShelleyTxCert.instance
    val certs = bodies.flatMap(_.certs)
    // by kind; no accepted value unregisters a credential, which the crafted certificates below do
    assertEquals(
      (
        certs.count(c.getRegTxCert(_).isDefined),
        certs.count(c.getUnRegTxCert(_).isDefined),
        certs.count(c.getDelegStakeTxCert(_).isDefined),
        certs.count(c.getRegPoolTxCert(_).isDefined),
        certs.count(c.getRetirePoolTxCert(_).isDefined),
        certs.count(c.getGenesisDelegTxCert(_).isDefined),
        certs.count(c.getMirTxCert(_).isDefined)
      ),
      (12, 0, 10, 21, 3, 3, 11)
    )
    assertEquals(
      (
        bodies.count(_.update.isDefined),
        bodies.count(_.withdrawals.unWithdrawals.nonEmpty),
        bodies.count(_.auxDataHash.isDefined),
        wits.count(_.vkeys.nonEmpty),
        wits.count(_.bootstrap.nonEmpty),
        wits.count(_.scripts.nonEmpty)
      ),
      (45, 6, 2, 35, 47, 2)
    )
  }

  /** Shelley's staking certificates of a script's credential and an unregistration, which no
    * accepted value holds, in a body, and a certificate of Conway's tag refused.
    */
  test("crafted Shelley certificates are read alike both ways") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    def h(b: Int) = bytes(Bytes(Vector.fill(28)(b.toByte)))
    // the reference's body of one input, one output, a fee and a time to live, with key 4 added
    val base = hex(
      "a50081825820111111111111111111111111111111111111111111111111111111111111111100018182581d61" +
        "222222222222222222222222222222222222222222222222222222221a001e8480021a00030d40031903e804"
    )
    val cases = Vector(
      "staking of a script" -> arr(
        arr(uint(0), arr(uint(1), h(3))),
        arr(uint(2), arr(uint(1), h(3)), h(4)),
        arr(uint(1), arr(uint(1), h(3))),
        arr(uint(1), arr(uint(0), h(5)))
      ),
      "a repeated certificate" -> arr(
        arr(uint(1), arr(uint(0), h(5))),
        arr(uint(1), arr(uint(0), h(5)))
      ),
      "a registration with a deposit" -> arr(arr(uint(7), arr(uint(0), h(5)), uint(2000000)))
    )
    val verdicts = cases.map { (name, certs) =>
      val raw = base ++ certs
      val flat = FlatTxBody.decode(raw, Era.Shelley)
      // the base body alone, without key 4, is the reference's accepted row
      assert(
        FlatTxBody
          .decode(Bytes(0xa4.toByte +: raw.value.drop(1).dropRight(1 + certs.size)), Era.Shelley)
          .isRight,
        name
      )
      layouts.foreach { l =>
        val era = ShelleyTxBody.decode(raw, l)
        assertEquals(era.isRight, flat.isRight, s"$name: flat $flat, era $era")
        era.left.foreach(e => assert(cause(e).isDefined, s"$name: $e"))
        flat.foreach(f => era.foreach(sameBody(_, f, name, l)))
      }
      name -> ShelleyTxBody.decode(raw, StateLayout.Node11_1).map(_.certs.size).toOption
    }
    assertEquals(
      verdicts,
      Vector(
        "staking of a script" -> Some(4),
        "a repeated certificate" -> Some(2),
        "a registration with a deposit" -> None
      )
    )
  }

  /** Shelley's scripts in a witness set, which no recorded Shelley witness set holds: each level of
    * the four forms, a script written twice (one script, as its bytes are one), the scripts in the
    * order they arrive, and a time lock, which Shelley's language does not have, refused.
    */
  test("crafted Shelley witness scripts are read alike both ways") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    def key(b: Int) = bytes(Bytes(Vector.fill(28)(b.toByte)))
    val sig = arr(uint(0), key(1))
    val nested = arr(
      uint(1),
      arr(arr(uint(0), key(2)), arr(uint(2), arr(sig, arr(uint(3), uint(1), arr(sig)))))
    )
    val atLeast = arr(uint(3), uint(2), arr(sig, arr(uint(0), key(3)), arr(uint(1), arr())))
    val cases = Vector(
      "the four forms" -> map(uint(1) -> arr(nested, atLeast, sig)),
      "a script twice" -> map(uint(1) -> arr(sig, nested, sig)),
      "a time lock" -> map(uint(1) -> arr(arr(uint(4), uint(5)))),
      "a time lock inside" -> map(uint(1) -> arr(arr(uint(1), arr(sig, arr(uint(5), uint(9)))))),
      "an unknown tag" -> map(uint(1) -> arr(arr(uint(6), uint(0))))
    )
    val verdicts = cases.map { (name, raw) =>
      val flat = FlatWitnesses.decode(raw, Era.Shelley)
      val era = ShelleyTxWits.decode(raw)
      assertEquals(era.isRight, flat.isRight, s"$name: flat $flat, era $era")
      era.left.foreach(e => assert(cause(e).isDefined, s"$name: $e"))
      flat.foreach(f => era.foreach(sameWits(_, f, name)))
      name -> era.map(w => (w.scripts.size, w.scriptArrival.size)).toOption
    }
    assertEquals(
      verdicts,
      Vector(
        "the four forms" -> Some((3, 3)),
        "a script twice" -> Some((2, 2)),
        "a time lock" -> None,
        "a time lock inside" -> None,
        "an unknown tag" -> None
      )
    )
  }

  /** The refusal of each way, or none. */
  private def refusals(row: Row): (Option[LedgerDecodeError], Vector[Option[EraTxError]]) =
    given ByteStrings = ByteStrings.of(DecoderVersion.of(Era.Shelley))
    row.part match
      case Part.Body =>
        val flat = FlatTxBody.decode(row.raw, Era.Shelley)
        val era = layouts.map(ShelleyTxBody.decode(row.raw, _))
        flat.foreach(f =>
          layouts.zip(era).foreach((l, x) => x.foreach(sameBody(_, f, row.name, l)))
        )
        (flat.left.toOption, era.map(_.left.toOption))
      case Part.Witnesses =>
        val flat = FlatWitnesses.decode(row.raw, Era.Shelley)
        val era = ShelleyTxWits.decode(row.raw)
        flat.foreach(f => era.foreach(sameWits(_, f, row.name)))
        (flat.left.toOption, Vector(era.left.toOption))
      case Part.Transaction =>
        val flat = FlatTx.fromEnvelope(row.raw, Era.Shelley)
        val era = layouts.map(ShelleyTx.fromEnvelope(row.raw, _))
        flat.foreach(f => layouts.zip(era).foreach((l, x) => x.foreach(sameTx(_, f, row.name, l))))
        (flat.left.toOption, era.map(_.left.toOption))
      case Part.Auxiliary =>
        val flat = AuxiliaryScripts.read(row.raw, Era.Shelley, 2)
        val era = ShelleyTxAuxData.decode(row.raw)
        era.foreach(sameAux(_, row.raw, row.name))
        (flat.left.toOption, Vector(era.left.toOption))

  test("every Shelley row of the reference's decoder corpora is read alike both ways") {
    val rows = typedRows ++ untypedRows
    val results = rows.map(r => r -> refusals(r))
    results.foreach { case (r, (flat, era)) =>
      val what = s"${r.corpus}: ${r.name}"
      // the layouts agree, the two ways agree, and both agree with the reference
      assert(era.forall(_ == era.head), s"$what: $era")
      assertEquals(era.head.isEmpty, flat.isEmpty, s"$what: flat $flat, era ${era.head}")
      assertEquals(flat.isEmpty, r.accepted, s"$what: flat $flat")
      // a refusal of the era's decoder is a decoder's, and the case the reference's recording names
      era.head.foreach(e => assert(cause(e).isDefined, s"$what: $e"))
    }
    val expectMiss = results.collect {
      case (r, (_, era))
          if !updateKeys.contains(r.name) &&
            r.expect.exists(x => era.head.flatMap(cause).flatMap(Refusal.of) != Some(x)) =>
        s"${r.corpus}: ${r.name}: ${era.head} ${r.expect}"
    }
    assertEquals(expectMiss, Vector.empty)
    // the refusals that differ from the flat decoder's, whole
    val differ = results.collect {
      case (r, (Some(f), era)) if era.head.flatMap(cause) != Some(f) =>
        r.name -> (f, era.head.flatMap(cause))
    }.toMap
    // An update proposal's value is read by the typed update's decoder, which names the site of a
    // refused value as the update's, where the flat decoder names the parameter; the reference
    // names neither ("expected word"), and the refusal's case is the same. No other refusal
    // differs: the envelopes, witness sets and the rest of the bodies are refused as the flat
    // decoder refuses them.
    val sites = differ -- updateKeys
    assert(sites.keys.forall(_.startsWith("shelley update value: ")), sites.keys.toString)
    sites.foreach((name, d) => assertEquals(d._2, Some(atUpdate(d._1)), name))
    assertEquals(sites.size, 37)
    // the update's own decoder refuses a parameter written twice with the reference's key
    // ("Duplicate key: 0 while decoding type PParamsUpdate ShelleyEra", 16 for the wide one), where
    // the flat decoder's refusal names no key
    assertEquals(
      differ.view.filterKeys(updateKeys.contains).toMap.map((name, d) => name -> d._2),
      Map(
        "shelley update: repeated key, same value" -> Some(
          LedgerDecodeError.PParamsCodec(
            PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, 0)
          )
        ),
        "shelley update: repeated key, other value, written wide" -> Some(
          LedgerDecodeError.PParamsCodec(
            PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, 16)
          )
        )
      )
    )
    // the rows read, by part and verdict
    assertEquals(
      rows.groupMapReduce(r => (r.part, r.accepted))(_ => 1)(_ + _),
      Map(
        (Part.Body, true) -> 97,
        (Part.Body, false) -> 144,
        (Part.Witnesses, true) -> 25,
        (Part.Witnesses, false) -> 17,
        (Part.Transaction, true) -> 38,
        (Part.Transaction, false) -> 6,
        (Part.Auxiliary, false) -> 3
      )
    )
  }

  /** The Shelley bodies of `fixtures/reference/address-headers`: an address or a reward account of
    * network 1 and of network 2 in each place a Shelley body reads one. The reference accepts each
    * of network 1 and refuses each of network 2 on the header it shows in its failure
    * (`decodeAddrStateLenientT` and `fromCborAccountAddress`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:655-666` and `:913-932`,
    * cardano-ledger f649f975): both ways give that verdict at every layout, and refuse with that
    * header.
    */
  test("the reference's Shelley address-header bodies are read with the recorded verdicts") {
    val rows = lines("fixtures/reference/address-headers/cases.jsonl")
      .filter(j => j.hcursor.get[String]("era").toOption.contains("shelley"))
      .filter(j => j.hcursor.get[String]("kind").toOption.contains("body"))
    // each refused row's header, as its recorded failure shows it in binary
    val refused = Map(
      "shelley body output enterprise network 2" -> LedgerDecodeError.AddressHeader(0x62),
      "shelley body output base network 2" -> LedgerDecodeError.AddressHeader(0x02),
      "shelley body output pointer network 2" -> LedgerDecodeError.AddressHeader(0x42),
      "shelley body withdrawal network 2" -> LedgerDecodeError.RewardAccountHeader(0xe2),
      "shelley body pool reward account network 2" -> LedgerDecodeError.RewardAccountHeader(0xe2)
    )
    val verdicts = rows.map { j =>
      val what = str(j, "name")
      val raw = hex(str(j, "bytes"))
      val accepted = j.hcursor.get[Boolean]("accepted").fold(e => fail(e.message), identity)
      val flat = FlatTxBody.decode(raw, Era.Shelley)
      layouts.foreach { l =>
        val era = ShelleyTxBody.decode(raw, l)
        assertEquals(era.isRight, accepted, s"$what at $l: $era")
        assertEquals(era.left.toOption.map(cause), flat.left.toOption.map(Some(_)), s"$what at $l")
        assertEquals(era.left.toOption.flatMap(cause), refused.get(what), s"$what at $l")
        flat.foreach(f => era.foreach(sameBody(_, f, what, l)))
      }
      accepted
    }
    assertEquals((verdicts.size, verdicts.count(identity)), (10, 5))
  }

  // ---- the reference CLI's seed and the bootstrap corpora's recorded fields

  /** The Shelley transaction the reference CLI wrote (`fixtures/fuzz/early-era-transactions`,
    * `cardano-cli compatible shelley transaction signed-transaction`): read both ways at every
    * layout, with the values its README records: one input, the transaction `00…00` at index 0; one
    * output to the enterprise address of header `60` and the bytes `00` to `1b`, of 1,000,000
    * lovelace; a fee of 200,000; no auxiliary data and an empty witness set. The time to live,
    * which the README does not record, is the one the seed's bytes hold, the largest `Word64`, and
    * the body holds no certificate, withdrawal or update.
    */
  test("the reference CLI's Shelley transaction is read with its recorded values") {
    val raw = hex(
      Files.readString(Path.of("fixtures/fuzz/early-era-transactions/shelley.hex")).trim
    )
    sameWhole(raw, "shelley.hex")
    val address = Bytes(0x60.toByte +: Vector.tabulate(28)(_.toByte))
    layouts.foreach { l =>
      val tx = ShelleyTx.fromEnvelope(raw, l).fold(e => fail(s"at $l: $e"), identity)
      val b = tx.body
      assertEquals(b.inputs.toVector, Vector(TxIn(Bytes(Vector.fill(32)(0.toByte)), 0)), s"$l")
      assertEquals(
        b.outputs.map(o => (o.rep.address.raw, o.rep.value.lovelace)),
        Vector((address, BigInt(1000000))),
        s"$l"
      )
      assertEquals(b.fee.value, BigInt(200000), s"$l")
      assertEquals(b.ttl.toBigInt, BigInt(2).pow(64) - 1, s"$l")
      assertEquals(
        (b.certs.size, b.withdrawals.unWithdrawals.size, b.update, b.auxDataHash, tx.auxData),
        (0, 0, None, None, None),
        s"$l"
      )
      assertEquals(
        (tx.wits.vkeys.size, tx.wits.bootstrap.size, tx.wits.scripts.size),
        (0, 0, 0),
        s"$l"
      )
    }
  }

  /** The Shelley rows of the bootstrap corpora read at Shelley's version, 2
    * (`fixtures/reference/bootstrap-duplicates` and `bootstrap-chain-codes`): the era's witness set
    * holds the witnesses the reference's sets kept, recorded by their `encCBOR` in the order of
    * each set (`keptBootstraps`, `keptVkeys`), and the address root of each bootstrap witness it
    * holds is the reference's `bootstrapWitKeyHash` (`keyHashes`;
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:112-146`, cardano-ledger
    * f649f975). The recorded values are the reference's, so a hashing mistake that the flat and the
    * era's paths shared would not pass. A witness recorded alone is read in the witness set `{2:
    * [witness]}`.
    */
  test("the bootstrap corpora's Shelley rows hold the recorded witnesses and key hashes") {
    import xyz.kd5ujc.scarab.ledger.{
      BootstrapChainCodesReferenceSuite as ChainCodes,
      BootstrapDuplicatesReferenceSuite as Duplicates
    }
    def wits(raw: Bytes, tx: Boolean, l: StateLayout): ShelleyTxWits =
      if tx then ShelleyTx.fromEnvelope(raw, l).fold(e => fail(e.toString), identity).wits
      else ShelleyTxWits.decode(raw).fold(e => fail(e.toString), identity)
    // a duplicates row: the kept bootstrap witnesses in order, their roots, and the vkey witnesses
    // in the order of the reference's set (`Ord (WitVKey kr)`, `Keys/WitVKey.hs:58-68`,
    // cardano-ledger f649f975)
    val duplicates = Duplicates.load
      .fold(e => fail(e.toString), identity)
      .filter(r => r.era == Era.Shelley && r.version == 2 && r.accepted)
    duplicates.foreach { r =>
      layouts.foreach { l =>
        val w = wits(r.raw, r.kind == Duplicates.Kind.Transaction, l)
        assertEquals(w.bootstrap.map(Duplicates.encoded), r.keptBootstraps, s"${r.name} at $l")
        assertEquals(w.bootstrap.map(_.addressRoot), r.keyHashes, s"${r.name} at $l")
        assertEquals(
          w.vkeys.toVector.map(k => Duplicates.encoded((k.vkey, k.signature))),
          r.keptVkeys,
          s"${r.name} at $l"
        )
        assert(
          r.keyHashes.toSet.subsetOf(EraTxWits.keyHashWitnessesTxWits[Shelley](w)),
          s"${r.name} at $l"
        )
      }
    }
    // a chain-codes row: the roots of its bootstrap witnesses, with the chain codes as written
    val chainCodes = ChainCodes.load
      .fold(e => fail(e.toString), identity)
      .filter(r => r.era.contains(Era.Shelley) && r.version == 2 && r.accepted)
      .filter(_.kind != ChainCodes.Kind.BlockBody)
    chainCodes.foreach { r =>
      val raw = r.kind match
        case ChainCodes.Kind.Alone => Bytes(Vector(0xa1, 0x02, 0x81).map(_.toByte)) ++ r.raw
        case _                     => r.raw
      layouts.foreach { l =>
        val w = wits(raw, r.kind == ChainCodes.Kind.Transaction, l)
        assertEquals(w.bootstrap.map(_.addressRoot), r.keyHashes, s"${r.name} at $l")
        assertEquals(w.bootstrap.map(_.chainCode.size), r.lengths, s"${r.name} at $l")
      }
    }
    assertEquals(
      (
        duplicates.count(_.kind == Duplicates.Kind.Transaction),
        duplicates.count(_.kind == Duplicates.Kind.Witnesses),
        chainCodes.groupMapReduce(_.kind)(_ => 1)(_ + _)
      ),
      (
        28,
        3,
        Map(
          ChainCodes.Kind.Witnesses -> 5,
          ChainCodes.Kind.Transaction -> 5,
          ChainCodes.Kind.Alone -> 5
        )
      )
    )
  }

  // ---- auxiliary data

  /** No recorded Shelley transaction holds auxiliary data, and the corpora's Shelley auxiliary data
    * are refused, so its reading is held to the flat readers' on crafted items: metadata whose
    * strings are longer than the 64 bytes later versions bound, a label written twice (its last
    * metadatum kept below version 9), the forms of later eras and a label outside `Word64`, alone
    * and in a whole transaction.
    */
  test("crafted Shelley auxiliary data are read alike both ways, alone and in a transaction") {
    import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb.*
    val long = Bytes(Vector.fill(100)(0x61.toByte))
    val cases = Vector(
      "empty" -> map(),
      "long strings" -> map(uint(1) -> bytes(long), uint(2) -> text("a" * 100)),
      "a label twice" -> map(uint(7) -> uint(1), uint(7) -> uint(2)),
      "nested" -> map(uint(0) -> arr(map(int(-3) -> arr()), bytes(long))),
      "Allegra's record" -> arr(map(), arr()),
      "Alonzo's tagged map" -> tag(259, map()),
      "a negative label" -> map(int(-1) -> uint(0)),
      "a label over Word64" -> map(tag(2, bytes(Bytes(Vector.fill(9)(1.toByte)))) -> uint(0))
    )
    val verdicts = cases.map { (name, raw) =>
      val flat = AuxiliaryScripts.read(raw, Era.Shelley, 2)(using
        ByteStrings.of(DecoderVersion.of(Era.Shelley))
      )
      val era = ShelleyTxAuxData.decode(raw)
      assertEquals(era.isRight, flat.isRight, s"$name: flat $flat, era $era")
      era.left.foreach(e => assert(cause(e).isDefined, s"$name: $e"))
      era.foreach(a => sameAux(a, raw, name))
      // the same auxiliary data in a whole transaction, which the body does not commit to
      val t = partTxs.head._2
      val whole = arr(t.body, t.witnesses, raw)
      val flatTx = FlatTx.fromEnvelope(whole, Era.Shelley)
      layouts.foreach { l =>
        val eraTx = ShelleyTx.fromEnvelope(whole, l)
        assertEquals(eraTx.isRight, flatTx.isRight, name)
        flatTx.foreach(f => eraTx.foreach(sameTx(_, f, name, l)))
      }
      name -> era.isRight
    }
    assertEquals(
      verdicts.filter(_._2).map(_._1),
      Vector("empty", "long strings", "a label twice", "nested")
    )
    // a label written twice keeps its last metadatum
    val twice = ShelleyTxAuxData
      .decode(cases(2)._2)
      .fold(e => fail(e.toString), identity)
    assertEquals(twice.metadata.map((k, v) => k.value -> v), Map(BigInt(7) -> Metadatum.Num(2)))
  }

  /** A refusal of an update proposal's value with its site the typed update decoder's: the update
    * (`parameter update`).
    */
  private def atUpdate(e: LedgerDecodeError): LedgerDecodeError =
    val update = DecodeField.ParameterUpdate
    e match
      case LedgerDecodeError.Expected(_, shape, v) => LedgerDecodeError.Expected(update, shape, v)
      case LedgerDecodeError.NumberOutOfRange(_, v, lo, hi) =>
        LedgerDecodeError.NumberOutOfRange(update, v, lo, hi)
      case LedgerDecodeError.RationalOutOfBounds(_, b) =>
        LedgerDecodeError.RationalOutOfBounds(update, b)
      case LedgerDecodeError.ExpectedTag(_, t, v) => LedgerDecodeError.ExpectedTag(update, t, v)
      case LedgerDecodeError.ZeroDenominator(_)   => LedgerDecodeError.ZeroDenominator(update)
      case LedgerDecodeError.ArrayLength(_, x, y) => LedgerDecodeError.ArrayLength(update, x, y)
      case other                                  => other

  private val updateKeys: Set[String] = Set(
    "shelley update: repeated key, same value",
    "shelley update: repeated key, other value, written wide"
  )
