// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.BootstrapWitness
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  Dijkstra,
  EraTag,
  Mary,
  Shelley
}

/** The witnesses every era's witness set has (`EraTxWits`, cardano-ledger f649f975
  * `libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:503-527`): key witnesses, bootstrap
  * witnesses and scripts by hash. Its superclass `EraScript era` is a member ([[scriptsOf]]).
  */
trait EraTxWits[E <: EraTag]:
  /** The scripts' class (the superclass `EraScript era`). */
  def scriptsOf: EraScript[E]

  /** `addrTxWitsL`. */
  def addrTxWits(wits: TxWits[E]): SortedSet[WitVKey]

  /** `bootAddrTxWitsL`. */
  def bootAddrTxWits(wits: TxWits[E]): Vector[BootstrapWitness]

  /** `scriptTxWitsL`: by hash. */
  def scriptTxWits(wits: TxWits[E]): SortedMap[Bytes, Script[E]]

  /** The hashes of [[scriptTxWits]] in the order the scripts arrived, each once: the node's own,
    * which no rule's verdict reads, only the choice of the first script a decoder gives no verdict
    * for (the reference's decoding always gives one), as the removed flat checks chose it.
    */
  def scriptTxWitsArrival(wits: TxWits[E]): Vector[Bytes]

/** The datums and redeemers of a witness set, from Alonzo (`AlonzoEraTxWits`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:480-483`, cardano-ledger f649f975), whose
  * scripts have Plutus scripts (the superclass `AlonzoEraScript era`).
  */
trait AlonzoEraTxWits[E <: EraTag] extends EraTxWits[E]:
  override def scriptsOf: AlonzoEraScript[E]

  /** `datsTxWitsL`: the datums, with the bytes they arrived as, each decoded. */
  def datsTxWits(wits: TxWits[E]): TxDats

  /** `rdmrsTxWitsL`: the redeemers by the era's purpose, with the bytes they arrived as, each
    * decoded.
    */
  def rdmrsTxWits(wits: TxWits[E]): Redeemers[PlutusPurpose[AsIx, E]]

/** The instances of each era, the one place that lists the eras having each witness class. */
object EraTxWits:
  /** `keyHashWitnessesTxWits` (`Core.hs:538-545`, cardano-ledger f649f975): the hashes of the keys
    * the witnesses provide, a key witness's key and a bootstrap witness's address root
    * (`bootstrapWitKeyHash`).
    */
  def keyHashWitnessesTxWits[E <: EraTag](wits: TxWits[E])(using w: EraTxWits[E]): Set[Bytes] =
    w.addrTxWits(wits).map(_.keyHash) ++ w.bootAddrTxWits(wits).map(_.addressRoot)

  given shelley: EraTxWits[Shelley] =
    xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTxWits.instance

  given allegra: EraTxWits[Allegra] =
    xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTxWits.instance

  given mary: EraTxWits[Mary] =
    xyz.kd5ujc.scarab.ledger.era.mary.MaryTxWits.instance

  given alonzo: AlonzoEraTxWits[Alonzo] =
    xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTxWits.instance

  given babbage: AlonzoEraTxWits[Babbage] =
    xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTxWits.instance

  given conway: AlonzoEraTxWits[Conway] =
    xyz.kd5ujc.scarab.ledger.era.conway.ConwayTxWits.instance

  given dijkstra: AlonzoEraTxWits[Dijkstra] =
    xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxWits.instance
