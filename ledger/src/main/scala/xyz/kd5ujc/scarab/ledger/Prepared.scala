// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{AlonzoBlock, DecodedBlock, PraosBlockHeader, TPraosBlockHeader}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlock
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A block decoded once for both the read-set fetch and the rules, as the rules of its era read it:
  * an Alonzo, Babbage or Conway block in the era's types, which its era's rules apply (#85); a
  * block of another era with its transactions read by the node's flat decoder, which the flat rules
  * apply.
  */
enum Prepared:
  /** A block of Shelley, Allegra or Mary, or one the flat decoder reads as of an era after Conway,
    * its transactions decoded by the flat decoder.
    */
  case Flat(block: Block.Shelley, txs: Vector[Either[LedgerDecodeError, Tx]])

  /** An Alonzo block, read into the era's types ([[AlonzoBlock.Read]]). */
  case Alonzo(read: AlonzoBlock.Read[TPraosBlockHeader, xyz.kd5ujc.scarab.ledger.state.Alonzo])

  /** A Babbage block, read into the era's types ([[AlonzoBlock.Read]]). */
  case Babbage(read: AlonzoBlock.Read[PraosBlockHeader, xyz.kd5ujc.scarab.ledger.state.Babbage])

  /** A Conway block, read into the era's types ([[ConwayBlock.Read]]). */
  case Conway(read: ConwayBlock.Read)

  /** The block as the block decoder read it. */
  def envelope: Block.Shelley = this match
    case Flat(block, _) => block
    case Alonzo(read)   => read.envelope
    case Babbage(read)  => read.envelope
    case Conway(read)   => read.envelope

  /** Everything the transactions can read from the UTxO set (not what the block itself creates), in
    * the ledger's order of inputs.
    */
  def inputs: SortedSet[TxIn] = this match
    case Flat(_, txs) =>
      val created = txs.collect { case Right(t) => t.body.id }.toSet
      SortedSet.from(txs.iterator.flatMap {
        case Right(t) =>
          (t.body.inputs ++ t.body.referenceInputs ++ t.body.collateral).filterNot(i =>
            created.contains(i.id)
          )
        case Left(_) => Vector.empty
      })
    case Alonzo(read)  => read.inputs
    case Babbage(read) => read.inputs
    case Conway(read)  => read.inputs

object Prepared:
  /** The block encoded as `raw`, decoded once ([[DecodedBlock]]) and read as the rules of its era
    * read it, an Alonzo, Babbage or Conway block's transactions in the pool parameters' `layout`;
    * none where the bytes are not a block of a Shelley-based era the flat decoder reads (the rules
    * then decode them and give their verdict).
    */
  def decode(raw: Bytes, layout: StateLayout): Option[Prepared] =
    DecodedBlock.decode(raw).toOption.flatMap(_.toOption).map(of(_, layout))

  /** The block the decoder read, as the rules of its era read it ([[decode]]). */
  def of(decoded: DecodedBlock, layout: StateLayout): Prepared =
    val b = decoded.block
    b.era match
      case Era.Alonzo =>
        AlonzoBlock.alonzoOf(decoded, layout).fold(_ => flat(b), Alonzo(_))
      case Era.Babbage =>
        AlonzoBlock.babbageOf(decoded, layout).fold(_ => flat(b), Babbage(_))
      case Era.Conway =>
        ConwayBlock.of(decoded, layout).fold(_ => flat(b), Conway(_))
      case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Dijkstra => flat(b)

  private def flat(b: Block.Shelley): Prepared =
    Flat(b, b.transactions.map(t => Tx.fromBlock(t, b.era)))
