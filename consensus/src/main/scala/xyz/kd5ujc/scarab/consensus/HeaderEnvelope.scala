// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.*

/** The envelope checks of every era (`validateEnvelope`, `HeaderValidation.hs:355-384`,
  * ouroboros-consensus 82ecba32): a header's number, slot and previous hash against the header
  * before it, in that order, then the configured checkpoints. An era's own limits are its rules'.
  *
  * A Byron boundary block has the number of the main block before it and the slot of the main block
  * after it (`Byron/Ledger/HeaderValidation.hs:43-54`). Between two eras both advance
  * (`HardFork/Combinator/Block.hs:248-277`). Only a boundary block can name the genesis, so only
  * one can start a Byron chain (`Byron/Ledger/Block.hs:240-246`).
  */
object HeaderEnvelope:
  /** What the number and the slot after a header depend on. */
  enum Parent:
    case ByronMain, ByronBoundary

    /** A header of a Shelley-based era. After it both advance, whatever comes next. A chain does
      * not go back to Byron: a Byron header that passes this check is refused for its era, or gets
      * no verdict while the ledger still forecasts Byron.
      */
    case ShelleyBased

  object Parent:
    def byron(boundary: Boolean): Parent = if boundary then ByronBoundary else ByronMain

  /** @param previous
    *   the header `header` extends, none at the chain's origin
    * @param parent
    *   what that header is; not read at the origin
    */
  def check(checkpoints: HeaderCheckpoints)(
      previous: Option[BlockRef],
      header: Header,
      parent: Parent
  ): Either[HeaderError, Unit] =
    val first = BigInt(0)
    val expected =
      previous.fold(first)(p =>
        p.blockNo + (if header.isBoundary && parent == Parent.ByronMain then 0 else 1)
      )
    val minimum =
      previous.fold(BigInt(0))(p =>
        p.slot + (if parent == Parent.ByronBoundary && header.isByronMain then 0 else 1)
      )
    val expectedHash = previous.map(_.hash)
    // a Byron boundary header that names the genesis has none, as consensus's `headerPrevHash`
    // reads it (#754, #1505)
    val actualHash = header.predecessor
    for
      _ <- Either.cond(
        header.blockNo == expected,
        (),
        HeaderError.Structure(HeaderStructureProblem.BlockNumber(header.blockNo, expected))
      )
      _ <- Either.cond(
        header.slot >= minimum,
        (),
        HeaderError.Structure(HeaderStructureProblem.SlotNumber(header.slot, minimum))
      )
      _ <- Either.cond(
        actualHash == expectedHash,
        (),
        HeaderError.Structure(HeaderStructureProblem.PreviousHash(actualHash, expectedHash))
      )
      _ <- checkpoints.validate(header).leftMap(HeaderError.Envelope(_))
    yield ()
