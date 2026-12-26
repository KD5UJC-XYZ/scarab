// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.protocol.Era

/** Below decoder version 12 the reference reads a `RecD` record written as an empty indefinite list
  * `9f ff` with its fields after the break (`decodeCount (RecD cn) n`,
  * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:482`;
  * `decodeListLikeT`, `Decoding/Decoder.hs:690-708`, cardano-ledger f649f975), and every enclosing
  * decoder counts the record as one item ([[DetachedRecords]]).
  *
  * `fixtures/reference/recd-detached/cases.jsonl` holds each record a block or a transaction can
  * hold written so, era by era, with the verdict of the unchanged released decoders and, for an
  * accepted body, transaction or block body, the ids they hash from the bytes they read. Scarab
  * must give the same verdict and hash the same bytes. Evidence for #687.
  */
class DetachedRecordsReferenceSuite extends FunSuite:
  import DetachedRecordsReferenceSuite.*

  // the governance action ids of a node-to-client query are read by the node (`NtcQueryRecordsSuite`)
  private val rows: Vector[Row] = load.filter(_.kind != Kind.GovActionIds)

  /** What a row is read as: the reference's decoder of its `kind`. */
  private def scarab(row: Row): Either[Refused, Verdict] = row.kind match
    case Kind.Body =>
      EraDecodeRef
        .bodyId(row.raw, row.era)
        .bimap(Refused.Decode(_), id => Verdict(Some(id), None, Vector.empty))
    case Kind.Witnesses =>
      EraDecodeRef
        .witsRaw(row.raw, row.era)
        .bimap(Refused.Decode(_), _ => Verdict(None, None, Vector.empty))
    case Kind.Auxiliary =>
      AuxiliaryScripts
        .read(row.raw, row.era, DecoderVersion.of(row.era).value)(using
          ByteStrings.of(DecoderVersion.of(row.era))
        )
        .bimap(Refused.Decode(_), _ => Verdict(None, None, Vector.empty))
    case Kind.Transaction =>
      EraDecodeRef
        .fromEnvelope(row.raw, row.era)
        .bimap(Refused.Decode(_), tx => Verdict(Some(tx.id), None, Vector.empty))
    case Kind.GovActionIds => Left(Refused.NotLedger)
    case Kind.BlockBody =>
      Block
        .decodeShelley(block(row.era, row.raw))
        .leftMap(Refused.Chain(_))
        .flatMap {
          case b: Block.Shelley =>
            b.transactions
              .traverse(t => EraDecodeRef.fromBlock(t, row.era).leftMap(Refused.Decode(_)))
              .as(Verdict(None, Some(b.bodyHash), b.transactions.map(_.id)))
          case _ => Left(Refused.NotShelleyBased)
        }

  test("the corpus covers every era and kind, refused and accepted") {
    // Dijkstra has no corpus here: its transactions are not decoded yet (#54)
    assertEquals(rows.map(_.era).toSet, Era.values.toSet - Era.Byron - Era.Dijkstra)
    assertEquals(rows.map(_.kind).toSet, Kind.values.toSet - Kind.GovActionIds)
    assertEquals(rows.map(_.name).distinct.size, rows.size)
    for era <- rows.map(_.era).distinct do
      assert(rows.exists(r => r.era == era && r.accepted), s"no accepted $era case")
      assert(rows.exists(r => r.era == era && !r.accepted), s"no refused $era case")
  }

  test(
    "every accepted case with a detached record has one the walk finds and a tree that shows it"
  ) {
    // The ordinary decode cannot accept these unread: the first detached record is an empty
    // indefinite list in the tree of items, or the tree is refused.
    for row <- rows if row.accepted && !row.name.endsWith(" blockbody plain") do
      val shape = row.kind match
        case Kind.Body         => DetachedRecords.Shapes.body(row.era)
        case Kind.Witnesses    => DetachedRecords.Shapes.witnesses(row.era)
        case Kind.Auxiliary    => DetachedRecords.Shapes.auxiliaryData(row.era)
        case Kind.Transaction  => DetachedRecords.Shapes.transaction(row.era)
        case Kind.BlockBody    => DetachedRecords.Shapes.blockShape(block(row.era, row.raw))
        case Kind.GovActionIds => DetachedRecords.Shape.ListOf(DetachedRecords.Shapes.actionId)
      val raw = if row.kind == Kind.BlockBody then block(row.era, row.raw) else row.raw
      assert(
        DetachedRecords.detached(raw, shape).exists(!_.isEmpty),
        s"${row.name}: no record found"
      )
      assert(
        Cbor
          .decode(raw, Cbor.Limits(maxInputBytes = 2500000))
          .forall(_.decodeHasEmptyIndefiniteList),
        s"${row.name}: no empty indefinite list in the tree"
      )
  }

  test("a fetched block body the reference accepts is accepted as the check that decodes first") {
    val bodies = rows.filter(row => row.kind == Kind.BlockBody && row.accepted)
    assert(bodies.nonEmpty, "no accepted block body")
    for row <- bodies do
      val hash = row.bodyHash
        .toRight("no recorded body hash")
        .flatMap(Bytes.fromHex(_).leftMap(_.message))
        .fold(e => fail(s"${row.name}: $e"), identity)
      val raw = block(row.era, row.raw, hash)
      Block.decodeShelley(raw) match
        case Right(b: Block.Shelley) =>
          val announced = b.header
          assertEquals(announced.bodyHash, hash, row.name)
          assertEquals(
            BlockTransport.fetchedWith(announced, raw, None, BlockTransport.decodeEraTx),
            Right(b),
            row.name
          )
          assertEquals(BlockTransport.check(announced, raw), Right(b), row.name)
        case other => fail(s"${row.name}: expected a Shelley-based block, got $other")
  }

  for row <- rows do
    test(s"${row.name}") {
      scarab(row) match
        case Right(verdict) =>
          assert(row.accepted, s"the reference refuses this encoding: ${row.failure}")
          row.txid.foreach(id =>
            assertEquals(verdict.id.map(_.hex), Some(id), "the transaction id")
          )
          row.bodyHash.foreach(h =>
            assertEquals(verdict.bodyHash.map(_.hex), Some(h), "the body hash")
          )
          row.txids.foreach(ids => assertEquals(verdict.ids.map(_.hex), ids, "the transaction ids"))
        case Left(e) => assert(!row.accepted, s"the reference accepts this encoding: $e")
    }

object DetachedRecordsReferenceSuite:
  enum Kind(val wire: String):
    case Body extends Kind("body")
    case Witnesses extends Kind("witnesses")
    case Auxiliary extends Kind("auxiliary")
    case Transaction extends Kind("transaction")
    case BlockBody extends Kind("blockbody")

    /** The set of `GovActionId` of the node-to-client query `GetProposals`. */
    case GovActionIds extends Kind("govactionids")

  /** A line of the corpus. */
  final case class Row(
      name: String,
      era: Era,
      kind: Kind,
      raw: Bytes,
      accepted: Boolean,
      failure: Option[String],
      txid: Option[String],
      bodyHash: Option[String],
      txids: Option[Vector[String]],
      actions: Option[Vector[String]]
  )

  /** Why Scarab refused a row. */
  enum Refused:
    case Decode(cause: LedgerDecodeError)
    case Chain(cause: ChainError)
    case NotShelleyBased

    /** A kind that the node reads, not the ledger. */
    case NotLedger

  /** What Scarab read: a transaction id, a block body's hash and its transactions' ids. */
  final case class Verdict(id: Option[Bytes], bodyHash: Option[Bytes], ids: Vector[Bytes])

  private val eras: Map[String, Era] = Era.values.map(e => e.toString.toLowerCase -> e).toMap

  private given Decoder[Row] = Decoder.instance { c =>
    for
      name <- c.get[String]("name")
      era <- c.get[String]("era").flatMap(e => eras.get(e).toRight(failure(c, s"era $e")))
      kind <- c
        .get[String]("kind")
        .flatMap(k => Kind.values.find(_.wire == k).toRight(failure(c, s"kind $k")))
      raw <- c
        .get[String]("bytes")
        .flatMap(h => Bytes.fromHex(h).leftMap(e => failure(c, e.toString)))
      accepted <- c.get[Boolean]("accepted")
      fail <- c.get[Option[String]]("failure")
      txid <- c.get[Option[String]]("txid")
      bodyHash <- c.get[Option[String]]("bodyHash")
      txids <- c.get[Option[Vector[String]]]("txids")
      actions <- c.get[Option[Vector[String]]]("actions")
    yield Row(name, era, kind, raw, accepted, fail, txid, bodyHash, txids, actions)
  }

  private def failure(c: io.circe.HCursor, what: String) =
    io.circe.DecodingFailure(s"unknown $what", c.history)

  /** The lines of the corpus. */
  def load: Vector[Row] =
    val path = Path.of("fixtures/reference/recd-detached/cases.jsonl")
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(line => parser.decode[Row](line).fold(e => sys.error(s"$path: $e"), identity))

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => sys.error(e.toString), identity)
  private def head(major: Int, n: Int): String = f"${(major << 5) | n}%02x"
  private def bytes(size: Int, fill: String): String =
    val length =
      if size < 24 then head(2, size) else if size < 256 then f"58$size%02x" else f"59$size%04x"
    length + fill * size

  /** A block of `era` around `body`, the parts after its header: `[tag, [header, body...]]` with a
    * header of the era's shape (TPraos 15 fields before Babbage, Praos 10 from it) that
    * [[Header.fromRaw]] reads and `bodyHash` in its field; no rule runs on it.
    */
  def block(era: Era, body: Bytes, bodyHash: Bytes = Bytes(Vector.fill(32)(0x05.toByte))): Bytes =
    val vrf = "82" + bytes(64, "01") + bytes(80, "02")
    val common = "01" + "02" + "f6" + bytes(32, "03") + bytes(32, "04")
    val fields =
      if era.ordinal < Era.Babbage.ordinal then
        "8f" + common + vrf + vrf + "00" + "5820" + bodyHash.hex + bytes(32, "06") + "00" + "00" +
          bytes(64, "07") + "02" + "00"
      else
        "8a" + common + vrf + "00" + "5820" + bodyHash.hex +
          ("84" + bytes(32, "06") + "00" + "00" + bytes(64, "07")) + "82" + "09" + "00"
    val header = "82" + fields + bytes(448, "08")
    val parts = if era.ordinal >= Era.Alonzo.ordinal then "85" else "84"
    hex("82" + f"${era.blockTag}%02x" + parts + header + body.hex)
