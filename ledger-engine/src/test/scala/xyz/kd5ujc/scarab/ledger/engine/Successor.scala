// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.kernel.Order.catsKernelOrderingForOrder
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Credential, Ptr, Utxo}
import xyz.kd5ujc.scarab.ledger.state.{
  BlocksMade,
  Coin,
  Conway,
  EpochNo,
  KeyHash,
  LedgerState,
  NewEpochState,
  StakePool,
  UtxoTables,
  Word64
}

/** The state after an accepted transaction against the one it should be, part by part: the ledger
  * state is the expected one, the totals kept beside the outputs are those of the outputs, and
  * nothing else of the state before has changed.
  */
object Successor:
  enum Part derives CanEqual:
    case Outputs, TotalCoin, Count, CredentialStake, PointerStake

    /** The ledger state but for its outputs. */
    case Ledger

    /** What a transaction does not reach: the epoch, the pots, the blocks made, the snapshots. */
    case Outside

  /** `state` with a value of its own in the fields a transaction does not reach that a test's state
    * leaves empty, so that losing one is seen.
    */
  def marked(state: NewEpochState[Conway]): NewEpochState[Conway] =
    def blocks(n: Long) = BlocksMade(SortedMap(pool -> Word64.fromUnsigned(n)))
    state.copy[Conway](
      bprev = blocks(3),
      bcur = blocks(5),
      es = state.es.copy(
        snapshots = state.es.snapshots.copy(fee = Coin(7)),
        nonMyopic = state.es.nonMyopic.copy(rewardPot = Coin(11))
      )
    )

  /** The parts in which `after` is not the state `before` with the ledger state `expected`. The
    * totals are compared with those of the expected outputs, computed from them alone: a recorded
    * state gives its outputs and no totals.
    */
  def differences(
      before: NewEpochState[Conway],
      expected: LedgerState[Conway],
      after: NewEpochState[Conway]
  ): Vector[Part] =
    val found = after.es.ls.utxo.utxo.utxo
    val outputs = expected.utxo.utxo.utxo.toMap
    val totals = Utxo.fromMap(outputs)
    Vector(
      Part.Outputs -> (found.toMap == outputs),
      Part.TotalCoin -> (found.coin == totals.coin),
      Part.Count -> (found.count == totals.count),
      Part.CredentialStake -> (found.stake == totals.stake),
      Part.PointerStake -> (found.ptrStake == totals.ptrStake),
      Part.Ledger -> (apart(after.es.ls) == apart(expected)),
      Part.Outside -> (holding(after, before.es.ls) == before)
    ).collect { case (part, false) => part }

  /** `after` with one thing wrong in each, and the part it is wrong in: [[differences]] must name
    * that part and no other.
    */
  def corrupted(after: NewEpochState[Conway]): Vector[(Part, NewEpochState[Conway])] =
    val ls = after.es.ls
    val utxo = ls.utxo.utxo.utxo
    def outputs(f: Utxo => Utxo) =
      holding(after, ls.copy(utxo = ls.utxo.copy(utxo = UtxoTables(f(utxo)))))
    val account = after.es.chainAccount
    Vector(
      // an output gone, with the totals as they were
      Part.Outputs -> outputs(u => u.copy(diff = u.diff -- u.toMap.keySet.take(1))),
      Part.TotalCoin -> outputs(u => u.copy(coin = u.coin + 1)),
      Part.Count -> outputs(u => u.copy(count = u.count + 1)),
      Part.CredentialStake -> outputs(u =>
        u.copy(stake = u.stake.updated(Credential.Key(nobody), BigInt(1)))
      ),
      Part.PointerStake -> outputs(u =>
        u.copy(ptrStake = u.ptrStake.updated(Ptr(1, 2, 3), BigInt(1)))
      ),
      Part.Ledger -> holding(
        after,
        ls.copy(utxo = ls.utxo.copy(fees = Coin(ls.utxo.fees.value + 1)))
      ),
      Part.Outside -> after.copy(es =
        after.es.copy(chainAccount = account.copy(reserves = Coin(account.reserves.value + 1)))
      ),
      Part.Outside -> after.copy(es =
        after.es.copy(chainAccount = account.copy(treasury = Coin(account.treasury.value + 1)))
      ),
      Part.Outside -> after.copy(epoch = EpochNo.fromUnsigned(after.epoch.toBigInt.toLong + 1)),
      Part.Outside -> after.copy(bprev = BlocksMade.empty),
      Part.Outside -> after.copy(bcur = BlocksMade.empty),
      Part.Outside -> after.copy(es =
        after.es.copy(snapshots = after.es.snapshots.copy(fee = Coin.zero))
      ),
      Part.Outside -> after.copy(es =
        after.es.copy(nonMyopic = after.es.nonMyopic.copy(rewardPot = Coin.zero))
      )
    )

  private val nobody: Bytes = Bytes(Vector.fill(28)(0x5a.toByte))
  private val pool: KeyHash[StakePool] = EngineKit.ok(KeyHash.fromBytes[StakePool](nobody))
  private val none = UtxoTables(Utxo.empty)

  private def apart(ls: LedgerState[Conway]): LedgerState[Conway] =
    ls.copy(utxo = ls.utxo.copy(utxo = none))

  private def holding(
      state: NewEpochState[Conway],
      ls: LedgerState[Conway]
  ): NewEpochState[Conway] = state.copy(es = state.es.copy(ls = ls))
