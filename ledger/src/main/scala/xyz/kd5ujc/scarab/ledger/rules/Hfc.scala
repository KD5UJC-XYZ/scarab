// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.Era

/** The ledger side of the hard-fork combinator's tick (`applyChainTickLedgerResult`,
  * `HardFork/Combinator/Ledger.hs:160`, ouroboros-consensus 82ecba32): bring the new-epoch state of
  * whichever era the chain is in to a slot, translating it into each era the chain has entered on
  * the way, and ticking it in the era it ends in.
  *
  * The order is the combinator's (`extendToSlot` before `tickOne`): at an epoch boundary where the
  * next era begins the state is translated first and the boundary (NEWEPOCH) runs in the new era.
  * Whether the chain leaves its era is the hard-fork configuration's decision ([[Transition]]),
  * made as the combinator makes it (`extendToSlot`): from the state before the tick.
  *
  * Like the reference, this ticks to a slot only: [[Tick]] runs once, in the epoch of the slot, and
  * NEWEPOCH does nothing when that epoch is not the one after the state's (`Shelley/Rules/
  * NewEpoch.hs:148` (cardano-ledger f649f975), `pure src`). The boundaries of an epoch with no
  * block are therefore not crossed here either.
  *
  * The only loop is over the eras translated on the way (the combinator's `extendToSlot`), so it is
  * `tailRecM`.
  */
object Hfc:

  /** What `singleEraTransition` reads of the state of the era the chain is in
    * (`ShelleyHFC.hs:194-227`, ouroboros-consensus 82ecba32).
    *
    * @param epoch
    *   the epoch of the state
    * @param update
    *   the protocol major version of the definite parameter update the next boundary adopts (`SJust
    *   pp` of `pparamsUpdate`); `None` when there is none, even if the parameters in force already
    *   have the version
    * @param afterVoting
    *   the blocks of `epoch` at or after its voting deadline (`shelleyAfterVoting`)
    */
  final case class Pending(era: Era, epoch: BigInt, update: Option[BigInt], afterVoting: Long)

  /** The epoch at which the chain leaves the era of the state, when that is decided. */
  type Transition = Pending => Option[BigInt]

  /** The state at `slot`, from the state `start` of the epoch the chain is in, whose blocks after
    * the voting deadline are `afterVoting`. A translation carries the update and the counter over
    * (`Cardano/CanHardFork.hs:704`, ouroboros-consensus 82ecba32), so every era on the way is asked
    * with the same counter.
    */
  def tick(globals: Globals, transition: Transition)(
      start: EraNes,
      afterVoting: Long,
      slot: SlotNo
  ): Either[TickFailure, EraNes] =
    tickWithParent(globals, transition)(start, afterVoting, slot)(
      [E <: EraTag] =>
        (era: ShelleyBasedEra[E], _: NewEpochState[E], next: NewEpochState[E]) =>
          EraNes.InEra(era, next)
    )

  /** The translated parent and the result of its single target-slot TICK share an era.
    * HardFork/Combinator/Ledger.hs at d6856cd1 extends to the target era before tickOne.
    */
  def tickWithParent[A](globals: Globals, transition: Transition)(
      start: EraNes,
      afterVoting: Long,
      slot: SlotNo
  )(
      use: [E <: EraTag] => (ShelleyBasedEra[E], NewEpochState[E], NewEpochState[E]) => A
  ): Either[TickFailure, A] =
    def finish(state: EraNes): Either[TickFailure, A] = state match
      case i: EraNes.InEra[e] =>
        given ShelleyBasedEra[e] = i.era
        Sts(Tick.sts[e])(globals, (), i.nes, slot).map(next => use(i.era, i.nes, next))

    val target = globals.epochOf(slot.toBigInt)
    type Result[A] = Either[TickFailure, A]
    // one step: translate into the next era (the slot is past the end of the state's era, as
    // decided from the state before it, whatever the state's own epoch: a state just handed over
    // from Byron is already of the slot's epoch, where a later era can start too), or tick
    Monad[Result].tailRecM(start) { current =>
      if transition(pending(current, afterVoting)).exists(_ <= target) then
        Translate.next(globals, current).flatMap {
          case Some(translated) => Right(Left(translated))
          case None             => finish(current).map(Right(_))
        }
      else finish(current).map(Right(_))
    }

  /** What the combinator reads of `e`: the definite update only (`ShelleyHFC.hs:222`,
    * ouroboros-consensus 82ecba32).
    */
  def pending(e: EraNes, afterVoting: Long): Pending = e match
    case i: EraNes.InEra[e] =>
      given ShelleyBasedEra[e] = i.era
      Pending(
        e.toEra,
        i.nes.epoch.toBigInt,
        EraLedger.futurePParams(i.nes.es.ls.utxo.gov).definite.map(_.protocolMajor),
        afterVoting
      )
