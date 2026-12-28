// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger.byron.{ByronBodyProof, ByronError, ByronTransport}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era, ReferenceBuild, StateLayout}

/** Transport failures precede ChainDB admission and are never tentative-block forgiveness cases. */
enum BlockTransportError extends DomainError:
  case Decode(cause: ChainError)
  case WrongEra(expected: Era, actual: Era)
  case WrongHeader(expected: ChainSync.Point, actual: ChainSync.Point)
  case WrongBodyHash(expected: Bytes, actual: Bytes)
  case TransactionDecode(id: Bytes, cause: LedgerDecodeError)
  case TransactionEraDecode(id: Bytes, cause: EraTxError)
  case ByronBodyDecode(cause: LedgerDecodeError)
  case ByronBodyProof(cause: ByronError)

  /** A Dijkstra block whose certificate disagrees with its header's flag, or that carries a
    * certificate and transactions ([[LeiosBlock.Fault]]).
    */
  case LeiosBody(fault: LeiosBlock.Fault)

  def message: String = this match
    case Decode(cause)                 => cause.message
    case WrongEra(expected, actual)    => s"fetched $actual block for $expected header"
    case WrongHeader(expected, actual) => s"fetched header $actual differs from announced $expected"
    case WrongBodyHash(expected, actual) =>
      s"fetched body hash ${actual.hex} differs from announced ${expected.hex}"
    case TransactionDecode(id, cause) =>
      s"fetched transaction ${id.hex} does not decode: ${cause.message}"
    case TransactionEraDecode(id, cause) =>
      s"fetched transaction ${id.hex} failed era decode: $cause"
    case ByronBodyDecode(cause) => s"fetched Byron body does not decode: ${cause.message}"
    case ByronBodyProof(cause)  => cause.message
    case LeiosBody(fault)       => s"fetched Dijkstra body does not match its header: $fault"

/** The pinned BlockFetch client's point/body checks, before storage or ledger selection.
  * Shelley/Ledger/Block.hs:214 (ouroboros-consensus 82ecba32) checks the body hash, not its
  * declared size. Byron delegates to abobMatchesBody (Byron/API/Common.hs:145-159, cardano-ledger
  * f649f975): main-block payload proofs, no EBB body proof. Original bytes are decoded and hashed;
  * this boundary never re-encodes an announced header.
  */
object BlockTransport:
  def check(announced: Header, raw: Bytes): Either[BlockTransportError, Block] =
    checkWith(announced, raw, None, decodeEraTx)

  def check(
      announced: Header,
      raw: Bytes,
      build: ReferenceBuild
  ): Either[BlockTransportError, Block] =
    checkWith(announced, raw, Some(build), decodeEraTx)

  private[scarab] def checkWith(
      announced: Header,
      raw: Bytes,
      build: Option[ReferenceBuild]
  ): Either[BlockTransportError, Block] =
    checkWith(announced, raw, build, decodeEraTx)

  private[scarab] def checkWith(
      announced: Header,
      raw: Bytes,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[BlockTransportError, Block] =
    checkWith(announced, raw, None, readTx)

  private[scarab] def checkWith(
      announced: Header,
      raw: Bytes,
      build: Option[ReferenceBuild],
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[BlockTransportError, Block] =
    val layout = build.fold(StateLayout.Node11_1)(StateLayout.of)
    ((announced, build) match
      case (byron: Header.Byron, None)    => Block.decode(raw, byron.epochSlots)
      case (byron: Header.Byron, Some(b)) => Block.decode(raw, byron.epochSlots, b)
      case (_, None)                      => Block.decodeShelley(raw)
      case (_, Some(b))                   => Block.decodeShelley(raw, b)
    ).leftMap(BlockTransportError.Decode(_)).flatMap(matchesWith(announced, _, readTx, layout))

  /** [[checkWith]] of a block a peer sent, the era, the point and the body hash compared before the
    * body's contents are decoded: bytes that are not the announced block's are refused without
    * reading a transaction. It accepts what [[checkWith]] accepts; of a block whose CBOR, framing
    * and header can be read, it names a mismatch with the header before a fault of the contents.
    * Blocks forged here and stored blocks keep [[checkWith]], the reference's order. A Byron body
    * is still decoded before its proof is checked, as the proof is over the decoded payloads.
    */
  private[scarab] def fetchedWith(
      announced: Header,
      raw: Bytes,
      build: Option[ReferenceBuild],
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit]
  ): Either[BlockTransportError, Block] =
    val epochSlots = announced match
      case byron: Header.Byron => Some(byron.epochSlots)
      case _: Header.Shelley   => None
    Block
      .decodeCommitted(raw, epochSlots, build)(BlockTransportError.Decode(_)) {
        case Block.Commitment.Byron(header) => names(announced, header)
        case Block.Commitment.Shelley(header, bodyHash) =>
          names(announced, header) *> (announced match
            case expected: Header.Shelley => commits(expected, bodyHash)
            case _: Header.Byron          => Right(()))
      }
      .flatMap(matchesWith(announced, _, readTx, build.fold(StateLayout.Node11_1)(StateLayout.of)))

  /** The block's header is of the announced era and at the announced point. */
  private def names(announced: Header, actual: Header): Either[BlockTransportError, Unit] =
    Either.cond(
      actual.era == announced.era,
      (),
      BlockTransportError.WrongEra(announced.era, actual.era)
    ) *> Either.cond(
      actual.point == announced.point,
      (),
      BlockTransportError.WrongHeader(announced.point, actual.point)
    )

  /** The announced header's body hash is `actual`. */
  private def commits(header: Header.Shelley, actual: Bytes): Either[BlockTransportError, Unit] =
    Either.cond(
      actual == header.bodyHash,
      (),
      BlockTransportError.WrongBodyHash(header.bodyHash, actual)
    )

  /** The checks of a decoded block against the header announced. A Dijkstra block's transactions
    * unread for a defect of the node's ([[LeiosBlock.unread]]) are none of them: such a block
    * passes here, and its application withholds it.
    */
  private[ledger] def matches(announced: Header, block: Block): Either[BlockTransportError, Block] =
    matchesWith(announced, block, decodeEraTx)

  private[ledger] def matchesWith(
      announced: Header,
      block: Block,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit],
      layout: StateLayout = StateLayout.Node11_1
  ): Either[BlockTransportError, Block] =
    for
      _ <- names(announced, block.header)
      _ <- (announced, block) match
        case (header: Header.Shelley, body: Block.Shelley) =>
          // Native TxSeq decoding constructs transaction bodies, witnesses and auxiliary data
          // before blockMatchesHeader; Dijkstra release blocks already decoded DijkstraTx in Block.
          // A malformed transaction is not a ledger-invalid trap.
          // A transaction rejected only for a node-local projection defect
          // (`EraTxError.isProjection`, as block application classifies it) passes transport
          // without blinding the body-hash check, so fetch and recovery withhold judgment rather
          // than punishing peers or dropping recovered blocks.
          (if body.era == Era.Dijkstra then Right(())
           else
             body.transactions.traverse_(tx =>
               decodeBlockTx(tx, body.era, announced.era, readTx, layout)
             )
          ) *> commits(header, body.bodyHash)
        // `blockMatchesHeader` of Praos2 (ouroboros-consensus 2416493b
        // `Shelley/Ledger/Block.hs:224-231`): the body hash, the certificate flag, and no
        // certificate with transactions; the body size is BBODY's. The transactions were decoded
        // whole with the block ([[LeiosBlock]]).
        case (header: Header.Shelley, body: Block.Dijkstra) =>
          commits(header, body.bodyHash) *> body.block.faults
            .collectFirst {
              case f @ (LeiosBlock.Fault.CertificateFlagDiffers(_, _) |
                  LeiosBlock.Fault.CertificateWithTransactions(_)) =>
                BlockTransportError.LeiosBody(f)
            }
            .toLeft(())
        case (header: Header.Byron, body: Block.Byron) =>
          ByronTransport
            .check(body.body, body.extra, header.boundary)
            .leftMap(BlockTransportError.ByronBodyDecode(_)) *>
            (if header.boundary then Right(())
             else
               ByronBodyProof
                 .check(header, body.body)
                 .leftMap(BlockTransportError.ByronBodyProof(_)))
        case _ => Right(())
    yield block

  private def decodeBlockTx(
      tx: Block.Transaction,
      era: Era,
      expected: Era,
      readTx: (Block.Transaction, Era, StateLayout) => Either[EraTxError, Unit],
      layout: StateLayout
  ): Either[BlockTransportError, Unit] =
    era match
      case Era.Byron | Era.Dijkstra => Left(BlockTransportError.WrongEra(expected, era))
      case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway =>
        readTx(tx, era, layout) match
          case Right(()) => Right(())
          case Left(EraTxError.Decode(cause)) =>
            Left(BlockTransportError.TransactionDecode(tx.id, cause))
          case Left(cause @ EraTxError.NotInEra(_)) =>
            Left(BlockTransportError.TransactionEraDecode(tx.id, cause))
          case Left(
                EraTxError.ScriptsReadAgain | EraTxError.WitnessDataReadAgain |
                EraTxError.OtherLevel | EraTxError.NoDelegatee | EraTxError.Vocab(_) |
                EraTxError.PParams(_) | EraTxError.StoredOutputDiffers |
                EraTxError.TranslationReadBack(_)
              ) =>
            Right(())

  private[scarab] def decodeEraTx(
      tx: Block.Transaction,
      era: Era,
      layout: StateLayout
  ): Either[EraTxError, Unit] =
    era match
      case Era.Shelley              => ShelleyTx.decode(tx, layout).void
      case Era.Allegra              => AllegraTx.decode(tx, layout).void
      case Era.Mary                 => MaryTx.decode(tx, layout).void
      case Era.Alonzo               => AlonzoTx.decode(tx, layout).void
      case Era.Babbage              => BabbageTx.decode(tx, layout).void
      case Era.Conway               => ConwayTx.decode(tx, layout).void
      case Era.Byron | Era.Dijkstra => Right(())
