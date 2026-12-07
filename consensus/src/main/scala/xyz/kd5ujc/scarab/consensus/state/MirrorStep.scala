// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.{
  ByronState,
  ConsensusExtras,
  FollowState,
  ForkTrigger,
  HardForkConfig
}
import xyz.kd5ujc.scarab.ledger.{Block, EpochGeometry, Header, PlutusStats, Utxo}
import xyz.kd5ujc.scarab.ledger.rules.EraNes
import xyz.kd5ujc.scarab.ledger.state.{
  BlockNo,
  ConwayGovState,
  Hash32,
  MirrorError,
  EpochState,
  LedgerState,
  NewEpochState,
  EraTag,
  FuturePParams,
  Gap,
  GovState,
  NodeExtras,
  ShelleyBasedEra,
  ShelleyGovState,
  SlotNo,
  UTxOState,
  UtxoTables,
  VocabError,
  Word64,
  WithOrigin
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Where the live mirror's telescopes sit on the era history: the epoch geometry (the resolved one
  * once a chain that begins in Byron has learned its first Shelley epoch), the Byron parameters and
  * the hard-fork configuration. What [[MirrorStep]] needs to extend a telescope into an era.
  */
final case class Placement(
    geometry: EpochGeometry,
    byron: EraHistory.ByronParams,
    forks: HardForkConfig
):
  /** The bound at the start of `epoch`. */
  def bound(epoch: BigInt): Bound = EraHistory.boundAt(geometry, byron, epoch)

/** What a block does to the mirror the node holds as its state: the tip, the new-epoch state, the
  * chain-dependent state and the node's bookkeeping, and, where the new-epoch state is of a later
  * era than the telescope's (the first block of an era, the hard-fork combinator having translated
  * the state in its tick), the telescopes extended into the era.
  *
  * The extension is `Telescope.extend` of the combinator, which `extendToSlot`
  * (`HardFork/Combinator/State.hs:219`) runs when the tick reaches a slot of a later era: the
  * current era ends where the next begins and the next holds the translated state. The ledger state
  * is translated by `translateLedgerState*Wrapper` (`Cardano/CanHardFork.hs` at ouroboros-consensus
  * 82ecba32: Byron to Shelley 343, Shelley to Allegra 485, Allegra to Mary 579, Mary to Alonzo 627,
  * Alonzo to Babbage 684, Babbage to Conway 766), each of which runs the era's `TranslateEra
  * NewEpochState` (`Allegra/Translation.hs:58`, `Mary/Translation.hs:50`,
  * `Alonzo/Translation.hs:51`, `Babbage/Translation.hs:48`, `Conway/Translation.hs:70`,
  * cardano-ledger f649f975); here that is the ledger's [[xyz.kd5ujc.scarab.ledger.rules.Translate]]
  * in `Hfc.tick`, so the state given to [[block]] is already of the new era. The chain-dependent
  * state is translated by `translateChainDepState` (`CanHardFork.hs:157-165`: Byron to Shelley 381,
  * `AcrossShelley` for the rest), which is the identity except from TPraos to Praos
  * (`Protocol/Praos.hs:763-773`: the previous epoch nonce is set to the epoch nonce); the header
  * rules do it ([[ProtocolState.in]]) before the state reaches [[block]].
  *
  * The bound the new era begins at is the configured epoch (`Test<Era>HardForkAtEpoch`), else the
  * epoch of the block that is the first of the era (what the node has always recorded as the epoch
  * the era was seen to begin in, `EraHistory.summary`), and never before the era it follows.
  */
object MirrorStep:

  /** The start of `era` when the block at `slot` is the first of it (or of an earlier one the state
    * was translated through at once): the configured epoch of the era, else the epoch of the block,
    * not before `previous`, the start of the era that ends there.
    *
    * The bound is that era's `mkUpperBound` from `previous` (`whenExtend` of `extendToSlot`,
    * ouroboros-consensus 2416493b `HardFork/Combinator/State.hs:266-287`, with the parameters of
    * the era that ends; [[EraHistory.unroundedUpperBound]]): the slot modulo 2^64, the time exact,
    * in the layout of `previous`. The era that ends is Byron when it started before the first
    * Shelley epoch, with Byron's epoch size and slot length, and a Shelley-based era otherwise,
    * with theirs; the eras skipped at once have no slots. Its Peras round is that of an era with no
    * rounds: the era that ends is one before `era`, and in neither build does an era before the
    * last have rounds (only Dijkstra, the last, has, [[EraHistory.perasRoundLength]]).
    */
  def startOf(placement: Placement, era: Era, slot: BigInt, previous: Bound): Bound =
    val epoch = placement.forks.triggers.get(era) match
      case Some(ForkTrigger.AtEpoch(e)) => e
      // Shelley begins where the Byron span ends (`EraHistory.summary`)
      case _ if era == Era.Shelley => placement.geometry.firstShelleyEpoch
      case _                       => placement.geometry.epochOf(slot)
    val (epochSize, slotLengthMillis) =
      if previous.epoch < placement.geometry.firstShelleyEpoch then
        (placement.byron.epochSlots, placement.byron.slotLengthMillis)
      else (placement.geometry.epochSize, BigInt(placement.geometry.slotLengthMillis))
    EraHistory.unroundedUpperBound(previous, epochSize, slotLengthMillis, epoch.max(previous.epoch))

  /** The telescope with `next` as the state of `era`. In the era the telescope is in, the state is
    * replaced; in a later one, the current era ends at `start` and the eras between (a state
    * translated through several at once) are empty there.
    */
  def into[A: EraIndexed](
      t: Telescope[A],
      era: Era,
      start: Bound,
      next: A
  ): Either[TelescopeError, Telescope[A]] =
    if era == t.era then Right(t.withState(next))
    else if era.index < t.era.index then Left(TelescopeError.WrongEra(era))
    else
      val skipped = Vector.fill(era.index - t.era.index - 1)(Past(start, start))
      Telescope.make(
        (t.past :+ Past(t.current.start, start)) ++ skipped,
        Current(start, next)
      )

  private def vocab[A](e: Either[VocabError, A]) =
    e.leftMap(v => StateMirrorError.Ledger(MirrorError.Vocab(v)))

  private def telescoped[A](e: Either[TelescopeError, A]) = e.leftMap(StateMirrorError.Telescope(_))

  /** The fourth field of the mirror's ledger state before a block whose new-epoch state is of
    * `layout`: the field of the Shelley-based state, of whichever era, or the origin's for a Byron
    * one.
    */
  private def layoutBefore(
      m: MirrorState,
      layout: StateLayout
  ): Either[StateMirrorError, ShelleyLedgerState.Layout] =
    m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_) => Right(ShelleyLedgerState.Layout.atOrigin(layout))
      case i: EraLedgerState.InShelleyEra[e] =>
        val held = i.state.layout
        Either.cond(
          held.stateLayout == layout,
          held,
          StateMirrorError.LayoutMismatch(held.stateLayout, layout)
        )

  /** The mirror after `block` of a Shelley-based era: the new-epoch state `nes` (the state after
    * the block, in the era of the block), the chain-dependent state `protocol`, the node's
    * `consensus` bookkeeping and the phase-2 counters. The mirror before the block may be in an
    * earlier Shelley-based era; a Byron mirror is the hand-over's ([[MirrorStep.handover]]).
    *
    * The fourth field of the ledger state is the one before the block, whatever its era (the
    * translations carry it, ouroboros-consensus 2416493b `Cardano/CanHardFork.hs:669,754`), or the
    * origin's when the mirror leaves Byron, after the block ([[ShelleyLedgerState.Layout.after]]).
    * It is of the layout of `nes`, or the step refuses ([[StateMirrorError.LayoutMismatch]]).
    */
  def block(
      m: MirrorState,
      placement: Placement,
      block: Block.Shelley,
      nes: EraNes,
      protocol: ProtocolState,
      consensus: ConsensusExtras,
      plutus: PlutusStats
  ): Either[StateMirrorError, MirrorState] =
    step(m, placement, block.header, _.after(block), nes, protocol, consensus, plutus)

  /** The mirror after a Dijkstra block whose header is `header`, as [[block]]: the fourth field
    * gains `txBytes`, the bytes of the block's transactions and of its certified endorser block's
    * closure ([[ShelleyLedgerState.Layout.afterBytes]]).
    */
  def dijkstraBlock(
      m: MirrorState,
      placement: Placement,
      header: Header.Shelley,
      txBytes: Word64,
      nes: EraNes,
      protocol: ProtocolState,
      consensus: ConsensusExtras,
      plutus: PlutusStats
  ): Either[StateMirrorError, MirrorState] =
    step(m, placement, header, _.afterBytes(txBytes), nes, protocol, consensus, plutus)

  private def step(
      m: MirrorState,
      placement: Placement,
      header: Header.Shelley,
      layoutAfter: ShelleyLedgerState.Layout => ShelleyLedgerState.Layout,
      nes: EraNes,
      protocol: ProtocolState,
      consensus: ConsensusExtras,
      plutus: PlutusStats
  ): Either[StateMirrorError, MirrorState] =
    m.extras match
      case _: MirrorExtras.InByron => Left(StateMirrorError.ExtrasMismatch(m.ext.ledgerState.era))
      case MirrorExtras.InShelley(ledgerExtras, _) =>
        for
          shelley <- (nes match
            case n: EraNes.InEra[e] =>
              (
                vocab(SlotNo.fromBigInt(header.slot)),
                vocab(BlockNo.fromBigInt(header.blockNo)),
                vocab(Hash32.fromBytes(header.hash)),
                transition(m, placement.geometry, header.slot),
                layoutBefore(m, n.nes.layout.stateLayout)
              ).tupled.map { (slot, blockNo, hash, counter, before) =>
                (
                  EraNes.eraOf(n.era),
                  EraLedgerState.inEra[e](
                    ShelleyLedgerState[e](
                      WithOrigin.At(ShelleyTip(slot, blockNo, hash)),
                      n.nes,
                      counter,
                      layoutAfter(before)
                    )
                  )(using n.era),
                  AnnTip(slot, blockNo, TipInfo.ShelleyBasedTip(n.era, hash))
                )
              }
          )
          (era, ledgerState, tip) = shelley
          past = m.ext.ledgerState.current.start
          start = startOf(placement, era, header.slot, past)
          ledger <- telescoped(into(m.ext.ledgerState, era, start, ledgerState))
          dep <- telescoped(into(m.ext.headerState.chainDep, era, start, protocol.dep))
        yield MirrorState(
          ExtLedgerState(ledger, HeaderState(WithOrigin.At(tip), dep), m.ext.layout),
          MirrorExtras.InShelley(
            ledgerExtras.copy(plutus = plutus),
            consensus.copy(protocol = protocol.extras)
          ),
          provenanceAfter(m, placement.geometry, era, header.slot, start.epoch),
          m.restored
        )

  /** Consensus `Shelley/Ledger/Ledger.hs:569-575,711-717,740-741` (82ecba3): reset at a new epoch,
    * then increment at/after the voting deadline `subSlots (2 * swindow) startOfNextEpoch`.
    * `subSlots` is `assert (x >= n) $ SlotNo (x - n)` (`HardFork/History/Util.hs:25-26`); release
    * builds compile the assertion out, so when `2 * swindow` exceeds the next epoch's first slot
    * the `Word64` subtraction wraps, the deadline lies past every slot and the counter does not
    * move. Native `succ` throws on Word32 overflow; this pure boundary reports a typed refusal
    * instead of an uncaught exception. Across-Shelley translation preserves the counter
    * (`Cardano/CanHardFork.hs:704`); Byron enters with zero (:360).
    */
  private val Word64Modulus: BigInt = BigInt(2).pow(64)

  private[state] def afterVoting(
      geometry: EpochGeometry,
      slot: BigInt,
      previousEpoch: Option[BigInt],
      previous: Word32
  ): Either[StateMirrorError, Word32] =
    val epoch = geometry.epochOf(slot)
    val before = if previousEpoch.contains(epoch) then previous.bits else 0
    val deadline = votingDeadline(geometry, epoch)
    if slot >= deadline && before == -1 then Left(StateMirrorError.TransitionCounterOverflow)
    else Right(Word32.fromUnsigned(if slot >= deadline then before + 1 else before))

  /** The first slot of `epoch` whose blocks count in `shelleyAfterVoting`: `2 * swindow` before the
    * next epoch, both `Word64` and the subtraction modulo 2^64 (`Ledger.hs:740-741`,
    * ouroboros-consensus 82ecba32).
    */
  def votingDeadline(geometry: EpochGeometry, epoch: BigInt): BigInt =
    val twice = (2 * geometry.stabilityWindow.toBigInt).mod(Word64Modulus)
    (geometry.firstSlot(epoch + 1) - twice).mod(Word64Modulus)

  /** A state whose after-voting counter was not known (`Gap.ShelleyTransition`, of a snapshot of
    * the retired flat formats) with the counter recounted from the stored chain: the blocks of the
    * tip's epoch at or after its voting deadline, which is what the reference's state holds
    * (`Ledger.hs:299-322`, ouroboros-consensus 82ecba32), and the gap closed. A Byron state has no
    * counter (Shelley starts it at zero), so only its gap is closed.
    */
  def recounted(m: MirrorState, afterVoting: Long): Either[StateMirrorError, MirrorState] =
    m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_) =>
        Right(m.copy(provenance = m.provenance.recovered(Gap.ShelleyTransition)))
      case i: EraLedgerState.InShelleyEra[e] =>
        Either
          .cond(
            afterVoting >= 0 && afterVoting <= 0xffffffffL,
            (),
            StateMirrorError.TransitionCounterOverflow
          )
          .map { _ =>
            val state =
              i.state.copy(transition = ShelleyTransition(Word32.fromUnsigned(afterVoting.toInt)))
            m.copy(
              ext = m.ext.copy(ledgerState =
                m.ext.ledgerState.withState(EraLedgerState.InShelleyEra(i.era, state))
              ),
              provenance = m.provenance.recovered(Gap.ShelleyTransition)
            )
          }

  /** The blocks of the tip's epoch at or after its voting deadline (`shelleyAfterVoting`), what the
    * hard-fork combinator reads of the state before ticking it; none before Shelley.
    */
  def afterVotingOf(m: MirrorState): Long =
    m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_)    => 0L
      case i: EraLedgerState.InShelleyEra[e] => i.state.transition.afterVoting.toLong

  private def transition(
      m: MirrorState,
      geometry: EpochGeometry,
      slot: BigInt
  ): Either[StateMirrorError, ShelleyTransition] =
    val previous = m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_) => None
      case i: EraLedgerState.InShelleyEra[e] =>
        i.state.tip match
          case WithOrigin.Origin => None
          case WithOrigin.At(tip) =>
            Some(geometry.epochOf(tip.slot.toBigInt) -> i.state.transition.afterVoting)
    afterVoting(geometry, slot, previous.map(_._1), previous.fold(Word32.fromUnsigned(0))(_._2))
      .map(ShelleyTransition(_))

  private def provenanceAfter(
      m: MirrorState,
      geometry: EpochGeometry,
      era: Era,
      slot: BigInt,
      entered: BigInt
  ): MirrorProvenance =
    val previousEpoch = nesOf(m).map { case i: EraNes.InEra[e] =>
      i.nes.epoch.toBigInt
    }
    val epoch = geometry.epochOf(slot)
    val next = if previousEpoch.exists(_ < epoch) then m.provenance.epochBoundary else m.provenance
    if era == m.ext.ledgerState.era then next
    else
      Era.values.iterator
        .filter(e => e.index > m.ext.ledgerState.era.index && e.index <= era.index)
        .foldLeft(next)((p, e) => p.entered(e, entered))

  /** The mirror of a chain that has just left Byron, with the first Shelley block applied: the
    * hand-over's state `nes` (of Shelley, at the epoch the chain entered it) and the
    * chain-dependent state Shelley starts from, on the Byron mirror's telescopes (Byron's current
    * era ends where Shelley's begins), the node's bookkeeping being `consensus` (its chain-follow
    * state finished and without a ledger).
    */
  def handover(
      byron: MirrorState,
      placement: Placement,
      block: Block.Shelley,
      nes: EraNes,
      protocol: ProtocolState,
      consensus: ConsensusExtras
  ): Either[StateMirrorError, MirrorState] =
    MirrorStep.block(
      byron.copy(extras = MirrorExtras.InShelley(NodeExtras.empty, consensus)),
      placement,
      block,
      nes,
      protocol,
      consensus,
      PlutusStats.zero
    )

  /** The mirror after a Byron block: the chain-follow state with the block applied (the PBFT window
    * is in it and in the chain-dependent state of the telescope), the follow state, and the tip,
    * annotated with whether the block is a boundary block.
    */
  def byronBlock(
      m: MirrorState,
      header: Header.Byron,
      byron: ByronState,
      follow: FollowState
  ): Either[StateMirrorError, MirrorState] =
    m.extras match
      case _: MirrorExtras.InShelley => Left(StateMirrorError.ExtrasMismatch(m.ext.ledgerState.era))
      case MirrorExtras.InByron(pending, _, protocol) =>
        (
          vocab(SlotNo.fromBigInt(header.slot)),
          vocab(BlockNo.fromBigInt(header.blockNo)),
          vocab(Hash32.fromBytes(header.hash))
        ).tupled.map { (slot, blockNo, hash) =>
          val ebb = if header.isBoundary then IsEBB.EBB else IsEBB.NotEBB
          MirrorState(
            ExtLedgerState(
              m.ext.ledgerState.withState(EraLedgerState.ByronCurrent(byron)),
              HeaderState(
                WithOrigin.At(AnnTip(slot, blockNo, TipInfo.ByronTip(hash, ebb))),
                m.ext.headerState.chainDep.withState(ChainDepState.PBft(byron.pbft))
              ),
              m.ext.layout
            ),
            MirrorExtras.InByron(pending, follow, protocol),
            m.provenance,
            m.restored
          )
        }

  /** The mirror with the handle on its UTxO set changed by `f`: the entries a block reads put in,
    * or the set settled to what the backing store holds. A Byron mirror has no handle (its set is
    * the Byron ledger's own) and is returned as it is.
    */
  def mapUtxo(m: MirrorState)(f: Utxo => Utxo): MirrorState =
    m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_) => m
      case i: EraLedgerState.InShelleyEra[e] =>
        val table = ShelleyLedgerState
          .nes[e]
          .andThen(NewEpochState.es[e])
          .andThen(EpochState.ls[e])
          .andThen(LedgerState.utxo[e])
          .andThen(UTxOState.utxo[e])
        val next =
          EraLedgerState.InShelleyEra(i.era, table.modify(t => UtxoTables(f(t.utxo)))(i.state))
        m.copy(ext = m.ext.copy(ledgerState = m.ext.ledgerState.withState(next)))

  /** The new-epoch state of a mirror, with the witness of its era; none for a Byron state. */
  def nesOf(m: MirrorState): Option[EraNes] = m.ext.ledgerState.state match
    case i: EraLedgerState.InShelleyEra[e] => Some(EraNes.InEra(i.era, i.state.nes))
    case EraLedgerState.ByronCurrent(_)    => None

  /** The handle on the UTxO set of a mirror; none while the chain is in Byron (the set is the Byron
    * ledger's own, and the Shelley state in the extras holds a placeholder).
    */
  def utxoOf(m: MirrorState): Option[Utxo] = m.ext.ledgerState.state match
    case EraLedgerState.ByronCurrent(_)    => None
    case i: EraLedgerState.InShelleyEra[e] => Some(i.state.nes.es.ls.utxo.utxo.utxo)

  /** The mirror of a snapshot with the node's whole parameter sets put back: the Haskell section
    * has only the fields of the era in its `PParams`, while the node's flat record has every field
    * in every era (the later eras' come from their genesis files at the start, and the translations
    * into those eras rely on them). The parameters in force and the previous ones are the
    * sidecar's; the future ones, which the section holds with the era's fields only, are the
    * sidecar's laid over with what the update changed
    * ([[xyz.kd5ujc.scarab.ledger.ProtocolParams.overlay]]). A Dijkstra state's parameters are as
    * the section holds them: its record is the era's, with every field of the era's parameters, and
    * no era comes after it whose fields the translation reads; the sidecar's records are kept
    * beside it ([[RestoredParams]]), so the sidecar is written again as it was read.
    */
  def withParams(
      m: MirrorState,
      params: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      prev: Option[xyz.kd5ujc.scarab.ledger.ProtocolParams]
  ): MirrorState =
    m.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(_) => m
      case i: EraLedgerState.InShelleyEra[e] =>
        withParamsIn(m, i, params, prev)(using i.era)

  private def withParamsIn[E <: EraTag](
      m: MirrorState,
      i: EraLedgerState.InShelleyEra[E],
      params: xyz.kd5ujc.scarab.ledger.ProtocolParams,
      prev: Option[xyz.kd5ujc.scarab.ledger.ProtocolParams]
  )(using era: ShelleyBasedEra[E]): MirrorState =
    val ls = i.state.nes.es.ls
    val gov = ls.utxo.gov
    def replace(widened: GovState[E]): MirrorState =
      val nes = i.state.nes
      val state = i.state.copy(nes =
        nes.copy(es = nes.es.copy(ls = ls.copy[E](utxo = ls.utxo.copy[E](gov = widened))))
      )
      m.copy(ext =
        m.ext.copy(ledgerState =
          m.ext.ledgerState.withState(EraLedgerState.InShelleyEra(era, state))
        )
      )
    def widenShelley(g: ShelleyGovState): ShelleyGovState =
      g.copy(
        curPParams = params,
        prevPParams = prev.getOrElse(g.prevPParams),
        futurePParams = FuturePParams.map(g.futurePParams)(
          xyz.kd5ujc.scarab.ledger.ProtocolParams.overlay(params, g.curPParams, _)
        )
      )
    def widenConway(g: ConwayGovState): ConwayGovState =
      g.copy(
        curPParams = params,
        prevPParams = prev.getOrElse(g.prevPParams),
        futurePParams = FuturePParams.map(g.futurePParams)(
          xyz.kd5ujc.scarab.ledger.ProtocolParams.overlay(params, g.curPParams, _)
        )
      )
    era match
      case ShelleyBasedEra.SShelley  => replace(widenShelley(gov))
      case ShelleyBasedEra.SAllegra  => replace(widenShelley(gov))
      case ShelleyBasedEra.SMary     => replace(widenShelley(gov))
      case ShelleyBasedEra.SAlonzo   => replace(widenShelley(gov))
      case ShelleyBasedEra.SBabbage  => replace(widenShelley(gov))
      case ShelleyBasedEra.SConway   => replace(widenConway(gov))
      case ShelleyBasedEra.SDijkstra => m.copy(restored = RestoredParams.of(gov, params, prev))
