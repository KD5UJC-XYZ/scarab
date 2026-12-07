// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, ChainError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A block the block decoder read from its bytes as one of a Shelley-based era (`Block.Shelley`)
  * (`Block.decodeShelley`, the reference's `DecCBOR (Annotator (AlonzoBlockBody era))`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:212-256`, cardano-ledger
  * f649f975): the decoder computed the body's hash and size from the segments it read, so a body
  * made from it has the contents, size and hash of one encoding. Only the block decoder's readings
  * make one ([[DecodedBlock.decode]], [[DecodedBlock.decodeByEra]]), so the bytes are decoded once
  * whichever era's reader takes the block (`ShelleyBlockBody.shelleyOf`, `AlonzoBlock.alonzoOf`,
  * `AlonzoBlock.babbageOf`, `conway.ConwayBlock.of`); [[DecodedBlock.decodeByEra]] reads a block of
  * Shelley, Allegra or Mary up to its segments instead, for the era's reader (`ShelleyEraBlock`).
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

  /** [[decode]] for `build`. */
  def decode(
      raw: Bytes,
      build: ReferenceBuild
  ): Either[ChainError, Either[FlatBlock, DecodedBlock]] =
    FlatBlock.decodeShelley(raw, build).map {
      case b: FlatBlock.Shelley => Right(new DecodedBlock(b))
      case other                => Left(other)
    }

  /** The block encoded as `raw`, its bytes parsed once and read by the era its envelope names
    * (`Block.decodeByEra`): a block of Shelley, Allegra or Mary up to its segments, for the era's
    * reader (the `Right`, `ShelleyEraBlock`); any other read by the block decoder as [[decode]]
    * reads it (the `Left`), a `Block.Shelley` as [[DecodedBlock]]. The block decoder's failure is
    * the outer `Left`.
    */
  private[ledger] def decodeByEra(
      raw: Bytes
  ): Either[ChainError, Either[Either[FlatBlock, DecodedBlock], FlatBlock.Segments]] =
    FlatBlock
      .decodeByEra(raw)
      .map(_.left.map {
        case b: FlatBlock.Shelley => Right(new DecodedBlock(b))
        case other                => Left(other)
      })

  /** [[decodeByEra]] for `build`. */
  private[ledger] def decodeByEra(
      raw: Bytes,
      build: ReferenceBuild
  ): Either[ChainError, Either[Either[FlatBlock, DecodedBlock], FlatBlock.Segments]] =
    FlatBlock
      .decodeByEra(raw, build)
      .map(_.left.map {
        case b: FlatBlock.Shelley => Right(new DecodedBlock(b))
        case other                => Left(other)
      })
