// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.Order
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.crypto.bls.{FnDsaVoteKey, VoteScheme}

/** The Leios voting keys of a network, of the vote scheme its genesis chooses once
  * ([[VoteScheme]]): BLS keys registered with the pools, which the ledger state holds, or the
  * FN-DSA-512 keys of the genesis pools of Dingo's post-quantum prototype (dingo 679bebd
  * `config/cardano/pq.go:74-101`, `ledger/genesis_set.go:137-142`), which only the genesis holds:
  * such a key is not a BLS key the pool state's codec can hold, so it is kept here, out of the
  * state, and each seat of a committee looks its pool's up ([[seatKeys]]).
  */
enum LeiosVoteKeys derives CanEqual:
  case Bls

  /** The genesis pools' keys whose proof of possession verifies (`verifiedPQLeiosKey`, dingo
    * 679bebd `ledger/leios/pq.go:160-184`); a genesis pool with none or with one that does not
    * verify is keyless (`resolveOnChainPQKeys`, `ledger/leios/manager.go:2236-2262`).
    */
  case FnDsa512(genesis: Map[KeyHash[StakePool], FnDsaVoteKey])

  def scheme: VoteScheme = this match
    case Bls         => VoteScheme.Bls
    case FnDsa512(_) => VoteScheme.FnDsa512

/** The voting keys of the seats of a seated committee ([[LeiosCommittee]]): a BLS committee's are
  * its seats' own; an FN-DSA-512 committee's, one per seat in seat order, are the genesis keys of
  * the seats' pools ([[LeiosVoteKeys.seatKeys]]). Nothing of it is persisted.
  */
enum LeiosSeatKeys derives CanEqual:
  case Bls
  case FnDsa512(keys: Vector[Option[FnDsaVoteKey]])

/** A seated committee and the voting keys of its seats: what a Leios committee is made of. */
final case class LeiosSeating(committee: LeiosCommittee, keys: LeiosSeatKeys) derives CanEqual

object LeiosSeating:
  /** The seating of a BLS network, whose committee holds its keys. */
  def bls(committee: LeiosCommittee): LeiosSeating = LeiosSeating(committee, LeiosSeatKeys.Bls)

  val empty: LeiosSeating = bls(LeiosCommittee.empty)

object LeiosVoteKeys:
  /** The voting keys of the seats of `committee`, seated from `pools` for `epoch` with `maxKeyAge`
    * ([[LeiosCommitteeSelection.select]]). On an FN-DSA-512 network each seat's pool is found by
    * the selection's order, the seat's weight its pool's stake ratio; its key is the pool's genesis
    * key while the pool registered no BLS key since and the key is not aged out, a genesis key
    * being registered in epoch 0 (`GetLeiosKeys`, dingo 679bebd `ledger/view.go:3274-3330`:
    * `committeeEpoch - registered < maxKeyAge`). A pool that registered a BLS key seats keyless, as
    * Dingo's verification of that key as an FN-DSA one fails (`manager.go:2250-2259`). A pool that
    * registered again without a key keeps its genesis key here, where Dingo drops it
    * (`ledger/pools_set.go:266-314`): the state does not say so.
    */
  def seatKeys(
      keys: LeiosVoteKeys,
      committee: LeiosCommittee,
      pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot],
      epoch: EpochNo,
      maxKeyAge: EpochInterval
  ): Either[LeiosCommitteeError, LeiosSeatKeys] = keys match
    case Bls => Right(LeiosSeatKeys.Bls)
    case FnDsa512(genesis) =>
      val seated = LeiosCommitteeSelection.seatedPools(committee.seats.size, pools)
      val fresh = Order[EpochNo].lt(epoch, EpochNo.fromUnsigned(0L).addInterval(maxKeyAge))
      Either
        .cond(seated.sizeIs == committee.seats.size, (), LeiosCommitteeError.SeatsNotOfPools)
        .flatMap(_ =>
          seated.zip(committee.seats).traverse { case ((pool, p), seat) =>
            p.blsKey match
              case PoolBlsKey.Node11_1 => Left(LeiosCommitteeError.LayoutMismatch(pool))
              case _ if p.stakeRatio != seat.weight => Left(LeiosCommitteeError.SeatsNotOfPools)
              case PoolBlsKey.Leios(Some(_))        => Right(None)
              case PoolBlsKey.Leios(None)           => Right(genesis.get(pool).filter(_ => fresh))
          }
        )
        .map(LeiosSeatKeys.FnDsa512(_))

  /** The seating of `committee` ([[seatKeys]]). */
  def seating(
      keys: LeiosVoteKeys,
      committee: LeiosCommittee,
      pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot],
      epoch: EpochNo,
      maxKeyAge: EpochInterval
  ): Either[LeiosCommitteeError, LeiosSeating] =
    seatKeys(keys, committee, pools, epoch, maxKeyAge).map(LeiosSeating(committee, _))

  /** The seating of the committee the set snapshot seats (`Layout.Leios`'s), selected from the
    * pools of the snapshot it was the mark of, which is the set's now, for the epoch the chain
    * entered when it rotated, the layout's mark epoch, with the key age of the layout.
    */
  def setSeating(
      keys: LeiosVoteKeys,
      snapshots: SnapShots,
      layout: SnapShots.Layout.Leios
  ): Either[LeiosCommitteeError, LeiosSeating] =
    EpochInterval
      .fromBigInt(layout.markMaxKeyAge)
      .flatMap(age =>
        seating(keys, layout.setCommittee, snapshots.set.pools, layout.markEpoch, age)
      )

  /** The seating of the committee the mark snapshot seats for the epoch after its own
    * ([[LeiosCommitteeSelection.ofMark]]).
    */
  def markSeating(
      keys: LeiosVoteKeys,
      mark: SnapShot,
      layout: SnapShots.Layout.Leios
  ): Either[LeiosCommitteeError, LeiosSeating] =
    for
      committee <- LeiosCommitteeSelection.ofMark(mark, layout)
      age <- EpochInterval.fromBigInt(layout.markMaxKeyAge)
      seated <- seating(
        keys,
        committee,
        mark.pools,
        layout.markEpoch.addInterval(EpochInterval.one),
        age
      )
    yield seated
