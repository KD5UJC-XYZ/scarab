// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import monocle.Lens
import org.scalacheck.Cogen
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.Proposals as StoredProposals
import xyz.kd5ujc.scarab.ledger.era.Proposals
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.cogenHash

/** What a cogen of a state may see of the two parts whose `Eq` is coarser than their `equals`: a
  * cogen that tells two equal values apart fails `antiSymmetryEq`.
  *
  * A likelihood is normalised, as `Eq[Likelihood]` compares it (`Likelihood` in `Rewards.scala`):
  * two values that differ only in likelihoods shifted by a constant have the same canonical form.
  * Conway's proposals are taken out of the state and seen as the node records them
  * (`conwayProposalsEq`): neither their graph nor the hash of an era's action is what `Eq` reads.
  * Nothing else in the value is changed.
  */
object Canonical:
  def likelihoods(
      held: SortedMap[KeyHash[StakePool], Likelihood]
  ): SortedMap[KeyHash[StakePool], Likelihood] =
    held.transform((_, likelihood) => likelihood.normalised)

  def nonMyopic(state: NonMyopic): NonMyopic = NonMyopic.likelihoods.modify(likelihoods)(state)

  def rewardUpdate(update: RewardUpdate): RewardUpdate =
    RewardUpdate.nonMyopic.modify(nonMyopic)(update)

  def pulsing(update: PulsingRewUpdate): PulsingRewUpdate = update match
    case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
      PulsingRewUpdate.Pulsing(
        snapshot.copy(
          nonMyopic = nonMyopic(snapshot.nonMyopic),
          likelihoods = likelihoods(snapshot.likelihoods)
        ),
        pulser
      )
    case PulsingRewUpdate.Complete(complete) => PulsingRewUpdate.Complete(rewardUpdate(complete))

  def epochState[E <: EraTag](state: EpochState[E]): EpochState[E] =
    EpochState.nonMyopic[E].modify(nonMyopic)(state)

  def newEpochState[E <: EraTag](state: NewEpochState[E]): NewEpochState[E] =
    NewEpochState.es[E].modify(epochState)(NewEpochState.ru[E].modify(_.map(pulsing))(state))

  /** `state` normalised, and Conway's proposals out of it as they are recorded. */
  def parted[E <: EraTag](state: NewEpochState[E])(using
      era: ShelleyBasedEra[E]
  ): (NewEpochState[E], Option[StoredProposals]) =
    era match
      case ShelleyBasedEra.SConway =>
        val proposals = ConwayNewEpochState.gov.andThen(ConwayGovState.proposals)
        (
          proposals.replace(ConwayProposals.empty)(newEpochState(state)),
          Some(ConwayProposals.toStored(proposals.get(state)))
        )
      case _ => (newEpochState(state), None)

  /** The cogen of a Conway state that holds its proposals at `proposals`, its other parts put in
    * their canonical form by `rest`.
    */
  def cogen[S](proposals: Lens[S, Proposals[Conway]])(rest: S => S = identity[S]): Cogen[S] =
    cogenHash[(S, StoredProposals)].contramap(state =>
      (
        proposals.replace(ConwayProposals.empty)(rest(state)),
        ConwayProposals.toStored(proposals.get(state))
      )
    )
