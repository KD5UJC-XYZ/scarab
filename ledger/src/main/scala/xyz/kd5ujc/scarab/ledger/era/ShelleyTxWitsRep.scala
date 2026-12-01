// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.BootstrapWitness
import xyz.kd5ujc.scarab.ledger.state.EraTag

/** The witness set the reference shares from Shelley to Mary (`newtype ShelleyTxWits era =
  * MkShelleyTxWits (MemoBytes (ShelleyTxWitsRaw era))` over `data ShelleyTxWitsRaw`, cardano-ledger
  * f649f975 `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:80-101`), with the bytes it
  * arrived as. Parameterised by what differs between the eras, the script `S`: Shelley's MultiSig
  * behind Shelley's witness set. Each era's witness set is an opaque type over it, so the
  * representation is shared and the types are not; it has no `CanEqual`, so under strict equality
  * two of its values are compared only as the same era's.
  *
  * @param bootstrap
  *   the bootstrap witnesses, one per address root ([[BootstrapWitness.set]])
  * @param scripts
  *   the era's scripts, by hash
  * @param scriptArrival
  *   the scripts' hashes in the order they arrived, each once
  */
final class ShelleyTxWitsRep[S] private[era] (
    val raw: Bytes,
    val vkeys: SortedSet[WitVKey],
    val bootstrap: Vector[BootstrapWitness],
    val scripts: SortedMap[Bytes, S],
    val scriptArrival: Vector[Bytes]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (raw, vkeys, bootstrap, scripts, scriptArrival)
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTxWitsRep[?] => fields == o.fields
    case _                      => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"ShelleyTxWitsRep($fields)"

object ShelleyTxWitsRep:
  /** The companion of an era's witness set `W`, an opaque type over this representation: its
    * fields, read only, written once for every era. Only the file that defines `W` can give the
    * evidence that `W` is the representation.
    */
  abstract class Fields[W, S](using is: W =:= ShelleyTxWitsRep[S]):
    extension (w: W)
      /** The shared representation, read only. */
      def rep: ShelleyTxWitsRep[S] = is(w)
      def raw: Bytes = is(w).raw
      def vkeys: SortedSet[WitVKey] = is(w).vkeys
      def bootstrap: Vector[BootstrapWitness] = is(w).bootstrap
      def scripts: SortedMap[Bytes, S] = is(w).scripts
      def scriptArrival: Vector[Bytes] = is(w).scriptArrival

  /** `EraTxWits` of every era whose witness set is this representation, written once as the
    * reference writes Shelley's lenses once over `ShelleyTxWits era` (`addrShelleyTxWitsL`,
    * `bootAddrShelleyTxWitsL` and `scriptShelleyTxWitsL`, `Shelley/TxWits.hs:136-159`,
    * cardano-ledger f649f975). An era's instance names its scripts' class; only its own file can
    * give the evidence that its witness set is the representation.
    */
  final class Instance[E <: EraTag](scripts: EraScript[E])(using
      rep: TxWits[E] =:= ShelleyTxWitsRep[Script[E]]
  ) extends EraTxWits[E]:
    override def scriptsOf: EraScript[E] = scripts
    override def addrTxWits(wits: TxWits[E]): SortedSet[WitVKey] = rep(wits).vkeys
    override def bootAddrTxWits(wits: TxWits[E]): Vector[BootstrapWitness] = rep(wits).bootstrap
    override def scriptTxWits(wits: TxWits[E]): SortedMap[Bytes, Script[E]] = rep(wits).scripts
    override def scriptTxWitsArrival(wits: TxWits[E]): Vector[Bytes] = rep(wits).scriptArrival
