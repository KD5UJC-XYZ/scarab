// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import java.nio.file.{Files, Path}
import scala.collection.immutable.SortedSet
import scala.jdk.CollectionConverters.*
import io.circe.{Json, parser}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  AuxiliaryScripts,
  ReferenceCorpus,
  Block,
  ByteStrings,
  DecoderVersion,
  DecodeField,
  LedgerDecodeError,
  Tx as FlatTx,
  TxBody as FlatTxBody,
  Unsigned,
  Witnesses as FlatWitnesses
}
import xyz.kd5ujc.scarab.ledger.ReferenceCorpus.{Corpus, Kind}
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraTxBodyRep,
  BlockBody,
  DecodedBlock,
  EraBlockBody,
  EraTx,
  EraTxError,
  EraTxWits,
  KeptUpdate,
  PParamsDecodeError,
  ProtVer,
  ShelleyBlockBody,
  TxCert,
  TxLevel,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit.WitsView
import xyz.kd5ujc.scarab.ledger.era.mary.{
  MaryTimelock,
  MaryTx,
  MaryTxAuxData,
  MaryTxBody,
  MaryTxOut,
  MaryTxWits
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Coin, EraTag, Mary}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Allegra's and Mary's era decoders against the flat decoder at each era, the path the node runs
  * for them, at every layout: on every Allegra and Mary transaction the repository holds (the era
  * walk, the chain-dependent capture, the recorded mainnet block and transaction, and the
  * reference's refusal corpora), the two accept and refuse alike, and an accepted value projects to
  * the flat one field by field.
  */
class AllegraMaryTxDifferentialSuite extends FunSuite:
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

  private def envelope(t: Block.Transaction): Bytes =
    Bytes(Vector(0x83.toByte)) ++ t.body ++ t.witnesses ++
      t.auxiliaryData.getOrElse(Bytes(Vector(0xf6.toByte)))

  // ---- the recorded transactions and blocks

  private val blockFiles: Vector[String] = Vector(
    "fixtures/eras/blocks.hex",
    "fixtures/chain-dep/blocks.hex",
    "fixtures/mainnet/mary-garbage-address-block.hex"
  )

  /** Every Shelley-based block of the block files, its source and the flat decoder's reading. */
  private lazy val blocks: Vector[(String, Bytes, Block.Shelley)] =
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
            case Right(b: Block.Shelley) => Some((at, raw, b))
            case _                       => None
        }
    }

  /** The transactions of the reference's refusal corpora of `era`, `[era, #6.24(bytes .cbor tx)]`.
    */
  private def refusalTxs(era: String): Vector[(String, Bytes)] =
    Vector(s"$era-families", s"$era-bootstrap-attributes").flatMap(d =>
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

  /** Every whole transaction of `era` the repository records, with its source. */
  private def wholeTxs(era: Era): Vector[(String, Bytes)] =
    val name = era match
      case Era.Allegra => "allegra"
      case _           => "mary"
    blocks
      .filter(_._3.era == era)
      .flatMap((at, _, b) => b.transactions.map(t => at.takeWhile(_ != ':') -> envelope(t))) ++
      refusalTxs(name) ++
      Option
        .when(era == Era.Mary)(
          "mary-pointer-tx" -> hex(
            Files.readString(Path.of("fixtures/mainnet/mary-pointer-tx-9a47e091.hex")).trim
          )
        )
        .toVector

  // ---- the comparisons

  private def check[A](field: String, era: A, flat: A): Vector[String] =
    if era == flat then Vector.empty else Vector(s"$field: era $era, flat $flat")

  /** Where the shared body projected onto the flat body's fields differs from it. */
  private def bodyDifferences[E <: EraTag, M](
      era: AllegraTxBodyRep[E, M],
      flat: FlatTxBody,
      outputs: Vector[xyz.kd5ujc.scarab.ledger.TxOut],
      certs: Vector[xyz.kd5ujc.scarab.ledger.Certificate],
      mint: Map[Bytes, Map[Bytes, BigInt]]
  ): Vector[String] =
    Vector(
      check("raw", era.raw, flat.raw),
      check("id", era.id, flat.id),
      check("inputs", era.inputs, SortedSet.from(flat.inputs)),
      check("outputs", outputs, flat.outputs),
      check("fee", era.fee, Coin(flat.fee)),
      check("validity end", era.vldt.invalidHereafter, flat.ttl),
      check("validity start", era.vldt.invalidBefore, flat.validityStart),
      check("certificates", certs, flat.certificates),
      check("withdrawals", Right(era.withdrawals), Convert.withdrawals(flat.withdrawals)),
      check("update bytes", era.update.map(_.stored), flat.update),
      check("auxiliary data hash", era.auxDataHash, flat.auxDataHash),
      check("mint", mint, flat.mint)
    ).flatten

  private def allegraDifferences(era: AllegraTxBody, flat: FlatTxBody): Vector[String] =
    val r = era.rep
    bodyDifferences(
      r,
      flat,
      r.outputs.map(AllegraTxOut.toStored),
      r.certs.map(c => BabbageTestKit.flatCertRep((c: TxCert[Allegra]).rep)),
      Map.empty
    ) ++ check(
      "update values",
      r.update.map(u => Right(u.update)),
      flat.update.map(KeptUpdate.fromStored[Allegra](_).map(_.update))
    )

  private def maryDifferences(era: MaryTxBody, flat: FlatTxBody): Vector[String] =
    val r = era.rep
    bodyDifferences(
      r,
      flat,
      r.outputs.map(MaryTxOut.toStored),
      r.certs.map(c => BabbageTestKit.flatCertRep((c: TxCert[Mary]).rep)),
      r.mint
    ) ++ check(
      "update values",
      r.update.map(u => Right(u.update)),
      flat.update.map(KeptUpdate.fromStored[Mary](_).map(_.update))
    )

  /** A body read both ways at every layout: both accept it and agree field by field, or both refuse
    * it.
    */
  private def sameBody(era: Era, raw: Bytes, what: String): Boolean =
    val flat = FlatTxBody.decode(raw, era)
    layouts.forall { l =>
      (era, flat) match
        case (Era.Allegra, Right(f)) =>
          val b = AllegraTxBody.decode(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
          assertEquals(allegraDifferences(b, f), Vector.empty, s"$what at $l")
          true
        case (_, Right(f)) =>
          val b = MaryTxBody.decode(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
          assertEquals(maryDifferences(b, f), Vector.empty, s"$what at $l")
          true
        case (Era.Allegra, Left(e)) =>
          assert(AllegraTxBody.decode(raw, l).isLeft, s"$what at $l: flat refuses with $e")
          false
        case (_, Left(e)) =>
          assert(MaryTxBody.decode(raw, l).isLeft, s"$what at $l: flat refuses with $e")
          false
    }

  test("every recorded Allegra and Mary body reads alike both ways, field by field") {
    val counts = Vector(Era.Allegra, Era.Mary).map { era =>
      val txs = wholeTxs(era)
      val accepted = txs.zipWithIndex.count { case ((source, raw), i) =>
        assert(FlatTx.fromEnvelope(raw, era).isRight, s"$source #$i")
        sameBody(era, items(raw)(0).original, s"$era $source #$i")
      }
      (era, txs.groupMapReduce(_._1)(_ => 1)(_ + _), accepted)
    }
    assertEquals(
      counts,
      Vector(
        (
          Era.Allegra,
          Map(
            "fixtures/eras/blocks.hex" -> 1,
            "fixtures/chain-dep/blocks.hex" -> 1,
            "allegra-families" -> 7,
            "allegra-bootstrap-attributes" -> 1
          ),
          10
        ),
        (
          Era.Mary,
          Map(
            "fixtures/eras/blocks.hex" -> 1,
            "fixtures/chain-dep/blocks.hex" -> 1,
            "fixtures/mainnet/mary-garbage-address-block.hex" -> 6,
            "mary-families" -> 7,
            "mary-bootstrap-attributes" -> 1,
            "mary-pointer-tx" -> 1
          ),
          17
        )
      )
    )
  }

  /** A body of the given entries, keys and values written as CBOR. */
  private def body(entries: (Int, Bytes)*): Bytes =
    val head = Bytes(Vector((0xa0 + entries.size).toByte))
    entries.foldLeft(head)((acc, kv) => acc ++ Bytes(Vector(kv._1.toByte)) ++ kv._2)

  // a minimal body: one input, no outputs, a fee of 0
  private val input = hex(
    "818258200000000000000000000000000000000000000000000000000000000000000000" + "00"
  )
  private val minimal: Vector[(Int, Bytes)] =
    Vector(0 -> input, 1 -> hex("80"), 2 -> hex("00"))

  test("key 9 is null at Allegra and a signed multi-asset at Mary, as the flat decoder reads it") {
    val nul = hex("f6")
    val policy = "581c" + "11" * 28
    val burn = hex(s"a1${policy}a14141" + "20") // one asset burnt: -1
    val zero = hex(s"a1${policy}a14141" + "00")
    assert(sameBody(Era.Allegra, body((minimal :+ (9 -> nul))*), "Allegra null mint"))
    assert(!sameBody(Era.Allegra, body((minimal :+ (9 -> burn))*), "Allegra mint"))
    assert(sameBody(Era.Mary, body((minimal :+ (9 -> burn))*), "Mary burn"))
    assert(sameBody(Era.Mary, body((minimal :+ (9 -> zero))*), "Mary zero quantity"))
    assert(!sameBody(Era.Mary, body((minimal :+ (9 -> nul))*), "Mary null mint"))
    assertEquals(
      MaryTxBody.decode(body((minimal :+ (9 -> burn))*), StateLayout.Node11_1).map(_.rep.mint),
      Right(Map(hex("11" * 28) -> Map(hex("41") -> BigInt(-1))))
    )
    assertEquals(
      AllegraTxBody.decode(body((minimal :+ (9 -> hex("a0")))*), StateLayout.Node11_1),
      Left(
        EraTxError.Decode(
          LedgerDecodeError.Expected(
            DecodeField.Mint,
            LedgerDecodeError.Shape.Null,
            Cbor.decode(hex("a0")).fold(e => fail(e.toString), _.value)
          )
        )
      )
    )
  }

  test(
    "the validity interval is keys 8 and 3, both optional, and the time to live is not required"
  ) {
    Vector(Era.Allegra, Era.Mary).foreach { era =>
      assert(sameBody(era, body(minimal*), s"$era no interval"))
      assert(sameBody(era, body((minimal ++ Vector(3 -> hex("1864"), 8 -> hex("0a")))*), s"$era"))
      assert(!sameBody(era, body(minimal.take(2)*), s"$era no fee"))
      assert(!sameBody(era, body((minimal :+ (10 -> hex("00")))*), s"$era key 10"))
    }
    assertEquals(
      AllegraTxBody
        .decode(body((minimal ++ Vector(3 -> hex("1864"), 8 -> hex("0a")))*), StateLayout.Node11_1)
        .map(_.rep.vldt),
      Right(xyz.kd5ujc.scarab.ledger.era.ValidityInterval(Some(BigInt(10)), Some(BigInt(100))))
    )
  }

  /** Auxiliary data read both ways: the era's decoder accepts what the flat reader accepts, with
    * the scripts' bytes in order, and refuses what it refuses.
    */
  private def sameAux(era: Era, raw: Bytes, what: String): Boolean =
    val version = DecoderVersion.of(era)
    val flat = AuxiliaryScripts.read(raw, era, version.value)(using ByteStrings.of(version))
    val read = era match
      case Era.Allegra =>
        AllegraTxAuxData.decode(raw).map(a => (a.rep.raw, a.rep.nativeScripts.map(_.rep.raw)))
      case _ => MaryTxAuxData.decode(raw).map(a => (a.rep.raw, a.rep.nativeScripts.map(_.rep.raw)))
    assertEquals(read.isRight, flat.isRight, s"$what: era $read, flat $flat")
    read.foreach((r, _) => assertEquals(r, raw, what))
    // the scripts in the order written, each with its bytes, where the plain parse exposes them
    val written = Cbor.decode(raw).toOption.map(_.value).map {
      case Value.Arr(xs) =>
        xs.lift(1).map(_.value) match
          case Some(Value.Arr(ss)) => ss.map(_.original)
          case _                   => Vector.empty
      case _ => Vector.empty
    }
    for (_, scripts) <- read; w <- written do assertEquals(scripts, w, s"$what: scripts")
    read.isRight

  test("no recorded Allegra or Mary transaction holds auxiliary data") {
    val counts = Vector(Era.Allegra, Era.Mary).map { era =>
      val aux = wholeTxs(era).flatMap((_, raw) =>
        Option.when(items(raw)(2).value != Value.Null)(items(raw)(2).original)
      )
      (era, aux.size, aux.count(sameAux(era, _, s"$era")))
    }
    // the recorded transactions hold no auxiliary data: the crafted ones below are the coverage
    assertEquals(counts, Vector((Era.Allegra, 0, 0), (Era.Mary, 0, 0)))
  }

  test("crafted auxiliary data, in the map and the array forms, are read alike both ways") {
    val sig = "8200581c" + "22" * 28
    val before = "820401"
    // a text of 64 bytes, at the bound, and one of 65, past it, from version 3
    // (`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:156`, cardano-ledger f649f975)
    val atBound = "7840" + "61" * 64
    val long = "7841" + "61" * 65
    Vector(Era.Allegra, Era.Mary).foreach { era =>
      def ok(h: String) = assert(sameAux(era, hex(h), s"$era $h"))
      def no(h: String) = assert(!sameAux(era, hex(h), s"$era $h"))
      ok("a0")
      ok("a10163616263")
      ok("82a080")
      ok(s"82a10102 82$sig$before".replace(" ", ""))
      ok(s"82a1010282${sig}${before}")
      no("83a08080")
      no("9fa080ff")
      no("80")
      ok(s"a101$atBound")
      no(s"a101$long")
      no("8280a0")
      no("01")
    }
    assertEquals(
      AllegraTxAuxData.decode(hex(s"82a1010282$sig$before")).map(_.rep.nativeScripts.size),
      Right(2)
    )
    assertEquals(MaryTxAuxData.decode(hex("a10102")).map(_.rep.metadata.size), Right(1))
  }

  private def allegraWits(era: AllegraTxWits): WitsView =
    val s = AllegraTimelock.instance
    WitsView(
      Some(era.raw),
      era.vkeys,
      era.bootstrap,
      era.scripts.toVector.map((h, x) =>
        (h, Some(s.originalBytes(x)), s.getNativeScript(x).map(_.rep.script))
      ),
      era.scriptArrival,
      None,
      Map.empty,
      None,
      Vector.empty
    )

  private def maryWits(era: MaryTxWits): WitsView =
    val s = MaryTimelock.instance
    WitsView(
      Some(era.raw),
      era.vkeys,
      era.bootstrap,
      era.scripts.toVector.map((h, x) =>
        (h, Some(s.originalBytes(x)), s.getNativeScript(x).map(_.rep.script))
      ),
      era.scriptArrival,
      None,
      Map.empty,
      None,
      Vector.empty
    )

  /** A whole transaction read both ways at every layout: its body is the body's decoder's, its
    * witness set projects to the flat witnesses, its fee size is the flat transaction's, and a
    * block's transaction read from its parts is the one read whole.
    */
  private def sameTx(era: Era, raw: Bytes, parts: Option[Block.Transaction], what: String): Unit =
    val flat = FlatTx.fromEnvelope(raw, era).fold(e => fail(s"$what: $e"), identity)
    // the body's own bytes, where the transaction parses with no detached record
    val xs = Cbor.decode(raw).toOption.map(_.value).collect { case Value.Arr(xs) => xs }
    layouts.foreach { l =>
      era match
        case Era.Allegra =>
          val tx = AllegraTx.fromEnvelope(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
          // the whole transaction's body against the flat one, its id among its fields, whether or
          // not the plain parse exposes the parts
          assertEquals(allegraDifferences(tx.body, flat.body), Vector.empty, what)
          assertEquals(tx.body.rep.id, flat.body.id, what)
          xs.foreach(x =>
            assertEquals(AllegraTxBody.decode(x(0).original, l), Right(tx.body), what)
          )
          assertEquals(
            BabbageTestKit.witsViewDifferences(
              allegraWits(tx.wits),
              BabbageTestKit.flatWitsView(flat.witnesses)
            ),
            Vector.empty,
            what
          )
          assertEquals(tx.sizeTxForFeeCalculation, flat.size, what)
          assertEquals(tx.auxData.map(_.rep.raw), flat.auxiliary, what)
          parts.foreach(t => assertEquals(AllegraTx.decode(t, l), Right(tx), what))
        case _ =>
          val tx = MaryTx.fromEnvelope(raw, l).fold(e => fail(s"$what at $l: $e"), identity)
          assertEquals(maryDifferences(tx.body, flat.body), Vector.empty, what)
          assertEquals(tx.body.rep.id, flat.body.id, what)
          xs.foreach(x => assertEquals(MaryTxBody.decode(x(0).original, l), Right(tx.body), what))
          assertEquals(
            BabbageTestKit.witsViewDifferences(
              maryWits(tx.wits),
              BabbageTestKit.flatWitsView(flat.witnesses)
            ),
            Vector.empty,
            what
          )
          assertEquals(tx.sizeTxForFeeCalculation, flat.size, what)
          assertEquals(tx.auxData.map(_.rep.raw), flat.auxiliary, what)
          parts.foreach(t => assertEquals(MaryTx.decode(t, l), Right(tx), what))
    }

  test("every recorded Allegra and Mary transaction reads alike both ways, whole and in parts") {
    Vector(Era.Allegra, Era.Mary).foreach { era =>
      blocks
        .filter(_._3.era == era)
        .flatMap((at, _, b) => b.transactions.map(at -> _))
        .zipWithIndex
        .foreach { case ((at, t), i) => sameTx(era, envelope(t), Some(t), s"$era $at #$i") }
      wholeTxs(era).zipWithIndex.foreach { case ((at, raw), i) =>
        sameTx(era, raw, None, s"$era $at #$i")
      }
    }
  }

  test("crafted witness sets with time-lock scripts are read alike both ways") {
    val sig = "8200581c" + "22" * 28
    val scripts = Vector(
      sig,
      "820401",
      "82051864",
      s"8201 81$sig".replace(" ", ""),
      s"830301 81$sig".replace(" ", "")
    )
    Vector(Era.Allegra, Era.Mary).foreach { era =>
      // each witness set with whether the reference's reader accepts it
      Vector(
        "a0" -> true,
        s"a101 85${scripts.mkString}".replace(" ", "") -> true,
        s"a101 82${sig}${sig}".replace(" ", "") -> true,
        "a10180" -> true,
        "a10380" -> false,
        "a101a0" -> false,
        s"a10181 8206 00".replace(" ", "") -> false
      ).foreach { (h, valid) =>
        val raw = hex(h)
        val flat = FlatWitnesses.decode(raw, era)
        val read = era match
          case Era.Allegra => AllegraTxWits.decode(raw).map(allegraWits)
          case _           => MaryTxWits.decode(raw).map(maryWits)
        assertEquals(read.isRight, valid, s"$era $h: $read")
        (read, flat) match
          case (Right(w), Right(f)) =>
            assertEquals(
              BabbageTestKit.witsViewDifferences(w, BabbageTestKit.flatWitsView(f)),
              Vector.empty,
              s"$era $h"
            )
            if h.startsWith("a10185") then assertEquals(w.scripts.size, 5, s"$era $h")
          case (Left(_), Left(_)) => ()
          case other              => fail(s"$era $h: $other")
      }
    }
  }

  /** Every block body of `era` read as the reference reads it (`read`): its hash and size the flat
    * decoder's and the header's, and each transaction's id, fee size and witnesses' key hashes the
    * flat transaction's. The number of blocks and of transactions read.
    */
  private def sameBlockBodies[E <: EraTag](
      era: Era,
      bb: EraBlockBody[E],
      read: (DecodedBlock, StateLayout) => Either[EraTxError, BlockBody[E]]
  )(using w: EraTxWits[E]): (Int, Int) =
    val t: EraTx[E] = bb.txOf
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    val counts = blocks.filter(_._3.era == era).map { (at, raw, flat) =>
      val decoded = DecodedBlock.decode(raw) match
        case Right(Right(d)) => d
        case other           => fail(s"$at: $other")
      layouts.foreach { l =>
        val body = read(decoded, l).fold(e => fail(s"$at at $l: $e"), identity)
        val txs = bb.txSeqBlockBody(body)
        assertEquals(bb.hashBlockBody(body).bytes, flat.bodyHash, at)
        assertEquals(bb.hashBlockBody(body).bytes, flat.header.bodyHash, at)
        assertEquals(
          bb.blockBodySize(
            ProtVer(
              Version.lit(3),
              Unsigned.from[Unsigned.Width.W32](0).getOrElse(fail("minor 0"))
            ),
            body
          ),
          flat.bodySize,
          at
        )
        assertEquals(txs.size, flat.transactions.size, at)
        txs.zip(flat.transactions).foreach { (tx, ft) =>
          assertEquals(t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx)), ft.id, at)
          assertEquals(
            t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx)),
            Blake2b.hash256.hash(ft.body),
            at
          )
          assertEquals(t.sizeTxF[TxLevel.Top](tx), ft.size, at)
          val flatWits =
            FlatWitnesses.decode(ft.witnesses, era).fold(e => fail(e.toString), identity)
          assertEquals(
            EraTxWits.keyHashWitnessesTxWits[E](t.wits[TxLevel.Top](tx)),
            flatWits.vkeys.map((vk, _) => Blake2b.hash224.hash(vk)).toSet ++
              flatWits.bootstrap.map(_.addressRoot),
            at
          )
        }
      }
      flat.transactions.size
    }
    (counts.size, counts.sum)

  test(
    "every recorded Allegra and Mary block body is read with the flat path's ids, sizes and key hashes"
  ) {
    assertEquals(
      sameBlockBodies[Allegra](Era.Allegra, EraBlockBody.allegra, ShelleyBlockBody.allegraOf),
      (200, 2)
    )
    assertEquals(
      sameBlockBodies[Mary](Era.Mary, EraBlockBody.mary, ShelleyBlockBody.maryOf),
      (195, 8)
    )
  }

  // ---- the decoder corpora

  /** What a part of a transaction is read as. */
  private enum Part derives CanEqual:
    case Body, Witnesses, Transaction, Auxiliary

  /** A row of a corpus at Allegra or Mary: what it is read as, its bytes and the reference's
    * verdict.
    */
  private final case class Row(
      era: Era,
      corpus: String,
      name: String,
      part: Part,
      raw: Bytes,
      accepted: Boolean,
      txid: Option[Bytes]
  )

  private def typedRows(era: Era): Vector[Row] =
    Corpus.values.toVector.flatMap(c =>
      ReferenceCorpus
        .load(c)
        .fold(e => fail(s"${c.directory}: $e"), identity)
        .filter(_.era == era)
        .map(r =>
          val part = r.kind match
            case Kind.Body        => Part.Body
            case Kind.Witnesses   => Part.Witnesses
            case Kind.Transaction => Part.Transaction
          Row(era, c.directory, r.name, part, r.raw, r.accepted, None)
        )
    )

  // the corpora the typed loader does not read, each a `cases.jsonl` of rows with a verdict
  private val untyped: Vector[String] = Vector(
    "fixtures/reference/recd-detached/cases.jsonl",
    "fixtures/reference/tx-envelope/cases.jsonl",
    "fixtures/reference/bootstrap-duplicates/cases.jsonl",
    "fixtures/reference/bootstrap-chain-codes/cases.jsonl",
    "fixtures/reference/era-decoders/cases.jsonl",
    "fixtures/reference/address-headers/cases.jsonl"
  )

  private def untypedRows(era: Era): Vector[Row] =
    val (name, version) = era match
      case Era.Allegra => ("allegra", 3)
      case _           => ("mary", 4)
    untyped.flatMap(c =>
      lines(c)
        .filter(j => j.hcursor.get[String]("era").toOption.contains(name))
        // a row recorded at another decoder version is not the era's to read
        .filter(j => j.hcursor.get[Int]("version").toOption.forall(_ == version))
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
                era,
                c,
                str(j, "name"),
                part,
                hex(str(j, "bytes")),
                j.hcursor.get[Boolean]("accepted").fold(e => fail(e.message), identity),
                j.hcursor.get[String]("txid").toOption.map(hex)
              )
            )
        )
    )

  private def cause(e: EraTxError): Option[LedgerDecodeError] = e match
    case EraTxError.Decode(c) => Some(c)
    case _                    => None

  /** The refusal of each way, or none; an accepted row is compared as the recorded ones are. */
  private def refusals(row: Row): (Option[LedgerDecodeError], Vector[Option[LedgerDecodeError]]) =
    val era = row.era
    val version = DecoderVersion.of(era)
    def mine[A](r: Either[EraTxError, A]): Option[LedgerDecodeError] =
      r.left.toOption.map(e =>
        cause(e).getOrElse(fail(s"${row.name}: not a decoder's refusal: $e"))
      )
    row.part match
      case Part.Body =>
        val flat = FlatTxBody.decode(row.raw, era)
        if flat.isRight then sameBody(era, row.raw, row.name)
        val read = layouts.map(l =>
          era match
            case Era.Allegra =>
              val b = AllegraTxBody.decode(row.raw, l)
              row.txid.foreach(id => b.foreach(x => assertEquals(x.rep.id, id, row.name)))
              mine(b)
            case _ =>
              val b = MaryTxBody.decode(row.raw, l)
              row.txid.foreach(id => b.foreach(x => assertEquals(x.rep.id, id, row.name)))
              mine(b)
        )
        (flat.left.toOption, read)
      case Part.Witnesses =>
        val flat = FlatWitnesses.decode(row.raw, era)
        val read = era match
          case Era.Allegra => AllegraTxWits.decode(row.raw).map(allegraWits)
          case _           => MaryTxWits.decode(row.raw).map(maryWits)
        for f <- flat; w <- read do
          assertEquals(
            BabbageTestKit.witsViewDifferences(w, BabbageTestKit.flatWitsView(f)),
            Vector.empty,
            row.name
          )
        (flat.left.toOption, Vector(mine(read)))
      case Part.Transaction =>
        val flat = FlatTx.fromEnvelope(row.raw, era)
        if flat.isRight then sameTx(era, row.raw, None, row.name)
        val read = layouts.map(l =>
          era match
            case Era.Allegra =>
              val t = AllegraTx.fromEnvelope(row.raw, l)
              row.txid.foreach(id => t.foreach(x => assertEquals(x.body.rep.id, id, row.name)))
              mine(t)
            case _ =>
              val t = MaryTx.fromEnvelope(row.raw, l)
              row.txid.foreach(id => t.foreach(x => assertEquals(x.body.rep.id, id, row.name)))
              mine(t)
        )
        (flat.left.toOption, read)
      case Part.Auxiliary =>
        val flat = AuxiliaryScripts.read(row.raw, era, version.value)(using ByteStrings.of(version))
        val read = era match
          case Era.Allegra => mine(AllegraTxAuxData.decode(row.raw))
          case _           => mine(MaryTxAuxData.decode(row.raw))
        (flat.left.toOption, Vector(read))

  test("every Allegra and Mary row of the reference's decoder corpora is read alike both ways") {
    val rows = Vector(Era.Allegra, Era.Mary).flatMap(e => typedRows(e) ++ untypedRows(e))
    val results = rows.map(r => r -> refusals(r))
    results.foreach { case (r, (flat, era)) =>
      val what = s"${r.era} ${r.corpus}: ${r.name}"
      assert(era.forall(_ == era.head), s"$what: $era")
      assertEquals(era.head.isEmpty, flat.isEmpty, s"$what: flat $flat, era ${era.head}")
      assertEquals(flat.isEmpty, r.accepted, s"$what: flat $flat")
    }
    // the refusals that differ from the flat decoder's: as at Shelley, an update proposal's value
    // is read by the typed update's decoder, which names the site of a refused value as the
    // update's where the flat decoder names the parameter, and refuses a parameter written twice
    // with the reference's key where the flat decoder's refusal names none; the reference names
    // neither site, and the refusal's case is the same. No other refusal differs.
    val differ = results.collect {
      case (r, (Some(f), era)) if era.head != Some(f) => (r.era, r.name, f, era.head)
    }
    val (keys, sites) = differ.partition((_, name, _, _) => name.contains(" update: repeated key"))
    assert(sites.forall((_, name, _, _) => name.contains(" update value: ")), sites.toString)
    sites.foreach((era, name, f, mine) => assertEquals(mine, Some(atUpdate(f)), s"$era $name"))
    assertEquals(sites.groupMapReduce(_._1)(_ => 1)(_ + _), Map(Era.Allegra -> 37, Era.Mary -> 37))
    assertEquals[Set[(Era, String, Option[LedgerDecodeError])], Set[
      (Era, String, Option[LedgerDecodeError])
    ]](
      keys.map((era, name, _, mine) => (era, name.dropWhile(_ != ':'), mine)).toSet,
      Set(Era.Allegra, Era.Mary).flatMap(e =>
        Set(
          (e, ": repeated key, same value", 0),
          (e, ": repeated key, other value, written wide", 16)
        ).map((e, n, k) =>
          (
            e,
            n,
            Option[LedgerDecodeError](
              LedgerDecodeError.PParamsCodec(
                PParamsDecodeError.DuplicateKey(DecodeField.ParameterUpdate, k)
              )
            )
          )
        )
      )
    )
    // the rows whose reference transaction id was compared, all accepted
    assert(rows.filter(_.txid.isDefined).forall(_.accepted), "a refused row with a txid")
    assertEquals(rows.count(_.txid.isDefined), 20)
    // the rows read, by era, part and verdict
    assertEquals(
      rows.groupMapReduce(r => (r.era, r.part, r.accepted))(_ => 1)(_ + _),
      Map(
        (Era.Allegra, Part.Body, true) -> 100,
        (Era.Allegra, Part.Body, false) -> 141,
        (Era.Allegra, Part.Witnesses, true) -> 28,
        (Era.Allegra, Part.Witnesses, false) -> 13,
        (Era.Allegra, Part.Transaction, true) -> 43,
        (Era.Allegra, Part.Transaction, false) -> 8,
        (Era.Allegra, Part.Auxiliary, true) -> 2,
        (Era.Allegra, Part.Auxiliary, false) -> 1,
        (Era.Mary, Part.Body, true) -> 111,
        (Era.Mary, Part.Body, false) -> 151,
        (Era.Mary, Part.Witnesses, true) -> 24,
        (Era.Mary, Part.Witnesses, false) -> 13,
        (Era.Mary, Part.Transaction, true) -> 43,
        (Era.Mary, Part.Transaction, false) -> 8,
        (Era.Mary, Part.Auxiliary, true) -> 2,
        (Era.Mary, Part.Auxiliary, false) -> 1
      )
    )
  }

  /** The flat refusal `e` with its site the update's, as the typed update's decoder names it. */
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

  // ---- whole transactions with auxiliary data

  test("a crafted transaction with auxiliary data of either form is read alike both ways") {
    val sig = "8200581c" + "22" * 28
    Vector(Era.Allegra, Era.Mary).foreach { era =>
      val (_, raw) = wholeTxs(era).headOption.getOrElse(fail(s"no recorded $era transaction"))
      val xs = items(raw)
      Vector("a10102", s"82a1010282${sig}820401", "82a080").foreach { aux =>
        val whole = Bytes(Vector(0x83.toByte)) ++ xs(0).original ++ xs(1).original ++ hex(aux)
        sameTx(era, whole, None, s"$era with $aux")
      }
    }
  }

  // ---- the reference's recorded block bodies

  /** The reference's recorded Allegra and Mary block bodies (the `blockbody` rows of
    * `recd-detached` and `bootstrap-chain-codes`, each its three segments), put after a recorded
    * header of the era as a block the block decoder reads: the era's body reads them, with the flat
    * decoder's hash and transaction ids, and, where the row records them, the reference's.
    */
  test(
    "the reference's recorded Allegra and Mary block bodies are read with the reference's hashes"
  ) {
    val counts = Vector(Era.Allegra, Era.Mary).map { era =>
      val (name, tag) = era match
        case Era.Allegra => ("allegra", 0x03)
        case _           => ("mary", 0x04)
      val (_, raw, _) = blocks.find(_._3.era == era).getOrElse(fail(s"no recorded $era block"))
      val header = items(items(raw)(1).original)(0).original
      val rows = Vector(
        "fixtures/reference/recd-detached/cases.jsonl",
        "fixtures/reference/bootstrap-chain-codes/cases.jsonl",
        "fixtures/reference/era-decoders/cases.jsonl"
      ).flatMap(f =>
        lines(f)
          .filter(j => j.hcursor.get[String]("era").toOption.contains(name))
          .filter(j => j.hcursor.get[String]("kind").toOption.contains("blockbody"))
      )
      rows.foreach { j =>
        val what = s"$era ${str(j, "name")}"
        assert(j.hcursor.get[Boolean]("accepted").toOption.forall(identity), what)
        val block = Bytes(Vector(0x82, tag, 0x84).map(_.toByte)) ++ header ++ hex(str(j, "bytes"))
        val flat = Block.decodeShelley(block) match
          case Right(b: Block.Shelley) => b
          case other                   => fail(s"$what: $other")
        val decoded = DecodedBlock.decode(block) match
          case Right(Right(d)) => d
          case other           => fail(s"$what: $other")
        layouts.foreach { l =>
          val (hash, ids, aux) = era match
            case Era.Allegra =>
              val t = EraTx.allegra
              given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
              val body =
                ShelleyBlockBody.allegraOf(decoded, l).fold(e => fail(s"$what: $e"), identity)
              (
                body.hash.bytes,
                body.txs.map(tx => t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx))),
                body.txs.map(_.auxData.map(_.rep.raw))
              )
            case _ =>
              val t = EraTx.mary
              given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
              val body = ShelleyBlockBody.maryOf(decoded, l).fold(e => fail(s"$what: $e"), identity)
              (
                body.hash.bytes,
                body.txs.map(tx => t.bodyOf.id[TxLevel.Top](t.body[TxLevel.Top](tx))),
                body.txs.map(_.auxData.map(_.rep.raw))
              )
          assertEquals(hash, flat.bodyHash, what)
          assertEquals(ids, flat.transactions.map(_.id), what)
          // each transaction's auxiliary data, by its index, the flat block's
          assertEquals(aux, flat.transactions.map(_.auxiliaryData), what)
          j.hcursor.get[String]("bodyHash").toOption.foreach(h => assertEquals(hash, hex(h), what))
          j.hcursor
            .get[Vector[String]]("txids")
            .toOption
            .foreach(xs => assertEquals(ids, xs.map(hex), what))
        }
      }
      era -> rows.size
    }
    assertEquals(counts, Vector(Era.Allegra -> 10, Era.Mary -> 13))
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

  /** A witness set read both ways: alike, and an accepted one compared whole. Whether accepted. */
  private def sameWitsVerdict(era: Era, raw: Bytes): Boolean =
    val flat = FlatWitnesses.decode(raw, era)
    val read = era match
      case Era.Allegra => AllegraTxWits.decode(raw).map(allegraWits)
      case _           => MaryTxWits.decode(raw).map(maryWits)
    (read, flat) match
      case (Right(w), Right(f)) =>
        assertEquals(
          BabbageTestKit.witsViewDifferences(w, BabbageTestKit.flatWitsView(f)),
          Vector.empty,
          raw.hex
        )
        true
      case (Left(e), Left(_)) =>
        assert(cause(e).isDefined, s"${raw.hex}: $e")
        false
      case other => fail(s"${raw.hex}: $other")

  /** A whole transaction read both ways at every layout: alike, and an accepted one compared whole.
    * Whether accepted.
    */
  private def sameTxVerdict(era: Era, raw: Bytes): Boolean =
    if FlatTx.fromEnvelope(raw, era).isRight then
      sameTx(era, raw, None, raw.hex)
      true
    else
      layouts.foreach { l =>
        val read = era match
          case Era.Allegra => AllegraTx.fromEnvelope(raw, l).map(_ => ())
          case _           => MaryTx.fromEnvelope(raw, l).map(_ => ())
        read match
          case Left(e)  => assert(cause(e).isDefined, s"${raw.hex}: $e")
          case Right(_) => fail(s"${raw.hex} at $l: the flat decoder refuses it")
      }
      false

  test(
    "mutants of every distinct Allegra and Mary body, witness set and transaction are judged alike"
  ) {
    val outcomes = Vector(Era.Allegra, Era.Mary).map { era =>
      val txs = wholeTxs(era).map(_._2).distinct
      val parts = txs.map(items)
      val bodies = parts.map(_(0).original).distinct
      val wits = parts.map(_(1).original).distinct
      val b = bodies.flatMap(mutants).map(sameBody(era, _, s"$era body mutant"))
      val w = wits.flatMap(mutants).map(sameWitsVerdict(era, _))
      val t = txs.flatMap(mutants).map(sameTxVerdict(era, _))
      (
        era,
        (bodies.size, wits.size, txs.size),
        Vector(b, w, t).map(o => (o.size, o.count(identity)))
      )
    }
    // the distinct parts, the mutants of each, and those both ways accept
    assertEquals(
      outcomes,
      Vector(
        (
          Era.Allegra,
          (10, 10, 10),
          Vector((3464, 709), (3484, 810), (2776, 595))
        ),
        (Era.Mary, (17, 17, 17), Vector((5532, 1175), (6148, 1427), (4800, 1043)))
      )
    )
  }

  // ---- the historical auxiliary corpus

  /** The reference's verdicts on Allegra's and Mary's auxiliary data at their protocol versions, 3
    * and 4 (`fixtures/reference/auxiliary-historical`): each auxiliary value read by the era's
    * reader is accepted exactly when the reference decoded it, with the reference's hash of its
    * original bytes; each whole transaction is read exactly when the reference decoded it, and its
    * body's hash and auxiliary data give the failures the reference's `validateMetadata`
    * (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:427-443`, cardano-ledger
    * f649f975) gave: a missing hash, missing data, or a hash that is not the data's.
    */
  test("the historical auxiliary corpus is read by the era readers as the reference read it") {
    val rows = json("fixtures/reference/auxiliary-historical/auxiliary.json").asArray
      .getOrElse(fail("auxiliary: not an array"))
      .filter(j => j.hcursor.get[String]("era").toOption.exists(e => e == "Allegra" || e == "Mary"))
    def oracle(j: Json) = j.hcursor.downField("oracle")
    val outcomes = rows.map { j =>
      val name = str(j, "name")
      val era = if str(j, "era") == "Allegra" then Era.Allegra else Era.Mary
      val bytes = hex(str(j, "cbor"))
      val decoded =
        oracle(j).get[Boolean]("decoded").fold(e => fail(s"$name: ${e.message}"), identity)
      val mode = str(j, "mode")
      if mode == "aux" then
        val raw = era match
          case Era.Allegra => AllegraTxAuxData.decode(bytes).map(_.rep.raw)
          case _           => MaryTxAuxData.decode(bytes).map(_.rep.raw)
        assertEquals(raw.isRight, decoded, s"$name: $raw")
        raw.foreach { r =>
          assertEquals(r, bytes, name)
          assertEquals(
            Blake2b.hash256.hash(r),
            hex(oracle(j).get[String]("auxHash").fold(e => fail(s"$name: ${e.message}"), identity)),
            name
          )
        }
      else
        layouts.foreach { l =>
          // the body's hash and the auxiliary data's own, where the transaction is read
          val read: Either[EraTxError, (Option[Bytes], Option[Bytes])] = era match
            case Era.Allegra =>
              AllegraTx
                .fromEnvelope(bytes, l)
                .map(t =>
                  (t.body.rep.auxDataHash, t.auxData.map(a => Blake2b.hash256.hash(a.rep.raw)))
                )
            case _ =>
              MaryTx
                .fromEnvelope(bytes, l)
                .map(t =>
                  (t.body.rep.auxDataHash, t.auxData.map(a => Blake2b.hash256.hash(a.rep.raw)))
                )
          assertEquals(read.isRight, decoded, s"$name at $l: $read")
          read.foreach { (hash, aux) =>
            val failures = (hash, aux) match
              case (None, None)                 => Vector.empty
              case (Some(_), None)              => Vector("MissingTxMetadata")
              case (None, Some(_))              => Vector("MissingTxBodyMetadataHash")
              case (Some(h), Some(a)) if h == a => Vector.empty
              case (Some(_), Some(_))           => Vector("ConflictingMetadataHash")
            assertEquals(
              failures,
              oracle(j)
                .get[Vector[String]]("failures")
                .fold(e => fail(s"$name: ${e.message}"), identity),
              name
            )
          }
        }
      (era, mode, decoded)
    }
    assertEquals(
      outcomes.groupMapReduce(identity)(_ => 1)(_ + _),
      Map(
        (Era.Allegra, "aux", true) -> 56,
        (Era.Allegra, "aux", false) -> 89,
        (Era.Allegra, "tx", true) -> 13,
        (Era.Allegra, "tx", false) -> 10,
        (Era.Mary, "aux", true) -> 56,
        (Era.Mary, "aux", false) -> 89,
        (Era.Mary, "tx", true) -> 13,
        (Era.Mary, "tx", false) -> 10
      )
    )
  }
