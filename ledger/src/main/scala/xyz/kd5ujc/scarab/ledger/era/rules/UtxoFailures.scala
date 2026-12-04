// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.Order
import cats.data.{NonEmptyList, NonEmptyMap, NonEmptySet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Address, TxIn, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W16
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.state.{
  AccountAddress,
  Allegra,
  Alonzo,
  Babbage,
  Coin,
  Conway,
  DeltaCoin,
  Dijkstra,
  EraTag,
  Mary,
  Shelley
}
import xyz.kd5ujc.scarab.plutus.ExUnits

// The failures of UTXO as the reference declares them (cardano-ledger f649f975, the `Rules/Utxo.hs`
// of Shelley, Allegra, Alonzo, Babbage and Conway): each era's own type, parameterised by the era as
// the reference's `data ... era` is, with the injections that carry one era's failures into a later
// era's (`InjectRuleFailure "UTXO"`). A predicate reports the failure type of the era that defines
// it, and the rule that runs it injects it into its own. At cardano-ledger 29a7d656 and 9df9f98c the
// types are the same but for the derived `Ord` instances and Alonzo's and Conway's units, held as
// `OrdExUnits` for that `Ord`; Shelley's injection into Allegra differs ([[AllegraUtxo]]).

/** The order of the sets the failures hold: `TxIn` 's is the reference's derived one, as is
  * `AccountAddress` 's, in its companion. An address is held by the bytes it was read from, whose
  * order is the bytes', where the reference collects decoded addresses (`Set Addr`, equal by value;
  * the Gap of `validateWrongNetwork`, #796).
  */
private[rules] given txInOrder: Order[TxIn] = Order.fromOrdering
private[rules] given addressOrder: Order[Address] =
  Order.by[Address, Bytes](_.raw)(using Order.fromOrdering)

/** `data ShelleyUtxoPredFailure era` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:
  * 166-189`, cardano-ledger f649f975): the failures Shelley's UTXO predicates report.
  */
enum ShelleyUtxoPredFailure[E <: EraTag]:
  case BadInputsUTxO(inputs: NonEmptySet[TxIn])

  /** The time to live (supplied) and the slot (expected). */
  case ExpiredUTxO(mismatch: Mismatch[RelLTEQ, BigInt])
  case MaxTxSizeUTxO(mismatch: Mismatch[RelLTEQ, BigInt])
  case InputSetEmptyUTxO()
  case FeeTooSmallUTxO(mismatch: Mismatch[RelGTEQ, Coin])

  /** What is consumed (supplied) and what is produced (expected). */
  case ValueNotConservedUTxO(mismatch: Mismatch[RelEQ, Value[E]])
  case WrongNetwork(expected: Network, addresses: NonEmptySet[Address])
  case WrongNetworkWithdrawal(expected: Network, accounts: NonEmptySet[AccountAddress])
  case OutputTooSmallUTxO(outputs: NonEmptyList[TxOut[E]])
  case UpdateFailure(failure: PpupPredFailure[E])
  case OutputBootAddrAttrsTooBig(outputs: NonEmptyList[TxOut[E]])

/** `data AllegraUtxoPredFailure era` (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:
  * 66-88`, cardano-ledger f649f975).
  */
enum AllegraUtxoPredFailure[E <: EraTag]:
  case BadInputsUTxO(inputs: NonEmptySet[TxIn])
  case OutsideValidityIntervalUTxO(interval: ValidityInterval, slot: BigInt)
  case MaxTxSizeUTxO(mismatch: Mismatch[RelLTEQ, BigInt])
  case InputSetEmptyUTxO()
  case FeeTooSmallUTxO(mismatch: Mismatch[RelGTEQ, Coin])
  case ValueNotConservedUTxO(mismatch: Mismatch[RelEQ, Value[E]])
  case WrongNetwork(expected: Network, addresses: NonEmptySet[Address])
  case WrongNetworkWithdrawal(expected: Network, accounts: NonEmptySet[AccountAddress])
  case OutputTooSmallUTxO(outputs: NonEmptyList[TxOut[E]])
  case UpdateFailure(failure: PpupPredFailure[E])
  case OutputBootAddrAttrsTooBig(outputs: NonEmptyList[TxOut[E]])
  case OutputTooBigUTxO(outputs: NonEmptyList[TxOut[E]])

/** `data AlonzoUtxoPredFailure era` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:
  * 120-174`, cardano-ledger f649f975).
  */
enum AlonzoUtxoPredFailure[E <: EraTag]:
  case BadInputsUTxO(inputs: NonEmptySet[TxIn])
  case OutsideValidityIntervalUTxO(interval: ValidityInterval, slot: BigInt)
  case MaxTxSizeUTxO(mismatch: Mismatch[RelLTEQ, BigInt])
  case InputSetEmptyUTxO()
  case FeeTooSmallUTxO(mismatch: Mismatch[RelGTEQ, Coin])
  case ValueNotConservedUTxO(mismatch: Mismatch[RelEQ, Value[E]])
  case WrongNetwork(expected: Network, addresses: NonEmptySet[Address])
  case WrongNetworkWithdrawal(expected: Network, accounts: NonEmptySet[AccountAddress])
  case OutputTooSmallUTxO(outputs: NonEmptyList[TxOut[E]])
  case UtxosFailure(failure: UtxosPredFailure[E])
  case OutputBootAddrAttrsTooBig(outputs: NonEmptyList[TxOut[E]])

  /** Each output with the size of its value and the parameters' maximum. */
  case OutputTooBigUTxO(outputs: NonEmptyList[(Int, Int, TxOut[E])])

  /** The balance (a `DeltaCoin`) and the collateral the fee requires. */
  case InsufficientCollateral(balance: DeltaCoin, required: Coin)
  case ScriptsNotPaidUTxO(outputs: NonEmptyMap[TxIn, TxOut[E]])
  case ExUnitsTooBigUTxO(mismatch: Mismatch[RelLTEQ, ExUnits])
  case CollateralContainsNonADA(value: Value[E])

  /** The body's network (supplied) and the node's (expected). */
  case WrongNetworkInTxBody(mismatch: Mismatch[RelEQ, Network])
  case OutsideForecast(slot: BigInt)

  /** The number of collateral inputs, narrowed to a `Word16`, and the parameters' maximum. */
  case TooManyCollateralInputs(mismatch: Mismatch[RelLTEQ, Unsigned[W16]])
  case NoCollateralInputs()

/** `data BabbageUtxoPredFailure era` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:
  * 83-97`, cardano-ledger f649f975).
  */
enum BabbageUtxoPredFailure[E <: EraTag]:
  case AlonzoInBabbageUtxoPredFailure(failure: AlonzoUtxoPredFailure[E])

  /** The collateral provided (a `DeltaCoin`) and the total the body declares. */
  case IncorrectTotalCollateralField(provided: DeltaCoin, declared: Coin)

  /** Each output with its least lovelace. */
  case BabbageOutputTooSmallUTxO(outputs: NonEmptyList[(TxOut[E], Coin)])
  case BabbageNonDisjointRefInputs(inputs: NonEmptyList[TxIn])

/** `data ConwayUtxoPredFailure era` (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxo.hs:
  * 72-144`, cardano-ledger f649f975), its constructors in the reference's order, which is their tag
  * (`:311-333`).
  */
enum ConwayUtxoPredFailure[E <: EraTag]:
  case UtxosFailure(failure: UtxosPredFailure[E])
  case BadInputsUTxO(inputs: NonEmptySet[TxIn])
  case OutsideValidityIntervalUTxO(interval: ValidityInterval, slot: BigInt)
  case MaxTxSizeUTxO(mismatch: Mismatch[RelLTEQ, BigInt])
  case InputSetEmptyUTxO()
  case FeeTooSmallUTxO(mismatch: Mismatch[RelGTEQ, Coin])
  case ValueNotConservedUTxO(mismatch: Mismatch[RelEQ, Value[E]])
  case WrongNetwork(expected: Network, addresses: NonEmptySet[Address])
  case WrongNetworkWithdrawal(expected: Network, accounts: NonEmptySet[AccountAddress])
  case OutputTooSmallUTxO(outputs: NonEmptyList[TxOut[E]])
  case OutputBootAddrAttrsTooBig(outputs: NonEmptyList[TxOut[E]])
  case OutputTooBigUTxO(outputs: NonEmptyList[(Int, Int, TxOut[E])])
  case InsufficientCollateral(balance: DeltaCoin, required: Coin)
  case ScriptsNotPaidUTxO(outputs: NonEmptyMap[TxIn, TxOut[E]])
  case ExUnitsTooBigUTxO(mismatch: Mismatch[RelLTEQ, ExUnits])
  case CollateralContainsNonADA(value: Value[E])
  case WrongNetworkInTxBody(mismatch: Mismatch[RelEQ, Network])
  case OutsideForecast(slot: BigInt)
  case TooManyCollateralInputs(mismatch: Mismatch[RelLTEQ, Unsigned[W16]])
  case NoCollateralInputs()
  case IncorrectTotalCollateralField(provided: DeltaCoin, declared: Coin)
  case BabbageOutputTooSmallUTxO(outputs: NonEmptyList[(TxOut[E], Coin)])
  case BabbageNonDisjointRefInputs(inputs: NonEmptyList[TxIn])

object ConwayUtxoPredFailure:
  given [E <: EraTag]: CanEqual[ConwayUtxoPredFailure[E], ConwayUtxoPredFailure[E]] =
    CanEqual.derived

/** `EraRuleFailure "UTXO" era`: Shelley's is its own (`Shelley/Rules/Utxo.hs:191`, cardano-ledger
  * f649f975), as are Allegra's (`Allegra/Rules/Utxo.hs:90`), Alonzo's (`Alonzo/Rules/Utxo.hs:176`),
  * Babbage's (`Babbage/Rules/Utxo.hs:100`), Conway's (`Conway/Rules/Utxo.hs:146`, cardano-ledger
  * f649f975) and Dijkstra's (`Dijkstra/Rules/Utxo.hs:172`, cardano-ledger 9df9f98c); Mary's is
  * Allegra's (`Mary/Rules/Utxo.hs:14`, cardano-ledger f649f975), as Mary runs Allegra's UTXO. Each
  * era adds its case with its rule.
  */
type UtxoPredFailure[E <: EraTag] = E match
  case Shelley  => ShelleyUtxoPredFailure[Shelley]
  case Allegra  => AllegraUtxoPredFailure[Allegra]
  case Mary     => AllegraUtxoPredFailure[Mary]
  case Alonzo   => AlonzoUtxoPredFailure[Alonzo]
  case Babbage  => BabbageUtxoPredFailure[Babbage]
  case Conway   => ConwayUtxoPredFailure[Conway]
  case Dijkstra => DijkstraUtxoPredFailure[Dijkstra]

/** `InjectRuleFailure "UTXO" f era` (`Core/Era.hs:120-126`, cardano-ledger f649f975): how era `E`
  * reports a failure `F` of a UTXO predicate defined in an earlier era, or its own. One instance
  * per era and failure type, in the companion. Shelley's differs by reference build, so it is a
  * value of the rule's context ([[InjectShelleyUtxoFailure]]).
  *
  * It is contravariant in `F`: an instance over a failure type serves every narrower type. Where
  * the reference's injection is partial (`error "Impossible"` on a constructor its rule never
  * reaches), the era's instance is over the union of the constructors its rule does reach, each
  * predicate declaring the constructors it reports ([[DijkstraUtxo]]), so every instance is total.
  */
trait InjectUtxoFailure[-F, E <: EraTag]:
  def injectFailure(failure: F): UtxoPredFailure[E]

object InjectUtxoFailure:
  /** `instance InjectRuleFailure "UTXO" ShelleyUtxoPredFailure ShelleyEra`
    * (`Shelley/Rules/Utxo.hs:193`, cardano-ledger f649f975): the identity.
    */
  given shelley: InjectUtxoFailure[ShelleyUtxoPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyUtxoPredFailure[Shelley]): UtxoPredFailure[Shelley] = failure

  /** `Shelley/Rules/Utxo.hs:195-196`, cardano-ledger f649f975: `UpdateFailure`. */
  given shelleyPpup: InjectUtxoFailure[ShelleyPpupPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyPpupPredFailure[Shelley]): UtxoPredFailure[Shelley] =
      ShelleyUtxoPredFailure.UpdateFailure(failure)

  /** `instance InjectRuleFailure "UTXO" AllegraUtxoPredFailure AllegraEra`
    * (`Allegra/Rules/Utxo.hs:92`, cardano-ledger f649f975): the identity. Shelley's failures are
    * injected by build ([[AllegraUtxo.injectShelleyFailure]]).
    */
  given allegra: InjectUtxoFailure[AllegraUtxoPredFailure[Allegra], Allegra] with
    def injectFailure(failure: AllegraUtxoPredFailure[Allegra]): UtxoPredFailure[Allegra] = failure

  /** `Allegra/Rules/Utxo.hs:94-95`, cardano-ledger f649f975: `UpdateFailure`. */
  given allegraPpup: InjectUtxoFailure[ShelleyPpupPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyPpupPredFailure[Allegra]): UtxoPredFailure[Allegra] =
      AllegraUtxoPredFailure.UpdateFailure(failure)

  /** `instance InjectRuleFailure "UTXO" Allegra.AllegraUtxoPredFailure MaryEra`
    * (`Mary/Rules/Utxo.hs:16`, cardano-ledger f649f975): the identity. Shelley's failures are
    * injected by build ([[MaryUtxo.injectShelleyFailure]]).
    */
  given mary: InjectUtxoFailure[AllegraUtxoPredFailure[Mary], Mary] with
    def injectFailure(failure: AllegraUtxoPredFailure[Mary]): UtxoPredFailure[Mary] = failure

  /** `Mary/Rules/Utxo.hs:21-22`, cardano-ledger f649f975: `Allegra.UpdateFailure`. */
  given maryPpup: InjectUtxoFailure[ShelleyPpupPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyPpupPredFailure[Mary]): UtxoPredFailure[Mary] =
      AllegraUtxoPredFailure.UpdateFailure(failure)

  /** `instance InjectRuleFailure "UTXO" AlonzoUtxoPredFailure AlonzoEra`
    * (`Alonzo/Rules/Utxo.hs:178`, cardano-ledger f649f975): the identity.
    */
  given alonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: AlonzoUtxoPredFailure[Alonzo]): UtxoPredFailure[Alonzo] = failure

  /** `Alonzo/Rules/Utxo.hs:180-181`, cardano-ledger f649f975: `UtxosFailure . injectFailure`,
    * PPUP's failure made UTXOS's ([[InjectUtxosFailure]]).
    */
  given alonzoPpup: InjectUtxoFailure[ShelleyPpupPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyPpupPredFailure[Alonzo]): UtxoPredFailure[Alonzo] =
      AlonzoUtxoPredFailure.UtxosFailure(InjectUtxosFailure.alonzoPpup.injectFailure(failure))

  /** `Alonzo/Rules/Utxo.hs:186-187`, cardano-ledger f649f975: `allegraToAlonzoUtxoPredFailure`. */
  given alonzoAllegra: InjectUtxoFailure[AllegraUtxoPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: AllegraUtxoPredFailure[Alonzo]): UtxoPredFailure[Alonzo] =
      AlonzoUtxo.allegraToAlonzoUtxoPredFailure[Alonzo](failure)

  /** `Alonzo/Rules/Utxo.hs:189-190`, cardano-ledger f649f975: `UtxosFailure`. */
  given alonzoUtxos: InjectUtxoFailure[AlonzoUtxosPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: AlonzoUtxosPredFailure[Alonzo]): UtxoPredFailure[Alonzo] =
      AlonzoUtxoPredFailure.UtxosFailure(failure)

  /** `instance InjectRuleFailure "UTXO" BabbageUtxoPredFailure BabbageEra`
    * (`Babbage/Rules/Utxo.hs:102`, cardano-ledger f649f975): the identity.
    */
  given babbage: InjectUtxoFailure[BabbageUtxoPredFailure[Babbage], Babbage] with
    def injectFailure(failure: BabbageUtxoPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Utxo.hs:104-105`, cardano-ledger f649f975: `AlonzoInBabbageUtxoPredFailure`. */
  given babbageAlonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[Babbage], Babbage] with
    def injectFailure(failure: AlonzoUtxoPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(failure)

  /** `Babbage/Rules/Utxo.hs:107-108`, cardano-ledger f649f975: `AlonzoInBabbageUtxoPredFailure .
    * Alonzo.UtxosFailure . injectFailure`, PPUP's failure made UTXOS's ([[InjectUtxosFailure]]).
    */
  given babbagePpup: InjectUtxoFailure[ShelleyPpupPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyPpupPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxoPredFailure.UtxosFailure(InjectUtxosFailure.babbagePpup.injectFailure(failure))
      )

  /** `Babbage/Rules/Utxo.hs:116-117`, cardano-ledger f649f975: `AlonzoInBabbageUtxoPredFailure .
    * Alonzo.allegraToAlonzoUtxoPredFailure`.
    */
  given babbageAllegra: InjectUtxoFailure[AllegraUtxoPredFailure[Babbage], Babbage] with
    def injectFailure(failure: AllegraUtxoPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxo.allegraToAlonzoUtxoPredFailure[Babbage](failure)
      )

  /** `Babbage/Rules/Utxo.hs:119-120`, cardano-ledger f649f975: `AlonzoInBabbageUtxoPredFailure .
    * Alonzo.UtxosFailure`, Babbage's UTXOS failure being Alonzo's.
    */
  given babbageAlonzoUtxos: InjectUtxoFailure[AlonzoUtxosPredFailure[Babbage], Babbage] with
    def injectFailure(failure: AlonzoUtxosPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxoPredFailure.UtxosFailure(failure)
      )

  /** `instance InjectRuleFailure "UTXO" ConwayUtxoPredFailure ConwayEra` (`Conway/Rules/Utxo.hs:
    * 150`, cardano-ledger f649f975): the identity.
    */
  given conway: InjectUtxoFailure[ConwayUtxoPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayUtxoPredFailure[Conway]): UtxoPredFailure[Conway] = failure

  /** `Conway/Rules/Utxo.hs:152-153`, cardano-ledger f649f975. */
  given conwayBabbage: InjectUtxoFailure[BabbageUtxoPredFailure[Conway], Conway] with
    def injectFailure(failure: BabbageUtxoPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxo.babbageToConwayUtxoPredFailure(failure)

  /** `Conway/Rules/Utxo.hs:155-156`, cardano-ledger f649f975. */
  given conwayAlonzo: InjectUtxoFailure[AlonzoUtxoPredFailure[Conway], Conway] with
    def injectFailure(failure: AlonzoUtxoPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxo.alonzoToConwayUtxoPredFailure(failure)

  /** `Conway/Rules/Utxo.hs:163-164`, cardano-ledger f649f975. */
  given conwayAllegra: InjectUtxoFailure[AllegraUtxoPredFailure[Conway], Conway] with
    def injectFailure(failure: AllegraUtxoPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxo.allegraToConwayUtxoPredFailure[Conway](failure)

  /** `Conway/Rules/Utxo.hs:166-170`, cardano-ledger f649f975: `alonzoToConwayUtxoPredFailure .
    * Alonzo.UtxosFailure . injectFailure`, Alonzo's UTXOS failure made Conway's UTXOS failure
    * ([[InjectAlonzoUtxos]]) and wrapped as UTXO's.
    */
  given conwayAlonzoUtxos: InjectUtxoFailure[AlonzoUtxosPredFailure[Conway], Conway] with
    def injectFailure(failure: AlonzoUtxosPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxo.alonzoToConwayUtxoPredFailure(
        AlonzoUtxoPredFailure.UtxosFailure[Conway](InjectAlonzoUtxos.conway.injectFailure(failure))
      )

  /** `Conway/Rules/Utxo.hs:428-429`, cardano-ledger f649f975: `UtxosFailure`. */
  given conwayUtxos: InjectUtxoFailure[ConwayUtxosPredFailure[Conway], Conway] with
    def injectFailure(failure: ConwayUtxosPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxoPredFailure.UtxosFailure(failure)

  /** `instance InjectRuleFailure "UTXO" DijkstraUtxoPredFailure DijkstraEra`
    * (`Dijkstra/Rules/Utxo.hs:177`, cardano-ledger 9df9f98c): the identity.
    */
  given dijkstra: InjectUtxoFailure[DijkstraUtxoPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxoPredFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      failure

  /** `Dijkstra/Rules/Utxo.hs:179-180`, cardano-ledger 9df9f98c, on the constructors the reference
    * maps ([[DijkstraUtxo.ConwayFailure]]).
    */
  given dijkstraConway: InjectUtxoFailure[DijkstraUtxo.ConwayFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxo.ConwayFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxo.conwayToDijkstraUtxoPredFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:182-183`, cardano-ledger 9df9f98c, on the constructors Dijkstra's UTXO
    * reports.
    */
  given dijkstraBabbage: InjectUtxoFailure[DijkstraUtxo.BabbageFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxo.BabbageFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxo.babbageToDijkstraUtxoPredFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:185-186`, cardano-ledger 9df9f98c, on the constructors Dijkstra's UTXO
    * reports.
    */
  given dijkstraAlonzo: InjectUtxoFailure[DijkstraUtxo.AlonzoFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxo.AlonzoFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxo.alonzoToDijkstraUtxoPredFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:188-192`, cardano-ledger 9df9f98c, on the constructors Dijkstra's UTXO
    * reports: one injection, as Dijkstra is of one build.
    */
  given dijkstraShelley: InjectUtxoFailure[DijkstraUtxo.ShelleyFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxo.ShelleyFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxo.shelleyToDijkstraUtxoPredFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:194-195`, cardano-ledger 9df9f98c, on the constructor Dijkstra's UTXO
    * reports.
    */
  given dijkstraAllegra: InjectUtxoFailure[DijkstraUtxo.AllegraFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: DijkstraUtxo.AllegraFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxo.allegraToDijkstraUtxoPredFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:197-198`, cardano-ledger 9df9f98c: `UtxosFailure`. */
  given dijkstraUtxos: InjectUtxoFailure[ConwayUtxosPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: ConwayUtxosPredFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxoPredFailure.UtxosFailure(failure)

  /** `Dijkstra/Rules/Utxo.hs:200-205`, cardano-ledger 9df9f98c: `conwayToDijkstraUtxoPredFailure .
    * alonzoToConwayUtxoPredFailure . Alonzo.UtxosFailure . injectFailure`, whose every value is
    * `UtxosFailure` of UTXOS's failure made Conway's ([[InjectAlonzoUtxos]]).
    */
  given dijkstraAlonzoUtxos: InjectUtxoFailure[AlonzoUtxosPredFailure[Dijkstra], Dijkstra] with
    def injectFailure(failure: AlonzoUtxosPredFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxoPredFailure.UtxosFailure(InjectAlonzoUtxos.dijkstra.injectFailure(failure))

/** `Embed (UTXOS era) (UTXO era)` (`Conway/Rules/Utxo.hs:286-295`, cardano-ledger f649f975): how
  * UTXOS's failures and events sit in UTXO's (`wrapFailed`, `wrapEvent`).
  */
trait EmbedUtxosInUtxo[E <: EraTag]:
  def wrapFailed(failure: UtxosPredFailure[E]): UtxoPredFailure[E]
  def wrapEvent(event: UtxosEvent[E]): AlonzoUtxoEvent[E]

object EmbedUtxosInUtxo:
  /** Alonzo's (`Alonzo/Rules/Utxo.hs:613-622`, cardano-ledger f649f975): `UtxosFailure` and
    * `UtxosEvent`.
    */
  given alonzo: EmbedUtxosInUtxo[Alonzo] with
    def wrapFailed(failure: UtxosPredFailure[Alonzo]): UtxoPredFailure[Alonzo] =
      AlonzoUtxoPredFailure.UtxosFailure(failure)
    def wrapEvent(event: UtxosEvent[Alonzo]): AlonzoUtxoEvent[Alonzo] =
      AlonzoUtxoEvent.UtxosEvent(event)

  /** Babbage's (`Babbage/Rules/Utxo.hs:528-537`, cardano-ledger f649f975):
    * `AlonzoInBabbageUtxoPredFailure . Alonzo.UtxosFailure` and Alonzo's `UtxosEvent`.
    */
  given babbage: EmbedUtxosInUtxo[Babbage] with
    def wrapFailed(failure: UtxosPredFailure[Babbage]): UtxoPredFailure[Babbage] =
      BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure(
        AlonzoUtxoPredFailure.UtxosFailure(failure)
      )
    def wrapEvent(event: UtxosEvent[Babbage]): AlonzoUtxoEvent[Babbage] =
      AlonzoUtxoEvent.UtxosEvent(event)

  /** Conway's: `UtxosFailure` and Alonzo's `UtxosEvent`. */
  given conway: EmbedUtxosInUtxo[Conway] with
    def wrapFailed(failure: UtxosPredFailure[Conway]): UtxoPredFailure[Conway] =
      ConwayUtxoPredFailure.UtxosFailure(failure)
    def wrapEvent(event: UtxosEvent[Conway]): AlonzoUtxoEvent[Conway] =
      AlonzoUtxoEvent.UtxosEvent(event)

  /** Dijkstra's (`Dijkstra/Rules/Utxo.hs:474-482`, cardano-ledger 9df9f98c): `UtxosFailure` and
    * Alonzo's `UtxosEvent`.
    */
  given dijkstra: EmbedUtxosInUtxo[Dijkstra] with
    def wrapFailed(failure: UtxosPredFailure[Dijkstra]): UtxoPredFailure[Dijkstra] =
      DijkstraUtxoPredFailure.UtxosFailure(failure)
    def wrapEvent(event: UtxosEvent[Dijkstra]): AlonzoUtxoEvent[Dijkstra] =
      AlonzoUtxoEvent.UtxosEvent(event)

/** `Embed (PPUP era) (UTXO era)` (`Shelley/Rules/Utxo.hs:649-658`, and Allegra's, which Mary's UTXO
  * is, `Allegra/Rules/Utxo.hs:315-324`, cardano-ledger f649f975): how the UTXO of the eras that run
  * PPUP themselves, Shelley to Mary, reports PPUP's failures and events (`wrapFailed`,
  * `wrapEvent`), `Ev` being the events of that UTXO (Shelley's [[ShelleyUtxoEvent]], Allegra's
  * [[AllegraUtxoEvent]]). One instance per era, in the companion.
  */
trait EmbedPpupInUtxo[E <: EraTag, Ev]:
  def wrapFailed(failure: ShelleyPpupPredFailure[E]): UtxoPredFailure[E]
  def wrapEvent(event: ShelleyPpupEvent[E]): Ev

object EmbedPpupInUtxo:
  /** Shelley's: `wrapFailed = UpdateFailure`, `wrapEvent = UpdateEvent`
    * (`Shelley/Rules/Utxo.hs:657-658`, cardano-ledger f649f975).
    */
  given shelley: EmbedPpupInUtxo[Shelley, ShelleyUtxoEvent[Shelley]] with
    def wrapFailed(failure: ShelleyPpupPredFailure[Shelley]): UtxoPredFailure[Shelley] =
      ShelleyUtxoPredFailure.UpdateFailure(failure)
    def wrapEvent(event: ShelleyPpupEvent[Shelley]): ShelleyUtxoEvent[Shelley] =
      ShelleyUtxoEvent.UpdateEvent(event)

  /** Allegra's: `wrapFailed = UpdateFailure`, `wrapEvent = UpdateEvent`
    * (`Allegra/Rules/Utxo.hs:323-324`, cardano-ledger f649f975).
    */
  given allegra: EmbedPpupInUtxo[Allegra, AllegraUtxoEvent[Allegra]] with
    def wrapFailed(failure: ShelleyPpupPredFailure[Allegra]): UtxoPredFailure[Allegra] =
      AllegraUtxoPredFailure.UpdateFailure(failure)
    def wrapEvent(event: ShelleyPpupEvent[Allegra]): AllegraUtxoEvent[Allegra] =
      AllegraUtxoEvent.UpdateEvent(event)

  /** Mary's, Allegra's instance at Mary (`EraRule "UTXO" MaryEra = Allegra.UTXO MaryEra`,
    * `Mary/Era.hs:71`, cardano-ledger f649f975).
    */
  given mary: EmbedPpupInUtxo[Mary, AllegraUtxoEvent[Mary]] with
    def wrapFailed(failure: ShelleyPpupPredFailure[Mary]): UtxoPredFailure[Mary] =
      AllegraUtxoPredFailure.UpdateFailure(failure)
    def wrapEvent(event: ShelleyPpupEvent[Mary]): AllegraUtxoEvent[Mary] =
      AllegraUtxoEvent.UpdateEvent(event)
