// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.syntax.all.*
import scala.collection.immutable.{SortedSet, TreeMap}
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
import xyz.kd5ujc.scarab.ledger.state.{EraTag, KeyHash, ProtVer, ShelleyBasedEra, StakePool}
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.node.read.{EraRead, EraViews}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellStateCodecs,
  LeiosStateCodecs,
  Node12StateCodecs,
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
  * Dijkstra answers these queries in the Leios session table at its lowest version, 12. The future
  * pool parameters in that era retain the voting keys stored in its ledger state.
  */
object CertStateAnswers:
  private[ntc] type DelegationsAndRewards = (Map[Credential, Bytes], Map[Credential, BigInt])

  /** The registered and future pool parameters a query returns, and their era's wire codec. */
  private enum ParameterForm[P]:
    case Earlier extends ParameterForm[PoolParams]
    case Leios extends ParameterForm[mirror.StakePoolParams]

    def current(network: Int, id: Bytes, pool: mirror.StakePoolState): Either[Unanswered, P] =
      this match
        case Earlier => Right(registered(network, id, pool))
        case Leios   => withKey(network, id, pool)

    def future(pool: mirror.StakePoolParams): Either[Unanswered, P] = this match
      case Earlier => futureParams(pool)
      case Leios   => Right(pool)

    /** `layout` is the layout of the state the parameters are of. */
    def codec(layout: StateLayout)(using ProtVer): Codec[P] = this match
      case Earlier => HaskellStateCodecs.poolParams
      case Leios   => votingPoolParams(layout)

  /** `StakePoolParams` with the voting key's place, in the codecs of the state's layout, which
    * refuse the other's: the 12.0 layout's, or the Leios layout's. The layouts of 11.1 and 11.2
    * answer nothing in Dijkstra.
    */
  private[ntc] def votingPoolParams(layout: StateLayout)(using
      ProtVer
  ): Codec[mirror.StakePoolParams] = layout match
    case StateLayout.Node12 => Node12StateCodecs.stakePoolParams
    case StateLayout.Leios | StateLayout.Node11_1 | StateLayout.Node11_2 =>
      LeiosStateCodecs.stakePoolParams

  private def parameterForm[E <: EraTag](
      era: ShelleyBasedEra[E]
  ): ParameterForm[QueryPoolParams[E]] =
    era match
      case ShelleyBasedEra.SShelley  => ParameterForm.Earlier
      case ShelleyBasedEra.SAllegra  => ParameterForm.Earlier
      case ShelleyBasedEra.SMary     => ParameterForm.Earlier
      case ShelleyBasedEra.SAlonzo   => ParameterForm.Earlier
      case ShelleyBasedEra.SBabbage  => ParameterForm.Earlier
      case ShelleyBasedEra.SConway   => ParameterForm.Earlier
      case ShelleyBasedEra.SDijkstra => ParameterForm.Leios

  /** `GetFilteredDelegationsAndRewardAccounts`: `queryStakePoolDelegsAndRewards`, the accounts of
    * the credentials asked for (none for the empty set), the pool each delegates to and its reward
    * balance (`Api/State/Query.hs:152-164`, cardano-ledger f649f975).
    */
  def delegationsAndRewards[E <: EraTag](
      l: EraRead[E],
      credentials: Set[Credential]
  ): Either[Unanswered, Bytes] =
    evaluateDelegationsAndRewards(EraFacts.ofEra(l.era, l), credentials)
      .flatMap(encodeDelegationsAndRewards(l.era, _))

  def evaluateDelegationsAndRewards[E <: EraTag](
      fx: EraFacts[E],
      credentials: Set[Credential],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, DelegationsAndRewards] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.cert.leftMap(Unanswered.Refused(_)).map { cert =>
        if credentials.isEmpty then (Map.empty, Map.empty)
        else
          given ShelleyBasedEra[E] = fx.l.era
          val matched = credentials.iterator.flatMap { cred =>
            mirrorCredential(cred)
              .flatMap(EraViews.account(cert, _))
              .map(cred -> _)
          }.toVector
          (
            matched.iterator.flatMap((c, a) => a.pool.map(pool => c -> pool.bytes)).toMap,
            matched.iterator.map((c, a) => c -> a.balance.toBigInt).toMap
          )
      }
    }

  def encodeDelegationsAndRewards[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: DelegationsAndRewards
  ): Either[Unanswered, Bytes] =
    inEra(era)(delegationsAndRewardsCodec.answer(result))

  /** `GetStakePools`: `getPools`, the ids of the registered pools (`Shelley/API/Wallet.hs:154-160`,
    * cardano-ledger f649f975), written with `toCBOR` (`Query.hs:1024`, ouroboros-consensus
    * 82ecba32): a set under tag 258 in every era, as the reference's answer in Babbage on the
    * devnet that walks the eras was (`d90102`, recorded 2026-11-15).
    */
  def stakePools[E <: EraTag](l: EraRead[E]): Either[Unanswered, Bytes] =
    evaluateStakePools(EraFacts.ofEra(l.era, l)).flatMap(encodeStakePools(l.era, _))

  def evaluateStakePools[E <: EraTag](
      fx: EraFacts[E],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, SortedSet[KeyHash[StakePool]]] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.certPools.leftMap(Unanswered.Refused(_)).map(_.keySet)
    }

  def encodeStakePools[E <: EraTag](
      era: ShelleyBasedEra[E],
      ids: SortedSet[KeyHash[StakePool]]
  ): Either[Unanswered, Bytes] =
    inEra(era) {
      Right(CborOut.build { w =>
        w.set(ids.size)
        ids.foreach(id => w.bytes(id.bytes))
      })
    }

  /** `GetStakePoolParams`: `queryPoolParameters`, the parameters of the registered pools asked for
    * (none for the empty set), the reward account on the node's network
    * (`Api/State/Query.hs:516-525`, cardano-ledger f649f975).
    */
  def stakePoolParams[E <: EraTag](
      l: EraRead[E],
      network: Int,
      ids: Set[Bytes]
  ): Either[Unanswered, Bytes] =
    evaluateStakePoolParams(EraFacts.ofEra(l.era, l), network, ids)
      .flatMap(encodeStakePoolParams(l.era, _, StateLayout.Node11_1))

  def evaluateStakePoolParams[E <: EraTag](
      fx: EraFacts[E],
      network: Int,
      ids: Set[Bytes],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, Map[Bytes, QueryPoolParams[E]]] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.certPools.leftMap(Unanswered.Refused(_)).flatMap { all =>
        val form = parameterForm(fx.l.era)
        all.iterator
          .collect { case (id, p) if ids(id.bytes) => id.bytes -> p }
          .toVector
          .traverse((id, p) => form.current(network, id, p).map(id -> _))
          .map(_.toMap)
      }
    }

  def encodeStakePoolParams[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: Map[Bytes, QueryPoolParams[E]],
      layout: StateLayout
  ): Either[Unanswered, Bytes] =
    inEra(era)(Wire.sortedMapOf(poolId, parameterForm(era).codec(layout)).answer(result))

  /** `GetPoolState`: `queryPoolState`, the registered pools' parameters, their future parameters,
    * their retirements and their deposits, of the pools asked for or of every pool
    * (`Api/State/Query.hs:485-514`, cardano-ledger f649f975).
    */
  def poolState[E <: EraTag](
      l: EraRead[E],
      network: Int,
      ids: Option[Set[Bytes]]
  ): Either[Unanswered, Bytes] =
    evaluatePoolState(EraFacts.ofEra(l.era, l), network, ids)
      .flatMap(encodePoolState(l.era, _, StateLayout.Node11_1))

  def evaluatePoolState[E <: EraTag](
      fx: EraFacts[E],
      network: Int,
      ids: Option[Set[Bytes]],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, PoolStateAnswer[QueryPoolParams[E]]] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.pState.leftMap(Unanswered.Refused(_)).flatMap { state =>
        def selected[V](m: Map[KeyHash[StakePool], V]): Map[Bytes, V] =
          m.iterator.collect {
            case (id, value) if ids.forall(_(id.bytes)) => id.bytes -> value
          }.toMap
        val pools = selected(state.stakePools)
        val future = selected(state.future)
        val retiring = selected(state.retiring).map((id, epoch) => id -> epoch.toBigInt)
        val deposits = pools.map((id, p) => id -> p.deposit.toBigInt)
        val form = parameterForm(fx.l.era)
        for
          currentRows <- pools.toVector
            .traverse((id, p) => form.current(network, id, p).map(id -> _))
          futureRows <- future.toVector.traverse((id, p) => form.future(p).map(id -> _))
        yield (currentRows.toMap, futureRows.toMap, retiring, deposits)
      }
    }

  def encodePoolState[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: PoolStateAnswer[QueryPoolParams[E]],
      layout: StateLayout
  ): Either[Unanswered, Bytes] =
    inEra(era)(poolStateCodec(parameterForm(era).codec(layout)).answer(result))

  /** `GetStakeSnapshots`: `queryStakeSnapshots`, each pool's stake in the mark, set and go
    * snapshots, and the snapshots' total active stakes (`Api/State/Query.hs:644-700`,
    * cardano-ledger f649f975).
    */
  def stakeSnapshots[E <: EraTag](
      l: EraRead[E],
      ids: Option[Set[Bytes]]
  ): Either[Unanswered, Bytes] =
    evaluateStakeSnapshots(EraFacts.ofEra(l.era, l), ids).flatMap(encodeStakeSnapshots(l.era, _))

  def evaluateStakeSnapshots[E <: EraTag](
      fx: EraFacts[E],
      ids: Option[Set[Bytes]],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, StakeSnapshotsAnswer] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.snapshots.leftMap(Unanswered.Refused(_)).map(stakeSnapshotsOf(fx.l.params, _, ids))
    }

  def encodeStakeSnapshots[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: StakeSnapshotsAnswer
  ): Either[Unanswered, Bytes] =
    inEra(era)(stakeSnapshotsCodec.answer(result))

  /** `GetStakeDelegDeposits`: `queryAccountsDeposits`, the deposit of each registered credential
    * asked for, of every one for the empty set (`Api/State/Query/Account.hs:24-33`, cardano-ledger
    * f649f975).
    */
  def stakeDelegDeposits[E <: EraTag](
      l: EraRead[E],
      credentials: Set[Credential]
  ): Either[Unanswered, Bytes] =
    evaluateStakeDelegDeposits(EraFacts.ofEra(l.era, l), credentials)
      .flatMap(encodeStakeDelegDeposits(l.era, _))

  def evaluateStakeDelegDeposits[E <: EraTag](
      fx: EraFacts[E],
      credentials: Set[Credential],
      table: QueryTable = QueryTable.Node11_1
  ): Either[Unanswered, Map[Credential, BigInt]] =
    supportedEra(fx.l.era, table).flatMap { _ =>
      fx.cert.leftMap(Unanswered.Refused(_)).map { cert =>
        given ShelleyBasedEra[E] = fx.l.era
        if credentials.isEmpty then
          EraViews.accounts(cert).map((k, a) => EraRead.credential(k) -> a.deposit.toBigInt).toMap
        else
          credentials.iterator.flatMap { cred =>
            mirrorCredential(cred)
              .flatMap(EraViews.account(cert, _))
              .map(a => cred -> a.deposit.toBigInt)
          }.toMap
      }
    }

  private def mirrorCredential(c: Credential): Option[mirror.Credential[mirror.Staking]] = c match
    case Credential.Key(h) =>
      mirror.KeyHash.fromBytes[mirror.Staking](h).toOption.map(mirror.Credential.KeyHashObj(_))
    case Credential.Script(h) =>
      mirror.ScriptHash.fromBytes(h).toOption.map(mirror.Credential.ScriptHashObj(_))

  def encodeStakeDelegDeposits[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: Map[Credential, BigInt]
  ): Either[Unanswered, Bytes] =
    inEra(era)(Wire.sortedMapOf(HaskellStateCodecs.nodeCredential, coin).answer(result))

  private def supportedEra[E <: EraTag](
      era: ShelleyBasedEra[E],
      table: QueryTable
  ): Either[Unanswered, ProtVer] =
    era match
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
        Right(Versions.eraLow(era))
      case ShelleyBasedEra.SDijkstra =>
        table match
          case QueryTable.Leios | QueryTable.Node12      => Right(Versions.eraLow(era))
          case QueryTable.Node11_1 | QueryTable.Node11_2 => Left(Unanswered.Unsupported)

  /** An answer of a query of `era`, written at the era's lowest version. */
  private def inEra[E <: EraTag](era: ShelleyBasedEra[E])(
      answer: ProtVer ?=> Either[Unanswered, Bytes]
  ): Either[Unanswered, Bytes] =
    answer(using Versions.eraLow(era))

  /** The bytes of an answer, or why there are none: its value is outside what the Haskell type
    * holds, or the state cannot be read.
    */
  extension [A](codec: Codec[A])
    private def answer(a: A): Either[Unanswered, Bytes] =
      codec.write(a).leftMap(_ => Unanswered.Unwritable)

  /** A pool's future parameters as the node's parameters write them (`StakePoolParams`'s nine
    * items): parameters holding a voting key, which nine items have no place for, are not written.
    */
  private[ntc] def futureParams(p: mirror.StakePoolParams): Either[Unanswered, PoolParams] =
    p.blsKey.named match
      case Some(_) => Left(Unanswered.Unwritable)
      case None    => Right(Convert.poolParamsBack(p))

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
    * #6226), as Dijkstra's answers write them. Its metadata is read as Dijkstra's decoder of the
    * pool's own layout reads it ([[mirror.PoolMetadata.read]] at version 12): its URL text definite
    * or chunked in the Leios build, and definite in 12.0.
    */
  private[ntc] def withKey(
      network: Int,
      id: Bytes,
      p: mirror.StakePoolState
  ): Either[Unanswered, mirror.StakePoolParams] =
    val key = mirror.PoolParamsBlsKey.certified(p.blsKey.stateLayout)
    p.metadata
      .traverse(
        mirror.PoolMetadata.read(_, DecoderVersion.of(Era.Dijkstra), p.blsKey.stateLayout)
      )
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

  /** `QueryPoolStateResult`: the pools' parameters, their future parameters, their retirements and
    * their deposits.
    */
  private[ntc] type PoolStateAnswer[P] =
    (Map[Bytes, P], Map[Bytes, P], Map[Bytes, BigInt], Map[Bytes, BigInt])

  private def poolStateCodec[P](paramsOf: Codec[P])(using ProtVer): Codec[PoolStateAnswer[P]] =
    val params = Wire.sortedMapOf(poolId, paramsOf)
    Record.of[PoolStateAnswer[P]](
      (params, params, Wire.sortedMapOf(poolId, coin), Wire.sortedMapOf(poolId, coin))
    )

  /** `StakeSnapshots`: each pool's stake in the mark, set and go snapshots, and their totals. */
  private[ntc] type StakeSnapshotsAnswer =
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
