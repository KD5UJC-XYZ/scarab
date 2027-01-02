// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.state.PraosState
import xyz.kd5ujc.scarab.ledger.{CrossingForecastFailure, ProtocolParams}
import xyz.kd5ujc.scarab.ledger.era.GovStateRecord
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, Globals, TickFailure}
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  Dijkstra,
  EpochNo,
  FuturePParams,
  LeiosSeating,
  LeiosVoteKeys,
  NewEpochState,
  PoolDistr,
  ProtVer,
  SlotNo,
  SnapShots,
  WithOrigin
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32}

/** The parts of the hard-fork combinator's crossing from Conway (Praos) into Dijkstra (Praos2) that
  * concern the protocol, at ouroboros-consensus 2416493b with cardano-ledger 9df9f98c (the forecast
  * across the boundary at ouroboros-consensus e2200779, [[forecast]]): the chain-dependent state
  * and the ledger view forecast across the boundary, and Dijkstra's own forecast
  * ([[forecastInEra]]). All are pure; the node's header rules use them under the Leios build
  * (`NodeHeaderRules`), and its ledger does not enter Dijkstra (#54).
  */
object DijkstraCrossing:

  /** `translateChainDepState` of `TranslateProto (Praos c) (Praos2 c)`
    * (`Protocol/Praos2.hs:189-200`, ouroboros-consensus 2416493b), which the crossing applies
    * through `translateChainDepStateAcrossShelley` (`Cardano/CanHardFork.hs:166-173`,
    * `Shelley/ShelleyHFC.hs:304-317`): every field carried unchanged and no announcement, since no
    * Praos header could carry one. The epoch transition is the tick's, not the translation's.
    */
  def chainDepState(praos: PraosState): Praos2.State = Praos2.State(praos, None)

  /** `crossEraForecastBound` (`Ouroboros/Consensus/Forecast.hs:174-200`, ouroboros-consensus
    * 2416493b): the exclusive upper bound of a forecast from `tip` across a transition at
    * `transition`, the lesser of what a next block of this era and the first block of the next
    * could change. Slot additions are the reference's unsigned words.
    */
  def forecastBound(
      tip: WithOrigin[SlotNo],
      transition: SlotNo,
      currentLookahead: BigInt,
      nextLookahead: BigInt
  ): SlotNo =
    val tipSucc = successor(tip)
    val fromNext = addSlots(nextLookahead, transition)
    if tipSucc.toBigInt < transition.toBigInt then
      val fromCurrent = addSlots(currentLookahead, tipSucc)
      if fromCurrent.toBigInt < fromNext.toBigInt then fromCurrent else fromNext
    else fromNext

  /** `crossEraForecastAcrossShelley` from Conway into Dijkstra (`Cardano/CanHardFork.hs:173-178`,
    * `forecastAcrossShelley`, `Shelley/ShelleyHFC.hs:314-356`, ouroboros-consensus e2200779): the
    * Dijkstra ledger view of `forecastFor` from the Conway state `nes` at `tip`, the transition at
    * `transition`. Conway's own view is forecast (`ledgerViewForecastAt` of Conway, Praos's
    * `ledgerViewForecastAtPolyPraos`, `Shelley/Ledger/SupportsProtocol.hs:120-154`) and translated
    * into Praos2's by `translateLedgerView` of `TranslateProto (Praos c) (Praos2 c)`
    * (`Protocol/Praos2.hs:230-268`), with the Dijkstra genesis as its context: the pools, the size
    * bounds and the protocol version are Conway's view's, the Leios parameters the genesis's
    * (`dgUpgradePParams`), and the committee is empty, none being seated before a snapshot rotation
    * within Dijkstra. This replaces consensus 2416493b's `crossEraForecastConwayToDijkstraWrapper`,
    * which forecast with Dijkstra's rules on the translated state and so seated the set snapshot's
    * committee.
    *
    * The slot must be before the crossing's bound ([[forecastBound]], the stability windows of
    * `conway` and `dijkstra`); then Conway's forecast's own bound, the stability window past the
    * tip's successor, holds as well where the windows are equal, and where it does not the
    * reference's `error` is the failure here. At the tip Conway's view is the state's
    * (`ledgerViewAtTip`); after it the state is first ticked by TICKF ([[praosAt]]).
    */
  def forecast(
      conway: Globals,
      dijkstra: Globals,
      transition: SlotNo,
      forecastFor: SlotNo,
      tip: WithOrigin[SlotNo],
      nes: NewEpochState[Conway]
  ): Either[CrossingForecastFailure, Praos2.LedgerView] =
    val maxFor =
      forecastBound(tip, transition, conway.stabilityWindow, dijkstra.stabilityWindow)
    for
      _ <- within(tip, maxFor, forecastFor)
      genesis <- dijkstra.ledger.dijkstra
        .toRight(CrossingForecastFailure.Translation(TickFailure.NoDijkstraGenesis))
      _ <- inEraBound(conway, forecastFor, tip)
      praos = praosAt(conway, forecastFor, tip, Basis.ofConway(nes))
      // `translateLedgerView`: the Leios parameters are the genesis's, which `upgrade` lays over
      // the Conway parameters, keeping the bounds and the protocol version the view reads
      view <- ledgerView(
        praos._1,
        genesis.upgrade(praos._2),
        Praos2.CommitteeSeats.Seated(LeiosSeating.empty)
      )
    yield view

  /** `ledgerViewForecastAtPolyPraos` of Dijkstra (`Shelley/Ledger/SupportsProtocol.hs:105-140`,
    * ouroboros-consensus 2416493b, the forecast of `ledgerViewForecastAt` for a Praos2 era): the
    * ledger view of `forecastFor` from the Dijkstra state `nes` at `tip`, the state's own at the
    * tip (`currentForecast`) and after it the state ticked by TICKF ([[tickf]]), up to the
    * exclusive bound of the stability window past the tip's successor. Dijkstra is the last era of
    * the build, so no transition bounds it.
    */
  def forecastInEra(
      dijkstra: Globals,
      forecastFor: SlotNo,
      tip: WithOrigin[SlotNo],
      nes: NewEpochState[Dijkstra]
  ): Either[CrossingForecastFailure, Praos2.LedgerView] =
    // the view is made only once the bound holds (`ledgerViewForecastAtPolyPraos` throws first)
    inEraBound(dijkstra, forecastFor, tip).flatMap(_ =>
      viewAt(dijkstra, forecastFor, tip, Basis.of(nes))
    )

  /** The bound of [[forecastInEra]]: none at the tip itself, else the stability window past the
    * tip's successor (`maxFor`, exclusive).
    */
  private def inEraBound(
      dijkstra: Globals,
      forecastFor: SlotNo,
      tip: WithOrigin[SlotNo]
  ): Either[CrossingForecastFailure, Unit] =
    if tip == WithOrigin.At(forecastFor) then Right(())
    else within(tip, addSlots(dijkstra.stabilityWindow, successor(tip)), forecastFor)

  /** What the forecast reads of a Dijkstra state: its epoch, its snapshots and its current and
    * future parameters.
    */
  private final case class Basis(
      epoch: EpochNo,
      snapshots: SnapShots,
      current: ProtocolParams,
      future: FuturePParams
  )

  private object Basis:
    def of(nes: NewEpochState[Dijkstra]): Basis =
      val gov = nes.es.ls.utxo.gov
      Basis(
        nes.epoch,
        nes.es.snapshots,
        GovStateRecord.view(gov.cgsCurPParams),
        GovStateRecord.futureView(gov.cgsFuturePParams)
      )

    /** What Conway's forecast reads of a Conway state. */
    def ofConway(nes: NewEpochState[Conway]): Basis =
      val gov = nes.es.ls.utxo.gov
      Basis(nes.epoch, nes.es.snapshots, gov.curPParams, gov.futurePParams)

  /** The view of [[forecastInEra]] once its bound holds. */
  private def viewAt(
      dijkstra: Globals,
      forecastFor: SlotNo,
      tip: WithOrigin[SlotNo],
      basis: Basis
  ): Either[CrossingForecastFailure, Praos2.LedgerView] =
    if tip == WithOrigin.At(forecastFor) then
      seated(dijkstra.ledger.leiosVoteKeys, basis.snapshots).flatMap(
        ledgerView(PoolDistr.of(basis.snapshots.set), basis.current, _)
      )
    else tickf(dijkstra, forecastFor, basis).flatMap(ledgerView.tupled)

  /** The committee the set snapshot seats (`ssStakeSet . ssLeiosCommittee`, the forecast's
    * `dfLeiosCommittee`, `Dijkstra/Forecast.hs:134`, cardano-ledger 9df9f98c).
    */
  private def seated(
      keys: LeiosVoteKeys,
      snapshots: SnapShots
  ): Either[CrossingForecastFailure, Praos2.CommitteeSeats] =
    snapshots.layout match
      case l: SnapShots.Layout.Leios =>
        LeiosVoteKeys
          .setSeating(keys, snapshots, l)
          .bimap(CrossingForecastFailure.Seating(_), Praos2.CommitteeSeats.Seated(_))
      case SnapShots.Layout.Node11_1 => Left(CrossingForecastFailure.CommitteeOfNode11_1)

  /** The pools and the parameters of the view of `slot` from `basis` at `tip` that Conway's TICKF
    * gives and Praos's view reads (`forecastToPolyPraosLedgerView`): the state's own at the tip,
    * else as [[tickf]] ticks them.
    */
  private def praosAt(
      globals: Globals,
      slot: SlotNo,
      tip: WithOrigin[SlotNo],
      basis: Basis
  ): (PoolDistr, ProtocolParams) =
    if tip == WithOrigin.At(slot) then (PoolDistr.of(basis.snapshots.set), basis.current)
    else
      val (crossed, solid) = ticked(globals, slot, basis)
      if crossed then (PoolDistr.of(basis.snapshots.mark), solid)
      else (PoolDistr.of(basis.snapshots.set), basis.current)

  /** Whether TICKF to `slot` crosses into the epoch after the state's, and the parameters it puts
    * in force there: the future parameters made certain from the slot of no return, the next
    * epoch's taking effect.
    */
  private def ticked(globals: Globals, slot: SlotNo, basis: Basis): (Boolean, ProtocolParams) =
    val now = slot.toBigInt
    val epoch = globals.epochOf(now)
    val pointOfNoReturn = globals.slotOfNoReturn(epoch)
    val future = basis.future
    val solid = if now < pointOfNoReturn then future else EraLedger.solidify(future)
    (epoch == basis.epoch.toBigInt + 1, solid.definite.getOrElse(basis.current))

  /** TICKF of Dijkstra, Conway's (`EraRule "TICKF" DijkstraEra = Conway.TICKF`,
    * `Dijkstra/Era.hs:224`; `Conway/Rules/Tickf.hs:59-85`; cardano-ledger 9df9f98c), as far as the
    * header view reads it: the future parameters made certain from the slot of no return
    * (`solidifyNextEpochPParams`, `Shelley/Rules/Tick.hs:147-159`; `getTheSlotOfNoReturn`,
    * `Slot.hs:106-114`), and only into the epoch after the state's the snapshots rotated by
    * Dijkstra's SNAP, the old mark becoming the set whose pool distribution the forecast reads
    * (`Dijkstra/Rules/Snap.hs:103-143`, `nesStakePoolDistrG`,
    * `Shelley/LedgerState/Types.hs:643-644`) with the committee the old mark seats as it becomes
    * the set (`mkSetSnapShot`, `State/SnapShots.hs:453-467, 544-550`;
    * [[Praos2.CommitteeSeats.OfMark]]), and the parameters of the next epoch in force
    * (`nextEpochPParams`, `State/Governance.hs:121-133`). The new mark is not in the view.
    */
  private def tickf(
      globals: Globals,
      slot: SlotNo,
      basis: Basis
  ): Either[CrossingForecastFailure, (PoolDistr, ProtocolParams, Praos2.CommitteeSeats)] =
    val (crossed, next) = ticked(globals, slot, basis)
    if !crossed then
      seated(globals.ledger.leiosVoteKeys, basis.snapshots)
        .map((PoolDistr.of(basis.snapshots.set), basis.current, _))
    else
      (basis.snapshots.layout match
        case l: SnapShots.Layout.Leios =>
          Right(Praos2.CommitteeSeats.OfMark(basis.snapshots.mark, l, globals.ledger.leiosVoteKeys))
        case SnapShots.Layout.Node11_1 => Left(CrossingForecastFailure.CommitteeOfNode11_1)
      ).map((PoolDistr.of(basis.snapshots.mark), next, _))

  /** `forecastToPolyPraosLedgerView` of Praos2 (`Protocol/Praos2.hs:136-159`, ouroboros-consensus
    * 2416493b) over `mkDijkstraForecast` (`Dijkstra/Forecast.hs:124-152`, cardano-ledger 9df9f98c),
    * the fields header validation, the Leios fetch and the certificate precheck read
    * ([[Praos2.LedgerView]]): the bound on an endorser block's transactions is
    * `maxEndorserBlockTxsSize` (`plvMaxEbTxsSize`, `Protocol/Praos2.hs:155-156`), the committee the
    * set snapshot seats and the quorum `leiosQuorumStakeThreshold` (`plvCommittee`,
    * `plvQuorumStakeThreshold`, `Protocol/Praos2.hs:143-146`; `Dijkstra/Forecast.hs:134-136`).
    */
  private def ledgerView(
      pools: PoolDistr,
      pp: ProtocolParams,
      committee: Praos2.CommitteeSeats
  ): Either[CrossingForecastFailure, Praos2.LedgerView] =
    def word16(n: BigInt) = Word16.from(n).leftMap(CrossingForecastFailure.Parameter(_))
    def word32(n: BigInt) = Word32.from(n).leftMap(CrossingForecastFailure.Parameter(_))
    (
      word16(pp.maxBlockHeaderSize),
      word32(pp.maxBlockBodySize),
      ProtVer
        .fromBigInt(pp.protocolMajor, pp.protocolMinor)
        .leftMap(CrossingForecastFailure.Vocabulary(_)),
      word32(pp.leiosAnnouncementPeriodLength),
      word32(pp.leiosVotePeriodLength),
      word32(pp.leiosDiffusionPeriodLength),
      word32(pp.maxEndorserBlockReferencesSize),
      word32(pp.maxEndorserBlockTxsSize)
    ).mapN(
      Praos2.LedgerView(
        pools.distribution.unsorted.map((id, p) => id -> Praos2.PoolStake(p.stake, p.vrf)),
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        committee,
        pp.leiosQuorumStakeThreshold
      )
    )

  private def within(
      tip: WithOrigin[SlotNo],
      maxFor: SlotNo,
      forecastFor: SlotNo
  ): Either[CrossingForecastFailure, Unit] =
    Either.cond(
      forecastFor.toBigInt < maxFor.toBigInt,
      (),
      CrossingForecastFailure.OutsideForecastRange(tip, maxFor, forecastFor)
    )

  /** `succWithOrigin`: the first slot after the tip. */
  private def successor(tip: WithOrigin[SlotNo]): SlotNo = tip match
    case WithOrigin.Origin => SlotNo.fromUnsigned(0)
    case WithOrigin.At(s)  => addSlots(1, s)

  /** `addSlots`, in the reference's unsigned word. */
  private def addSlots(n: BigInt, slot: SlotNo): SlotNo =
    SlotNo.fromUnsigned((slot.toBigInt + n).toLong)
