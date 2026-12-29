// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.protocol.Era

/** The envelope checks of every era (`validateEnvelope`, `HeaderValidation.hs:355-384`,
  * ouroboros-consensus 82ecba32): a header's number, slot and previous hash against the header
  * before it, in that order, then the configured checkpoints. An era's own limits are its rules'.
  */
object HeaderEnvelope:
  /** @param byronGenesis
    *   the hash of the Byron genesis, of a chain that has one
    * @param previous
    *   the header `header` extends, none at the chain's origin
    * @param previousBoundary
    *   whether that header is a Byron boundary block's
    */
  def check(checkpoints: HeaderCheckpoints, byronGenesis: Option[Bytes])(
      previous: Option[BlockRef],
      header: Header,
      previousBoundary: Boolean
  ): Either[HeaderError, Unit] =
    val boundary = header match
      case h: Header.Byron => h.boundary
      case _               => false
    val first = BigInt(0)
    val expected =
      previous.fold(first)(p => p.blockNo + (if boundary && !previousBoundary then 0 else 1))
    val minimum =
      previous.fold(BigInt(0))(p => p.slot + (if previousBoundary && !boundary then 0 else 1))
    val expectedHash = previous.map(_.hash)
    // a Byron boundary header that names the genesis has none, as consensus's `headerPrevHash`
    // reads it (`Header.predecessor`, #754, #1505)
    val actualHash = header match
      case h: Header.Byron if h.boundary => h.predecessor
      case _ =>
        header.prevHash.filterNot(h =>
          header.era == Era.Byron && byronGenesis.contains(h) && previous.isEmpty
        )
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
