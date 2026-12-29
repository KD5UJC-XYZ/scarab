// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Value}
import xyz.kd5ujc.scarab.protocol.Era

/** A block body's auxiliary data map, read by `decodeIntMap`
  * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:858-878`,
  * cardano-ledger f649f975; `Shelley/BlockBody/Internal.hs:262-264`,
  * `Alonzo/BlockBody/Internal.hs:227-229` at that pin). Every entry's value is read as the era's
  * auxiliary data before the map is built. Below decoder version 9 an index named twice keeps its
  * last entry, and an entry the later one overwrites is still refused when it is no auxiliary data
  * of the era (#1562): the block decoder reads it, and the kept entry is left to the era's
  * transaction decoder, as it was. From 9 the index named twice is refused.
  */
class BlockAuxiliaryDataSuite extends FunSuite:
  import ContextReferenceCases.hex

  private val historical = Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage)

  /** Each era of `eras` with every decoder version of its range. */
  private def versions(eras: Vector[Era]): Vector[(Era, DecoderVersion)] =
    eras.flatMap(era => DecoderVersion.range(era).versions.toVector.map(era -> _))

  /** A transaction body every era from Shelley to Babbage reads: no inputs, no outputs, a fee and a
    * time to live of 0.
    */
  private val body = "a4" + "0080" + "0180" + "0200" + "0300"

  /** A block of `era` with one transaction, `transaction` its body and an empty witness set, its
    * auxiliary data map `map`.
    */
  private def block(era: Era, map: String, transaction: String = body): Bytes =
    val invalid = if era.ordinal >= Era.Alonzo.ordinal then "80" else ""
    DetachedRecordsReferenceSuite.block(era, hex("81" + transaction + "81a0" + map + invalid))

  /** The map naming transaction 0 twice, `first` and then `last`. */
  private def twice(first: String, last: String): String = "a2" + "00" + first + "00" + last

  private def transactions(
      raw: Bytes,
      version: DecoderVersion
  ): Either[ChainError, Vector[Block.Transaction]] =
    Block.decodeShelley(raw, _ => version).map {
      case b: Block.Shelley => b.transactions
      case other            => fail(s"expected a Shelley-based block, got $other")
    }

  private def auxiliaryData(
      raw: Bytes,
      version: DecoderVersion
  ): Either[ChainError, Vector[Option[Bytes]]] =
    transactions(raw, version).map(_.map(_.auxiliaryData))

  /** The refusal of `entry` as auxiliary data of `era` at `version`: the one the era's transaction
    * decoder gives a transaction that keeps it.
    */
  private def reason(era: Era, version: DecoderVersion, entry: String): LedgerDecodeError =
    given ByteStrings = ByteStrings.of(version)
    AuxiliaryScripts.read(hex(entry), era, version.value) match
      case Left(e)  => e
      case Right(_) => fail(s"$entry is auxiliary data of $era")

  /** [[reason]] as the block decoder gives it, for an entry the map drops. */
  private def refusal(
      era: Era,
      version: DecoderVersion,
      entry: String
  ): Either[ChainError, Vector[Option[Bytes]]] =
    Left(ChainError.Decode(DecodeField.Block, reason(era, version, entry)))

  private val metadata = "a10001"

  test("an overwritten entry that is no auxiliary data refuses the block, Shelley to Babbage") {
    for (era, version) <- versions(historical) do
      val expected = refusal(era, version, "00")
      assertEquals(
        expected,
        Left(
          ChainError.Decode(
            DecodeField.Block,
            LedgerDecodeError.Expected(
              DecodeField.AuxiliaryData,
              if era == Era.Shelley then LedgerDecodeError.Shape.Map
              else LedgerDecodeError.Shape.ArrayOrMap,
              Value.UInt(0)
            )
          )
        ),
        s"$era"
      )
      assertEquals(auxiliaryData(block(era, twice("00", metadata)), version), expected, s"$era")
  }

  test("a kept entry is read by the transaction decoder, after the body, as before") {
    for era <- historical do
      val version = DecoderVersion.of(era)
      val refused = Left(reason(era, version, "00"))
      // kept after a valid entry the map drops, or named once
      for map <- Vector(twice(metadata, "00"), "a1" + "00" + "00") do
        val read = transactions(block(era, map), version)
        assertEquals(read.map(_.map(_.auxiliaryData)), Right(Vector(Some(hex("00")))), s"$era")
        assertEquals(read.map(_.map(EraDecodeRef.fromBlock(_, era).void)), Right(Vector(refused)))
      // a body that does not decode is refused before the auxiliary data, which the block decoder
      // left unread
      val malformed = transactions(block(era, "a1" + "00" + "00", "a0"), version)
        .fold(e => fail(s"$era: $e"), identity)
      malformed.foreach { t =>
        val bodyFirst = EraDecodeRef.fromBlock(t.copy(auxiliaryData = None), era).void
        assert(bodyFirst.isLeft, s"$era")
        assertEquals(EraDecodeRef.fromBlock(t, era).void, bodyFirst, s"$era")
      }
  }

  test("a key that is no integer decides no entry dropped, and the index check refuses it") {
    // `decodeInt` refuses the text key before either value is read
    val text = "a2" + "6161" + "00" + "6161" + metadata
    for (era, version) <- versions(historical) do
      assertEquals(
        auxiliaryData(block(era, text), version),
        Left(
          ChainError.Decode(
            DecodeField.Block,
            LedgerDecodeError.TransactionIndex(Value.Text("a"), 1)
          )
        ),
        s"$era"
      )
  }

  test("an overwritten entry is read as the era's auxiliary data at the block's decoder version") {
    // `[{}, []]`: metadata and native scripts from Allegra, no Shelley auxiliary data
    val pair = "82a080"
    // metadata whose text is 65 bytes: refused above decoder version 2 (`decodeMetadatum`,
    // `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:156,178-179`, cardano-ledger f649f975)
    val long = "a100" + "7841" + "61" * 65
    for (era, version) <- versions(historical) do
      val kept = Right(Vector(Some(hex(metadata))))
      val listed = if era == Era.Shelley then refusal(era, version, pair) else kept
      val bounded = if era == Era.Shelley then kept else refusal(era, version, long)
      assertEquals(auxiliaryData(block(era, twice(pair, metadata)), version), listed, s"$era")
      assertEquals(auxiliaryData(block(era, twice(long, metadata)), version), bounded, s"$era")
  }

  test("two valid entries for one index keep the last, Shelley to Babbage") {
    for (era, version) <- versions(historical) do
      assertEquals(
        auxiliaryData(block(era, twice(metadata, "a10002")), version),
        Right(Vector(Some(hex("a10002")))),
        s"$era"
      )
  }

  test("from Conway an index named twice is refused, whatever its entries hold") {
    val duplicate =
      Left(
        ChainError.Decode(
          DecodeField.Block,
          LedgerDecodeError.DuplicateKey(DecodeField.AuxiliaryData)
        )
      )
    for (era, version) <- versions(Vector(Era.Conway)) do
      assertEquals(auxiliaryData(block(era, twice(metadata, "a10002")), version), duplicate)
      // refused; the reference refuses the first value as it decodes it, before it compares the
      // map's size (`decodeMapLikeEnforceNoDuplicatesInternal` through
      // `decodeListLikeEnforceNoDuplicates`,
      // `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:843-856,
      // 1053-1062`, cardano-ledger f649f975), where Scarab finds the duplicate first: the cause
      // differs
      assert(auxiliaryData(block(era, twice("00", metadata)), version).isLeft)
  }
