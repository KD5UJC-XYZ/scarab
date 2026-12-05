// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoBlock,
  DecodedBlock,
  PraosBlockHeader,
  ShelleyEraBlock,
  TPraosBlockHeader
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayBlock
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra as AllegraEra,
  Mary as MaryEra,
  Shelley as ShelleyEra
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A block decoded once for both the read-set fetch and the rules, as the rules of its era read it:
  * a block of Shelley, Allegra, Mary, Alonzo, Babbage or Conway in the era's types, which its era's
  * rules apply (#85).
  */
enum Prepared:
  /** A block an Alonzo, Babbage or Conway reader gives back as of another era than its own
    * (`AlonzoBlock.alonzoOf`'s, `babbageOf` 's or `conway.ConwayBlock.of` 's `Left`), its
    * transactions decoded by the flat decoder. [[of]] asks each reader only for a block of its era,
    * so since the switch of Shelley, Allegra and Mary (#85, stage 5) no block is prepared so; the
    * case goes with the flat rules. No rule takes one (`NodeRules.prepare`'s `fits`).
    */
  case Flat(block: Block.Shelley, txs: Vector[Either[LedgerDecodeError, Tx]])

  /** A Shelley block, read into the era's types ([[ShelleyEraBlock.Read]]). */
  case Shelley(read: ShelleyEraBlock.Read[ShelleyEra])

  /** An Allegra block, read into the era's types ([[ShelleyEraBlock.Read]]). */
  case Allegra(read: ShelleyEraBlock.Read[AllegraEra])

  /** A Mary block, read into the era's types ([[ShelleyEraBlock.Read]]). */
  case Mary(read: ShelleyEraBlock.Read[MaryEra])

  /** An Alonzo block, read into the era's types ([[AlonzoBlock.Read]]). */
  case Alonzo(read: AlonzoBlock.Read[TPraosBlockHeader, xyz.kd5ujc.scarab.ledger.state.Alonzo])

  /** A Babbage block, read into the era's types ([[AlonzoBlock.Read]]). */
  case Babbage(read: AlonzoBlock.Read[PraosBlockHeader, xyz.kd5ujc.scarab.ledger.state.Babbage])

  /** A Conway block, read into the era's types ([[ConwayBlock.Read]]). */
  case Conway(read: ConwayBlock.Read)

  /** The block as the block decoder read it. */
  def envelope: Block.Shelley = this match
    case Flat(block, _) => block
    case Shelley(read)  => read.envelope
    case Allegra(read)  => read.envelope
    case Mary(read)     => read.envelope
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
    case Shelley(read) => read.inputs
    case Allegra(read) => read.inputs
    case Mary(read)    => read.inputs
    case Alonzo(read)  => read.inputs
    case Babbage(read) => read.inputs
    case Conway(read)  => read.inputs

object Prepared:
  /** The block encoded as `raw`, its bytes parsed once and read as the rules of its era read them
    * ([[Block.decodeByEra]]), in the pool parameters' `layout`: a block of Shelley, Allegra or Mary
    * by its era's reader from its segments, in the reference's order (`ShelleyEraBlock`); any other
    * through the block decoder's reading of it ([[DecodedBlock]], [[of]]). None where the bytes are
    * not a block of a Shelley-based era the readers read, or a block of Shelley, Allegra or Mary
    * its era's reader refuses: the rules then read them and give their verdict.
    */
  def decode(raw: Bytes, layout: StateLayout): Option[Prepared] =
    DecodedBlock.decodeByEra(raw).toOption.flatMap {
      case Right(segments) =>
        segments.era match
          case Era.Shelley => ShelleyEraBlock.shelleyOf(segments, layout).toOption.map(Shelley(_))
          case Era.Allegra => ShelleyEraBlock.allegraOf(segments, layout).toOption.map(Allegra(_))
          case Era.Mary    => ShelleyEraBlock.maryOf(segments, layout).toOption.map(Mary(_))
          // the block decoder reads only these three eras' blocks up to their segments
          case Era.Byron | Era.Alonzo | Era.Babbage | Era.Conway | Era.Dijkstra => None
      case Left(decoded) => decoded.toOption.flatMap(of(_, layout))
    }

  /** The block the decoder read, as the rules of its era read it ([[decode]]): an Alonzo, Babbage
    * or Conway block in the era's types (a field they refuse is in the reading,
    * `AlonzoBlock.Read.block`), or, where the era's reader gives it back as of another era, as the
    * flat decoder reads it ([[Flat]]), which the match on the era rules out. None for a block of
    * another era, which no reader of this reads from the decoder's reading: one of Shelley, Allegra
    * or Mary is read from its segments ([[decode]]).
    */
  def of(decoded: DecodedBlock, layout: StateLayout): Option[Prepared] =
    val b = decoded.block
    b.era match
      case Era.Alonzo =>
        Some(AlonzoBlock.alonzoOf(decoded, layout).fold(_ => flat(b), Alonzo(_)))
      case Era.Babbage =>
        Some(AlonzoBlock.babbageOf(decoded, layout).fold(_ => flat(b), Babbage(_)))
      case Era.Conway =>
        Some(ConwayBlock.of(decoded, layout).fold(_ => flat(b), Conway(_)))
      case Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Dijkstra => None

  private def flat(b: Block.Shelley): Prepared =
    Flat(b, b.transactions.map(t => Tx.fromBlock(t, b.era)))
