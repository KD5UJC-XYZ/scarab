// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, ChainError}

/** A block the block decoder read from its bytes as one of a Shelley-based era (`Block.Shelley`)
  * (`Block.decodeShelley`, the reference's `DecCBOR (Annotator (AlonzoBlockBody era))`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:212-256`, cardano-ledger
  * f649f975): the decoder computed the body's hash and size from the segments it read, so a body
  * made from it has the contents, size and hash of one encoding. Only [[DecodedBlock.decode]] makes
  * one, so the bytes are decoded once whichever era's reader takes the block
  * (`ShelleyBlockBody.shelleyOf`, `AlonzoBlock.alonzoOf`, `AlonzoBlock.babbageOf`,
  * `conway.ConwayBlock.of`).
  */
final class DecodedBlock private (val block: FlatBlock.Shelley):
  override def toString: String = s"DecodedBlock(${block.era}, ${block.header.slot})"

object DecodedBlock:
  /** The block encoded as `raw` read by the block decoder (`Block.decodeShelley`, whose failure is
    * the `Left`): a `Block.Shelley` as [[DecodedBlock]], any other as the decoder read it.
    */
  def decode(raw: Bytes): Either[ChainError, Either[FlatBlock, DecodedBlock]] =
    FlatBlock.decodeShelley(raw).map {
      case b: FlatBlock.Shelley => Right(new DecodedBlock(b))
      case other                => Left(other)
    }
