// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import xyz.kd5ujc.scarab.codec.{Bytes, WordedError}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState, Word32}
import xyz.kd5ujc.scarab.ledger.state.{
  EpochNo,
  EraTag,
  Hash32,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  WithOrigin
}
import xyz.kd5ujc.scarab.consensus.{LedgerForecast, MirrorForecast}
import xyz.kd5ujc.scarab.protocol.Era

/** What the header rules keep of a chain: its state after a block, for the next header. */
enum ChainState:
  /** Of a chain in a Shelley-based era.
    *
    * @param protocol
    *   the reference's chain-dependent state (`cardano-cli query protocol-state` shows it):
    *   TPraos's from Shelley to Alonzo, Praos's in Babbage and Conway
    * @param firstShelleyEpoch
    *   the epoch in which the chain entered Shelley, where the configuration leaves it to be
    *   learned, as mainnet's and preprod's do; none elsewhere
    */
  case Shelley(protocol: ChainDepState, firstShelleyEpoch: Option[EpochNo])

/** A place on a chain with the state there, from which a [[Selection]] starts. */
enum Checkpoint:
  /** Before a chain's first block. */
  case Origin(state: ChainState)

  /** After `block`, a block of `era`. */
  case At(block: BlockRef, era: Era, state: ChainState)

object Checkpoint:
  /** The origin of a chain that starts in a Shelley-based era: its nonces are the hash of the bytes
    * of the Shelley genesis file.
    */
  def origin(context: ConsensusContext, shelleyGenesisHash: Hash32): Checkpoint =
    val era = context.forks.initialEra(context.geometry.k)(0)
    Origin(ChainState.Shelley(ProtocolState.initial(era, shelleyGenesisHash.bytes).dep, None))

/** Why a checkpoint is not one a selection of the context starts from. */
enum StartError extends WordedError:
  /** The configuration leaves the first Shelley epoch to be learned, and the state has none. */
  case FirstShelleyEpochMissing

  /** The state's first Shelley epoch is not the configuration's. */
  case OtherFirstShelleyEpoch(state: EpochNo, configured: BigInt)

  /** The engine does not start in the era yet. */
  case EraNotYet(era: Era)

  /** The place is before the chain's first Shelley slot: at Origin, or in the block's slot. */
  case InByron(slot: Option[BigInt], firstShelleySlot: BigInt)

  /** A Byron boundary block, said to be of a Shelley-based era. */
  case Boundary(block: BlockRef)

  /** The block's slot or number does not fit in 64 bits, or its hash is not of 32 bytes. */
  case BlockWidth(block: BlockRef)

  /** The state is not one of the protocol the era runs. */
  case OtherProtocol(era: Era, state: ChainDepState)

  /** A nonce of the state is not of 32 bytes. */
  case NonceWidth(nonce: Bytes)

  /** The last slot the state records is not the block's. */
  case OtherLastSlot(state: WithOrigin[SlotNo], block: Option[BigInt])

  def message: String = this match
    case FirstShelleyEpochMissing => "the epoch in which the chain entered Shelley is not given"
    case OtherFirstShelleyEpoch(state, configured) =>
      s"the state has Shelley start in epoch ${state.toBigInt} and the configuration in $configured"
    case EraNotYet(era) => s"a chain in $era is not followed yet"
    case InByron(slot, first) =>
      s"${slot.fold("the origin")(s => s"slot $s")} is before the first Shelley slot $first"
    case Boundary(block) => s"the block at slot ${block.slot} is a Byron boundary block"
    case BlockWidth(block) =>
      s"slot ${block.slot}, number ${block.blockNo} and a hash of ${block.hash.size} bytes are " +
        "not a block's"
    case OtherProtocol(era, state) =>
      s"the state is of ${ChainDepState.firstEra(state)}'s protocol, which $era does not run"
    case NonceWidth(nonce) => s"a nonce of ${nonce.size} bytes, not 32"
    case OtherLastSlot(state, block) =>
      s"the state's last slot is $state and the block's ${block.fold("none")(_.toString)}"

/** The ledger a header is judged from, as far as header rules read it: the state after the block at
  * `tip`, with nothing ticked.
  *
  * The caller answers for it. The engine cannot check that it is the ledger the chain produces, or,
  * at Origin, that it is of the same network. It does not establish that the pools' shares and keys
  * and the genesis delegations could come from a chain, and what is wrong there can end in an
  * ordinary refusal of a good header: with a share its pool does not have, the leader check answers
  * as for that share.
  */
enum LedgerAnchor:
  /** @param afterVoting
    *   the blocks of the ledger's epoch at or after its voting deadline (`shelleyAfterVoting`),
    *   which decide with its definite update whether the next epoch is of the next era
    */
  case Shelley[E <: EraTag](
      tip: Option[BlockRef],
      ledger: LedgerForecast[E],
      afterVoting: Word32
  )

object LedgerAnchor:
  /** The anchor of a whole ledger state, such as one a session of `ledger-engine` holds. */
  def ofState[E <: EraTag](
      tip: Option[BlockRef],
      in: ShelleyBasedEra[E],
      whole: NewEpochState[E],
      afterVoting: Word32
  ): LedgerAnchor =
    Shelley(
      tip,
      new MirrorForecast[E]:
        val era: ShelleyBasedEra[E] = in
        val state: NewEpochState[E] = whole
      ,
      afterVoting
    )

/** A header's own bytes, `[header body, KES signature]`, with the era they are of. The hash and the
  * signature are over them, so no decoded header is taken.
  */
final class EncodedHeader private (val era: Era, val bytes: Bytes)

object EncodedHeader:
  def apply(era: Era, bytes: Bytes): EncodedHeader = new EncodedHeader(era, bytes)
