// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{
  Committee,
  Constitution,
  EnactState,
  PrevIds,
  ProtocolParams,
  PulsingSnapshot,
  RatifyState,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.ConwayGenesis
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals

/** Per-era sealed builder for an empty governance state from flat [[ProtocolParams]]: Shelley
  * through Conway (Dijkstra's governance record is parameterised by the era's own
  * `PParams[Dijkstra]`).
  */
sealed trait EmptyGov[E <: EraTag]:
  def govState(params: ProtocolParams): GovState[E]

object EmptyGov:
  private def emptyShelley(params: ProtocolParams): ShelleyGovState =
    ShelleyGovState(Sorted.empty, Sorted.empty, params, params, FuturePParams.NoPParamsUpdate)

  private def emptyConway(params: ProtocolParams): ConwayGovState =
    val constitution = Constitution(ConwayGenesis.noAnchor, None)
    val enact = EnactState(
      Some(Committee(Map.empty, Rational.zero)),
      constitution,
      params,
      params,
      BigInt(0),
      Map.empty,
      PrevIds()
    )
    ConwayGovState(
      ConwayProposals.empty,
      None,
      constitution,
      params,
      params,
      FuturePParams.NoPParamsUpdate,
      DRComplete(
        PulsingSnapshot.empty,
        RatifyState(enact, Vector.empty, Set.empty, delayed = false)
      )
    )

  private def make[E <: EraTag](f: ProtocolParams => GovState[E]): EmptyGov[E] =
    new EmptyGov[E]:
      def govState(params: ProtocolParams): GovState[E] = f(params)

  given shelley: EmptyGov[Shelley] = make(emptyShelley)
  given allegra: EmptyGov[Allegra] = make(emptyShelley)
  given mary: EmptyGov[Mary] = make(emptyShelley)
  given alonzo: EmptyGov[Alonzo] = make(emptyShelley)
  given babbage: EmptyGov[Babbage] = make(emptyShelley)
  given conway: EmptyGov[Conway] = make(emptyConway)

/** The empty value of each era-dependent part of the state, chosen by the era witness: the type
  * families of `Eras.scala` reduce in each branch, so no cast is needed. The protocol parameters
  * are the one thing an empty state cannot invent, so they are an argument. These are the states of
  * a chain at its first block: nothing registered, nothing staked, nothing proposed.
  */
object Empty:
  import ShelleyBasedEra.*

  val pState: PState =
    PState(Sorted.empty, Sorted.empty, Sorted.empty, Sorted.empty, Sorted.emptySet[BlsVerKeyHash])

  private val noRewards: InstantaneousRewards =
    InstantaneousRewards(Sorted.empty, Sorted.empty, DeltaCoin(BigInt(0)), DeltaCoin(BigInt(0)))

  private val vState: VState =
    VState(Sorted.empty, CommitteeState(Sorted.empty), EpochNo.fromUnsigned(0L))

  private val shelleyCert: ShelleyCertState =
    ShelleyCertState(
      pState,
      DState(ShelleyAccounts(Sorted.empty, Sorted.empty), Sorted.empty, Sorted.empty, noRewards)
    )

  private val conwayCert: ConwayCertState =
    ConwayCertState(
      vState,
      pState,
      DState(ConwayAccounts(Sorted.empty), Sorted.empty, Sorted.empty, noRewards)
    )

  def certState[E <: EraTag](using era: ShelleyBasedEra[E]): CertState[E] = era match
    case SShelley  => shelleyCert
    case SAllegra  => shelleyCert
    case SMary     => shelleyCert
    case SAlonzo   => shelleyCert
    case SBabbage  => shelleyCert
    case SConway   => conwayCert
    case SDijkstra => conwayCert

  private val shelleyInstant: ShelleyInstantStake =
    ShelleyInstantStake(Sorted.empty, Sorted.empty)

  private val conwayInstant: ConwayInstantStake =
    ConwayInstantStake(Sorted.empty)

  def instantStake[E <: EraTag](using era: ShelleyBasedEra[E]): InstantStake[E] = era match
    case SShelley  => shelleyInstant
    case SAllegra  => shelleyInstant
    case SMary     => shelleyInstant
    case SAlonzo   => shelleyInstant
    case SBabbage  => shelleyInstant
    case SConway   => conwayInstant
    case SDijkstra => conwayInstant

  /** The governance state with `params` as the current and the previous parameters, no update
    * pending, and (Conway) no committee, an anchorless constitution and a completed empty pulser.
    */
  def govState[E <: EraTag](params: ProtocolParams)(using empty: EmptyGov[E]): GovState[E] =
    empty.govState(params)

  /** `StashedAVVMAddresses`: the UTxO (empty) in Shelley, `()` after. */
  def stashedAvvm[E <: EraTag](using era: ShelleyBasedEra[E]): StashedAVVM[E] = era match
    case SShelley  => UtxoTables(Utxo.empty)
    case SAllegra  => ()
    case SMary     => ()
    case SAlonzo   => ()
    case SBabbage  => ()
    case SConway   => ()
    case SDijkstra => ()

  def ledgerState[E <: EraTag](params: ProtocolParams)(using
      ShelleyBasedEra[E],
      EmptyGov[E]
  ): LedgerState[E] =
    LedgerState[E](
      certState[E],
      UTxOState[E](
        UtxoTables(Utxo.empty),
        Coin.zero,
        Coin.zero,
        govState[E](params),
        instantStake[E],
        Coin.zero
      ),
      None
    )

  def epochState[E <: EraTag](params: ProtocolParams)(using
      ShelleyBasedEra[E],
      EmptyGov[E]
  ): EpochState[E] =
    EpochState[E](
      ChainAccountState(Coin.zero, Coin.zero),
      ledgerState[E](params),
      SnapShots.empty,
      NonMyopic.empty
    )
