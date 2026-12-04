// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.syntax.all.*
import scala.collection.immutable.TreeMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Credential,
  DecoderVersion,
  PoolParams,
  ProtocolParams,
  RewardAccount
}
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state as mirror
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ProtVer, ShelleyBasedEra}
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.node.read.{EraRead, EraViews, Read}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellStateCodecs,
  LeiosStateCodecs,
  Record,
  Versions,
  Wire
}
import xyz.kd5ujc.scarab.storage.haskell.state.NodeOrders.given

/** The answers of the queries that read the certificate state of a Shelley-based era, its pools and
  * its stake accounts, and of the pools' stake snapshots: `GetFilteredDelegationsAndRewardAccounts`
  * (10), `GetStakePools` (16), `GetStakePoolParams` (17), `GetPoolState` (19), `GetStakeSnapshots`
  * (20) and `GetStakeDelegDeposits` (22). The reference answers each alike in every Shelley-based
  * era (`answerPureBlockQuery`, `Shelley/Ledger/Query.hs:430-431, 440-453`, ouroboros-consensus
  * 82ecba32), the ledger reading the era's certificate state through `EraCertState`, Shelley's
  * accounts before Conway and Conway's in it (`Api/State/Query.hs:152-164, 485-525, 644-700`,
  * `Api/State/Query/Account.hs:24-33`, `Shelley/API/Wallet.hs:154-160`, cardano-ledger f649f975);
  * it writes them at the era's lowest version (`LC.toEraCBOR @era`, `Query.hs:1018, 1025-1030`), so
  * that a pool's owners are a set under tag 258 from Conway and a plain list before it, and
  * `GetStakePools` with `toCBOR` (`Query.hs:1024`).
  *
  * In Dijkstra of the Leios build the reference answers them alike (`answerPureBlockQuery`,
  * `Shelley/Ledger/Query.hs:377-398`, ouroboros-consensus e22007791db8) and writes them at
  * Dijkstra's lowest version, 12 (`encodeShelleyResult`, `:915-934`), where a pool's parameters
  * carry its voting key ([[Form.LeiosDijkstra]]), to a session that reads queries as that build
  * does ([[QueryTable.Leios]]); a session of the 11.1 build's table gets none of them there, as
  * that build answers none.
  */
object CertStateAnswers:
  /** `GetFilteredDelegationsAndRewardAccounts`: `queryStakePoolDelegsAndRewards`, the accounts of
    * the credentials asked for (none for the empty set), the pool each delegates to and its reward
    * balance (`Api/State/Query.hs:152-164`, cardano-ledger f649f975).
    */
  def delegationsAndRewards[E <: EraTag](
      l: EraRead[E],
      table: QueryTable,
      credentials: Set[Credential]
  ): Either[Unanswered, Bytes] =
    inEra(l, table) { _ =>
      delegationsAndRewardsCodec.answerRead(accounts(l).map { all =>
        val asked = all.filter((c, _) => credentials(c)).toMap
        (
          asked.flatMap((c, a) => a.pool.map(pool => c -> pool.bytes)),
          asked.map((c, a) => c -> a.balance.toBigInt)
        )
      })
    }

  /** `GetStakePools`: `getPools`, the ids of the registered pools (`Shelley/API/Wallet.hs:154-160`,
    * cardano-ledger f649f975), written with `toCBOR` (`Query.hs:1024`, ouroboros-consensus
    * 82ecba32): a set under tag 258 in every era, as the reference's answer in Babbage on the
    * devnet that walks the eras was (`d90102`, recorded 2026-11-15).
    */
  def stakePools[E <: EraTag](l: EraRead[E], table: QueryTable): Either[Unanswered, Bytes] =
    inEra(l, table) { _ =>
      pools(l).leftMap(Unanswered.Refused(_)).map { all =>
        CborOut.build { w =>
          w.set(all.size)
          all.keysIterator.foreach(id => w.bytes(id.bytes))
        }
      }
    }

  /** `GetStakePoolParams`: `queryPoolParameters`, the parameters of the registered pools asked for
    * (none for the empty set), the reward account on the node's network
    * (`Api/State/Query.hs:516-525`, cardano-ledger f649f975; `:537-546` at 2db03976), in Dijkstra
    * with each pool's voting key ([[withKey]]).
    */
  def stakePoolParams[E <: EraTag](
      l: EraRead[E],
      table: QueryTable,
      network: Int,
      ids: Set[Bytes]
  ): Either[Unanswered, Bytes] =
    inEra(l, table) {
      case Form.UpToConway(_) =>
        Wire
          .sortedMapOf(poolId, HaskellStateCodecs.poolParams)
          .answerRead(pools(l).map { all =>
            all.iterator.collect {
              case (id, p) if ids(id.bytes) => id.bytes -> registered(network, id.bytes, p)
            }.toMap
          })
      case Form.LeiosDijkstra =>
        pools(l)
          .leftMap(Unanswered.Refused(_))
          .flatMap(
            _.toVector
              .collect { case (id, p) if ids(id.bytes) => id.bytes -> p }
              .traverse((id, p) => withKey(network, id, p).map(id -> _))
          )
          .flatMap(rows =>
            Wire.sortedMapOf(poolId, LeiosStateCodecs.stakePoolParams).answer(rows.toMap)
          )
    }

  /** `GetPoolState`: `queryPoolState`, the registered pools' parameters, their future parameters,
    * their retirements and their deposits, of the pools asked for or of every pool
    * (`Api/State/Query.hs:485-514`, cardano-ledger f649f975; `mkQueryPoolStateResult`, `:506-534`
    * at 2db03976), in Dijkstra the parameters with their voting keys: the registered pools' read
    * back from their state ([[withKey]]), the future ones as the state holds them.
    */
  def poolState[E <: EraTag](
      l: EraRead[E],
      table: QueryTable,
      network: Int,
      ids: Option[Set[Bytes]]
  ): Either[Unanswered, Bytes] =
    def pick[V](m: Map[Bytes, V]): Map[Bytes, V] =
      ids.fold(m)(keep => m.filter((id, _) => keep(id)))
    inEra(l, table) { form =>
      pState(l).leftMap(Unanswered.Refused(_)).flatMap { state =>
        val registeredPools = pick(state.stakePools.iterator.map((id, p) => id.bytes -> p).toMap)
        val future = pick(state.future.iterator.map((id, p) => id.bytes -> p).toMap)
        val retiring = pick(state.retiring.iterator.map((id, e) => id.bytes -> e.toBigInt).toMap)
        val deposits = registeredPools.map((id, p) => id -> p.deposit.toBigInt)
        form match
          case Form.UpToConway(_) =>
            future.toVector
              .traverse((id, p) => futureParams(p).map(id -> _))
              .flatMap(futureRows =>
                poolStateCodec(HaskellStateCodecs.poolParams).answer(
                  (
                    registeredPools.map((id, p) => id -> registered(network, id, p)),
                    futureRows.toMap,
                    retiring,
                    deposits
                  )
                )
              )
          case Form.LeiosDijkstra =>
            registeredPools.toVector
              .traverse((id, p) => withKey(network, id, p).map(id -> _))
              .flatMap(current =>
                poolStateCodec(LeiosStateCodecs.stakePoolParams)
                  .answer((current.toMap, future, retiring, deposits))
              )
      }
    }

  /** `GetStakeSnapshots`: `queryStakeSnapshots`, each pool's stake in the mark, set and go
    * snapshots, and the snapshots' total active stakes (`Api/State/Query.hs:644-700`,
    * cardano-ledger f649f975).
    */
  def stakeSnapshots[E <: EraTag](
      l: EraRead[E],
      table: QueryTable,
      ids: Option[Set[Bytes]]
  ): Either[Unanswered, Bytes] =
    inEra(l, table)(_ =>
      stakeSnapshotsCodec.answerRead(l.snapshots.map(stakeSnapshotsOf(l.params, _, ids)))
    )

  /** `GetStakeDelegDeposits`: `queryAccountsDeposits`, the deposit of each registered credential
    * asked for, of every one for the empty set (`Api/State/Query/Account.hs:24-33`, cardano-ledger
    * f649f975).
    */
  def stakeDelegDeposits[E <: EraTag](
      l: EraRead[E],
      table: QueryTable,
      credentials: Set[Credential]
  ): Either[Unanswered, Bytes] =
    inEra(l, table) { _ =>
      Wire
        .sortedMapOf(HaskellStateCodecs.nodeCredential, coin)
        .answerRead(accounts(l).map { all =>
          all
            .filter((c, _) => credentials.isEmpty || credentials(c))
            .map((c, a) => c -> a.deposit.toBigInt)
            .toMap
        })
    }

  /** How the answers of a state are written, by its era and the session's table: each at the era's
    * lowest version (`LC.toEraCBOR @era`). The era decides what a pool's parameters hold.
    */
  private enum Form:
    /** An era from Shelley to Conway: a pool's parameters are the node's nine items. */
    case UpToConway(eraLow: ProtVer)

    /** Dijkstra of the Leios build, at version 12: a pool's parameters with its voting key, ten
      * items where it has one (`withStakePoolParamsFlatEncoding`, `State/StakePool.hs:738-777`,
      * cardano-ledger 2db03976).
      */
    case LeiosDijkstra

    def version: ProtVer = this match
      case UpToConway(eraLow) => eraLow
      case LeiosDijkstra      => Versions.eraLow(ShelleyBasedEra.SDijkstra)

  /** An answer of a query of the era of `l`, in its era's form, at the era's lowest version. A
    * Dijkstra state answers in the Leios build's form only to a session of that build's table
    * (version 23); to one of the 11.1 build's table it answers none, as that build answers none.
    */
  private def inEra[E <: EraTag](l: EraRead[E], table: QueryTable)(
      answer: Form => ProtVer ?=> Either[Unanswered, Bytes]
  ): Either[Unanswered, Bytes] =
    val form = l.era match
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
        Right(Form.UpToConway(Versions.eraLow(l.era)))
      case ShelleyBasedEra.SDijkstra =>
        table match
          case QueryTable.Leios    => Right(Form.LeiosDijkstra)
          case QueryTable.Node11_1 => Left(Unanswered.Unsupported)
    form.flatMap(f => answer(f)(using f.version))

  /** The bytes of an answer, or why there are none: its value is outside what the Haskell type
    * holds, or the state cannot be read.
    */
  extension [A](codec: Codec[A])
    private def answer(a: A): Either[Unanswered, Bytes] =
      codec.write(a).leftMap(_ => Unanswered.Unwritable)

    private def answerRead(a: Read[A]): Either[Unanswered, Bytes] =
      a.leftMap(Unanswered.Refused(_)).flatMap(answer)

  /** The pools of the era's certificate state. */
  private def pState[E <: EraTag](l: EraRead[E]): Read[mirror.PState] =
    l.cert.map(EraViews.pState(_)(using l.era))

  private def pools[E <: EraTag](
      l: EraRead[E]
  ): Read[Map[mirror.KeyHash[mirror.StakePool], mirror.StakePoolState]] =
    pState(l).map(_.stakePools)

  /** The stake accounts of the era's certificate state by credential, as every era's accounts see
    * them.
    */
  private def accounts[E <: EraTag](
      l: EraRead[E]
  ): Read[Iterator[(Credential, EraViews.Account)]] =
    l.cert.map(c => EraViews.accounts(c)(using l.era).map((k, a) => EraRead.credential(k) -> a))

  /** A pool's future parameters as the node's parameters write them (`StakePoolParams`'s nine
    * items): parameters holding a voting key, which nine items have no place for, are not written.
    */
  private[ntc] def futureParams(p: mirror.StakePoolParams): Either[Unanswered, PoolParams] =
    p.blsKey match
      case mirror.PoolParamsBlsKey.Leios(Some(_)) => Left(Unanswered.Unwritable)
      case mirror.PoolParamsBlsKey.Leios(None) | mirror.PoolParamsBlsKey.Node11_1 =>
        Right(Convert.poolParamsBack(p))

  /** The parameters of a registered pool as the reference reads them back
    * (`stakePoolStateToStakePoolParams`, `State/StakePool.hs:275-291`, cardano-ledger f649f975):
    * the reward account on the node's network.
    */
  private def registered(network: Int, id: Bytes, p: mirror.StakePoolState): PoolParams =
    PoolParams(
      id,
      p.vrf.bytes,
      p.pledge.value,
      p.cost.value,
      p.margin,
      RewardAccount(network, EraRead.credential(p.accountId)),
      p.owners.iterator.map(_.bytes).toSet,
      p.relays,
      p.metadata
    )

  /** `stakePoolStateToStakePoolParams` (`State/StakePool.hs:357-374`, cardano-ledger cf400247): a
    * registered pool's parameters read back from its state ([[registered]]) with no voting key
    * (`sppBlsKey = SNothing`, `:363`: the state keeps no proof of possession to give back, ledger
    * #6226), as Dijkstra's answers write them. Its metadata is read as
    * Dijkstra's decoder of the Leios build reads it, its URL text definite or chunked
    * ([[mirror.PoolMetadata.read]] at version 12).
    */
  private[ntc] def withKey(
      network: Int,
      id: Bytes,
      p: mirror.StakePoolState
  ): Either[Unanswered, mirror.StakePoolParams] =
    val key = p.blsKey match
      case mirror.PoolBlsKey.Leios(_) => mirror.PoolParamsBlsKey.Leios(None)
      case mirror.PoolBlsKey.Node11_1 => mirror.PoolParamsBlsKey.Node11_1
    p.metadata
      .traverse(mirror.PoolMetadata.read(_, DecoderVersion.of(Era.Dijkstra), StateLayout.Leios))
      .leftMap(Unanswered.UnreadablePoolMetadata(_))
      .flatMap(metadata =>
        Convert
          .stakePoolParams(registered(network, id, p), key, metadata)
          .leftMap(e => Unanswered.Refused(mirror.MirrorError.Vocab(e)))
      )

  private val coin = Wire.word(64)
  private val poolId = Wire.hash(28)

  private def delegationsAndRewardsCodec(using
      ProtVer
  ): Codec[(Map[Credential, Bytes], Map[Credential, BigInt])] =
    Record.of[(Map[Credential, Bytes], Map[Credential, BigInt])](
      (
        Wire.sortedMapOf(HaskellStateCodecs.nodeCredential, poolId),
        Wire.sortedMapOf(HaskellStateCodecs.nodeCredential, coin)
      )
    )

  /** `QueryPoolStateResult` (`Api/State/Query.hs:475-487`, cardano-ledger 2db03976): the pools'
    * parameters `P`, their future parameters, their retirements and their deposits.
    */
  private type PoolStateAnswer[P] =
    (Map[Bytes, P], Map[Bytes, P], Map[Bytes, BigInt], Map[Bytes, BigInt])

  private def poolStateCodec[P](paramsOf: Codec[P])(using ProtVer): Codec[PoolStateAnswer[P]] =
    val params = Wire.sortedMapOf(poolId, paramsOf)
    Record.of[PoolStateAnswer[P]](
      (params, params, Wire.sortedMapOf(poolId, coin), Wire.sortedMapOf(poolId, coin))
    )

  /** `StakeSnapshots`: each pool's stake in the mark, set and go snapshots, and their totals. */
  private type StakeSnapshotsAnswer =
    (Map[Bytes, (BigInt, BigInt, BigInt)], BigInt, BigInt, BigInt)

  private def stakeSnapshotsCodec(using ProtVer): Codec[StakeSnapshotsAnswer] =
    Record.of[StakeSnapshotsAnswer](
      (
        Wire.sortedMapOf(poolId, Record.of[(BigInt, BigInt, BigInt)]((coin, coin, coin))),
        coin,
        coin,
        coin
      )
    )

  /** `queryStakeSnapshots` (`Api/State/Query.hs:644-700`, cardano-ledger f649f975). Without a list
    * of pools: before protocol version 11 the pools that have a delegator in any snapshot, each
    * with its stake in every snapshot (zero where it has none); from 11 those with stake, and of
    * the pools asked for only those with stake. The totals are each snapshot's active stake, 1 when
    * it has none (`ssTotalActiveStake`, `sumAllActiveStake`, `State/SnapShots.hs:272-281, 397-403`,
    * `State/Stake.hs:157-160`).
    */
  private[ntc] def stakeSnapshotsOf(
      params: ProtocolParams,
      snapshots: mirror.SnapShots,
      ids: Option[Set[Bytes]]
  ): StakeSnapshotsAnswer =
    val snaps = Vector(snapshots.mark, snapshots.set, snapshots.go)
    val before11 = params.protocolMajor < 11
    // each pool's stake in each snapshot, by pool id
    val stakes: Vector[Map[Bytes, BigInt]] =
      snaps.map(_.pools.iterator.map((id, s) => id.bytes -> s.stake.toBigInt).toMap)
    def stakeOf(i: Int, p: Bytes): BigInt = stakes(i).getOrElse(p, BigInt(0))
    val chosen: Set[Bytes] = ids.getOrElse {
      snaps
        .flatMap(_.pools.iterator.collect {
          case (p, s) if (if before11 then !s.numDelegators.isZero else s.stake.toBigInt > 0) =>
            p.bytes
        })
        .toSet
    }
    val rows = chosen.toVector
      .map(p => p -> snaps.indices.map(stakeOf(_, p)))
      .filter((_, st) => before11 || st.exists(_ > 0))
      .map((p, st) => p -> (st(0), st(1), st(2)))
    (TreeMap.from(rows), totalActive(snaps(0)), totalActive(snaps(1)), totalActive(snaps(2)))

  /** The active stake of a snapshot, summed; 1 for none (a `NonZero Coin`). */
  private def totalActive(s: mirror.SnapShot): BigInt =
    s.activeStake.entries.valuesIterator
      .foldLeft(BigInt(0))(_ + _.stake.value.toBigInt)
      .max(1)
