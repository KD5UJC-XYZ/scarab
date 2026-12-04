// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.Order
import cats.data.{NonEmptyList, NonEmptySet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.TxIn
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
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

// The failures and events of UTXOW as the reference declares them (cardano-ledger f649f975, the
// `Rules/Utxow.hs` of Shelley, Alonzo, Babbage and Conway), each era's own type with the injections
// that carry one era's failures into a later era's (`InjectRuleFailure "UTXOW"`), as
// `UtxoFailures.scala` declares UTXO's. At cardano-ledger 29a7d656 and 9df9f98c the types are the
// same but for their derived `Ord` instances.

/** The order of the hash sets the failures hold: the bytes', as the reference's derived `Ord` of a
  * hash is.
  */
private[rules] given hashOrder: Order[Bytes] = Order.fromOrdering

/** The signers of `MIRInsufficientGenesisSigsUTXOW`, of the eras that have MIR certificates: the
  * hashes of the genesis delegates' keys that signed, `Set (KeyHash Witness)`
  * (`Shelley/Rules/Utxow.hs:121`, cardano-ledger f649f975), possibly none, in Shelley, Allegra,
  * Mary, Alonzo and Babbage.
  * Conway has none, its case no value: the reference's injection into Conway calls it impossible
  * (`shelleyToConwayUtxowPredFailure`, `Conway/Rules/Utxow.hs:303-316`, cardano-ledger f649f975),
  * which this type makes so. Dijkstra has none either (`EraRule "MIR" DijkstraEra` is
  * `VoidEraRule`, `Dijkstra/Era.hs:92-96`, cardano-ledger 9df9f98c).
  */
type MirSigners[E <: EraTag] = E match
  case Shelley  => Set[Bytes]
  case Allegra  => Set[Bytes]
  case Mary     => Set[Bytes]
  case Alonzo   => Set[Bytes]
  case Babbage  => Set[Bytes]
  case Conway   => Nothing
  case Dijkstra => Nothing

/** `data ShelleyUtxowPredFailure era` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/
  * Utxow.hs:111-132`, cardano-ledger f649f975).
  */
enum ShelleyUtxowPredFailure[E <: EraTag]:
  /** The keys of the key and bootstrap witnesses whose signature does not verify. */
  case InvalidWitnessesUTXOW(keys: NonEmptyList[Bytes])
  case MissingVKeyWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case MissingScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case ScriptWitnessNotValidatingUTXOW(hashes: NonEmptySet[Bytes])
  case UtxoFailure(failure: UtxoPredFailure[E])
  case MIRInsufficientGenesisSigsUTXOW(signers: MirSigners[E])
  case MissingTxBodyMetadataHash(hash: Bytes)
  case MissingTxMetadata(hash: Bytes)
  case ConflictingMetadataHash(mismatch: Mismatch[RelEQ, Bytes])
  case InvalidMetadata()
  case ExtraneousScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])

/** `data AlonzoUtxowPredFailure era` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:
  * 89-116`, cardano-ledger f649f975).
  */
enum AlonzoUtxowPredFailure[E <: EraTag]:
  case ShelleyInAlonzoUtxowPredFailure(failure: ShelleyUtxowPredFailure[E])

  /** The purposes with no redeemer, as items, with the hash of the script each needs. */
  case MissingRedeemers(purposes: NonEmptyList[(PlutusPurpose[AsItem, E], Bytes)])

  /** The datums missing, and the witnesses' datums. */
  case MissingRequiredDatums(missing: NonEmptySet[Bytes], received: Set[Bytes])

  /** The supplemental datums not allowed, and those allowed. */
  case NotAllowedSupplementalDatums(unallowed: NonEmptySet[Bytes], acceptable: Set[Bytes])
  case PPViewHashesDontMatch(mismatch: Mismatch[RelEQ, Option[Bytes]])
  case UnspendableUTxONoDatumHash(inputs: NonEmptySet[TxIn])
  case ExtraRedeemers(purposes: NonEmptyList[PlutusPurpose[AsIx, E]])

  /** The supplied and computed hashes, and the bytes the computed one is over. */
  case ScriptIntegrityHashMismatch(
      mismatch: Mismatch[RelEQ, Option[Bytes]],
      expected: Option[Bytes]
  )

/** `data BabbageUtxowPredFailure era` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/
  * Utxow.hs:80-94`, cardano-ledger f649f975).
  */
enum BabbageUtxowPredFailure[E <: EraTag]:
  case AlonzoInBabbageUtxowPredFailure(failure: AlonzoUtxowPredFailure[E])
  case UtxoFailure(failure: UtxoPredFailure[E])
  case MalformedScriptWitnesses(hashes: NonEmptySet[Bytes])
  case MalformedReferenceScripts(hashes: NonEmptySet[Bytes])
  case ScriptIntegrityHashMismatch(
      mismatch: Mismatch[RelEQ, Option[Bytes]],
      expected: Option[Bytes]
  )

/** `data ConwayUtxowPredFailure era` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxow.hs:
  * 58-112`, cardano-ledger f649f975), its constructors in the reference's order, which is their tag
  * (`:227-245`).
  */
enum ConwayUtxowPredFailure[E <: EraTag]:
  case UtxoFailure(failure: UtxoPredFailure[E])
  case InvalidWitnessesUTXOW(keys: NonEmptyList[Bytes])
  case MissingVKeyWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case MissingScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case ScriptWitnessNotValidatingUTXOW(hashes: NonEmptySet[Bytes])
  case MissingTxBodyMetadataHash(hash: Bytes)
  case MissingTxMetadata(hash: Bytes)
  case ConflictingMetadataHash(mismatch: Mismatch[RelEQ, Bytes])
  case InvalidMetadata()
  case ExtraneousScriptWitnessesUTXOW(hashes: NonEmptySet[Bytes])
  case MissingRedeemers(purposes: NonEmptyList[(PlutusPurpose[AsItem, E], Bytes)])
  case MissingRequiredDatums(missing: NonEmptySet[Bytes], received: Set[Bytes])
  case NotAllowedSupplementalDatums(unallowed: NonEmptySet[Bytes], acceptable: Set[Bytes])
  case PPViewHashesDontMatch(mismatch: Mismatch[RelEQ, Option[Bytes]])
  case UnspendableUTxONoDatumHash(inputs: NonEmptySet[TxIn])
  case ExtraRedeemers(purposes: NonEmptyList[PlutusPurpose[AsIx, E]])
  case MalformedScriptWitnesses(hashes: NonEmptySet[Bytes])
  case MalformedReferenceScripts(hashes: NonEmptySet[Bytes])
  case ScriptIntegrityHashMismatch(
      mismatch: Mismatch[RelEQ, Option[Bytes]],
      expected: Option[Bytes]
  )

object ShelleyUtxowPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyUtxowPredFailure[E], ShelleyUtxowPredFailure[E]] =
    CanEqual.derived

object AlonzoUtxowPredFailure:
  given [E <: EraTag]: CanEqual[AlonzoUtxowPredFailure[E], AlonzoUtxowPredFailure[E]] =
    CanEqual.derived

object BabbageUtxowPredFailure:
  given [E <: EraTag]: CanEqual[BabbageUtxowPredFailure[E], BabbageUtxowPredFailure[E]] =
    CanEqual.derived

object ConwayUtxowPredFailure:
  given [E <: EraTag]: CanEqual[ConwayUtxowPredFailure[E], ConwayUtxowPredFailure[E]] =
    CanEqual.derived

/** `EraRuleFailure "UTXOW" era`: Shelley's (`Shelley/Rules/Utxow.hs:134`, cardano-ledger
  * f649f975), which Allegra's and Mary's are (`Allegra/Rules/Utxow.hs:26`, `Mary/Rules/Utxow.hs:14`),
  * and each later era's own, Alonzo's (`Alonzo/Rules/Utxow.hs:118`), Babbage's
  * (`Babbage/Rules/Utxow.hs:96`), Conway's (`Conway/Rules/Utxow.hs:114`) and Dijkstra's
  * (`Dijkstra/Rules/Utxow.hs:145`, cardano-ledger 9df9f98c).
  */
type UtxowPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyUtxowPredFailure[Shelley]
  case Allegra  => ShelleyUtxowPredFailure[Allegra]
  case Mary     => ShelleyUtxowPredFailure[Mary]
  case Alonzo   => AlonzoUtxowPredFailure[Alonzo]
  case Babbage  => BabbageUtxowPredFailure[Babbage]
  case Conway   => ConwayUtxowPredFailure[Conway]
  case Dijkstra => DijkstraUtxowPredFailure[Dijkstra]

/** `EraRuleEvent "UTXO" era`: Conway's is Alonzo's (`Conway/Rules/Utxo.hs:148`, cardano-ledger
  * f649f975), and so is Dijkstra's (`Dijkstra/Rules/Utxo.hs:175`, cardano-ledger 9df9f98c).
  * Shelley's, Allegra's, Mary's, Alonzo's and Babbage's UTXO have no such instance at f649f975;
  * their event is the `Event` of their rule all the same: Shelley's own (`type Event (UTXO era) =
  * UtxoEvent era`, `Shelley/Rules/Utxo.hs:288`), Allegra's, which Mary's UTXO is (`type Event (UTXO
  * era) = AllegraUtxoEvent era`, `Allegra/Rules/Utxo.hs:309`), and Alonzo's (`type Event (UTXO era)
  * =AlonzoUtxoEvent era`, `Alonzo/Rules/Utxo.hs:607`; `type Event (UTXO era)=
  * Alonzo.AlonzoUtxoEvent era`, `Babbage/Rules/Utxo.hs:522`, cardano-ledger f649f975).
  */
type UtxoEvent[E <: EraTag] = E match
  case Shelley  => ShelleyUtxoEvent[Shelley]
  case Allegra  => AllegraUtxoEvent[Allegra]
  case Mary     => AllegraUtxoEvent[Mary]
  case Alonzo   => AlonzoUtxoEvent[Alonzo]
  case Babbage  => AlonzoUtxoEvent[Babbage]
  case Conway   => AlonzoUtxoEvent[Conway]
  case Dijkstra => AlonzoUtxoEvent[Dijkstra]

/** `newtype ShelleyUtxowEvent era` (`Shelley/Rules/Utxow.hs:144-146`, cardano-ledger f649f975). */
enum ShelleyUtxowEvent[E <: EraTag]:
  case UtxoEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.UtxoEvent[E])

/** `newtype AlonzoUtxowEvent era` (`Alonzo/Rules/Utxow.hs:178-180`, cardano-ledger f649f975). */
enum AlonzoUtxowEvent[E <: EraTag]:
  case WrappedShelleyEraEvent(event: ShelleyUtxowEvent[E])

/** `EraRuleEvent "UTXOW" era`: Conway's is Alonzo's (`Conway/Rules/Utxow.hs:116`, cardano-ledger
  * f649f975), and so is Dijkstra's (`Dijkstra/Rules/Utxow.hs:147`, cardano-ledger 9df9f98c).
  * Shelley's, Allegra's, Mary's, Alonzo's and Babbage's UTXOW have no such instance at f649f975;
  * their event is the `Event` of their rule all the same: Shelley's, which Allegra's and Mary's UTXOW
  * is (`type Event (UTXOW era) = ShelleyUtxowEvent era`, `Shelley/Rules/Utxow.hs:361`,
  * `Allegra/Rules/Utxow.hs:65`), and Alonzo's (`Alonzo/Rules/Utxow.hs:412`,
  * `Babbage/Rules/Utxow.hs:423`).
  */
type UtxowEvent[E <: EraTag] = E match
  case Shelley  => ShelleyUtxowEvent[Shelley]
  case Allegra  => ShelleyUtxowEvent[Allegra]
  case Mary     => ShelleyUtxowEvent[Mary]
  case Alonzo   => AlonzoUtxowEvent[Alonzo]
  case Babbage  => AlonzoUtxowEvent[Babbage]
  case Conway   => AlonzoUtxowEvent[Conway]
  case Dijkstra => AlonzoUtxowEvent[Dijkstra]

/** `InjectRuleFailure "UTXOW" f era` (`Core/Era.hs:122-125`, cardano-ledger f649f975): how era `E`
  * reports a failure `F` of a UTXOW predicate defined in an earlier era, or its own. One instance
  * per era and failure type, in the companion. It is contravariant in `F`, as [[InjectUtxoFailure]]
  * is, so the identity of an era's failure type serves a predicate that declares one of its
  * constructors.
  */
trait InjectUtxowFailure[-F, E <: EraTag]:
  def injectFailure(failure: F): UtxowPredFailure[E]

object InjectUtxowFailure:
  /** `Shelley/Rules/Utxow.hs:136`, cardano-ledger f649f975: the identity. */
  given shelley: InjectUtxowFailure[ShelleyUtxowPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Shelley]): UtxowPredFailure[Shelley] =
      failure

  /** The failures of UTXO's predicates and of PPUP, each `UtxoFailure . injectFailure`
    * (`Shelley/Rules/Utxow.hs:138-142`, cardano-ledger f649f975; Shelley's UTXO failure by
    * `UtxoFailure` alone, its injection into UTXO's the identity, [[InjectUtxoFailure.shelley]]):
    * one instance for each type Shelley's UTXO injects ([[InjectUtxoFailure]]), its injection into
    * UTXO's then wrapped.
    */
  given shelleyUtxo[F](using inject: InjectUtxoFailure[F, Shelley]): InjectUtxowFailure[F, Shelley]
  with
    def injectFailure(failure: F): UtxowPredFailure[Shelley] =
      ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Allegra/Rules/Utxow.hs:28`, cardano-ledger f649f975: the identity. */
  given allegra: InjectUtxowFailure[ShelleyUtxowPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Allegra]): UtxowPredFailure[Allegra] =
      failure

  /** The failures of Allegra's UTXO predicates and of PPUP, each `Shelley.UtxoFailure .
    * injectFailure` (`Allegra/Rules/Utxow.hs:30-37`, cardano-ledger f649f975; Allegra's own UTXO
    * failure by `Shelley.UtxoFailure` alone): one instance for each type Allegra's UTXO injects
    * ([[InjectUtxoFailure]]), its injection into UTXO's then wrapped. Shelley's UTXO failures are
    * injected by the build's value (`UtxoContext`), so theirs is [[allegraShelleyUtxo]].
    */
  given allegraUtxo[F](using
      inject: InjectUtxoFailure[F, Allegra]
  ): InjectUtxowFailure[F, Allegra] with
    def injectFailure(failure: F): UtxowPredFailure[Allegra] =
      ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Allegra/Rules/Utxow.hs:33-34`, cardano-ledger f649f975: Shelley's UTXO failures by the
    * build's injection into UTXO's ([[AllegraUtxo.injectShelleyFailure]]), then wrapped.
    */
  def allegraShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Allegra]
  ): InjectUtxowFailure[ShelleyUtxoPredFailure[Allegra], Allegra] =
    new InjectUtxowFailure[ShelleyUtxoPredFailure[Allegra], Allegra]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Allegra]): UtxowPredFailure[Allegra] =
        ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Mary/Rules/Utxow.hs:16`, cardano-ledger f649f975: the identity. */
  given mary: InjectUtxowFailure[ShelleyUtxowPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Mary]): UtxowPredFailure[Mary] = failure

  /** The failures of Allegra's UTXO predicates and of PPUP in Mary, each `Shelley.UtxoFailure .
    * injectFailure` (`Mary/Rules/Utxow.hs:18-25`, cardano-ledger f649f975), as Allegra's
    * ([[allegraUtxo]]). Shelley's UTXO failures are injected by the build's value, so theirs is
    * [[maryShelleyUtxo]].
    */
  given maryUtxo[F](using inject: InjectUtxoFailure[F, Mary]): InjectUtxowFailure[F, Mary] with
    def injectFailure(failure: F): UtxowPredFailure[Mary] =
      ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Mary/Rules/Utxow.hs:21-22`, cardano-ledger f649f975: Shelley's UTXO failures by the build's
    * injection into UTXO's ([[MaryUtxo.injectShelleyFailure]]), then wrapped.
    */
  def maryShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Mary]
  ): InjectUtxowFailure[ShelleyUtxoPredFailure[Mary], Mary] =
    new InjectUtxowFailure[ShelleyUtxoPredFailure[Mary], Mary]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Mary]): UtxowPredFailure[Mary] =
        ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Alonzo/Rules/Utxow.hs:120`, cardano-ledger f649f975: the identity. */
  given alonzo: InjectUtxowFailure[AlonzoUtxowPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: AlonzoUtxowPredFailure[Alonzo]): UtxowPredFailure[Alonzo] = failure

  /** `Alonzo/Rules/Utxow.hs:122-123`, cardano-ledger f649f975. */
  given alonzoShelley: InjectUtxowFailure[ShelleyUtxowPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Alonzo]): UtxowPredFailure[Alonzo] =
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(failure)

  /** The failures of UTXO's predicates and of UTXOS, each `ShelleyInAlonzoUtxowPredFailure .
    * Shelley.UtxoFailure . injectFailure` (`Alonzo/Rules/Utxow.hs:125-138`, cardano-ledger
    * f649f975; Alonzo's own UTXO failure by the identity): one instance for each type Alonzo's UTXO
    * injects ([[InjectUtxoFailure]]), its injection into UTXO's then wrapped. Shelley's UTXO
    * failures are injected by the build's value (`UtxoContext`), so theirs is
    * [[alonzoShelleyUtxo]].
    */
  given alonzoUtxo[F](using inject: InjectUtxoFailure[F, Alonzo]): InjectUtxowFailure[F, Alonzo]
  with
    def injectFailure(failure: F): UtxowPredFailure[Alonzo] =
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
        ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))
      )

  /** `Alonzo/Rules/Utxow.hs:134-135`, cardano-ledger f649f975: Shelley's UTXO failures by the
    * build's injection into UTXO's, then wrapped.
    */
  def alonzoShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Alonzo]
  ): InjectUtxowFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo] =
    new InjectUtxowFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Alonzo]): UtxowPredFailure[Alonzo] =
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
          ShelleyUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))
        )

  /** `Babbage/Rules/Utxow.hs:98`, cardano-ledger f649f975: the identity. */
  given babbage: InjectUtxowFailure[BabbageUtxowPredFailure[Babbage], Babbage] with
    def injectFailure(failure: BabbageUtxowPredFailure[Babbage]): UtxowPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Utxow.hs:100-101`, cardano-ledger f649f975. */
  given babbageAlonzo: InjectUtxowFailure[AlonzoUtxowPredFailure[Babbage], Babbage] with
    def injectFailure(failure: AlonzoUtxowPredFailure[Babbage]): UtxowPredFailure[Babbage] =
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(failure)

  /** `Babbage/Rules/Utxow.hs:103-104`, cardano-ledger f649f975. */
  given babbageShelley: InjectUtxowFailure[ShelleyUtxowPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Babbage]): UtxowPredFailure[Babbage] =
      BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
        AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(failure)
      )

  /** The failures of UTXO's predicates and of UTXOS, each `UtxoFailure . injectFailure`
    * (`Babbage/Rules/Utxow.hs:106-122`, cardano-ledger f649f975; Babbage's own UTXO failure by the
    * identity): one instance for each type Babbage's UTXO injects ([[InjectUtxoFailure]]), its
    * injection into UTXO's then wrapped. Shelley's UTXO failures are injected by the build's value
    * (`UtxoContext`), so theirs is [[babbageShelleyUtxo]].
    */
  given babbageUtxo[F](using
      inject: InjectUtxoFailure[F, Babbage]
  ): InjectUtxowFailure[F, Babbage] with
    def injectFailure(failure: F): UtxowPredFailure[Babbage] =
      BabbageUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Babbage/Rules/Utxow.hs:118-119`, cardano-ledger f649f975: Shelley's UTXO failures by the
    * build's injection into UTXO's, then wrapped.
    */
  def babbageShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Babbage]
  ): InjectUtxowFailure[ShelleyUtxoPredFailure[Babbage], Babbage] =
    new InjectUtxowFailure[ShelleyUtxoPredFailure[Babbage], Babbage]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Babbage]): UtxowPredFailure[Babbage] =
        BabbageUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Conway/Rules/Utxow.hs:118`, cardano-ledger f649f975: the identity. */
  given conway: InjectUtxowFailure[ConwayUtxowPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayUtxowPredFailure[Conway]): UtxowPredFailure[Conway] = failure

  /** `Conway/Rules/Utxow.hs:120-121`, cardano-ledger f649f975. */
  given conwayBabbage: InjectUtxowFailure[BabbageUtxowPredFailure[Conway], Conway] with
    def injectFailure(failure: BabbageUtxowPredFailure[Conway]): UtxowPredFailure[Conway] =
      ConwayUtxow.babbageToConwayUtxowPredFailure(failure)

  /** `Conway/Rules/Utxow.hs:123-124`, cardano-ledger f649f975. */
  given conwayAlonzo: InjectUtxowFailure[AlonzoUtxowPredFailure[Conway], Conway] with
    def injectFailure(failure: AlonzoUtxowPredFailure[Conway]): UtxowPredFailure[Conway] =
      ConwayUtxow.alonzoToConwayUtxowPredFailure(failure)

  /** `Conway/Rules/Utxow.hs:126-127`, cardano-ledger f649f975. */
  given conwayShelley: InjectUtxowFailure[ShelleyUtxowPredFailure[Conway], Conway] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Conway]): UtxowPredFailure[Conway] =
      ConwayUtxow.shelleyToConwayUtxowPredFailure[Conway](failure)

  /** The failures of UTXO's predicates and of UTXOS, each `UtxoFailure . injectFailure`
    * (`Conway/Rules/Utxow.hs:129-145` and `:318-319`, cardano-ledger f649f975): one instance for
    * each type Conway's UTXO injects ([[InjectUtxoFailure]]), its injection into UTXO's then
    * wrapped. Shelley's UTXO failures are injected by the build's value (`UtxoContext`), so theirs
    * is [[conwayShelleyUtxo]].
    */
  given conwayUtxo[F](using inject: InjectUtxoFailure[F, Conway]): InjectUtxowFailure[F, Conway]
  with
    def injectFailure(failure: F): UtxowPredFailure[Conway] =
      ConwayUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Conway/Rules/Utxow.hs:141-142`, cardano-ledger f649f975: Shelley's UTXO failures by the
    * build's injection into UTXO's, then wrapped.
    */
  def conwayShelleyUtxo(
      inject: InjectShelleyUtxoFailure[Conway]
  ): InjectUtxowFailure[ShelleyUtxoPredFailure[Conway], Conway] =
    new InjectUtxowFailure[ShelleyUtxoPredFailure[Conway], Conway]:
      def injectFailure(failure: ShelleyUtxoPredFailure[Conway]): UtxowPredFailure[Conway] =
        ConwayUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

  /** `Dijkstra/Rules/Utxow.hs:149`, cardano-ledger 9df9f98c: the identity. */
  given dijkstra: InjectUtxowFailure[DijkstraUtxowPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxowPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      failure

  /** `Dijkstra/Rules/Utxow.hs:151-152`, cardano-ledger 9df9f98c. */
  given dijkstraConway: InjectUtxowFailure[ConwayUtxowPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ConwayUtxowPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      DijkstraUtxow.conwayToDijkstraUtxowPredFailure(failure)

  /** `Dijkstra/Rules/Utxow.hs:154-155`, cardano-ledger 9df9f98c. */
  given dijkstraBabbage: InjectUtxowFailure[BabbageUtxowPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: BabbageUtxowPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      DijkstraUtxow.conwayToDijkstraUtxowPredFailure(
        ConwayUtxow.babbageToConwayUtxowPredFailure(failure)
      )

  /** `Dijkstra/Rules/Utxow.hs:157-158`, cardano-ledger 9df9f98c. */
  given dijkstraAlonzo: InjectUtxowFailure[AlonzoUtxowPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: AlonzoUtxowPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      DijkstraUtxow.conwayToDijkstraUtxowPredFailure(
        ConwayUtxow.alonzoToConwayUtxowPredFailure(failure)
      )

  /** `Dijkstra/Rules/Utxow.hs:160-161`, cardano-ledger 9df9f98c: through Conway's, whose MIR case
    * has no value at Dijkstra ([[MirSigners]]).
    */
  given dijkstraShelley: InjectUtxowFailure[ShelleyUtxowPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ShelleyUtxowPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      DijkstraUtxow.conwayToDijkstraUtxowPredFailure(
        ConwayUtxow.shelleyToConwayUtxowPredFailure[Dijkstra](failure)
      )

  /** The failures of UTXO's predicates and of UTXOS, each `UtxoFailure . injectFailure`
    * (`Dijkstra/Rules/Utxow.hs:163-185`, cardano-ledger 9df9f98c): one instance for each type
    * Dijkstra's UTXO injects ([[InjectUtxoFailure]]), its injection into UTXO's then wrapped.
    */
  given dijkstraUtxo[F](using
      inject: InjectUtxoFailure[F, Dijkstra]
  ): InjectUtxowFailure[F, Dijkstra] with
    def injectFailure(failure: F): UtxowPredFailure[Dijkstra] =
      DijkstraUtxowPredFailure.UtxoFailure(inject.injectFailure(failure))

/** `Embed (UTXO era) (UTXOW era)` (`Shelley/Rules/Utxow.hs:328-337`, `Allegra/Rules/Utxow.hs:
  * 73-81`, `Alonzo/Rules/Utxow.hs:416-428`, `Babbage/Rules/Utxow.hs:427-439`,
  * `Conway/Rules/Utxow.hs:201-213`, cardano-ledger f649f975): how UTXO's failures and events sit in
  * UTXOW's (`wrapFailed`, `wrapEvent`). UTXO's event is the era's (`Event (EraRule "UTXO" era)`,
  * [[UtxoEvent]]): each instance is of one era, where the family is the type its reference
  * instance equates it with (`Event (EraRule "UTXO" era) ~ UtxoEvent era` in Shelley's, `~
  * AlonzoUtxoEvent era` from Alonzo).
  */
trait EmbedUtxoInUtxow[E <: EraTag]:
  def wrapFailed(failure: UtxoPredFailure[E]): UtxowPredFailure[E]
  def wrapEvent(event: UtxoEvent[E]): UtxowEvent[E]

object EmbedUtxoInUtxow:
  /** Shelley's: `UtxoFailure`, and `UtxoEvent`. */
  given shelley: EmbedUtxoInUtxow[Shelley] with
    def wrapFailed(failure: UtxoPredFailure[Shelley]): UtxowPredFailure[Shelley] =
      ShelleyUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Shelley]): UtxowEvent[Shelley] =
      ShelleyUtxowEvent.UtxoEvent(event)

  /** Allegra's: `Shelley.UtxoFailure`, and `Shelley.UtxoEvent`. */
  given allegra: EmbedUtxoInUtxow[Allegra] with
    def wrapFailed(failure: UtxoPredFailure[Allegra]): UtxowPredFailure[Allegra] =
      ShelleyUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Allegra]): UtxowEvent[Allegra] =
      ShelleyUtxowEvent.UtxoEvent(event)

  /** Mary's, Allegra's instance (`Allegra/Rules/Utxow.hs:73-81`, cardano-ledger
    * f649f975): `Shelley.UtxoFailure`, and
    * `Shelley.UtxoEvent`.
    */
  given mary: EmbedUtxoInUtxow[Mary] with
    def wrapFailed(failure: UtxoPredFailure[Mary]): UtxowPredFailure[Mary] =
      ShelleyUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Mary]): UtxowEvent[Mary] =
      ShelleyUtxowEvent.UtxoEvent(event)

  /** Alonzo's: `ShelleyInAlonzoUtxowPredFailure . Shelley.UtxoFailure`, and
    * `WrappedShelleyEraEvent . Shelley.UtxoEvent`.
    */
  given alonzo: EmbedUtxoInUtxow[Alonzo] with
    def wrapFailed(failure: UtxoPredFailure[Alonzo]): UtxowPredFailure[Alonzo] =
      AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(
        ShelleyUtxowPredFailure.UtxoFailure(failure)
      )
    def wrapEvent(event: UtxoEvent[Alonzo]): UtxowEvent[Alonzo] =
      AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(event))

  /** Babbage's: `UtxoFailure`, and `WrappedShelleyEraEvent . Shelley.UtxoEvent`. */
  given babbage: EmbedUtxoInUtxow[Babbage] with
    def wrapFailed(failure: UtxoPredFailure[Babbage]): UtxowPredFailure[Babbage] =
      BabbageUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Babbage]): UtxowEvent[Babbage] =
      AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(event))

  /** Conway's: `UtxoFailure`, and `WrappedShelleyEraEvent . UtxoEvent`. */
  given conway: EmbedUtxoInUtxow[Conway] with
    def wrapFailed(failure: UtxoPredFailure[Conway]): UtxowPredFailure[Conway] =
      ConwayUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Conway]): UtxowEvent[Conway] =
      AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(event))

  /** Dijkstra's (`Dijkstra/Rules/Utxow.hs:359-367`, cardano-ledger 9df9f98c): `UtxoFailure`, and
    * `WrappedShelleyEraEvent . UtxoEvent`.
    */
  given dijkstra: EmbedUtxoInUtxow[Dijkstra] with
    def wrapFailed(failure: UtxoPredFailure[Dijkstra]): UtxowPredFailure[Dijkstra] =
      DijkstraUtxowPredFailure.UtxoFailure(failure)
    def wrapEvent(event: UtxoEvent[Dijkstra]): UtxowEvent[Dijkstra] =
      AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(event))
