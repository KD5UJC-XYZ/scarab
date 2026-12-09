// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.era.EraTxChecks
import xyz.kd5ujc.scarab.ledger.era.EraTxChecks.Read
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxowPredFailure as UtxowF
import xyz.kd5ujc.scarab.protocol.Era

/** Every row of the independent Shelley/Allegra/Mary auxiliary corpus (#290) against Scarab's
  * shared reader and hash/presence predicate. The reference ran the unchanged cardano-ledger
  * f649f975 decoder, `validateTxAuxData` and the Utxow rule's `validateMetadata`; nothing is
  * excluded.
  */
class HistoricalAuxiliarySuite extends FunSuite:
  import ContextReferenceCases.{field, hex}

  private val rows: Vector[Json] =
    parse(Files.readString(Path.of("fixtures/reference/auxiliary-historical/auxiliary.json")))
      .fold(error => fail(error.message), identity)
      .asArray
      .getOrElse(fail("not an array"))

  private def era(row: Json): Era = field[String](row, "era") match
    case "Shelley" => Era.Shelley
    case "Allegra" => Era.Allegra
    case "Mary"    => Era.Mary
    case other     => fail(s"unknown era $other")

  /** A valid pre-Alonzo body (one input, one output) carrying an optional auxiliary-data hash. */
  private def body(hash: Option[Bytes]): Bytes =
    val input = "825820" + "00" * 32 + "00"
    val output = "82581d61" + "22" * 28 + "00"
    hex(
      (if hash.isDefined then "a5"
       else "a4") + "0081" + input + "0181" + output + "0200" + "031864" +
        hash.fold("")(h => "075820" + h.hex)
    )

  private def reference(row: Json, key: String): Json = field[Json](field[Json](row, "oracle"), key)

  /** `validateMetadata` of the row's era on the transaction `r` its decoder reads, at the row's
    * major ([[EraTxChecks.metadata]]).
    */
  private def metadata(row: Json, r: Read) =
    EraTxChecks.metadata(
      era(row),
      r,
      TestLedger.params(field[Int](row, "protocolMajor")),
      TestLedger.env.decoder
    )

  private def failures(row: Json): Vector[String] =
    reference(row, "failures").asArray.getOrElse(fail("no failures")).map(_.asString.getOrElse(""))

  rows.foreach { row =>
    val name = field[String](row, "name")
    val major = field[Int](row, "protocolMajor")
    val decoded = field[Boolean](field[Json](row, "oracle"), "decoded")
    val mode = field[String](row, "mode")

    test(s"$name: Scarab matches the reference at the decoder/predicate boundary") {
      val bytes = hex(field[String](row, "cbor"))
      if mode == "aux" then
        // The shared reader, the block path and the predicate agree with the reference verdict.
        val valid = body(None)
        val block = Block.Transaction(valid, hex("a0"), Some(bytes), true)
        assertEquals(AuxiliaryScripts.read(bytes, era(row), major).isRight, decoded)
        assertEquals(EraDecodeRef.fromBlock(block, era(row)).isRight, decoded)
        assertEquals(EraTxChecks.decoded(era(row), Read.Parts(block)).isRight, decoded)
        if decoded then
          val tx = EraDecodeRef
            .fromBlock(
              block.copy(body = body(Some(Blake2b.hash256.hash(bytes)))),
              era(row)
            )
            .fold(error => fail(error.toString), identity)
          assertEquals(
            field[String](row, "expectedAuxHash"),
            Blake2b.hash256.hash(tx.auxRaw.getOrElse(fail("no auxiliary"))).hex
          )
          // the era's UTXOW's `validateMetadata` on the transaction its decoder reads
          assertEquals(
            metadata(row, Read.Parts(block.copy(body = body(Some(Blake2b.hash256.hash(bytes)))))),
            Right(Vector.empty)
          )
          assertEquals(reference(row, "valid"), Json.True)
      else
        val parsed = EraDecodeRef.fromEnvelope(bytes, era(row))
        assertEquals(parsed.isRight, decoded)
        assertEquals(EraTxChecks.decoded(era(row), Read.Envelope(bytes)).isRight, decoded)
        parsed.foreach { tx =>
          val checked = metadata(row, Read.Envelope(bytes))
          val wanted = failures(row)
          // The auxiliary bytes reach the predicate exactly as supplied.
          assertEquals(
            tx.auxRaw.map(_.hex),
            field[Option[String]](row, "auxiliary")
          )
          wanted match
            case Vector() => assertEquals(checked, Right(Vector.empty))
            case Vector("MissingTxMetadata") =>
              checked match
                case Right(Vector(_: UtxowF.MissingTxMetadata[?])) => ()
                case other                                         => fail(s"$other")
            case Vector("MissingTxBodyMetadataHash") =>
              checked match
                case Right(Vector(_: UtxowF.MissingTxBodyMetadataHash[?])) => ()
                case other                                                 => fail(s"$other")
            case Vector("ConflictingMetadataHash") =>
              checked match
                case Right(Vector(_: UtxowF.ConflictingMetadataHash[?])) => ()
                case other                                               => fail(s"$other")
            case other => fail(s"reference failure set not modelled: $other")
        }
    }
  }

  test("a bad historical auxiliary refuses its transaction at block decoding, before any state") {
    val good = body(None)
    val block = Block.Shelley(
      Era.Mary,
      PreparedBlockFixture.header,
      Vector(
        Block.Transaction(good, hex("a0"), Some(hex("a0")), true),
        Block.Transaction(good, hex("a0"), Some(hex("d90103a0")), true)
      ),
      100,
      Bytes.empty
    )
    val decoded = block.transactions.map(EraDecodeRef.fromBlock(_, block.era))
    assert(decoded(0).isRight)
    assert(decoded(1).left.exists(_.isInstanceOf[LedgerDecodeError.Expected]))
  }

  test("deep historical metadata and nested native scripts read on a 256KiB stack") {
    val metadata =
      Bytes(Vector(0xa1.toByte, 0.toByte) ++ Vector.fill(20000)(0x81.toByte) ++ Vector(0.toByte))
    val scripts = Bytes(
      Vector(0x82.toByte, 0xa0.toByte, 0x81.toByte) ++
        Vector.fill(5000)(Vector(0x82.toByte, 1.toByte, 0x81.toByte)).flatten ++
        Vector(0x82.toByte, 4.toByte, 7.toByte)
    )
    for era <- Vector(Era.Shelley, Era.Allegra, Era.Mary) do
      assertEquals(
        PreprodDeepTx.onSmallStack(
          AuxiliaryScripts.read(metadata, era, DecoderVersion.of(era).value)
        ),
        Right(Vector.empty)
      )
    for era <- Vector(Era.Allegra, Era.Mary) do
      assertEquals(
        PreprodDeepTx.onSmallStack(
          AuxiliaryScripts.read(scripts, era, DecoderVersion.of(era).value)
        ),
        Right(Vector.empty)
      )
  }
