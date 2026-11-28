// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, LedgerGlobals, SystemStart}
import xyz.kd5ujc.scarab.ledger.state.{EpochInterval, Network, NonZero, VocabError, Word64}

/** The constants of a network that the era-indexed rules read from their environment: Haskell's
  * `Globals` (`Cardano/Ledger/BaseTypes.hs:761-789`, cardano-ledger f649f975), the reader
  * environment of `ShelleyBase = ReaderT Globals Identity` (`BaseTypes.hs:796`), which every rule
  * of the ledger runs in.
  *
  * It is made of the node's two records rather than a third copy of their fields: the ledger's own
  * constants ([[LedgerGlobals]]: the supply, the network, the update quorum) and the era history
  * ([[EpochGeometry]]: `epochInfo`, the stability windows and the security parameter). The pairing
  * is by value, so a chain that learns its first Shelley epoch while it syncs ([[resolved]])
  * changes both together through [[resolved]].
  */
final case class Globals(ledger: LedgerGlobals, geometry: EpochGeometry):
  /** `networkId`: the Shelley genesis's `networkId` ([[LedgerGlobals.network]]). */
  def networkId: Network = ledger.network

  /** `systemStart`: the Shelley genesis's ([[LedgerGlobals.systemStart]]), from which the Plutus
    * script contexts' times count; the geometry's is the hard-fork combinator's.
    */
  def systemStart: SystemStart = ledger.systemStart

  /** `quorum`, a `Word64` (`BaseTypes.hs:777`, cardano-ledger f649f975): for update-system votes
    * and MIR certificates.
    */
  def quorum: Word64 = ledger.updateQuorum

  /** `maxLovelaceSupply`. */
  def maxLovelaceSupply: BigInt = ledger.maxSupply

  /** `activeSlotCoeff`, exact. */
  def activeSlotCoeff: Rational = ledger.activeSlotsCoeff

  /** `securityParameter`: the most blocks that can be rolled back. */
  def securityParameter: NonZero[Word64] = geometry.securityParam

  /** `stabilityWindow` (3k/f): protocol updates must be submitted at least twice this before an
    * epoch boundary.
    */
  def stabilityWindow: BigInt = geometry.stabilityWindow.toBigInt

  /** `getTheSlotOfNoReturn`'s slot for the epoch `epoch` ([[EpochGeometry.slotOfNoReturn]]). */
  def slotOfNoReturn(epoch: BigInt): BigInt = geometry.slotOfNoReturn(epoch)

  /** `randomnessStabilisationWindow` (4k/f): slots before the end of the epoch at which the
    * candidate nonce stops updating.
    */
  def randomnessStabilisationWindow: BigInt = geometry.randomnessStabilisationWindow.toBigInt

  /** `epochInfo`, the two functions the rules use: the epoch of a slot, and the first slot of an
    * epoch.
    */
  def epochOf(slot: BigInt): BigInt = geometry.epochOf(slot)
  def firstSlot(epoch: BigInt): BigInt = geometry.firstSlot(epoch)

  /** `maxKeyAgeEpochs` (cardano-ledger 9df9f98c `Dijkstra/Rules/Snap.hs:150-165`): the epochs a
    * registered Leios voting key is honoured for, the KES lifetime ([[LedgerGlobals.kes]]) in whole
    * epochs plus two ([[EpochInterval.ofKes]]). The reference takes the epoch's length from
    * `epochInfoPure`; the Shelley-based eras' is the genesis's fixed one ([[EpochGeometry]],
    * positive by construction), so the epoch it is measured at does not change it.
    */
  def maxKeyAgeEpochs: Either[VocabError, EpochInterval] =
    NonZero
      .from(Word64.fromUnsigned(geometry.epochLength))
      .map(EpochInterval.ofKes(ledger.kes.maxEvolutions, ledger.kes.slotsPerPeriod, _))

  /** The same constants once the chain is known to enter Shelley at `firstShelleyEpoch`. */
  def resolved(firstShelleyEpoch: BigInt): Globals =
    Globals(ledger.copy(firstEpoch = firstShelleyEpoch), geometry.resolved(firstShelleyEpoch))
