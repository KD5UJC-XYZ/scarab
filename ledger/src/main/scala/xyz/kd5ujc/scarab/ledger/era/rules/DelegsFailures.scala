// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import xyz.kd5ujc.scarab.ledger.era.{MIRPot, Mismatch}
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Coin,
  Credential,
  EpochNo,
  EraTag,
  Genesis,
  GenesisDelegate,
  KeyHash,
  Mary,
  Shelley,
  SlotNo,
  StakePool,
  Staking,
  VRFVerKeyHash
}

// The failures and events of Shelley's certificate rules, which the eras up to Babbage run, as the
// reference declares them (cardano-ledger f649f975,
// `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/{Delegs,Delpl,Deleg}.hs`), with each era's
// injections (Shelley's in those files, each later era's in its own
// `eras/<era>/impl/src/Cardano/Ledger/<Era>/Rules/{Delegs,Delpl,Deleg}.hs`) and the embeddings of
// each rule in the rule that runs it. POOL's are in `CertsFailures.scala`, and the family of
// DELEGS's failures (`DelegsPredFailure`) in `LedgerFailures.scala`. At 9df9f98c the types derive
// `Ord` too, and `StakeKeyAlreadyRegisteredDELEG` is `DelegAccountAlreadyRegistered`, over
// Shelley's `AccountAlreadyRegistered`, a newtype of the same credential with the same tag and
// bytes (`Shelley/Rules/Deleg.hs:84-87, 126-127`, `Allegra/Rules/Deleg.hs:16-17`,
// `Mary/Rules/Deleg.hs:16-17`, `Babbage/Rules/Deleg.hs:16-17`, cardano-ledger 9df9f98c); the era
// types of Shelley to Babbage follow the 11.1 build's ledger, which has neither.

/** `data ShelleyDelegPredFailure era` (`Shelley/Rules/Deleg.hs:89-122`, cardano-ledger f649f975),
  * its constructors in their order (tags 0 to 9, then 11 to 16, `:153-195`: tag 10 is unused).
  */
enum ShelleyDelegPredFailure[E <: EraTag]:
  case StakeKeyAlreadyRegisteredDELEG(credential: Credential[Staking])
  case StakeKeyNotRegisteredDELEG(credential: Credential[Staking])

  /** The balance left in the account. */
  case StakeKeyNonZeroAccountBalanceDELEG(coin: Coin)
  case StakeDelegationImpossibleDELEG(credential: Credential[Staking])

  /** A pool's certificate reached the rule, which it never does through DELPL. */
  case WrongCertificateTypeDELEG()
  case GenesisKeyNotInMappingDELEG(genesis: KeyHash[Genesis])
  case DuplicateGenesisDelegateDELEG(delegate: KeyHash[GenesisDelegate])

  /** The rewards the pot is to pay (supplied) and what it has (expected). */
  case InsufficientForInstantaneousRewardsDELEG(pot: MIRPot, mismatch: Mismatch[RelLTEQ, Coin])

  /** The slot (supplied) and the first slot too late for the epoch (expected). */
  case MIRCertificateTooLateinEpochDELEG(mismatch: Mismatch[RelLT, SlotNo])
  case DuplicateGenesisVRFDELEG(vrf: VRFVerKeyHash)
  case MIRTransferNotCurrentlyAllowed()
  case MIRNegativesNotCurrentlyAllowed()

  /** The amount to move (supplied) and what the pot has left (expected). */
  case InsufficientForTransferDELEG(pot: MIRPot, mismatch: Mismatch[RelLTEQ, Coin])
  case MIRProducesNegativeUpdate()

  /** The amount the certificate moves. */
  case MIRNegativeTransfer(pot: MIRPot, coin: Coin)
  case DelegateeNotRegisteredDELEG(pool: KeyHash[StakePool])

/** `newtype ShelleyDelegEvent era = DelegNewEpoch EpochNo` (`Shelley/Rules/Deleg.hs:128`,
  * cardano-ledger f649f975): the epoch after the environment's, which a MIR certificate's check of
  * its slot tells.
  */
enum ShelleyDelegEvent[E <: EraTag]:
  case DelegNewEpoch(epoch: EpochNo)

/** `data ShelleyDelplPredFailure era` (`Shelley/Rules/Delpl.hs:60-63`, cardano-ledger f649f975),
  * its constructors in the order of their tags (0 and 1, `:143-151`).
  */
enum ShelleyDelplPredFailure[E <: EraTag]:
  case PoolFailure(failure: PoolPredFailure[E])
  case DelegFailure(failure: DelegPredFailure[E])

/** `data ShelleyDelplEvent era` (`Shelley/Rules/Delpl.hs:75-77`, cardano-ledger f649f975). */
enum ShelleyDelplEvent[E <: EraTag]:
  case PoolEvent(event: PoolRuleEvent[E])
  case DelegEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.DelegEvent[E])

/** `newtype ShelleyDelegsPredFailure era = DelplFailure ...` (`Shelley/Rules/Delegs.hs:82-84`,
  * cardano-ledger f649f975), tag 1 (`:148-152`).
  */
enum ShelleyDelegsPredFailure[E <: EraTag]:
  case DelplFailure(failure: DelplPredFailure[E])

/** `newtype ShelleyDelegsEvent era = DelplEvent ...` (`Shelley/Rules/Delegs.hs:100`, cardano-ledger
  * f649f975).
  */
enum ShelleyDelegsEvent[E <: EraTag]:
  case DelplEvent(event: xyz.kd5ujc.scarab.ledger.era.rules.DelplEvent[E])

/** `EraRuleFailure "DELPL" era`: Shelley's own (`Shelley/Rules/Delpl.hs:65`), and Allegra's,
  * Mary's, Alonzo's and Babbage's are Shelley's (`Allegra/Rules/Delpl.hs:14`,
  * `Mary/Rules/Delpl.hs:14`, `Alonzo/Rules/Delpl.hs:14`, `Babbage/Rules/Delpl.hs:14`,
  * cardano-ledger f649f975). DELPL is a rule of the eras up to Babbage only.
  */
type DelplPredFailure[E <: EraTag] = E match
  case Shelley => ShelleyDelplPredFailure[Shelley]
  case Allegra => ShelleyDelplPredFailure[Allegra]
  case Mary    => ShelleyDelplPredFailure[Mary]
  case Alonzo  => ShelleyDelplPredFailure[Alonzo]
  case Babbage => ShelleyDelplPredFailure[Babbage]

/** `Event (EraRule "DELPL" era)`: every era's DELPL is Shelley's (`type instance EraRule "DELPL"
  * ShelleyEra = DELPL ShelleyEra`, `Shelley/Era.hs:197`; `type instance EraRule "DELPL" AlonzoEra =
  * Shelley.DELPL AlonzoEra`, `Alonzo/Era.hs:95`; `Allegra/Era.hs:51`, `Mary/Era.hs:41` and
  * `Babbage/Era.hs:92`, cardano-ledger f649f975), whose event is `ShelleyDelplEvent`
  * (`Shelley/Rules/Delpl.hs:132`).
  */
type DelplEvent[E <: EraTag] = E match
  case Shelley => ShelleyDelplEvent[Shelley]
  case Allegra => ShelleyDelplEvent[Allegra]
  case Mary    => ShelleyDelplEvent[Mary]
  case Alonzo  => ShelleyDelplEvent[Alonzo]
  case Babbage => ShelleyDelplEvent[Babbage]

/** `Event (EraRule "DELEGS" era)`: every era's DELEGS is Shelley's (`Shelley/Era.hs:195`,
  * `Allegra/Era.hs:49`, `Mary/Era.hs:39`, `Alonzo/Era.hs:93`, `Babbage/Era.hs:90`, cardano-ledger
  * f649f975), whose event is `ShelleyDelegsEvent` (`Shelley/Rules/Delegs.hs:138`).
  */
type DelegsEvent[E <: EraTag] = E match
  case Shelley => ShelleyDelegsEvent[Shelley]
  case Allegra => ShelleyDelegsEvent[Allegra]
  case Mary    => ShelleyDelegsEvent[Mary]
  case Alonzo  => ShelleyDelegsEvent[Alonzo]
  case Babbage => ShelleyDelegsEvent[Babbage]

/** `InjectRuleFailure "DELPL" f era` (`Shelley/Rules/Delpl.hs:67-73`,
  * `Allegra/Rules/Delpl.hs:16-22`, `Mary/Rules/Delpl.hs:16-22`, `Alonzo/Rules/Delpl.hs:16-22`,
  * `Babbage/Rules/Delpl.hs:16-22`, cardano-ledger f649f975): how era `E` 's DELPL reports a failure
  * `F` of its own or of a rule it runs. One instance per era and failure type, in the companion.
  */
trait InjectDelplFailure[F, E <: EraTag]:
  def injectFailure(failure: F): DelplPredFailure[E]

object InjectDelplFailure:
  /** `Shelley/Rules/Delpl.hs:67` (cardano-ledger f649f975): the identity. */
  given shelley: InjectDelplFailure[ShelleyDelplPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyDelplPredFailure[Shelley]): DelplPredFailure[Shelley] =
      failure

  /** `Shelley/Rules/Delpl.hs:69-70` (cardano-ledger f649f975): `PoolFailure`. */
  given shelleyPool: InjectDelplFailure[ShelleyPoolPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyPoolPredFailure[Shelley]): DelplPredFailure[Shelley] =
      ShelleyDelplPredFailure.PoolFailure(failure)

  /** `Shelley/Rules/Delpl.hs:72-73` (cardano-ledger f649f975): `DelegFailure`. */
  given shelleyDeleg: InjectDelplFailure[ShelleyDelegPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyDelegPredFailure[Shelley]): DelplPredFailure[Shelley] =
      ShelleyDelplPredFailure.DelegFailure(failure)

  /** `Allegra/Rules/Delpl.hs:16` (cardano-ledger f649f975): the identity. */
  given allegra: InjectDelplFailure[ShelleyDelplPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyDelplPredFailure[Allegra]): DelplPredFailure[Allegra] =
      failure

  /** `Allegra/Rules/Delpl.hs:18-19` (cardano-ledger f649f975): `PoolFailure`. */
  given allegraPool: InjectDelplFailure[ShelleyPoolPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyPoolPredFailure[Allegra]): DelplPredFailure[Allegra] =
      ShelleyDelplPredFailure.PoolFailure(failure)

  /** `Allegra/Rules/Delpl.hs:21-22` (cardano-ledger f649f975): `DelegFailure`. */
  given allegraDeleg: InjectDelplFailure[ShelleyDelegPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyDelegPredFailure[Allegra]): DelplPredFailure[Allegra] =
      ShelleyDelplPredFailure.DelegFailure(failure)

  /** `Mary/Rules/Delpl.hs:16` (cardano-ledger f649f975): the identity. */
  given mary: InjectDelplFailure[ShelleyDelplPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyDelplPredFailure[Mary]): DelplPredFailure[Mary] =
      failure

  /** `Mary/Rules/Delpl.hs:18-19` (cardano-ledger f649f975): `PoolFailure`. */
  given maryPool: InjectDelplFailure[ShelleyPoolPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyPoolPredFailure[Mary]): DelplPredFailure[Mary] =
      ShelleyDelplPredFailure.PoolFailure(failure)

  /** `Mary/Rules/Delpl.hs:21-22` (cardano-ledger f649f975): `DelegFailure`. */
  given maryDeleg: InjectDelplFailure[ShelleyDelegPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyDelegPredFailure[Mary]): DelplPredFailure[Mary] =
      ShelleyDelplPredFailure.DelegFailure(failure)

  /** `Alonzo/Rules/Delpl.hs:16` (cardano-ledger f649f975): the identity. */
  given alonzo: InjectDelplFailure[ShelleyDelplPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyDelplPredFailure[Alonzo]): DelplPredFailure[Alonzo] =
      failure

  /** `Alonzo/Rules/Delpl.hs:18-19` (cardano-ledger f649f975): `PoolFailure`. */
  given alonzoPool: InjectDelplFailure[ShelleyPoolPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyPoolPredFailure[Alonzo]): DelplPredFailure[Alonzo] =
      ShelleyDelplPredFailure.PoolFailure(failure)

  /** `Alonzo/Rules/Delpl.hs:21-22` (cardano-ledger f649f975): `DelegFailure`. */
  given alonzoDeleg: InjectDelplFailure[ShelleyDelegPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyDelegPredFailure[Alonzo]): DelplPredFailure[Alonzo] =
      ShelleyDelplPredFailure.DelegFailure(failure)

  /** `Babbage/Rules/Delpl.hs:16` (cardano-ledger f649f975): the identity. */
  given babbage: InjectDelplFailure[ShelleyDelplPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyDelplPredFailure[Babbage]): DelplPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Delpl.hs:18-19` (cardano-ledger f649f975): `PoolFailure`. */
  given babbagePool: InjectDelplFailure[ShelleyPoolPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyPoolPredFailure[Babbage]): DelplPredFailure[Babbage] =
      ShelleyDelplPredFailure.PoolFailure(failure)

  /** `Babbage/Rules/Delpl.hs:21-22` (cardano-ledger f649f975): `DelegFailure`. */
  given babbageDeleg: InjectDelplFailure[ShelleyDelegPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyDelegPredFailure[Babbage]): DelplPredFailure[Babbage] =
      ShelleyDelplPredFailure.DelegFailure(failure)

/** `InjectRuleFailure "DELEGS" f era` (`Shelley/Rules/Delegs.hs:89-98`, and each later era's
  * `Rules/Delegs.hs:15-24`, `Babbage/Rules/Delegs.hs:15-24` among them, cardano-ledger f649f975):
  * how era `E` 's DELEGS reports a failure `F` of its own or of a rule below it, DELPL's
  * `DelplFailure . injectFailure`.
  */
trait InjectDelegsFailure[F, E <: EraTag]:
  def injectFailure(failure: F): DelegsPredFailure[E]

object InjectDelegsFailure:
  /** `Shelley/Rules/Delegs.hs:89` (cardano-ledger f649f975): the identity. */
  given shelley: InjectDelegsFailure[ShelleyDelegsPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyDelegsPredFailure[Shelley]): DelegsPredFailure[Shelley] =
      failure

  /** `Shelley/Rules/Delegs.hs:91-92` (cardano-ledger f649f975): DELPL's failure, `DelplFailure`. */
  given shelleyDelpl: InjectDelegsFailure[ShelleyDelplPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyDelplPredFailure[Shelley]): DelegsPredFailure[Shelley] =
      ShelleyDelegsPredFailure.DelplFailure(failure)

  /** `Shelley/Rules/Delegs.hs:94-95` (cardano-ledger f649f975): POOL's failure,
    * `DelplFailure . injectFailure`.
    */
  given shelleyPool: InjectDelegsFailure[ShelleyPoolPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyPoolPredFailure[Shelley]): DelegsPredFailure[Shelley] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.shelleyPool.injectFailure(failure))

  /** `Shelley/Rules/Delegs.hs:97-98` (cardano-ledger f649f975): DELEG's failure,
    * `DelplFailure . injectFailure`.
    */
  given shelleyDeleg: InjectDelegsFailure[ShelleyDelegPredFailure[Shelley], Shelley] with
    def injectFailure(failure: ShelleyDelegPredFailure[Shelley]): DelegsPredFailure[Shelley] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.shelleyDeleg.injectFailure(failure))

  /** `Allegra/Rules/Delegs.hs:15` (cardano-ledger f649f975): the identity. */
  given allegra: InjectDelegsFailure[ShelleyDelegsPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyDelegsPredFailure[Allegra]): DelegsPredFailure[Allegra] =
      failure

  /** `Allegra/Rules/Delegs.hs:17-18` (cardano-ledger f649f975): DELPL's failure, `DelplFailure`. */
  given allegraDelpl: InjectDelegsFailure[ShelleyDelplPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyDelplPredFailure[Allegra]): DelegsPredFailure[Allegra] =
      ShelleyDelegsPredFailure.DelplFailure(failure)

  /** `Allegra/Rules/Delegs.hs:20-21` (cardano-ledger f649f975): POOL's failure,
    * `DelplFailure . injectFailure`.
    */
  given allegraPool: InjectDelegsFailure[ShelleyPoolPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyPoolPredFailure[Allegra]): DelegsPredFailure[Allegra] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.allegraPool.injectFailure(failure))

  /** `Allegra/Rules/Delegs.hs:23-24` (cardano-ledger f649f975): DELEG's failure,
    * `DelplFailure . injectFailure`.
    */
  given allegraDeleg: InjectDelegsFailure[ShelleyDelegPredFailure[Allegra], Allegra] with
    def injectFailure(failure: ShelleyDelegPredFailure[Allegra]): DelegsPredFailure[Allegra] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.allegraDeleg.injectFailure(failure))

  /** `Mary/Rules/Delegs.hs:15` (cardano-ledger f649f975): the identity. */
  given mary: InjectDelegsFailure[ShelleyDelegsPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyDelegsPredFailure[Mary]): DelegsPredFailure[Mary] =
      failure

  /** `Mary/Rules/Delegs.hs:17-18` (cardano-ledger f649f975): DELPL's failure, `DelplFailure`. */
  given maryDelpl: InjectDelegsFailure[ShelleyDelplPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyDelplPredFailure[Mary]): DelegsPredFailure[Mary] =
      ShelleyDelegsPredFailure.DelplFailure(failure)

  /** `Mary/Rules/Delegs.hs:20-21` (cardano-ledger f649f975): POOL's failure,
    * `DelplFailure . injectFailure`.
    */
  given maryPool: InjectDelegsFailure[ShelleyPoolPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyPoolPredFailure[Mary]): DelegsPredFailure[Mary] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.maryPool.injectFailure(failure))

  /** `Mary/Rules/Delegs.hs:23-24` (cardano-ledger f649f975): DELEG's failure,
    * `DelplFailure . injectFailure`.
    */
  given maryDeleg: InjectDelegsFailure[ShelleyDelegPredFailure[Mary], Mary] with
    def injectFailure(failure: ShelleyDelegPredFailure[Mary]): DelegsPredFailure[Mary] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.maryDeleg.injectFailure(failure))

  /** `Alonzo/Rules/Delegs.hs:15` (cardano-ledger f649f975): the identity. */
  given alonzo: InjectDelegsFailure[ShelleyDelegsPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyDelegsPredFailure[Alonzo]): DelegsPredFailure[Alonzo] =
      failure

  /** `Alonzo/Rules/Delegs.hs:17-18` (cardano-ledger f649f975): DELPL's failure, `DelplFailure`. */
  given alonzoDelpl: InjectDelegsFailure[ShelleyDelplPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyDelplPredFailure[Alonzo]): DelegsPredFailure[Alonzo] =
      ShelleyDelegsPredFailure.DelplFailure(failure)

  /** `Alonzo/Rules/Delegs.hs:20-21` (cardano-ledger f649f975): POOL's failure,
    * `DelplFailure . injectFailure`.
    */
  given alonzoPool: InjectDelegsFailure[ShelleyPoolPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyPoolPredFailure[Alonzo]): DelegsPredFailure[Alonzo] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.alonzoPool.injectFailure(failure))

  /** `Alonzo/Rules/Delegs.hs:23-24` (cardano-ledger f649f975): DELEG's failure,
    * `DelplFailure . injectFailure`.
    */
  given alonzoDeleg: InjectDelegsFailure[ShelleyDelegPredFailure[Alonzo], Alonzo] with
    def injectFailure(failure: ShelleyDelegPredFailure[Alonzo]): DelegsPredFailure[Alonzo] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.alonzoDeleg.injectFailure(failure))

  /** `Babbage/Rules/Delegs.hs:15` (cardano-ledger f649f975): the identity. */
  given babbage: InjectDelegsFailure[ShelleyDelegsPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyDelegsPredFailure[Babbage]): DelegsPredFailure[Babbage] =
      failure

  /** `Babbage/Rules/Delegs.hs:17-18` (cardano-ledger f649f975): DELPL's failure, `DelplFailure`. */
  given babbageDelpl: InjectDelegsFailure[ShelleyDelplPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyDelplPredFailure[Babbage]): DelegsPredFailure[Babbage] =
      ShelleyDelegsPredFailure.DelplFailure(failure)

  /** `Babbage/Rules/Delegs.hs:20-21` (cardano-ledger f649f975): POOL's failure,
    * `DelplFailure . injectFailure`.
    */
  given babbagePool: InjectDelegsFailure[ShelleyPoolPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyPoolPredFailure[Babbage]): DelegsPredFailure[Babbage] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.babbagePool.injectFailure(failure))

  /** `Babbage/Rules/Delegs.hs:23-24` (cardano-ledger f649f975): DELEG's failure,
    * `DelplFailure . injectFailure`.
    */
  given babbageDeleg: InjectDelegsFailure[ShelleyDelegPredFailure[Babbage], Babbage] with
    def injectFailure(failure: ShelleyDelegPredFailure[Babbage]): DelegsPredFailure[Babbage] =
      ShelleyDelegsPredFailure.DelplFailure(InjectDelplFailure.babbageDeleg.injectFailure(failure))

/** `Embed (Shelley.POOL era) (DELPL era)` and `Embed (DELEG era) (DELPL era)`
  * (`Shelley/Rules/Delpl.hs:205-228`, cardano-ledger f649f975): how the failures and events of the
  * rules DELPL runs sit in DELPL's, `PoolFailure` with `PoolEvent` and `DelegFailure` with
  * `DelegEvent`.
  */
trait EmbedInDelpl[E <: EraTag]:
  def wrapPoolFailed(failure: PoolPredFailure[E]): ShelleyDelplPredFailure[E]
  def wrapPoolEvent(event: PoolRuleEvent[E]): ShelleyDelplEvent[E]
  def wrapDelegFailed(failure: ShelleyDelegPredFailure[E]): ShelleyDelplPredFailure[E]
  def wrapDelegEvent(event: ShelleyDelegEvent[E]): ShelleyDelplEvent[E]

object EmbedInDelpl:
  given shelley: EmbedInDelpl[Shelley] with
    def wrapPoolFailed(failure: PoolPredFailure[Shelley]): ShelleyDelplPredFailure[Shelley] =
      ShelleyDelplPredFailure.PoolFailure(failure)
    def wrapPoolEvent(event: PoolRuleEvent[Shelley]): ShelleyDelplEvent[Shelley] =
      ShelleyDelplEvent.PoolEvent(event)
    def wrapDelegFailed(
        failure: ShelleyDelegPredFailure[Shelley]
    ): ShelleyDelplPredFailure[Shelley] = ShelleyDelplPredFailure.DelegFailure(failure)
    def wrapDelegEvent(event: ShelleyDelegEvent[Shelley]): ShelleyDelplEvent[Shelley] =
      ShelleyDelplEvent.DelegEvent(event)

  given allegra: EmbedInDelpl[Allegra] with
    def wrapPoolFailed(failure: PoolPredFailure[Allegra]): ShelleyDelplPredFailure[Allegra] =
      ShelleyDelplPredFailure.PoolFailure(failure)
    def wrapPoolEvent(event: PoolRuleEvent[Allegra]): ShelleyDelplEvent[Allegra] =
      ShelleyDelplEvent.PoolEvent(event)
    def wrapDelegFailed(
        failure: ShelleyDelegPredFailure[Allegra]
    ): ShelleyDelplPredFailure[Allegra] = ShelleyDelplPredFailure.DelegFailure(failure)
    def wrapDelegEvent(event: ShelleyDelegEvent[Allegra]): ShelleyDelplEvent[Allegra] =
      ShelleyDelplEvent.DelegEvent(event)

  given mary: EmbedInDelpl[Mary] with
    def wrapPoolFailed(failure: PoolPredFailure[Mary]): ShelleyDelplPredFailure[Mary] =
      ShelleyDelplPredFailure.PoolFailure(failure)
    def wrapPoolEvent(event: PoolRuleEvent[Mary]): ShelleyDelplEvent[Mary] =
      ShelleyDelplEvent.PoolEvent(event)
    def wrapDelegFailed(
        failure: ShelleyDelegPredFailure[Mary]
    ): ShelleyDelplPredFailure[Mary] = ShelleyDelplPredFailure.DelegFailure(failure)
    def wrapDelegEvent(event: ShelleyDelegEvent[Mary]): ShelleyDelplEvent[Mary] =
      ShelleyDelplEvent.DelegEvent(event)

  given alonzo: EmbedInDelpl[Alonzo] with
    def wrapPoolFailed(failure: PoolPredFailure[Alonzo]): ShelleyDelplPredFailure[Alonzo] =
      ShelleyDelplPredFailure.PoolFailure(failure)
    def wrapPoolEvent(event: PoolRuleEvent[Alonzo]): ShelleyDelplEvent[Alonzo] =
      ShelleyDelplEvent.PoolEvent(event)
    def wrapDelegFailed(
        failure: ShelleyDelegPredFailure[Alonzo]
    ): ShelleyDelplPredFailure[Alonzo] = ShelleyDelplPredFailure.DelegFailure(failure)
    def wrapDelegEvent(event: ShelleyDelegEvent[Alonzo]): ShelleyDelplEvent[Alonzo] =
      ShelleyDelplEvent.DelegEvent(event)

  given babbage: EmbedInDelpl[Babbage] with
    def wrapPoolFailed(failure: PoolPredFailure[Babbage]): ShelleyDelplPredFailure[Babbage] =
      ShelleyDelplPredFailure.PoolFailure(failure)
    def wrapPoolEvent(event: PoolRuleEvent[Babbage]): ShelleyDelplEvent[Babbage] =
      ShelleyDelplEvent.PoolEvent(event)
    def wrapDelegFailed(
        failure: ShelleyDelegPredFailure[Babbage]
    ): ShelleyDelplPredFailure[Babbage] = ShelleyDelplPredFailure.DelegFailure(failure)
    def wrapDelegEvent(event: ShelleyDelegEvent[Babbage]): ShelleyDelplEvent[Babbage] =
      ShelleyDelplEvent.DelegEvent(event)

/** `Embed (DELPL era) (DELEGS era)` (`Shelley/Rules/Delegs.hs:199-208`, cardano-ledger f649f975):
  * `DelplFailure` and `DelplEvent`.
  */
trait EmbedDelplInDelegs[E <: EraTag]:
  def wrapFailed(failure: ShelleyDelplPredFailure[E]): ShelleyDelegsPredFailure[E]
  def wrapEvent(event: ShelleyDelplEvent[E]): ShelleyDelegsEvent[E]

object EmbedDelplInDelegs:
  given shelley: EmbedDelplInDelegs[Shelley] with
    def wrapFailed(failure: ShelleyDelplPredFailure[Shelley]): ShelleyDelegsPredFailure[Shelley] =
      ShelleyDelegsPredFailure.DelplFailure(failure)
    def wrapEvent(event: ShelleyDelplEvent[Shelley]): ShelleyDelegsEvent[Shelley] =
      ShelleyDelegsEvent.DelplEvent(event)

  given allegra: EmbedDelplInDelegs[Allegra] with
    def wrapFailed(failure: ShelleyDelplPredFailure[Allegra]): ShelleyDelegsPredFailure[Allegra] =
      ShelleyDelegsPredFailure.DelplFailure(failure)
    def wrapEvent(event: ShelleyDelplEvent[Allegra]): ShelleyDelegsEvent[Allegra] =
      ShelleyDelegsEvent.DelplEvent(event)

  given mary: EmbedDelplInDelegs[Mary] with
    def wrapFailed(failure: ShelleyDelplPredFailure[Mary]): ShelleyDelegsPredFailure[Mary] =
      ShelleyDelegsPredFailure.DelplFailure(failure)
    def wrapEvent(event: ShelleyDelplEvent[Mary]): ShelleyDelegsEvent[Mary] =
      ShelleyDelegsEvent.DelplEvent(event)

  given alonzo: EmbedDelplInDelegs[Alonzo] with
    def wrapFailed(failure: ShelleyDelplPredFailure[Alonzo]): ShelleyDelegsPredFailure[Alonzo] =
      ShelleyDelegsPredFailure.DelplFailure(failure)
    def wrapEvent(event: ShelleyDelplEvent[Alonzo]): ShelleyDelegsEvent[Alonzo] =
      ShelleyDelegsEvent.DelplEvent(event)

  given babbage: EmbedDelplInDelegs[Babbage] with
    def wrapFailed(failure: ShelleyDelplPredFailure[Babbage]): ShelleyDelegsPredFailure[Babbage] =
      ShelleyDelegsPredFailure.DelplFailure(failure)
    def wrapEvent(event: ShelleyDelplEvent[Babbage]): ShelleyDelegsEvent[Babbage] =
      ShelleyDelegsEvent.DelplEvent(event)

object ShelleyDelegPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyDelegPredFailure[E], ShelleyDelegPredFailure[E]] =
    CanEqual.derived

object ShelleyDelegEvent:
  given [E <: EraTag]: CanEqual[ShelleyDelegEvent[E], ShelleyDelegEvent[E]] = CanEqual.derived

object ShelleyDelplPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyDelplPredFailure[E], ShelleyDelplPredFailure[E]] =
    CanEqual.derived

object ShelleyDelplEvent:
  given [E <: EraTag]: CanEqual[ShelleyDelplEvent[E], ShelleyDelplEvent[E]] = CanEqual.derived

object ShelleyDelegsPredFailure:
  given [E <: EraTag]: CanEqual[ShelleyDelegsPredFailure[E], ShelleyDelegsPredFailure[E]] =
    CanEqual.derived

object ShelleyDelegsEvent:
  given [E <: EraTag]: CanEqual[ShelleyDelegsEvent[E], ShelleyDelegsEvent[E]] = CanEqual.derived
