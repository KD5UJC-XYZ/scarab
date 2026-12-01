// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.preview

import xyz.kd5ujc.scarab.ledger.Phase2
import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayPhase2, EraPhase2}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage}
import xyz.kd5ujc.scarab.node.MirrorRules

/** Interpreter of the existing synchronous tooling callback. Observation and drain run in the
  * ordered validation owner, after joined workers land their values. One block's immutable
  * observations are retained; draining at afterBlock releases them before the next block. An
  * Alonzo, Babbage or Conway block is observed by its era run (`EraPhase2.Observation`); the blocks
  * the flat rules apply hold no Plutus script.
  */
final class ReplayObservations:
  private val pending = Vector.newBuilder[ReplayObservations.Observed]

  /** A flat rules' observation (`Phase2.Observation`), which no block the node applies makes now
    * (#85): the suites' own.
    */
  def observe(observation: Phase2.Observation): Unit =
    val _ = pending.addOne(ReplayObservations.Observed.Flat(observation))

  def observeAlonzo(observation: EraPhase2.Observation[Alonzo]): Unit =
    val _ = pending.addOne(ReplayObservations.Observed.InAlonzo(observation))

  def observeBabbage(observation: EraPhase2.Observation[Babbage]): Unit =
    val _ = pending.addOne(ReplayObservations.Observed.InBabbage(observation))

  def observeConway(observation: ConwayPhase2.Observation): Unit =
    val _ = pending.addOne(ReplayObservations.Observed.InConway(observation))

  /** The node's phase-2 observer that tells this one of each. */
  def observer: MirrorRules.Phase2Observer =
    MirrorRules.Phase2Observer(observeAlonzo, observeBabbage, observeConway)

  private[preview] def drainRaw(): Vector[ReplayObservations.Observed] =
    val observations = pending.result()
    pending.clear()
    observations

  def drain(): Vector[ReplayTrace.Transaction] =
    drainRaw().map {
      case ReplayObservations.Observed.Flat(o)      => ReplayTrace.from(o)
      case ReplayObservations.Observed.InAlonzo(o)  => ReplayTrace.fromAlonzo(o)
      case ReplayObservations.Observed.InBabbage(o) => ReplayTrace.fromBabbage(o)
      case ReplayObservations.Observed.InConway(o)  => ReplayTrace.from(o)
    }

object ReplayObservations:
  /** An observation told to the callback, by whose rules made it. */
  enum Observed:
    case Flat(observation: Phase2.Observation)
    case InAlonzo(observation: EraPhase2.Observation[Alonzo])
    case InBabbage(observation: EraPhase2.Observation[Babbage])
    case InConway(observation: ConwayPhase2.Observation)
