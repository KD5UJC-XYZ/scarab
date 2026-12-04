// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, ChainError, DecodeField, LedgerDecodeError}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb
import xyz.kd5ujc.scarab.ledger.state.{Allegra, EraTag, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The block readers of Shelley, Allegra and Mary ([[ShelleyEraBlock]], #85), which read a body's
  * segments in the reference's order (`DecCBOR (Annotator (ShelleyBlockBody era))`,
  * `Shelley/BlockBody/Internal.hs:246-290`, cardano-ledger f649f975): every body, every witness
  * set, the auxiliary data's entries in wire order, then the indices and the counts. Held to:
  *   - the block decoder and the era's body reader that reads through it
  *     (`FlatBlock.decodeShelley`, `ShelleyBlockBody.shelleyOf` and the others): every block of the
  *     three eras the repository's captures hold (`fixtures/eras`, `fixtures/chain-dep`, the
  *     recorded mainnet Shelley block) is read with the same envelope, header fields, transactions,
  *     size and hash; and byte mutants of them are refused by the one exactly when by the other;
  *   - the reference's recorded block bodies of the three eras (`recd-detached`, `era-decoders`),
  *     each after a captured header of its era: accepted, as the reference accepted them, with the
  *     body hash and transaction ids it recorded;
  *   - bodies crafted to be refused for two causes at once: the cause is the one the reference's
  *     order meets first (a body before a witness set before the auxiliary data's values before
  *     their indices before the counts), where the block decoder's reading checks the counts and
  *     the indices first (#85 comment 7259823157, the Alonzo and Babbage precedent).
  */
class ShelleyEraBlockSuite extends FunSuite:
  private def ok[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private def hex(s: String): Bytes = ok(s)(Bytes.fromHex(s))

  private def items(raw: Bytes): Vector[Node] = ok("CBOR")(Cbor.decode(raw)).value match
    case Value.Arr(xs) => xs
    case other         => fail(s"not a list: $other")

  /** What a reader of one era is: the era, its tag, the era reader and the reader through the block
    * decoder, each giving the transaction ids, the body's size and hash.
    */
  private final case class EraReader[E <: EraTag](
      era: Era,
      tag: Int,
      read: (Bytes, StateLayout) => Either[AlonzoBlockError, ShelleyEraBlock.Read[E]],
      decoded: (DecodedBlock, StateLayout) => Either[EraTxError, ShelleyBlockBody[E]]
  )(using val bb: EraBlockBody[E]):
    def ids(txs: Vector[Tx[TxLevel.Top, E]]): Vector[Bytes] =
      val t = bb.txOf
      given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
      txs.map(tx => t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx)))

    /** The block through the block decoder and the era's body reader, as the era reader's result:
      * its envelope, header and body, or a refusal.
      */
    def throughDecoder(
        raw: Bytes,
        layout: StateLayout
    ): Either[Unit, (FlatBlock.Shelley, TPraosBlockHeader, ShelleyBlockBody[E])] =
      DecodedBlock.decode(raw) match
        case Right(Right(d)) if d.block.era == era =>
          for
            h <- TPraosBlockHeader.fromHeader(d.block.header).left.map(_ => ())
            b <- decoded(d, layout).left.map(_ => ())
          yield (d.block, h, b)
        case _ => Left(())

  private val shelley = EraReader[Shelley](
    Era.Shelley,
    2,
    ShelleyEraBlock.readShelley,
    ShelleyBlockBody.shelleyOf
  )
  private val allegra = EraReader[Allegra](
    Era.Allegra,
    3,
    ShelleyEraBlock.readAllegra,
    ShelleyBlockBody.allegraOf
  )
  private val mary =
    EraReader[Mary](Era.Mary, 4, ShelleyEraBlock.readMary, ShelleyBlockBody.maryOf)
  private val readers: Vector[EraReader[?]] = Vector(shelley, allegra, mary)
  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private val blockFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/mainnet/shelley-pool-network-block.hex"
  )

  /** Every block of the block files of the three eras, with where it is and its bytes. */
  private lazy val captured: Vector[(String, Era, Bytes)] =
    blockFiles.flatMap { f =>
      Files
        .readString(Path.of(f))
        .linesIterator
        .zipWithIndex
        .map((l, i) => (s"$f:${i + 1}", l.trim.split("\\s+").last))
        .filter((_, h) => h.nonEmpty && !h.startsWith("8200") && !h.startsWith("8201"))
        .map((at, h) => (at, hex(h)))
        .flatMap { (at, raw) =>
          FlatBlock.decodeShelley(raw) match
            case Right(b: FlatBlock.Shelley) =>
              Option.when(readers.exists(_.era == b.era))((at, b.era, raw))
            case Right(_) => None
            case other    => fail(s"$at: $other")
        }
    }

  private def readerOf(era: Era): EraReader[?] =
    readers.find(_.era == era).getOrElse(fail(s"no reader of $era"))

  /** The era reader's reading of `raw` and the reading through the block decoder agree: both
    * refuse, or both read the same envelope, header fields, transactions, size and hash. Whether it
    * was read.
    */
  private def alike[E <: EraTag](r: EraReader[E], what: String, raw: Bytes): Boolean =
    layouts
      .map { layout =>
        (r.read(raw, layout), r.throughDecoder(raw, layout)) match
          case (Right(read), Right((envelope, header, body))) =>
            assertEquals(read.envelope, envelope, s"$what: envelope")
            assertEquals(read.layout, layout, what)
            val h = read.block.blockHeader
            assertEquals(
              (h.issuer, h.slot, h.bodySize, h.bodyHash, h.protVer),
              (header.issuer, header.slot, header.bodySize, header.bodyHash, header.protVer),
              s"$what: header"
            )
            val b = read.block.blockBody
            val eraBody = r.bb.txSeqBlockBody(b)
            assertEquals(eraBody, body.txs, s"$what: transactions")
            assertEquals(r.bb.hashBlockBody(b), body.hash, s"$what: hash")
            assertEquals(r.ids(eraBody), envelope.transactions.map(_.id), s"$what: ids")
            true
          case (Left(_), Left(())) => false
          case (era, through)      => fail(s"$what at $layout: era reader $era, decoder $through")
      }
      .reduce((a, b) =>
        assertEquals(a, b, s"$what: by layout")
        a
      )

  test("every captured Shelley, Allegra and Mary block is read as the block decoder reads it") {
    val counts = captured.groupBy(_._2).view.mapValues(_.size).toMap
    assertEquals(counts, Map(Era.Shelley -> 201, Era.Allegra -> 200, Era.Mary -> 194))
    captured.foreach((at, era, raw) => assert(alike(readerOf(era), at, raw), at))
    // another era's reader refuses it, as of another era
    captured.foreach { (at, era, raw) =>
      readers
        .filterNot(_.era == era)
        .foreach(r =>
          assertEquals(
            r.read(raw, StateLayout.Node11_1).map(_ => ()),
            Left(AlonzoBlockError.OtherEra(era)),
            at
          )
        )
    }
  }

  /** The bytes cut short, with a byte flipped, deleted and doubled at up to 32 places. */
  private def mutants(raw: Bytes): Vector[Bytes] =
    val bytes = raw.value
    val step = math.max(1, bytes.size / 32)
    (0 until bytes.size by step).toVector.flatMap { i =>
      Vector(
        bytes.take(i),
        bytes.updated(i, (bytes(i) ^ 0x01).toByte),
        bytes.patch(i, Nil, 1),
        bytes.patch(i, Vector(bytes(i)), 0)
      ).map(Bytes(_))
    }

  test(
    "byte mutants of captured blocks of each era are refused by the era reader as by the decoder"
  ) {
    val outcomes = readers.map { r =>
      val withTxs = captured
        .filter((_, era, _) => era == r.era)
        .filter((at, _, raw) =>
          ok(at)(FlatBlock.decodeShelley(raw)) match
            case b: FlatBlock.Shelley => b.transactions.nonEmpty
            case _                    => false
        )
        .take(2)
      assert(withTxs.nonEmpty, s"${r.era}: a captured block with a transaction")
      val judged = withTxs.flatMap((at, _, raw) =>
        mutants(raw).zipWithIndex.map((m, i) => alike(r, s"$at mutant $i", m))
      )
      (judged.size, judged.count(identity))
    }
    // the mutants, and those both ways read
    outcomes.foreach((n, read) => assert(n > 0 && read > 0 && read < n, outcomes.toString))
  }

  // ---- the reference's recorded block bodies

  private def lines(path: String): Vector[Json] =
    Files
      .readAllLines(Path.of(path))
      .asScala
      .toVector
      .filter(_.trim.nonEmpty)
      .map(l => parser.parse(l).fold(e => fail(e.message), identity))

  private def str(j: Json, name: String): String =
    j.hcursor.get[String](name).fold(e => fail(s"$name: ${e.message}"), identity)

  /** The header of a captured block of `era`, as its bytes. */
  private def headerOf(era: Era): Bytes =
    val raw = captured.find(_._2 == era).getOrElse(fail(s"no captured $era block"))._3
    items(items(raw)(1).original)(0).original

  /** `body` (its three segments) after the header of a captured block of the era of `r`. */
  private def blockOf(r: EraReader[?], body: Bytes): Bytes =
    Bytes(Vector(0x82, r.tag, 0x84).map(_.toByte)) ++ headerOf(r.era) ++ body

  test("the reference's recorded Shelley, Allegra and Mary block bodies are read as it read them") {
    val rows = Vector(
      "fixtures/reference/recd-detached/cases.jsonl",
      "fixtures/reference/era-decoders/cases.jsonl"
    ).flatMap(path =>
      lines(path)
        .filter(j => j.hcursor.get[String]("kind").toOption.contains("blockbody"))
        .flatMap(j =>
          j.hcursor.get[String]("era").toOption.flatMap {
            case "shelley" => Some(shelley -> j)
            case "allegra" => Some(allegra -> j)
            case "mary"    => Some(mary -> j)
            case _         => None
          }
        )
    )
    assertEquals(rows.size, 16)
    rows.foreach { (r, j) =>
      val what = str(j, "name")
      assertEquals(j.hcursor.get[Boolean]("accepted").toOption, Some(true), what)
      val raw = blockOf(r, hex(str(j, "bytes")))
      assert(alike(r, what, raw), what)
      val read = ok(what)(r.read(raw, StateLayout.Node11_1))
      j.hcursor
        .get[String]("bodyHash")
        .toOption
        .foreach(h => assertEquals(read.envelope.bodyHash, hex(h), what))
      j.hcursor
        .get[Vector[String]]("txids")
        .toOption
        .foreach(xs => assertEquals(read.envelope.transactions.map(_.id), xs.map(hex), what))
    }
  }

  // ---- a body refused for two causes

  private def decodeFailure(reason: LedgerDecodeError): ChainError =
    ChainError.Decode(DecodeField.Block, reason)

  /** A captured block of the era of `r` with a transaction, its header and its three segments'
    * items.
    */
  private def template(r: EraReader[?]): (Bytes, Vector[Bytes], Vector[Bytes], Bytes) =
    val raw = captured
      .filter(_._2 == r.era)
      .map(_._3)
      .find(raw =>
        items(items(raw)(1).original)(1).value match
          case Value.Arr(xs) => xs.nonEmpty
          case _             => false
      )
      .getOrElse(fail(s"no captured ${r.era} block with a transaction"))
    val parts = items(items(raw)(1).original)
    (
      parts(0).original,
      items(parts(1).original).map(_.original),
      items(parts(2).original).map(_.original),
      parts(3).original
    )

  private def block(
      r: EraReader[?],
      header: Bytes,
      bodies: Vector[Bytes],
      wits: Vector[Bytes],
      aux: Bytes
  ) =
    Cb.arr(Cb.uint(r.tag), Cb.arr(header, Cb.arr(bodies*), Cb.arr(wits*), aux))

  /** The era reader's cause and the block decoder's, each a refusal. */
  private def causes(r: EraReader[?], raw: Bytes): (AlonzoBlockError, Either[ChainError, Unit]) =
    val era = r.read(raw, StateLayout.Node11_1) match
      case Left(e)  => e
      case Right(_) => fail(s"${r.era}: read")
    // the block decoder's reading, which checks the counts and the indices first
    val flat = FlatBlock.decodeShelley(raw).map(_ => ())
    assert(r.throughDecoder(raw, StateLayout.Node11_1).isLeft, s"${r.era}: through the decoder")
    (era, flat)

  test("a body refused for two causes is refused for the first the reference's order meets") {
    import Cb.*
    readers.foreach { r =>
      val (header, bodies, wits, aux) = template(r)
      val badBody = map()
      // a witness set of a key no era knows
      val badWits = map(uint(7) -> arr())
      val noAux = map()
      def bodyCause(raw: Bytes) = r.read(raw, StateLayout.Node11_1)
      // an ill-typed body and one witness set too many: the body's, where the decoder counts first
      val (e1, f1) = causes(r, block(r, header, bodies.updated(0, badBody), wits :+ wits(0), aux))
      assert(e1.isInstanceOf[AlonzoBlockError.Era], s"${r.era}: $e1")
      assertEquals(
        f1,
        Left(decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies.size, wits.size + 1))),
        s"${r.era}: the decoder's"
      )
      // the same body alone is refused for the same cause
      assertEquals(
        bodyCause(block(r, header, bodies.updated(0, badBody), wits, aux)).map(_ => ()),
        Left(e1),
        s"${r.era}: the body alone"
      )
      // a body read, a witness set refused and one body too many: the witness set's
      val (e2, f2) = causes(r, block(r, header, bodies :+ bodies(0), wits.updated(0, badWits), aux))
      assert(e2.isInstanceOf[AlonzoBlockError.Era], s"${r.era}: $e2")
      assertNotEquals(e2, e1, s"${r.era}: the witness set's cause, not the body's")
      assertEquals(
        f2,
        Left(decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies.size + 1, wits.size))),
        s"${r.era}: the decoder's"
      )
      // the auxiliary data: an entry of no index of the block after one refused: the value's,
      // where the decoder checks the indices first
      val outOfRange = uint(BigInt(bodies.size + 5))
      val (e3, f3) = causes(
        r,
        block(
          r,
          header,
          bodies,
          wits,
          map(uint(0) -> bytes(Bytes(Vector(1.toByte))), outOfRange -> map())
        )
      )
      assert(e3.isInstanceOf[AlonzoBlockError.Era], s"${r.era}: $e3")
      assertEquals(
        f3.left.map(_ => ()),
        Left(()),
        s"${r.era}: the decoder refuses it"
      )
      f3.left.foreach {
        case ChainError.Decode(_, LedgerDecodeError.TransactionIndex(_, _)) => ()
        case other => fail(s"${r.era}: the decoder's $other")
      }
      // every body before any witness set: of a later body refused and an earlier witness set
      // refused, the body's
      val twoBodies = Vector(bodies(0), badBody)
      val bodyFirst = r.read(
        block(r, header, twoBodies, Vector(badWits, wits(0)), noAux),
        StateLayout.Node11_1
      )
      assertEquals(
        bodyFirst.map(_ => ()),
        bodyCause(block(r, header, twoBodies, Vector(wits(0), wits(0)), noAux)).map(_ => ()),
        s"${r.era}: the later body's, not the earlier witness set's"
      )
      assert(bodyFirst.left.exists(_.isInstanceOf[AlonzoBlockError.Era]), s"${r.era}: $bodyFirst")
      assertNotEquals(
        bodyFirst.map(_ => ()),
        bodyCause(
          block(r, header, Vector(bodies(0), bodies(0)), Vector(badWits, wits(0)), noAux)
        ).map(_ => ()),
        s"${r.era}: the two causes differ"
      )
      // every witness set before the auxiliary data: of a witness set and an auxiliary value
      // refused, the witness set's
      val badAux = map(uint(0) -> bytes(Bytes(Vector(1.toByte))))
      val witsFirst =
        r.read(block(r, header, bodies, wits.updated(0, badWits), badAux), StateLayout.Node11_1)
      assertEquals(
        witsFirst.map(_ => ()),
        bodyCause(block(r, header, bodies, wits.updated(0, badWits), noAux)).map(_ => ()),
        s"${r.era}: the witness set's, not the auxiliary value's"
      )
      assert(witsFirst.left.exists(_.isInstanceOf[AlonzoBlockError.Era]), s"${r.era}: $witsFirst")
      assertNotEquals(
        witsFirst.map(_ => ()),
        bodyCause(block(r, header, bodies, wits, badAux)).map(_ => ()),
        s"${r.era}: the two causes differ"
      )
      // an index out of range and one witness set too many: the index's
      val (e4, f4) = causes(r, block(r, header, bodies, wits :+ wits(0), map(outOfRange -> map())))
      e4 match
        case AlonzoBlockError.Decode(
              ChainError.Decode(_, LedgerDecodeError.TransactionIndex(_, n))
            ) =>
          assertEquals(n, bodies.size, r.era.toString)
        case other => fail(s"${r.era}: $other")
      assertEquals(
        f4,
        Left(decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies.size, wits.size + 1))),
        s"${r.era}: the decoder's"
      )
      // the counts alone: refused for them both ways
      val (e5, f5) = causes(r, block(r, header, bodies, wits :+ wits(0), noAux))
      assertEquals(
        e5,
        AlonzoBlockError.Decode(
          decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies.size, wits.size + 1))
        )
      )
      assertEquals(
        f5,
        Left(decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies.size, wits.size + 1)))
      )
      // and the template itself is read
      assert(alike(r, s"${r.era} template", block(r, header, bodies, wits, aux)))
    }
  }
