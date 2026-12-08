// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.{Eq, Show}

/** The eras of the ledger-state mirror, as types (phantoms: never instantiated). The era-dependent
  * parts of the Haskell state are type families over the era (`CertState era`, `GovState era`,
  * ...); here they are the match types below, selected by the [[ShelleyBasedEra]] witness.
  */
sealed trait EraTag
sealed abstract class Shelley extends EraTag
sealed abstract class Allegra extends EraTag
sealed abstract class Mary extends EraTag
sealed abstract class Alonzo extends EraTag
sealed abstract class Babbage extends EraTag
sealed abstract class Conway extends EraTag
sealed abstract class Dijkstra extends EraTag

/** The closed witness of an era: matching on it refines `E`, so the match types below reduce in the
  * branch with no cast, and the compiler checks that every era is handled. Era-generic code takes
  * it as `using ShelleyBasedEra[E]`.
  *
  * Conventions the encoding imposes (spike 2026-10-15): give the era to `apply` /`copy` of an
  * era-generic case class (`LedgerState[Conway](..)`); write `Eq` /`Show` of an era-generic
  * composite by hand over the witness (kittens cannot derive them for an abstract `E`); one Monocle
  * `Focus` per concrete case class, composed with `andThen`; one case per era in a match type.
  */
enum ShelleyBasedEra[E <: EraTag]:
  case SShelley extends ShelleyBasedEra[Shelley]
  case SAllegra extends ShelleyBasedEra[Allegra]
  case SMary extends ShelleyBasedEra[Mary]
  case SAlonzo extends ShelleyBasedEra[Alonzo]
  case SBabbage extends ShelleyBasedEra[Babbage]
  case SConway extends ShelleyBasedEra[Conway]
  case SDijkstra extends ShelleyBasedEra[Dijkstra]

object ShelleyBasedEra:
  def apply[E <: EraTag](using era: ShelleyBasedEra[E]): ShelleyBasedEra[E] = era

  given ShelleyBasedEra[Shelley] = SShelley
  given ShelleyBasedEra[Allegra] = SAllegra
  given ShelleyBasedEra[Mary] = SMary
  given ShelleyBasedEra[Alonzo] = SAlonzo
  given ShelleyBasedEra[Babbage] = SBabbage
  given ShelleyBasedEra[Conway] = SConway
  given ShelleyBasedEra[Dijkstra] = SDijkstra

  given [E <: EraTag]: Show[ShelleyBasedEra[E]] = Show.show(_.toString)

// ---- the era-dependent parts of the state
//
// The records themselves are in `CertState.scala` (`ShelleyCertState`, `ConwayCertState`),
// `Stake.scala` (accounts, instant stake) and `GovState.scala` (`ShelleyGovState`,
// `ConwayGovState`); here only the type families that choose between them.

/** `CertState era`: the certificate state grew the voting state in Conway. */
type CertState[E <: EraTag] = E match
  case Shelley  => ShelleyCertState
  case Allegra  => ShelleyCertState
  case Mary     => ShelleyCertState
  case Alonzo   => ShelleyCertState
  case Babbage  => ShelleyCertState
  case Conway   => ConwayCertState
  case Dijkstra => ConwayCertState

/** `Accounts era`: the stake accounts lost the pointer map and gained the DRep in Conway. Every
  * case is an [[AccountsRecord]], so a delegation state of any era is a `DState[Accounts[E]]`.
  */
type Accounts[E <: EraTag] <: AccountsRecord = E match
  case Shelley  => ShelleyAccounts
  case Allegra  => ShelleyAccounts
  case Mary     => ShelleyAccounts
  case Alonzo   => ShelleyAccounts
  case Babbage  => ShelleyAccounts
  case Conway   => ConwayAccounts
  case Dijkstra => ConwayAccounts

/** `InstantStake era`: the pointer stake is gone in Conway. */
type InstantStake[E <: EraTag] = E match
  case Shelley  => ShelleyInstantStake
  case Allegra  => ShelleyInstantStake
  case Mary     => ShelleyInstantStake
  case Alonzo   => ShelleyInstantStake
  case Babbage  => ShelleyInstantStake
  case Conway   => ConwayInstantStake
  case Dijkstra => ConwayInstantStake

/** `GovState era`: the governance state of Conway replaces the proposed protocol-parameter updates.
  * Dijkstra's is the era's own record (`Dijkstra/Governance.hs:29`, cardano-ledger 9df9f98c), with
  * the era's parameters and updates; Conway's is still the node's flat record.
  */
type GovState[E <: EraTag] = E match
  case Shelley  => ShelleyGovState
  case Allegra  => ShelleyGovState
  case Mary     => ShelleyGovState
  case Alonzo   => ShelleyGovState
  case Babbage  => ShelleyGovState
  case Conway   => ConwayGovState
  case Dijkstra => xyz.kd5ujc.scarab.ledger.era.ConwayGovState[Dijkstra]

/** `StashedAVVMAddresses era`: the UTxO (the same opaque handle as the main one) in Shelley, `()`
  * after (`LedgerState/Types.hs:357-359`, cardano-ledger f649f975).
  */
type StashedAVVM[E <: EraTag] = E match
  case Shelley  => UtxoTables
  case Allegra  => Unit
  case Mary     => Unit
  case Alonzo   => Unit
  case Babbage  => Unit
  case Conway   => Unit
  case Dijkstra => Unit

/** `Eq` and `Show` of the types the families select, by case analysis on the witness. They cannot
  * be found by implicit search from an abstract `E` (a match type has no implicit scope to look
  * in), so the era-generic composites import this object's givens.
  */
object EraInstances:
  import ShelleyBasedEra.*

  /** Dijkstra's governance record compared by its values (`ProposalProcedure` 's equality ignores
    * the proposal it was read as) and shown as a whole.
    */
  private val eraGovEq: Eq[xyz.kd5ujc.scarab.ledger.era.ConwayGovState[Dijkstra]] =
    Eq.fromUniversalEquals

  private val eraGovShow: Show[xyz.kd5ujc.scarab.ledger.era.ConwayGovState[Dijkstra]] =
    Show.fromToString

  given certStateEq[E <: EraTag](using era: ShelleyBasedEra[E]): Eq[CertState[E]] = era match
    case SShelley  => Eq[ShelleyCertState]
    case SAllegra  => Eq[ShelleyCertState]
    case SMary     => Eq[ShelleyCertState]
    case SAlonzo   => Eq[ShelleyCertState]
    case SBabbage  => Eq[ShelleyCertState]
    case SConway   => Eq[ConwayCertState]
    case SDijkstra => Eq[ConwayCertState]

  given certStateShow[E <: EraTag](using era: ShelleyBasedEra[E]): Show[CertState[E]] = era match
    case SShelley  => Show[ShelleyCertState]
    case SAllegra  => Show[ShelleyCertState]
    case SMary     => Show[ShelleyCertState]
    case SAlonzo   => Show[ShelleyCertState]
    case SBabbage  => Show[ShelleyCertState]
    case SConway   => Show[ConwayCertState]
    case SDijkstra => Show[ConwayCertState]

  given govStateEq[E <: EraTag](using era: ShelleyBasedEra[E]): Eq[GovState[E]] = era match
    case SShelley  => Eq[ShelleyGovState]
    case SAllegra  => Eq[ShelleyGovState]
    case SMary     => Eq[ShelleyGovState]
    case SAlonzo   => Eq[ShelleyGovState]
    case SBabbage  => Eq[ShelleyGovState]
    case SConway   => Eq[ConwayGovState]
    case SDijkstra => eraGovEq

  given govStateShow[E <: EraTag](using era: ShelleyBasedEra[E]): Show[GovState[E]] = era match
    case SShelley  => Show[ShelleyGovState]
    case SAllegra  => Show[ShelleyGovState]
    case SMary     => Show[ShelleyGovState]
    case SAlonzo   => Show[ShelleyGovState]
    case SBabbage  => Show[ShelleyGovState]
    case SConway   => Show[ConwayGovState]
    case SDijkstra => eraGovShow

  given instantStakeEq[E <: EraTag](using era: ShelleyBasedEra[E]): Eq[InstantStake[E]] =
    era match
      case SShelley  => Eq[ShelleyInstantStake]
      case SAllegra  => Eq[ShelleyInstantStake]
      case SMary     => Eq[ShelleyInstantStake]
      case SAlonzo   => Eq[ShelleyInstantStake]
      case SBabbage  => Eq[ShelleyInstantStake]
      case SConway   => Eq[ConwayInstantStake]
      case SDijkstra => Eq[ConwayInstantStake]

  given instantStakeShow[E <: EraTag](using era: ShelleyBasedEra[E]): Show[InstantStake[E]] =
    era match
      case SShelley  => Show[ShelleyInstantStake]
      case SAllegra  => Show[ShelleyInstantStake]
      case SMary     => Show[ShelleyInstantStake]
      case SAlonzo   => Show[ShelleyInstantStake]
      case SBabbage  => Show[ShelleyInstantStake]
      case SConway   => Show[ConwayInstantStake]
      case SDijkstra => Show[ConwayInstantStake]

  given stashedAvvmEq[E <: EraTag](using era: ShelleyBasedEra[E]): Eq[StashedAVVM[E]] = era match
    case SShelley  => Eq[UtxoTables]
    case SAllegra  => Eq[Unit]
    case SMary     => Eq[Unit]
    case SAlonzo   => Eq[Unit]
    case SBabbage  => Eq[Unit]
    case SConway   => Eq[Unit]
    case SDijkstra => Eq[Unit]

  given stashedAvvmShow[E <: EraTag](using era: ShelleyBasedEra[E]): Show[StashedAVVM[E]] =
    era match
      case SShelley  => Show[UtxoTables]
      case SAllegra  => Show[Unit]
      case SMary     => Show[Unit]
      case SAlonzo   => Show[Unit]
      case SBabbage  => Show[Unit]
      case SConway   => Show[Unit]
      case SDijkstra => Show[Unit]

  given certStateDiff[E <: EraTag](using era: ShelleyBasedEra[E]): Diff[CertState[E]] = era match
    case SShelley  => Diff[ShelleyCertState]
    case SAllegra  => Diff[ShelleyCertState]
    case SMary     => Diff[ShelleyCertState]
    case SAlonzo   => Diff[ShelleyCertState]
    case SBabbage  => Diff[ShelleyCertState]
    case SConway   => Diff[ConwayCertState]
    case SDijkstra => Diff[ConwayCertState]

  given govStateDiff[E <: EraTag](using era: ShelleyBasedEra[E]): Diff[GovState[E]] = era match
    case SShelley  => Diff[ShelleyGovState]
    case SAllegra  => Diff[ShelleyGovState]
    case SMary     => Diff[ShelleyGovState]
    case SAlonzo   => Diff[ShelleyGovState]
    case SBabbage  => Diff[ShelleyGovState]
    case SConway   => Diff[ConwayGovState]
    case SDijkstra => Diff.leaf(eraGovEq, eraGovShow.show)

  given instantStakeDiff[E <: EraTag](using era: ShelleyBasedEra[E]): Diff[InstantStake[E]] =
    era match
      case SShelley  => Diff[ShelleyInstantStake]
      case SAllegra  => Diff[ShelleyInstantStake]
      case SMary     => Diff[ShelleyInstantStake]
      case SAlonzo   => Diff[ShelleyInstantStake]
      case SBabbage  => Diff[ShelleyInstantStake]
      case SConway   => Diff[ConwayInstantStake]
      case SDijkstra => Diff[ConwayInstantStake]

  given stashedAvvmDiff[E <: EraTag](using era: ShelleyBasedEra[E]): Diff[StashedAVVM[E]] =
    era match
      case SShelley  => Diff[UtxoTables]
      case SAllegra  => Diff[Unit]
      case SMary     => Diff[Unit]
      case SAlonzo   => Diff[Unit]
      case SBabbage  => Diff[Unit]
      case SConway   => Diff[Unit]
      case SDijkstra => Diff[Unit]
