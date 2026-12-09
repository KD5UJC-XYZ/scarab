// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.era.GovStateRecord
import xyz.kd5ujc.scarab.ledger.rules.{Convert, Counted, InstantStakeOps, ShelleyInstantStakeOps}

/** Native era-indexed state builders for rule tests, including independent VRF key counts, exact
  * snapshots and a pulser. The rule suites run on them through
  * [[xyz.kd5ujc.scarab.ledger.rules.NativeRules]].
  *
  * Every builder takes the era by its witness, as the rules do, so one test body can be written for
  * a family of eras.
  */
object Build:
  private def fail(why: String): Nothing = throw new AssertionError(why)

  /** The state of an empty chain in `epoch` with `params` in force (`NewEpochState.empty`). A
    * Dijkstra state's governance record is the era's: Conway's empty record with `params`, read
    * into Dijkstra's as the chain's translation reads it ([[GovStateRecord.fromStored]]).
    */
  def nes[E <: EraTag](epoch: Long, params: node.ProtocolParams)(using
      ShelleyBasedEra[E]
  ): NewEpochState[E] =
    nesAt[E](EpochNo.fromUnsigned(epoch), params)

  /** [[nes]] at `epoch`. */
  def nesAt[E <: EraTag](epoch: EpochNo, params: node.ProtocolParams)(using
      era: ShelleyBasedEra[E]
  ): NewEpochState[E] =
    era match
      case ShelleyBasedEra.SShelley  => NewEpochState.empty[Shelley](epoch, params)
      case ShelleyBasedEra.SAllegra  => NewEpochState.empty[Allegra](epoch, params)
      case ShelleyBasedEra.SMary     => NewEpochState.empty[Mary](epoch, params)
      case ShelleyBasedEra.SAlonzo   => NewEpochState.empty[Alonzo](epoch, params)
      case ShelleyBasedEra.SBabbage  => NewEpochState.empty[Babbage](epoch, params)
      case ShelleyBasedEra.SConway   => NewEpochState.empty[Conway](epoch, params)
      case ShelleyBasedEra.SDijkstra => dijkstra(epoch, params)

  /** The ledger state of [[nes]] (`Empty.ledgerState`). */
  def ledgerState[E <: EraTag](params: node.ProtocolParams)(using
      ShelleyBasedEra[E]
  ): LedgerState[E] =
    nes[E](0L, params).es.ls

  /** [[nes]] in Dijkstra. */
  def dijkstra(epoch: EpochNo, params: node.ProtocolParams): NewEpochState[Dijkstra] =
    val c = NewEpochState.empty[Conway](epoch, params)
    val gov = GovStateRecord
      .fromStored[Dijkstra](c.es.ls.utxo.gov)
      .fold(e => fail(s"$e"), identity)
    val u = c.es.ls.utxo
    NewEpochState[Dijkstra](
      c.epoch,
      c.bprev,
      c.bcur,
      EpochState[Dijkstra](
        c.es.chainAccount,
        LedgerState[Dijkstra](
          c.es.ls.cert,
          UTxOState[Dijkstra](u.utxo, u.deposited, u.fees, gov, u.instantStake, u.donation),
          None
        ),
        c.es.snapshots,
        c.es.nonMyopic
      ),
      c.ru,
      c.layout,
      ()
    )

  /** The ledger state of `nes` with the node's phase-2 counters at zero: what a LEDGER judgment is
    * run on.
    */
  def counted[E <: EraTag](nes: NewEpochState[E]): Counted[LedgerState[E]] =
    Counted(nes.es.ls, node.PlutusStats.zero)

  /** `nes` holding `funds` as its UTxO set, and the instant stake they make. */
  def funded[E <: EraTag](nes: NewEpochState[E], funds: Map[node.TxIn, node.TxOut])(using
      era: ShelleyBasedEra[E]
  ): NewEpochState[E] =
    val ls = nes.es.ls
    def shelleyStake: ShelleyInstantStake =
      ShelleyInstantStakeOps
        .update(Empty.instantStake[Shelley], funds.values, Nil)
        .fold(e => fail(s"$e"), identity)
    def conwayStake: ConwayInstantStake =
      InstantStakeOps
        .update(Empty.instantStake[Conway], funds.values, Nil)
        .fold(e => fail(s"$e"), identity)
    val stake: InstantStake[E] = era match
      case ShelleyBasedEra.SShelley  => shelleyStake
      case ShelleyBasedEra.SAllegra  => shelleyStake
      case ShelleyBasedEra.SMary     => shelleyStake
      case ShelleyBasedEra.SAlonzo   => shelleyStake
      case ShelleyBasedEra.SBabbage  => shelleyStake
      case ShelleyBasedEra.SConway   => conwayStake
      case ShelleyBasedEra.SDijkstra => conwayStake
    nes.copy(es =
      nes.es.copy(ls =
        ls.copy[E](utxo =
          ls.utxo.copy[E](utxo = UtxoTables(node.Utxo(funds)), instantStake = stake)
        )
      )
    )

  /** The state's parameters of the node's `params` in the 11.1 layout (or the one of `blsKey`), as
    * POOL makes them, their metadata's hash read.
    */
  def stakePoolParams(
      params: node.PoolParams,
      blsKey: PoolParamsBlsKey = PoolParamsBlsKey.Node11_1
  ): StakePoolParams =
    params.metadata
      .fold[Either[Any, Option[PoolMetadata]]](Right(None))(PoolMetadata.held(_).map(Some(_)))
      .flatMap(Convert.stakePoolParams(params, blsKey, _))
      .fold(e => fail(s"$e"), identity)

  /** `nes` with the pool registered and its supplied VRF keys seeded in the key-count map,
    * independently of the protocol version. `future` is a re-registration waiting for the next
    * epoch. Tests of pre-version-11 key-map maintenance must set their starting map explicitly.
    */
  def pool[E <: EraTag](
      nes: NewEpochState[E],
      params: node.PoolParams,
      deposit: BigInt,
      future: Option[node.PoolParams] = None
  )(using ShelleyBasedEra[E]): NewEpochState[E] =
    val operator = Convert.keyHash[StakePool](params.operator).fold(e => fail(s"$e"), identity)
    val state = Convert
      .poolState(
        params,
        PoolBlsKey.Node11_1,
        CompactCoin.fromBigInt(deposit).fold(e => fail(s"$e"), identity),
        Sorted.emptySet[Credential[Staking]]
      )
      .fold(e => fail(s"$e"), identity)
    val keys =
      (params +: future.toVector).flatMap(p => VRFVerKeyHash.fromBytes(p.vrfKeyHash).toOption)
    val ls = nes.es.ls
    val ps = LedgerState.pState[E].get(ls)
    val next = ps.copy(
      stakePools = ps.stakePools.updated(operator, state),
      future = future.fold(ps.future)(f => ps.future.updated(operator, stakePoolParams(f))),
      vrfKeyHashes = keys.foldLeft(ps.vrfKeyHashes)((m, k) => m.updated(k, NonZero.oneWord))
    )
    nes.copy(es = nes.es.copy(ls = LedgerState.pState[E].replace(next)(ls)))
