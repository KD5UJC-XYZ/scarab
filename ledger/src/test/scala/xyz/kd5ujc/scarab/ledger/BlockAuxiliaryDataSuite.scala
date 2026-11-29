// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Value}
import xyz.kd5ujc.scarab.protocol.Era

/** A block body's auxiliary data map, read by `decodeIntMap`
  * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:858-878`,
  * cardano-ledger f649f975; `Shelley/BlockBody/Internal.hs:262-264`,
  * `Alonzo/BlockBody/Internal.hs:227-229` at that pin). Every entry's value is read as the era's
  * auxiliary data before the map is built. Below decoder version 9 an index named twice keeps its
  * last entry, and an entry the later one overwrites is still refused when it is no auxiliary data
  * of the era (#1562); from 9 the index named twice is refused.
  */
class BlockAuxiliaryDataSuite extends FunSuite:
  import ContextReferenceCases.hex

  private val historical = Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage)

  /** Each era of `eras` with every decoder version of its range. */
  private def versions(eras: Vector[Era]): Vector[(Era, DecoderVersion)] =
    eras.flatMap(era => DecoderVersion.range(era).versions.toVector.map(era -> _))

  /** A block of `era` with one transaction, its auxiliary data map `map`. The body and the witness
    * set are empty maps, which the block decoder does not read.
    */
  private def block(era: Era, map: String): Bytes =
    val invalid = if era.ordinal >= Era.Alonzo.ordinal then "80" else ""
    DetachedRecordsReferenceSuite.block(era, hex("81a0" + "81a0" + map + invalid))

  /** The map naming transaction 0 twice, `first` and then `last`. */
  private def twice(first: String, last: String): String = "a2" + "00" + first + "00" + last

  private def auxiliaryData(
      raw: Bytes,
      version: DecoderVersion
  ): Either[ChainError, Vector[Option[Bytes]]] =
    Block.decodeShelley(raw, _ => version).map {
      case b: Block.Shelley => b.transactions.map(_.auxiliaryData)
      case other            => fail(s"expected a Shelley-based block, got $other")
    }

  /** The refusal of `entry` as `era` 's auxiliary data at `version`, as the block decoder gives it:
    * the one [[Tx.fromBlock]] gives a transaction that keeps it.
    */
  private def refusal(
      era: Era,
      version: DecoderVersion,
      entry: String
  ): Either[ChainError, Vector[Option[Bytes]]] =
    given ByteStrings = ByteStrings.of(version)
    AuxiliaryScripts.read(hex(entry), era, version.value) match
      case Left(e)  => Left(ChainError.Decode(DecodeField.Block, e))
      case Right(_) => fail(s"$entry is auxiliary data of $era")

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
      // the same refusal when the entry is the one kept
      assertEquals(auxiliaryData(block(era, twice(metadata, "00")), version), expected, s"$era")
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
      assertEquals(auxiliaryData(block(era, twice("00", metadata)), version), duplicate)
  }
