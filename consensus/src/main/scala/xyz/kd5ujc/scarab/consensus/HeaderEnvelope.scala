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
  * one can start a Byron chain (`Byron/Ledger/Block.hs:240-246`). The parent's era is not known
  * here: a boundary header after a header of a later era, which the reference gives the next
  * number, is the caller's to refuse, as a chain does not go back to Byron.
  */
object HeaderEnvelope:
  /** @param previous
    *   the header `header` extends, none at the chain's origin
    * @param previousBoundary
    *   whether that header is a Byron boundary block's
    */
  def check(checkpoints: HeaderCheckpoints)(
      previous: Option[BlockRef],
      header: Header,
      previousBoundary: Boolean
  ): Either[HeaderError, Unit] =
    val first = BigInt(0)
    val expected =
      previous.fold(first)(p =>
        p.blockNo + (if header.isBoundary && !previousBoundary then 0 else 1)
      )
    val minimum =
      previous.fold(BigInt(0))(p =>
        p.slot + (if previousBoundary && header.isByronMain then 0 else 1)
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
