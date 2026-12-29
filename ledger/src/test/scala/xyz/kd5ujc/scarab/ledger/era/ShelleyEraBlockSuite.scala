// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Block as FlatBlock,
  ChainError,
  DecodeField,
  LedgerDecodeError,
  Prepared
}
import xyz.kd5ujc.scarab.ledger.era.allegra.{AllegraTxAuxData, AllegraTxBody, AllegraTxWits}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.Cb
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTxAuxData, MaryTxBody, MaryTxWits}
import xyz.kd5ujc.scarab.ledger.era.shelley.{ShelleyTxAuxData, ShelleyTxBody, ShelleyTxWits}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, EraTag, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The block readers of Shelley, Allegra and Mary ([[ShelleyEraBlock]], #85), which read a body's
  * segments in the reference's order (`DecCBOR (Annotator (ShelleyBlockBody era))`,
  * `Shelley/BlockBody/Internal.hs:246-290`, cardano-ledger f649f975): every body, every witness
  * set, the auxiliary data's entries in wire order, then the indices and the counts. Held to:
  *   - the block decoder and the era's body reader that reads through it
  *     (`FlatBlock.decodeShelley`, `ShelleyBlockBody.shelleyOf` and the others): every block of the
  *     three eras the repository's captures hold, blocks the reference's nodes made
  *     (`fixtures/eras`, `fixtures/chain-dep`, the mainnet Shelley and Mary blocks of
  *     `fixtures/mainnet`, Preprod's first Shelley blocks of `fixtures/preprod`) is read with the
  *     same envelope, header fields, transactions and hash; and byte mutants of them are refused by
  *     the one exactly when by the other, for the same cause but where the block decoder checks the
  *     block's length, the counts or the indices before the parts;
  *   - the reference's recorded block bodies of the three eras (`recd-detached`, `era-decoders`,
  *     `bootstrap-chain-codes`), each after a captured header of its era: accepted, as the
  *     reference accepted them, with the body hash and transaction ids it recorded where it
  *     recorded them;
  *   - blocks crafted to be refused for two causes at once: the cause is the one the reference's
  *     order meets first (a body before a witness set before an auxiliary key before its value
  *     before the indices before the counts before the block's length), each expected cause the
  *     era's part decoder's own or the block decoder's named failure, where the block decoder's
  *     reading checks the length, the counts and the indices first (#85 comment 7259823157, the
  *     Alonzo and Babbage precedent).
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
      decoded: (DecodedBlock, StateLayout) => Either[EraTxError, ShelleyBlockBody[E]],
      bodyOf: Bytes => Either[EraTxError, ?],
      witsOf: Bytes => Either[EraTxError, ?],
      auxOf: Bytes => Either[EraTxError, ?]
  )(using val bb: EraBlockBody[E]):
    /** The refusal of a part by the era's own decoder of it, as a block's refusal. */
    def partCause(r: Either[EraTxError, ?]): AlonzoBlockError =
      r.fold(AlonzoBlockError.of, _ => fail(s"$era: the part is read"))

    /** The block through the block decoder and the era's body reader: its refusal, or none. */
    def flatCause(raw: Bytes, layout: StateLayout): Option[AlonzoBlockError] =
      DecodedBlock.decode(raw) match
        case Left(e)                               => Some(AlonzoBlockError.Decode(e))
        case Right(Left(other))                    => Some(AlonzoBlockError.OtherEra(other.era))
        case Right(Right(d)) if d.block.era != era => Some(AlonzoBlockError.OtherEra(d.block.era))
        case Right(Right(d)) =>
          TPraosBlockHeader
            .fromHeader(d.block.header)
            .left
            .toOption
            .orElse(decoded(d, layout).left.toOption.map(AlonzoBlockError.of))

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
    ShelleyBlockBody.shelleyOf,
    ShelleyTxBody.decode(_, StateLayout.Node11_1),
    ShelleyTxWits.decode,
    ShelleyTxAuxData.decode
  )
  private val allegra = EraReader[Allegra](
    Era.Allegra,
    3,
    ShelleyEraBlock.readAllegra,
    ShelleyBlockBody.allegraOf,
    AllegraTxBody.decode(_, StateLayout.Node11_1),
    AllegraTxWits.decode,
    AllegraTxAuxData.decode
  )
  private val mary = EraReader[Mary](
    Era.Mary,
    4,
    ShelleyEraBlock.readMary,
    ShelleyBlockBody.maryOf,
    MaryTxBody.decode(_, StateLayout.Node11_1),
    MaryTxWits.decode,
    MaryTxAuxData.decode
  )
  private val readers: Vector[EraReader[?]] = Vector(shelley, allegra, mary)
  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private val blockFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/mainnet/shelley-pool-network-block.hex",
    "fixtures/mainnet/mary-garbage-address-block.hex",
    "fixtures/preprod/blocks.hex"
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
    assertEquals(counts, Map(Era.Shelley -> 225, Era.Allegra -> 200, Era.Mary -> 195))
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

  test("a block of another era is read by the decoder of the layout's build") {
    // a Dijkstra block with an output of 1,489 names under one policy, which 12.0 reads
    // (`Mary/Value.hs:397-409`, cardano-ledger 48bf9494); each layout before it refuses it by the
    // Leios build's decoder, 11.1's and 11.2's too
    val names = (0 until 1489).map(i => f"42$i%04x01").mkString
    val value = s"8200a1581c${"11" * 28}b905d1$names"
    val output = s"82581d61${"22" * 28}$value"
    val tx = s"84a30081825820${"01" * 32}000181${output}0200a0f6f5"
    val recorded = Files
      .readString(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .linesIterator
      .map(_.split("\t", -1))
      .collectFirst { case p if p(0) == "announcing-with-txs" => hex(p(5)) }
      .getOrElse(fail("no recorded block"))
    val header = items(items(recorded)(1).original)(0).original
    val block = hex("820882") ++ header ++ hex(s"8381${tx}f6f6")
    readers.foreach { r =>
      assertEquals(
        r.read(block, StateLayout.Node12).map(_ => ()),
        Left(AlonzoBlockError.OtherEra(Era.Dijkstra)),
        r.era.toString
      )
      Vector(StateLayout.Node11_1, StateLayout.Node11_2, StateLayout.Leios).foreach { layout =>
        r.read(block, layout).map(_ => ()) match
          case Left(AlonzoBlockError.Decode(ChainError.Decode(_, cause))) =>
            assertEquals(
              cause,
              LedgerDecodeError.MultiAssetTooBig(DecodeField.OutputValue, 1489, 1),
              s"${r.era} at $layout"
            )
          case other => fail(s"${r.era} at $layout: $other")
      }
    }
  }

  test("a Dijkstra block's header record is walked as the reader after the walk reads it") {
    // `[8, [9f ff, body, signature, body]]`, the header a `RecD` record written as an empty
    // indefinite list with its fields after it: 11.1 alone reads such a record in Dijkstra's
    // header, and the readers here read the block as the Leios build does under 11.1 and 11.2, so
    // the bytes past the block's list of two are trailing under every layout
    val block = hex("8208829fff") ++ hex("8a" + "00" * 10) ++ hex("40") ++ hex("80")
    for
      r <- readers
      layout <- StateLayout.values
    do
      r.read(block, layout).map(_ => ()) match
        case Left(AlonzoBlockError.Decode(ChainError.Decode(at, cause))) =>
          assertEquals(
            (at, cause),
            (DecodeField.Block, LedgerDecodeError.Syntax(Cbor.Error.TrailingBytes)),
            s"${r.era} at $layout"
          )
        case other => fail(s"${r.era} at $layout: $other")
  }

  private type Reading =
    (Era, FlatBlock.Shelley, scala.collection.immutable.SortedSet[xyz.kd5ujc.scarab.ledger.TxIn])

  /** The envelope and inputs of the node's one reading of `raw` (`Prepared.decode`, #85) where it
    * is a Shelley, Allegra or Mary block read into its era's types, with that era.
    */
  private def prepared(raw: Bytes, layout: StateLayout): Option[Reading] =
    Prepared.decode(raw, layout).collect {
      case Prepared.Shelley(read) => (Era.Shelley, read.envelope, read.inputs)
      case Prepared.Allegra(read) => (Era.Allegra, read.envelope, read.inputs)
      case Prepared.Mary(read)    => (Era.Mary, read.envelope, read.inputs)
    }

  /** The era readers' reading of `raw`, as [[prepared]] gives it: the first that reads it. */
  private def byReaders(raw: Bytes, layout: StateLayout): Option[Reading] =
    readers.iterator
      .flatMap(r => r.read(raw, layout).toOption.map(read => (r.era, read.envelope, read.inputs)))
      .nextOption()

  // the node reads a block's bytes once (`Block.decodeByEra`): a block of these eras from its
  // segments by its era's reader, so the node's reading is the era reader's, block for block, and
  // where a byte mutant is refused by every reader it is not prepared (the rules read it again)
  test("the node's one reading of a Shelley, Allegra or Mary block is its era reader's") {
    captured.foreach { (at, era, raw) =>
      layouts.foreach { layout =>
        assertEquals(prepared(raw, layout), byReaders(raw, layout), s"$at at $layout")
        assertEquals(prepared(raw, layout).map(_._1), Some(era), s"$at at $layout")
      }
    }
    captured.groupBy(_._2).values.flatMap(_.take(4)).foreach { (at, _, raw) =>
      mutants(raw).zipWithIndex.foreach { (m, i) =>
        assertEquals(
          prepared(m, StateLayout.Node11_1),
          byReaders(m, StateLayout.Node11_1),
          s"$at mutant $i"
        )
      }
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

  private def refusal(e: LedgerDecodeError): AlonzoBlockError =
    AlonzoBlockError.Decode(decodeFailure(e))

  /** The first cause, in the reference's order, of a block the CBOR parser reads, found apart from
    * the reader from the reference's decoders (`DecCBOR (Annotator (Block h era))`,
    * `Block.hs:99-111`; `DecCBOR (Annotator (ShelleyBlockBody era))`, `Internal.hs:257-290`;
    * `decodeIntMap`, `Decoder.hs:858-878`; `decodeListLikeT` and `matchSize`, `Decoder.hs:700-708,
    * 1407-1416`, cardano-ledger f649f975) with the era's part decoders: the header; every body;
    * every witness set; each auxiliary key then its value; the indices kept; the counts; the
    * block's length. An item the list lacks is met at the end of the input after a definite list
    * and at the break of an indefinite one. None where none is met.
    */
  private def referenceOrder[E <: EraTag](r: EraReader[E], raw: Bytes): Option[AlonzoBlockError] =
    def of(e: Either[EraTxError, ?]) = e.left.map(AlonzoBlockError.of)
    def list(n: Node): Either[AlonzoBlockError, Vector[Node]] = n.value match
      case Value.Arr(xs) => Right(xs)
      case other =>
        Left(
          refusal(
            LedgerDecodeError.Expected(DecodeField.Block, LedgerDecodeError.Shape.Array, other)
          )
        )
    val result = for
      root <- list(ok("CBOR")(Cbor.decode(raw, Cbor.Limits.Unbounded)))
      node = root(1)
      xs <- list(node)
      at = (i: Int, site: DecodeField, shape: LedgerDecodeError.Shape) =>
        xs.lift(i)
          .toRight(
            refusal(
              if node.isIndefinite then LedgerDecodeError.Expected(site, shape, Value.Simple(31))
              else LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)
            )
          )
      headerItem <- at(0, DecodeField.Header, LedgerDecodeError.Shape.Array)
      header <- xyz.kd5ujc.scarab.ledger.Header
        .fromRaw(r.era, headerItem.original)
        .left
        .map(AlonzoBlockError.Decode(_))
      _ <- TPraosBlockHeader.fromHeader(header)
      bodies <- at(1, DecodeField.Block, LedgerDecodeError.Shape.Array).flatMap(list)
      _ <- bodies.traverse(b => of(r.bodyOf(b.original)))
      wits <- at(2, DecodeField.Block, LedgerDecodeError.Shape.Array).flatMap(list)
      _ <- wits.traverse(w => of(r.witsOf(w.original)))
      auxNode <- at(3, DecodeField.AuxiliaryData, LedgerDecodeError.Shape.Map)
      entries <- auxNode.value match
        case Value.Map(es) => Right(es)
        case other =>
          Left(
            refusal(
              LedgerDecodeError.Expected(
                DecodeField.AuxiliaryData,
                LedgerDecodeError.Shape.Map,
                other
              )
            )
          )
      keyed <- entries.traverse { (k, v) =>
        val key = k.value match
          case Value.UInt(i) if i.isValidLong => Right(i)
          case Value.NInt(i) if i.isValidLong => Right(i)
          case other =>
            Left(
              refusal(
                LedgerDecodeError.Expected(
                  DecodeField.AuxiliaryData,
                  LedgerDecodeError.Shape.Integer,
                  other
                )
              )
            )
        key.flatMap(i => of(r.auxOf(v.original)).map(_ => i -> k))
      }
      _ <- scala.collection.immutable.SortedMap.from(keyed).toVector.traverse { (i, k) =>
        Either.cond(
          i >= 0 && i < bodies.size,
          (),
          refusal(LedgerDecodeError.TransactionIndex(k.value, bodies.size))
        )
      }
      _ <- Either.cond(
        bodies.sizeIs == wits.size,
        (),
        refusal(LedgerDecodeError.BodyWitnessCount(bodies.size, wits.size))
      )
      _ <- Either.cond(
        xs.sizeIs == 4,
        (),
        refusal(
          if node.isIndefinite then LedgerDecodeError.IndefiniteLength(DecodeField.Block)
          else LedgerDecodeError.ArrayLength(DecodeField.Block, xs.size, 4)
        )
      )
    yield ()
    result.left.toOption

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
        mutants(raw).zipWithIndex.map { (m, i) =>
          val what = s"$at mutant $i"
          val read = alike(r, what, m)
          // a refusal's cause: the block decoder's, but where it checks the block's length, the
          // counts or the indices, which the reference checks after the parts it reads: there the
          // cause the reference's order meets first, found apart from the reader
          val later = (read, r.flatCause(m, StateLayout.Node11_1)) match
            case (true, _) => false
            case (false, Some(flat)) =>
              val era = r.read(m, StateLayout.Node11_1).fold(identity, _ => fail(what))
              flat match
                case AlonzoBlockError.Decode(
                      ChainError.Decode(
                        _,
                        LedgerDecodeError.ArrayLength(DecodeField.Block, 4, _) |
                        LedgerDecodeError.BodyWitnessCount(_, _) |
                        LedgerDecodeError.TransactionIndex(_, _)
                      )
                    ) if era != flat =>
                  assertEquals(Some(era), referenceOrder(r, m), s"$what: the reference's cause")
                  true
                case _ =>
                  assertEquals(era, flat, s"$what: the cause")
                  false
            case (false, None) => fail(s"$what: read through the decoder")
          (read, later)
        }
      )
      (judged.size, judged.count(_._1), judged.count(_._2))
    }
    // the mutants, those both ways read, and those whose cause the order of the checks decides
    outcomes.foreach((n, read, later) =>
      assert(n > 0 && read > 0 && read < n && later < n - read, outcomes.toString)
    )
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
      "fixtures/reference/era-decoders/cases.jsonl",
      "fixtures/reference/bootstrap-chain-codes/cases.jsonl"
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
    assertEquals(rows.size, 31)
    // the rows that record the body's hash and its transactions' ids
    assertEquals(
      rows.count((_, j) =>
        j.hcursor.get[String]("bodyHash").isRight && j.hcursor.get[Vector[String]]("txids").isRight
      ),
      13
    )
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

  /** The block `[tag, [header, segments...]]` of the era of `r`, its list's items as given. */
  private def listed(r: EraReader[?], header: Bytes, segments: Bytes*): Bytes =
    Cb.arr(Cb.uint(r.tag), Cb.arr((header +: segments)*))

  /** The era reader's refusal of `raw`. */
  private def eraCause(r: EraReader[?], raw: Bytes): AlonzoBlockError =
    r.read(raw, StateLayout.Node11_1).fold(identity, _ => fail(s"${r.era}: read"))

  /** The block decoder's refusal of `raw`, the refusal of the decoder's own checks. */
  private def flatCause(r: EraReader[?], raw: Bytes): AlonzoBlockError =
    r.flatCause(raw, StateLayout.Node11_1).getOrElse(fail(s"${r.era}: read through the decoder"))

  private def count(bodies: Int, witnesses: Int): AlonzoBlockError =
    AlonzoBlockError.Decode(decodeFailure(LedgerDecodeError.BodyWitnessCount(bodies, witnesses)))

  /** The block `[tag, [_ header, segments... ]]` of the era of `r`, its list indefinite. */
  private def indefinite(r: EraReader[?], header: Bytes, segments: Bytes*): Bytes =
    Cb.arr(
      Cb.uint(r.tag),
      Bytes(Vector(0x9f.toByte)) ++ (header +: segments).reduce(_ ++ _) ++ Bytes(
        Vector(0xff.toByte)
      )
    )

  test("a block refused for two causes is refused for the first the reference's order meets") {
    import Cb.*
    readers.foreach { r =>
      val (header, bodies, wits, aux) = template(r)
      val badBody = map()
      // a witness set of a key no era knows
      val badWits = map(uint(7) -> arr())
      val badAuxValue = bytes(Bytes(Vector(1.toByte)))
      val noAux = map()
      // each part's refusal by the era's own decoder of it
      val bodyRefused = r.partCause(r.bodyOf(badBody))
      val witsRefused = r.partCause(r.witsOf(badWits))
      val auxRefused = r.partCause(r.auxOf(badAuxValue))
      assert(
        Vector(bodyRefused, witsRefused, auxRefused).forall(_.isInstanceOf[AlonzoBlockError.Era]),
        r.era.toString
      )
      assertEquals(Vector(bodyRefused, witsRefused, auxRefused).distinct.size, 3, r.era.toString)
      // an ill-typed body and one witness set too many: the body's, where the decoder counts first
      val c1 = block(r, header, bodies.updated(0, badBody), wits :+ wits(0), aux)
      assertEquals(eraCause(r, c1), bodyRefused, s"${r.era}: body and count")
      assertEquals(flatCause(r, c1), count(bodies.size, wits.size + 1), s"${r.era}: the decoder's")
      // a witness set refused and one body too many: the witness set's
      val c2 = block(r, header, bodies :+ bodies(0), wits.updated(0, badWits), aux)
      assertEquals(eraCause(r, c2), witsRefused, s"${r.era}: witness set and count")
      assertEquals(flatCause(r, c2), count(bodies.size + 1, wits.size), s"${r.era}: the decoder's")
      // a later body refused and an earlier witness set refused: the body's
      val c3 =
        block(r, header, Vector(bodies(0), badBody), Vector(badWits, wits(0)), noAux)
      assertEquals(eraCause(r, c3), bodyRefused, s"${r.era}: later body, earlier witness set")
      // a witness set and an auxiliary value refused: the witness set's
      val c4 = block(r, header, bodies, wits.updated(0, badWits), map(uint(0) -> badAuxValue))
      assertEquals(eraCause(r, c4), witsRefused, s"${r.era}: witness set and auxiliary value")
      // an auxiliary value refused before an entry of no index of the block: the value's, where
      // the decoder checks the indices first
      val outOfRange = uint(BigInt(bodies.size + 5))
      val c5 = block(r, header, bodies, wits, map(uint(0) -> badAuxValue, outOfRange -> map()))
      assertEquals(eraCause(r, c5), auxRefused, s"${r.era}: auxiliary value and index")
      val index = refusal(
        LedgerDecodeError.TransactionIndex(ok("index")(Cbor.decode(outOfRange)).value, bodies.size)
      )
      assertEquals(flatCause(r, c5), index, s"${r.era}: the decoder's")
      // an auxiliary key `decodeInt` does not read: refused as such where its entry is read, even
      // after an entry of no index of the block, which is checked after the map; the decoder
      // refuses either as an index
      val textKey = text("a")
      val keyRefused = AlonzoBlockError.Decode(
        decodeFailure(
          LedgerDecodeError.Expected(
            DecodeField.AuxiliaryData,
            LedgerDecodeError.Shape.Integer,
            ok("text")(Cbor.decode(textKey)).value
          )
        )
      )
      val c6 = block(r, header, bodies, wits, map(outOfRange -> map(), textKey -> map()))
      assertEquals(eraCause(r, c6), keyRefused, s"${r.era}: an index, then a key")
      val c7 = block(r, header, bodies, wits, map(textKey -> badAuxValue))
      assertEquals(eraCause(r, c7), keyRefused, s"${r.era}: a key before its value")
      // an index out of range alone: refused as an index, after the map
      val c8 = block(r, header, bodies, wits, map(outOfRange -> map()))
      assertEquals(eraCause(r, c8), index, s"${r.era}: the index")
      // an index out of range and one witness set too many: the index's
      val c9 = block(r, header, bodies, wits :+ wits(0), map(outOfRange -> map()))
      assertEquals(eraCause(r, c9), index, s"${r.era}: index and count")
      assertEquals(flatCause(r, c9), count(bodies.size, wits.size + 1), s"${r.era}: the decoder's")
      // the counts alone: refused for them both ways
      val c10 = block(r, header, bodies, wits :+ wits(0), noAux)
      assertEquals(eraCause(r, c10), count(bodies.size, wits.size + 1), r.era.toString)
      assertEquals(flatCause(r, c10), count(bodies.size, wits.size + 1), r.era.toString)
      // the block's list of five items, its body missing its fee: the body's, the list's length
      // checked after the header and the body (`decodeRecordNamed "Block"`); the decoder checks
      // the length first
      val feeless = ok("body")(Cbor.decode(bodies(0))).value match
        case Value.Map(fields) =>
          ok("re-encode")(
            Cbor.encode(
              Value.Map(fields.filterNot((k, _) => k.value == Value.UInt(BigInt(2)))),
              Cbor.Limits.Unbounded
            )
          )
        case other => fail(s"${r.era}: a body that is no map: $other")
      val feeRefused = r.partCause(r.bodyOf(feeless))
      assertEquals(
        feeRefused,
        AlonzoBlockError.Era(
          EraTxError.Decode(
            LedgerDecodeError.MissingField(DecodeField.TransactionBody, DecodeField.Fee)
          )
        ),
        r.era.toString
      )
      val c11 = listed(r, header, arr(bodies.updated(0, feeless)*), arr(wits*), aux, uint(0))
      assertEquals(eraCause(r, c11), feeRefused, s"${r.era}: the body before the length")
      // the block decoder's own check: four asked, five read
      assertEquals(
        flatCause(r, c11),
        refusal(LedgerDecodeError.ArrayLength(DecodeField.Block, 4, 5)),
        s"${r.era}: the decoder's"
      )
      // five items whose four are read: `matchSize` of the declared five against the record's four
      val c12 = listed(r, header, arr(bodies*), arr(wits*), aux, uint(0))
      assertEquals(
        eraCause(r, c12),
        refusal(LedgerDecodeError.ArrayLength(DecodeField.Block, 5, 4)),
        s"${r.era}: the definite list's length"
      )
      // as an indefinite list: the item where the break is looked for ("Excess terms in array")
      val c12i = indefinite(r, header, arr(bodies*), arr(wits*), aux, uint(0))
      assertEquals(
        eraCause(r, c12i),
        refusal(LedgerDecodeError.IndefiniteLength(DecodeField.Block)),
        s"${r.era}: the indefinite list's length"
      )
      // three items, the header, bodies and witness sets read: the auxiliary map is looked for at
      // the end of the input after a definite list, and at the break of an indefinite one
      assertEquals(
        eraCause(r, listed(r, header, arr(bodies*), arr(wits*))),
        refusal(LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd)),
        s"${r.era}: no auxiliary data, definite"
      )
      assertEquals(
        eraCause(r, indefinite(r, header, arr(bodies*), arr(wits*))),
        refusal(
          LedgerDecodeError.Expected(
            DecodeField.AuxiliaryData,
            LedgerDecodeError.Shape.Map,
            Value.Simple(31)
          )
        ),
        s"${r.era}: no auxiliary data, indefinite"
      )
      // each refused as the reference's order finds it apart from the reader
      Vector(c1, c2, c3, c4, c5, c6, c7, c8, c9, c10, c11, c12, c12i).foreach(raw =>
        assertEquals(Some(eraCause(r, raw)), referenceOrder(r, raw), s"${r.era}: the order")
      )
      Vector(listed(r, header, arr(bodies*), arr(wits*))).foreach(raw =>
        assertEquals(Some(eraCause(r, raw)), referenceOrder(r, raw), s"${r.era}: the order")
      )
      assertEquals(
        eraCause(r, listed(r, header, arr(bodies*), arr(wits.updated(0, badWits)*))),
        witsRefused,
        s"${r.era}: a witness set refused, no auxiliary data"
      )
      // and the template itself is read
      assert(alike(r, s"${r.era} template", block(r, header, bodies, wits, aux)))
    }
  }

  test("a block of a later era is of another era to each reader, after its header") {
    import Cb.*
    val raw = Files
      .readString(Path.of("fixtures/eras/blocks.hex"))
      .linesIterator
      .map(_.trim.split("\\s+").last)
      .find(_.startsWith("8205"))
      .map(hex)
      .getOrElse(fail("no captured Alonzo block"))
    val parts = items(items(raw)(1).original)
    val wits = items(parts(2).original).map(_.original)
    // its header read, one witness set too many: the block decoder refuses the body
    val counted = arr(
      uint(5),
      arr(
        parts(0).original,
        parts(1).original,
        arr((wits :+ map())*),
        parts(3).original,
        parts(4).original
      )
    )
    assert(
      FlatBlock.decodeShelley(counted).left.exists {
        case ChainError.Decode(_, LedgerDecodeError.BodyWitnessCount(_, _)) => true
        case _                                                              => false
      },
      "the block decoder's"
    )
    readers.foreach { r =>
      Vector(raw, counted).foreach(b =>
        assertEquals(
          r.read(b, StateLayout.Node11_1).map(_ => ()),
          Left(AlonzoBlockError.OtherEra(Era.Alonzo)),
          r.era.toString
        )
      )
    }
  }
