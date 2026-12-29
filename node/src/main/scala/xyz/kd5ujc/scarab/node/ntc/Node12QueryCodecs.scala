// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Order
import scala.collection.immutable.{SortedMap, TreeSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.storage.haskell.state.{Node12StateCodecs, Record, Wire}

/** A pool of a distribution as a Dijkstra query gives it: its stake and VRF key hash, and its
  * voting key with the epoch the key was registered in (`individualPoolStakeBls`, a `StrictMaybe
  * BlsKeyState`, `State/PoolDistr.hs:73` at cardano-ledger 48bf9494). The Leios build reports the
  * key without the epoch.
  */
private[ntc] final case class QueriedPoolStake(
    stake: Rational,
    totalPoolStake: CompactCoin,
    vrf: VRFVerKeyHash,
    blsKey: Option[BlsKeyState]
)

/** A pool distribution as a Dijkstra query gives it. */
private[ntc] final case class QueriedPoolDistr(
    pools: SortedMap[KeyHash[StakePool], QueriedPoolStake],
    totalActiveStake: NonZero[Coin]
)

private[ntc] object QueriedPoolDistr:
  /** `pd`, a distribution of `snapshot`, with the voting keys of the snapshot's pools
    * (`calculatePoolDistr`, `State/SnapShots.hs:686-706` at cardano-ledger 48bf9494).
    */
  def of(snapshot: SnapShot, pd: PoolDistr): QueriedPoolDistr =
    QueriedPoolDistr(
      pd.distribution.transform((id, p) =>
        QueriedPoolStake(
          p.stake,
          p.totalPoolStake,
          p.vrf,
          snapshot.pools.get(id).flatMap(_.blsKey.held)
        )
      ),
      pd.totalActiveStake
    )

/** A pool distribution as the build of the session reports it. Only 12.0's names the epochs of the
  * voting keys, which are looked up for it alone; the others have the distribution as the state
  * holds it.
  */
private[ntc] enum PoolDistrResult:
  /** The builds of the 11.x releases, which report no voting key. */
  case Release(distribution: PoolDistr)
  case Leios(distribution: PoolDistr)
  case Node12(distribution: QueriedPoolDistr)

private[ntc] object PoolDistrResult:
  /** `pd`, a distribution of `snapshot`, as a session that reads `table` is answered it. */
  def of(table: QueryTable, snapshot: SnapShot, pd: PoolDistr): PoolDistrResult = table match
    case QueryTable.Node11_1 | QueryTable.Node11_2 => Release(pd)
    case QueryTable.Leios                          => Leios(pd)
    case QueryTable.Node12                         => Node12(QueriedPoolDistr.of(snapshot, pd))

/** A seat of a committee with the pool it belongs to (`QueryResultLeiosSeat`,
  * `Api/State/Query.hs:1034-1038` at cardano-ledger 48bf9494).
  */
private[ntc] final case class QueriedSeat(
    weight: Rational,
    verificationKey: Option[Bytes],
    pool: KeyHash[StakePool]
)

private[ntc] object QueriedSeat:
  /** `toQueryResultLeiosSeats` (`Api/State/Query.hs:1118-1130` at cardano-ledger 48bf9494): the
    * seats beside the pools of the distribution the committee was selected from, largest stake
    * first, equal stakes by ascending id. The pairing is by position and ends with the shorter, so
    * only as many pools are ordered as there are seats.
    */
  def of(committee: LeiosCommittee, distribution: PoolDistr): Vector[QueriedSeat] =
    committee.seats
      .zip(seated(committee.seats.size, distribution))
      .map((seat, pool) => QueriedSeat(seat.weight, seat.verificationKey, pool))

  /** The `count` pools that come before the others, in their order. No two entries are equal under
    * [[seating]], which ends with the id.
    */
  private def seated(count: Int, distribution: PoolDistr): Vector[KeyHash[StakePool]] =
    if count == 0 then Vector.empty
    else
      distribution.distribution.iterator
        .foldLeft(TreeSet.empty(using seating))((kept, pool) => (kept + pool).take(count))
        .toVector
        .map(_._1)

  private val seating: Ordering[(KeyHash[StakePool], IndividualPoolStake)] = (a, b) =>
    val byStake = b._2.totalPoolStake.toBigInt.compare(a._2.totalPoolStake.toBigInt)
    if byStake != 0 then byStake else Order[KeyHash[StakePool]].compare(a._1, b._1)

/** The three replies cardano-node 12.0.0 writes in another form than the Leios build, whose query
  * module it otherwise shares ([[QueryTable.Node12]]): the ledger's encoders of its query results
  * at cardano-ledger 48bf9494. They are written for a client and never stored, so they are here and
  * not among the state's codecs.
  */
private[ntc] object Node12QueryCodecs:
  import Node12StateCodecs.given

  /** `EncCBOR QueryResultPoolDistr` from version 12 (`Api/State/Query.hs:962-970, 982` at
    * 48bf9494): what `GetPoolDistr2` answers in Dijkstra. Four items in every entry, the key a
    * `StrictMaybe` of `QueryResultBlsKeyState`, `[key, epoch]` (`:642-647`).
    */
  def setDistribution(using ProtVer): Codec[QueriedPoolDistr] =
    distribution(
      Record.of[QueriedPoolStake](
        (
          Wire.ratio,
          summon[Codec[CompactCoin]],
          summon[Codec[VRFVerKeyHash]],
          Wire.strictMaybe(summon[Codec[BlsKeyState]])
        )
      )
    )

  /** `EncCBOR PoolDistr` (`State/PoolDistr.hs:86-98` at 48bf9494): what `GetStakeDistribution2`
    * answers. The key, a `StrictMaybe` of `[key, epoch]` too, is a fourth item only where there is
    * one.
    */
  def poolDistr(using ProtVer): Codec[QueriedPoolDistr] =
    val key = Wire.strictMaybe(summon[Codec[BlsKeyState]])
    distribution(
      Wire.writeOnly[QueriedPoolStake]("a pool's stake of GetStakeDistribution2") { (p, out) =>
        out.arrayHead(if p.blsKey.isEmpty then 3 else 4)
        Wire.ratio.encode(p.stake, out)
        summon[Codec[CompactCoin]].encode(p.totalPoolStake, out)
        summon[Codec[VRFVerKeyHash]].encode(p.vrf, out)
        if p.blsKey.nonEmpty then key.encode(p.blsKey, out)
      }
    )

  private def distribution(
      pool: Codec[QueriedPoolStake]
  )(using ProtVer): Codec[QueriedPoolDistr] =
    Record.of[QueriedPoolDistr](
      (Wire.mapOf(summon[Codec[KeyHash[StakePool]]], pool), Node12StateCodecs.nonZero[Coin])
    )

  /** `EncCBOR QueryResultLeiosCommittee` (`Api/State/Query.hs:1092-1096` at 48bf9494): what
    * `GetLeiosCommittee` answers, the committee of this epoch and that of the next, a
    * `StrictMaybe`.
    */
  def committees(using ProtVer): Codec[LeiosCommitteeResult.Node12] =
    Record.of[LeiosCommitteeResult.Node12]((seats, Wire.strictMaybe(seats)))

  /** A `Vector` of seats, whose list has a definite length whatever its size (`encodeVector`,
    * `Binary/Encoding/Encoder.hs:536-542`), each `[weight, key, pool]`
    * (`Api/State/Query.hs:1044-1049`), both at 48bf9494.
    */
  private def seats(using ProtVer): Codec[Vector[QueriedSeat]] =
    val seat = Record.of[QueriedSeat](
      (
        Wire.ratio,
        Wire.strictMaybe(Node12StateCodecs.blsVerificationKey),
        summon[Codec[KeyHash[StakePool]]]
      )
    )
    Wire.writeOnly("the seats of GetLeiosCommittee") { (seats, out) =>
      out.arrayHead(seats.size)
      seats.foreach(seat.encode(_, out))
    }
