// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.protocol.{EbHash, Era, ReferenceBuild}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.{
  ChainDepState,
  MirrorState,
  PraosState,
  ProtocolExtras,
  ProtocolState
}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  CrossingForecastFailure,
  EbAnnouncement,
  LeiosHeader,
  Nonce,
  WhyNotCertifiable
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, TickFailure, Translate}
import xyz.kd5ujc.scarab.ledger.state.{
  BlockIssuer,
  BlockNo,
  Conway,
  NewEpochState,
  FuturePParams,
  KeyHash,
  ProtVer,
  ShelleyBasedEra,
  SlotNo,
  Sorted,
  Word64,
  WithOrigin
}
import xyz.kd5ujc.scarab.node.MirrorSteps
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32}

/** The protocol's crossing from Conway into Dijkstra ([[DijkstraCrossing]]) on the reference
  * cluster's chain of `fixtures/dijkstra-devnet-w49` (the Leios testnet build rc-2026w49,
  * cardano-node 2d43d1c5; provenance in its README), which forks into Dijkstra at epoch 1, slot
  * 200.
  *
  * The Conway blocks 0 to 35 go through the node's rules from genesis. From the state after the
  * last one, the chain-dependent state is translated and the ledger view of each Dijkstra block's
  * slot forecast across the boundary; every Dijkstra header the reference adopted must then pass
  * Praos2's validation, its VRF proof against the epoch nonce the translated state ticks into and
  * its leader check against the forecast stake.
  *
  * The ledger of this chain is at major 12, which this build's maximum of 11 refuses (#54); the
  * suite's own configurations raise it to 12, as the reference's `ExperimentalHardForksEnabled`
  * does. No node path is changed.
  */
class DijkstraCrossingSuite extends munit.FunSuite:
  private val devnet = Path.of("fixtures", "dijkstra-devnet-w49")
  private val setup = NodeSetup
    .fromConfigFile(ReferenceBuild.Leios)(devnet.resolve("genesis/config.json"))
    .fold(e => fail(e.message), identity)
  private val praos = setup.praos.copy(forks = setup.praos.forks.copy(maxMajorProtVer = 12))
  private val globals = Globals(setup.globals, praos.geometry)
  private val transition = SlotNo.fromUnsigned(200)

  private def rows(file: String): Vector[Array[String]] =
    Files.readAllLines(devnet.resolve(file)).asScala.toVector.filter(_.nonEmpty).map(_.split('\t'))
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val conwayBlocks = rows("blocks.tsv").filter(_(0) == "7").map { r =>
    val raw = hex(r(4))
    (Block.decode(raw, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity), raw)
  }
  private val dijkstraHeaders = rows("headers.tsv").filter(_(0) == "8").map { r =>
    LeiosHeader.decode(hex(r(4))).fold(e => fail(e.message), identity)
  }

  private lazy val crossing: MirrorState =
    conwayBlocks.foldLeft(setup.mirrorStart) { case (state, (block, raw)) =>
      MirrorSteps
        .block(setup, state, block.header, raw, Some(praos))
        .fold(f => fail(s"block ${block.header.blockNo} refused: ${f.reason}"), identity)
    }
  private lazy val ledger: NewEpochState[Conway] = MirrorSteps.ledger(crossing) match
    case Some(i: InEra.Of[e]) =>
      i.era match
        case ShelleyBasedEra.SConway => i.read.nes.fold(e => fail(e.toString), identity)
        case other                   => fail(s"not in Conway: $other")
    case None => fail("no Shelley-based ledger")
  private lazy val praosState: PraosState = crossing.protocol.dep match
    case ChainDepState.Praos(p) => p
    case other                  => fail(s"not Praos: $other")
  private lazy val last = conwayBlocks.last._1.header
  private lazy val tip = WithOrigin.At(SlotNo.fromUnsigned(last.slot.toLong))

  private def slotOf(h: LeiosHeader) = SlotNo.fromUnsigned(h.slot.toLong)
  private def forecast(
      slot: SlotNo,
      g: Globals = globals,
      tipAt: WithOrigin[SlotNo] = tip,
      state: => NewEpochState[Conway] = ledger
  ) =
    DijkstraCrossing.forecast(g, g, transition, slot, tipAt, state)

  /** The replayed state with a mark snapshot that has lost a pool, and the future parameters `f` of
    * a larger header limit: on the devnet's chain the snapshots are all the genesis one and no
    * update is pending, so these are what tell the rotation and the next parameters apart.
    */
  private def altered(f: xyz.kd5ujc.scarab.ledger.ProtocolParams => FuturePParams) =
    val ls = ledger.es.ls
    val gov = ls.utxo.gov
    val snapshots = ledger.es.snapshots
    ledger.copy(es =
      ledger.es.copy(
        ls = ls.copy[Conway](utxo =
          ls.utxo.copy[Conway](gov =
            gov.copy(futurePParams = f(gov.curPParams.copy(maxBlockHeaderSize = 1200)))
          )
        ),
        snapshots = snapshots.copy(mark = snapshots.mark.copy(pools = snapshots.mark.pools.drop(1)))
      )
    )
  private def headerLimit(v: Either[CrossingForecastFailure, Praos2.LedgerView]): Int =
    v.fold(e => fail(e.toString), _.maxHeaderSize.toInt)
  private def word16(n: Int) = Word16.from(n).fold(e => fail(e.toString), identity)
  private def word32(n: Long) = Word32.from(n).fold(e => fail(e.toString), identity)

  test("the chain crosses at slot 200, after the 36 Conway blocks") {
    assertEquals(conwayBlocks.size, 36)
    assertEquals(last.slot, BigInt(197))
    assertEquals(dijkstraHeaders.map(_.blockNo), (36 to 48).map(BigInt(_)).toVector)
  }

  test("the chain-dependent state carries every Praos field and no announcement") {
    val p = PraosState(
      WithOrigin.At(SlotNo.fromUnsigned(7)),
      Sorted.empty,
      Nonce.Neutral,
      Nonce.Hash(hex("11" * 32)),
      Nonce.Hash(hex("22" * 32)),
      Nonce.Neutral,
      Nonce.Hash(hex("33" * 32)),
      Nonce.Hash(hex("44" * 32))
    )
    assertEquals(DijkstraCrossing.chainDepState(p), Praos2.State(p, None))
  }

  test("the node's tick moves a Praos2 state into a new epoch as tickChainDepStatePolyPraos does") {
    val p = PraosState(
      WithOrigin.At(SlotNo.fromUnsigned(7)),
      Sorted.empty,
      Nonce.Hash(hex("11" * 32)),
      Nonce.Hash(hex("22" * 32)),
      Nonce.Hash(hex("33" * 32)),
      Nonce.Neutral,
      Nonce.Hash(hex("44" * 32)),
      Nonce.Hash(hex("55" * 32))
    )
    val issuer = KeyHash
      .fromBytes[BlockIssuer](hex("66" * 28))
      .fold(e => fail(e.toString), identity)
    val announced = Praos2.AnnouncedBy(issuer, EbAnnouncement(EbHash.fromBytes(hex("77" * 32)), 9))
    val state = ProtocolState(
      ChainDepState.Praos2(Praos2.State(p, Some(announced))),
      ProtocolExtras(1, Nonce.Neutral)
    )
    // the same epoch: nothing changes, the announcement is kept
    assertEquals(Praos.tick(state, Era.Dijkstra, 1), state)
    // a new epoch (PolyPraos.hs:620-633, ouroboros-consensus a65b396b): the epoch nonce is the
    // candidate with the last epoch block nonce, the previous the old epoch nonce, the last epoch
    // block nonce the lab nonce, and the pending announcement may no longer be certified
    // (`markUncertifiable AnnouncedInPreviousEpoch`)
    val next = Praos.tick(state, Era.Dijkstra, 2)
    val moved = p.copy(
      epochNonce = p.candidateNonce.combine(p.lastEpochBlockNonce),
      previousEpochNonce = p.epochNonce,
      lastEpochBlockNonce = p.labNonce
    )
    assertEquals(
      next,
      ProtocolState(
        ChainDepState.Praos2(
          Praos2.State(
            moved,
            Praos2.Certifiable.NotCertifiable(WhyNotCertifiable.AnnouncedInPreviousEpoch)
          )
        ),
        ProtocolExtras(2, Nonce.Neutral)
      )
    )
    assertEquals(next.view, moved)
  }

  test("every Dijkstra header the reference adopted passes Praos2 from the translated state") {
    val config = Praos2.Config(
      praos,
      Word64.fromUnsigned(12),
      Praos2.EpochInfo.fromGeometry(praos.geometry)
    )
    val atTip = Praos2.ChainState(
      Some(
        Praos2.Tip(last.hash, BlockNo.fromUnsigned(last.blockNo.toLong), SlotNo.fromUnsigned(197))
      ),
      DijkstraCrossing.chainDepState(praosState)
    )
    val end = dijkstraHeaders.foldLeft(atTip) { (state, h) =>
      val view = forecast(slotOf(h)).fold(e => fail(s"block ${h.blockNo}: $e"), identity)
      val ticked = Praos2.tick(config, view, slotOf(h), state).fold(e => fail(e.toString), identity)
      Praos2
        .validate(config, h, ticked)
        .fold(e => fail(s"block ${h.blockNo} refused: $e"), identity)
    }
    assertEquals(end.tip.map(_.blockNo.toBigInt), Some(BigInt(48)))
    assertNotEquals(end.protocol.praos.epochNonce, praosState.epochNonce)
  }

  test("the view holds the Dijkstra genesis's Leios parameters and the epoch's stake") {
    val view = forecast(slotOf(dijkstraHeaders.head)).fold(e => fail(e.toString), identity)
    assertEquals(view.announcementPeriodMillis, word32(1000))
    assertEquals(view.votePeriodMillis, word32(4000))
    assertEquals(view.diffusionPeriodMillis, word32(7000))
    assertEquals(view.maxEbReferencesSize, word32(40000))
    assertEquals(view.maxEbTxsSize, word32(260000))
    assertEquals(view.protocolVersion, ProtVer(Word64.fromUnsigned(12), Word64.zero))
    assertEquals(view.maxHeaderSize, word16(1100))
    assertEquals(view.pools.size, 3)
    assertEquals(
      view.pools.view.mapValues(_.share).toMap,
      ledger.es.snapshots.mark.pools.unsorted.collect {
        case (id, p) if !p.numDelegators.isZero => id -> p.stakeRatio
      }.toMap
    )
  }

  test("past the stability window after the transition the forecast is out of range") {
    // from a tip at the last slot before the transition, whose successor is the transition, only
    // the next era's window bounds it: 200 + 75 (the chain's own tip, block 35 at slot 197, is
    // bounded by its era's window first: 197 + 1 + 75)
    val lastConwaySlot = WithOrigin.At(SlotNo.fromUnsigned(199))
    val bound = SlotNo.fromUnsigned(275)
    assertEquals(praos.geometry.stabilityWindow.toBigInt, BigInt(75))
    assert(forecast(SlotNo.fromUnsigned(274), tipAt = lastConwaySlot).isRight)
    assertEquals(
      forecast(bound, tipAt = lastConwaySlot),
      Left(CrossingForecastFailure.OutsideForecastRange(lastConwaySlot, bound, bound))
    )
    val own = SlotNo.fromUnsigned(273)
    assert(forecast(SlotNo.fromUnsigned(272)).isRight)
    assertEquals(forecast(own), Left(CrossingForecastFailure.OutsideForecastRange(tip, own, own)))
  }

  test("from an earlier tip the current era's window bounds the forecast first") {
    val earlier = WithOrigin.At(SlotNo.fromUnsigned(150))
    val bound = SlotNo.fromUnsigned(226)
    assertEquals(
      forecast(bound, tipAt = earlier),
      Left(CrossingForecastFailure.OutsideForecastRange(earlier, bound, bound))
    )
  }

  test("crossEraForecastBound, case by case") {
    def bound(tip: WithOrigin[SlotNo], transition: Long, current: Int, next: Int): Long =
      DijkstraCrossing
        .forecastBound(tip, SlotNo.fromUnsigned(transition), current, next)
        .toBigInt
        .toLong
    def at(s: Long) = WithOrigin.At(SlotNo.fromUnsigned(s))
    // more blocks of this era can come: the lesser of the two bounds
    assertEquals(bound(at(150), 200, 75, 75), 226L)
    assertEquals(bound(at(150), 200, 75, 10), 210L)
    assertEquals(bound(WithOrigin.Origin, 200, 75, 75), 75L)
    // no block of this era can come: the next era's alone
    assertEquals(bound(at(199), 200, 75, 75), 275L)
    assertEquals(bound(at(199), 200, 0, 30), 230L)
    // a next era of no lookahead cannot be forecast into at all
    assertEquals(bound(at(199), 200, 75, 0), 200L)
  }

  test("without a Dijkstra genesis the translation is refused, as the node refuses it") {
    val bare = globals.copy(ledger = globals.ledger.copy(dijkstra = None))
    assertEquals(
      forecast(slotOf(dijkstraHeaders.head), g = bare),
      Left(CrossingForecastFailure.Translation(TickFailure.NoDijkstraGenesis))
    )
  }

  test("into the next epoch the forecast reads the rotated mark and the definite parameters") {
    val state = altered(FuturePParams.DefinitePParamsUpdate(_))
    val view =
      forecast(slotOf(dijkstraHeaders.head), state = state).fold(e => fail(e.toString), identity)
    assertEquals(view.pools.keySet, state.es.snapshots.mark.pools.keySet)
    assertEquals(view.pools.size, 2)
    assertEquals(view.maxHeaderSize, word16(1200))
    // the Leios parameters are those of the next parameters upgraded by the Dijkstra genesis
    assertEquals(view.diffusionPeriodMillis, word32(7000))
  }

  test("the view across the boundary seats no committee, in the tip's epoch and into the next") {
    // `translateLedgerView` of `TranslateProto (Praos c) (Praos2 c)` (ouroboros-consensus e2200779
    // `Protocol/Praos2.hs:241-256`): `llvCommittee = emptyLeiosCommittee`, whatever the Conway
    // state's snapshots seat; the quorum is the Dijkstra genesis's
    val snapshots = ledger.es.snapshots
    val set = xyz.kd5ujc.scarab.ledger.state.LeiosCommittee(
      Vector(xyz.kd5ujc.scarab.ledger.state.LeiosSeat(xyz.kd5ujc.scarab.codec.Rational(1, 3), None))
    )
    val layout = snapshots.layout match
      case l: xyz.kd5ujc.scarab.ledger.state.SnapShots.Layout.Leios =>
        l.copy(markCommitteeSize = BigInt(2), setCommittee = set)
      case xyz.kd5ujc.scarab.ledger.state.SnapShots.Layout.Node11_1 |
          xyz.kd5ujc.scarab.ledger.state.SnapShots.Layout.Node11_2(_) |
          xyz.kd5ujc.scarab.ledger.state.SnapShots.Layout.Node12(_, _, _, _) =>
        fail("the Leios build's snapshots are of the Leios layout")
    val state = ledger.copy(es = ledger.es.copy(snapshots = snapshots.copy(layout = layout)))
    val atTip = forecast(SlotNo.fromUnsigned(last.slot.toLong), state = state)
      .fold(e => fail(e.toString), identity)
    val next = forecast(slotOf(dijkstraHeaders.head), state = state)
      .fold(e => fail(e.toString), identity)
    val empty = Right(xyz.kd5ujc.scarab.ledger.state.LeiosCommittee.empty)
    assertEquals(atTip.committee.committee, empty, "in the tip's epoch")
    assertEquals(next.committee.committee, empty, "into the next epoch")
    assertEquals(Some(atTip.quorum), globals.ledger.dijkstra.map(_.leiosQuorumStakeThreshold))
    assertEquals(Some(next.quorum), globals.ledger.dijkstra.map(_.leiosQuorumStakeThreshold))
  }

  test("the view across the boundary carries the Conway state's own maxTxSize") {
    // `forecastAcrossShelley` reads `maxTxSize` from the forecast Conway state and hands it to
    // `translateLedgerView` (ouroboros-consensus e77b540d `Shelley/ShelleyHFC.hs:331-356`,
    // dc3fe614), as upstream's `prop_conwayToDijkstraForecast` checks against a generated Conway
    // state: values the devnet's genesis (16,384) does not hold, in the current parameters and in a
    // definite update adopted at the boundary
    def withMaxTx(current: Int, future: Option[Int]) =
      val ls = ledger.es.ls
      val gov = ls.utxo.gov
      val cur = gov.curPParams.copy(maxTxSize = BigInt(current))
      val next = future.fold(FuturePParams.NoPParamsUpdate)(n =>
        FuturePParams.DefinitePParamsUpdate(cur.copy(maxTxSize = BigInt(n)))
      )
      ledger.copy(es =
        ledger.es.copy(ls =
          ls.copy[Conway](utxo =
            ls.utxo.copy[Conway](gov = gov.copy(curPParams = cur, futurePParams = next))
          )
        )
      )
    def maxTx(slot: SlotNo, state: NewEpochState[Conway]) =
      forecast(slot, state = state).map(_.maxTxSize)
    val atTip = SlotNo.fromUnsigned(last.slot.toLong)
    val crossed = slotOf(dijkstraHeaders.head)
    val kept = withMaxTx(20000, None)
    assertEquals(maxTx(atTip, kept), Right(word32(20000)), "at the tip, no update")
    assertEquals(maxTx(crossed, kept), Right(word32(20000)), "into Dijkstra, no update")
    val updated = withMaxTx(20000, Some(21000))
    assertEquals(maxTx(atTip, updated), Right(word32(20000)), "at the tip, before the update")
    assertEquals(maxTx(crossed, updated), Right(word32(21000)), "into Dijkstra, the update adopted")
  }

  test("a potential update is adopted only from the slot of no return of the slot's epoch") {
    // the slot of no return of epoch 1 is 400 - 2 * 75; a crossing tip past epoch 0's (50) has
    // ticked its own state past it, so a tip holding a potential update is synthetic
    val state = altered(pp => FuturePParams.PotentialPParamsUpdate(Some(pp)))
    assertEquals(headerLimit(forecast(SlotNo.fromUnsigned(249), state = state)), 1100)
    assertEquals(headerLimit(forecast(SlotNo.fromUnsigned(250), state = state)), 1200)
  }

  test("the views across the boundary are the translated state's own, but for the committee") {
    // Conway's view translated (ouroboros-consensus e2200779 `Shelley/ShelleyHFC.hs:314-356`,
    // `Protocol/Praos2.hs:241-256`) has the pools, bounds, version and Leios parameters Dijkstra's
    // own forecast from the whole translated state has, header after header from the one Conway
    // anchor, and no committee
    def whole(state: NewEpochState[Conway], slot: SlotNo) =
      DijkstraCrossing.forecastInEra(
        globals,
        slot,
        tip,
        Translate.conwayToDijkstra(globals, state).fold(e => fail(e.toString), identity)
      )
    // 272: the last slot the chain's tip at 197 forecasts
    val slots = dijkstraHeaders.map(slotOf) ++ Vector(249L, 250L, 272L).map(SlotNo.fromUnsigned)
    val states = Vector(
      ledger,
      altered(FuturePParams.DefinitePParamsUpdate(_)),
      altered(pp => FuturePParams.PotentialPParamsUpdate(Some(pp)))
    )
    for
      state <- states
      slot <- slots
    do
      val view = forecast(slot, state = state)
      assert(view.isRight, s"slot ${slot.toBigInt}: $view")
      val none = Praos2.CommitteeSeats.Seated(xyz.kd5ujc.scarab.ledger.state.LeiosCommittee.empty)
      assertEquals(view.map(_.committee), Right(none), s"slot ${slot.toBigInt}")
      assertEquals(
        view,
        whole(state, slot).map(_.copy(committee = none)),
        s"slot ${slot.toBigInt}"
      )
  }
