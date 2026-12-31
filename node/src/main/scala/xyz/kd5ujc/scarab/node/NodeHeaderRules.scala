// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import xyz.kd5ujc.scarab.consensus.leios.{CertRb, CertRbInfo, LeiosRollForward}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.*
import xyz.kd5ujc.scarab.consensus.HeaderRules.{ForecastReason, Outcome, Prepared}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PBftState, ProtocolState}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.ledger.rules.{FromByron, Handover}
import xyz.kd5ujc.scarab.ledger.state.{EpochNo, ShelleyBasedEra, WithOrigin}
import xyz.kd5ujc.scarab.node.read.{ChainRead, InEra, MirrorEraRead}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** Header-first state across the Byron/Shelley boundary. The pending Shelley state is distinct from
  * the active PBFT state. A state names the block it follows, and holds nothing of a ledger: what
  * is forecast for the next header comes from the anchor alone.
  *
  * A Shelley state a header's validation leaves keeps, besides the Leios view it was validated
  * against, what that header claims of its block's Leios certificate, as validation read it
  * ([[ShelleyValidated]]), which [[NodeHeaderRules.certRbInfo]] reads; a state not left by
  * validating a header (one of a ledger, [[NodeHeaderRules.at]]) claims none.
  */
enum NodeHeaderState:
  case Byron(
      pbft: PBftState,
      pendingShelley: ProtocolState,
      previous: Option[BlockRef]
  )
  case Shelley(
      state: ProtocolState,
      era: Era,
      previous: Option[BlockRef],
      firstEpoch: Option[BigInt],
      leiosView: LeiosView = LeiosView.WithoutLeios,
      claimed: LeiosCert = LeiosCert.Absent
  )

  def protocol: Option[ProtocolState] = this match
    case Shelley(state, _, _, _, _, _) => Some(state)
    case _: Byron                      => None

  /** The Leios view the header this state follows was validated against, and what the header claims
    * of its block's Leios certificate: neither for a Byron state.
    */
  def leios: (LeiosView, LeiosCert) = this match
    case Shelley(_, _, _, _, view, claimed) => (view, claimed)
    case _: Byron                           => (LeiosView.WithoutLeios, LeiosCert.Absent)

/** Header validation never counts an unchecked header. Its Byron ledger forecast is the native
  * exclusive NOW+1+2k bound (Byron/Ledger/Ledger.hs:268–320), and its first Shelley view uses the
  * same exact initial forecast as the reference hard-fork combinator (CanHardFork.hs:421–470).
  */
final class NodeHeaderRules[S](
    config: PraosConfig,
    globals: LedgerGlobals,
    byron: Option[ByronRules.Config] = None,
    handOver: Option[FromByron] = None
)(using read: ChainRead[S], history: HeaderTimeRead[S])
    extends HeaderRules[S, NodeHeaderState]
    with HeaderRules.Timing[S, NodeHeaderState]:
  private val shelleyRules = ShelleyHeaderForecast[S](config, globals)

  def tiebreaker(anchor: S): ChainSelection.Tiebreaker = ChainSelection.tiebreakerFor(anchor.era)

  def forecastTime(
      anchor: S,
      tip: Option[BlockRef],
      @scala.annotation.unused previous: NodeHeaderState,
      header: Header
  ): HeaderRules.TimeForecast =
    history.forecast(anchor, tip, header.slot, config, byron)

  /** The header state names its own block: the header after it is checked against that block, not
    * against the tip of the anchor, which is older once our chain has left the block
    * (`untickedHeaderStateTip`, `HeaderValidation.hs:505-514`, ouroboros-consensus 82ecba32).
    */
  def at(state: S): NodeHeaderState =
    if state.era == Era.Byron then
      val old = state.consensus.byron
      NodeHeaderState.Byron(old.pbft, state.protocol, state.tipBlock)
    else
      // the bound of the view at the tip of the ledger, as the reference's header state of an
      // applied block records the view (`ledgerViewOfTip`, `HeaderStateHistory.hs:250-262` at
      // 2416493b); a ledger that cannot be read leaves it unknown
      NodeHeaderState.Shelley(
        state.protocol,
        state.era,
        state.tipBlock,
        state.consensus.byron.firstShelleyEpoch,
        state.ledger(None) match
          case Left(_)                          => LeiosView.Unknown
          case Right(None)                      => LeiosView.WithoutLeios
          case Right(Some(InEra.Of(_, ledger))) => shelleyRules.viewOfTip(state, ledger)
      )

  def validate(
      anchor: S,
      tip: Option[BlockRef],
      previous: NodeHeaderState,
      header: Header
  ): Outcome[NodeHeaderState] =
    prepareValidation(anchor, tip, previous, header).result

  def prepareValidation(
      anchor: S,
      tip: Option[BlockRef],
      previous: NodeHeaderState,
      header: Header
  ): Prepared[NodeHeaderState] =
    anchor.ledger(tip) match
      case Left(error) =>
        Prepared.Invalid(HeaderError.Structure(HeaderStructureProblem.LedgerRead(error)))
      case Right(None) => fromByronAnchor(anchor, tip, previous, header)
      case Right(Some(InEra.Of(_, ledger))) =>
        (previous, header) match
          case (old: NodeHeaderState.Shelley, h: Header.Shelley) =>
            wrap(
              shelleyRules.prepareShelley(
                anchor,
                ledger,
                anchor.afterVoting,
                tip,
                old.previous,
                old.state,
                old.era,
                h,
                genericEnvelope = envelope(old, h)
              ),
              h,
              old.firstEpoch
            )
          case (old: NodeHeaderState.Shelley, h: Header.Byron) =>
            shelleyRules.refuseByron(anchor, ledger, anchor.afterVoting, tip, h, envelope(old, h))
          // the anchor is never after the parent, so a Byron parent has a Byron anchor
          case (_: NodeHeaderState.Byron, _) =>
            Prepared.Invalid(HeaderError.Structure(HeaderStructureProblem.MissingByronLedger))

  /** The body and closure limits at the requested slot (ouroboros-consensus d6856cd1,
    * `LeiosFetch/Decision.hs` 's `forecastEbBounds`). A pre-Leios ledger view has zero bounds.
    */
  def leiosEbBounds(
      anchor: S,
      tip: Option[BlockRef],
      slot: BigInt
  ): Option[Either[Praos2Headers.Unforecast, EbBounds]] =
    leiosView(anchor, tip, slot).map(_.map(_.fold(EbBounds.zero)(EbBounds.fromView)))

  /** The Leios ledger view forecast from `anchor`, at `tip`, for `slot`
    * ([[Praos2Headers.leiosView]]), none of it for a view of an era without Leios within the
    * forecast's range: the view `checkLeiosVotes` reads of the immutable tip (ouroboros-consensus
    * a65b396b `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:489-498`). None in a
    * build without Praos2 ([[Praos2Headers.of]]), which runs no LeiosNotify.
    */
  def leiosView(
      anchor: S,
      tip: Option[BlockRef],
      slot: BigInt
  ): Option[Either[Praos2Headers.Unforecast, Option[Praos2.LedgerView]]] =
    leiosViews.map(_(anchor, tip, slot))

  /** [[leiosView]] as one function of the anchor, its tip and the slot, in a build with Praos2. */
  def leiosViews: Option[
    (S, Option[BlockRef], BigInt) => Either[Praos2Headers.Unforecast, Option[Praos2.LedgerView]]
  ] =
    Praos2Headers.of(globals.referenceBuild).map { rules => (anchor, tip, slot) =>
      anchor.ledger(tip) match
        case Left(error) =>
          Left(Praos2Headers.Unforecast.Unread(HeaderStructureProblem.LedgerRead(error)))
        case Right(Some(InEra.Of(_, ledger))) =>
          shelleyRules.leiosView(rules, anchor, ledger, anchor.afterVoting, tip, slot)
        case Right(None) =>
          (byron, anchor.consensus.byron.ledger) match
            case (Some(cfg), Some(ledger)) => rules.leiosViewFromByron(config, cfg, ledger, slot)
            case _ =>
              Left(Praos2Headers.Unforecast.Unread(HeaderStructureProblem.MissingByronLedger))
    }

  /** The out-of-context check of a header relayed as an announcement, against an anchor at its tip,
    * the immutable tip, as the Leios build's LeiosNotify client checks it
    * (`validateAnnouncementHeader`, `LeiosDemoLogic/Announcements/Validate.hs:205-247` at
    * ouroboros-consensus 2416493b; [[Praos2Headers.announcement]]): none in a build without Praos2
    * ([[Praos2Headers.of]]), which runs no LeiosNotify.
    */
  def announcementRules: Option[(S, Option[BlockRef], LeiosHeader) => AnnouncementCheck] =
    Praos2Headers.of(globals.referenceBuild).map { rules => (anchor, tip, header) =>
      anchor.ledger(tip) match
        case Left(error) =>
          AnnouncementCheck.Unreadable(
            HeaderError.Structure(HeaderStructureProblem.LedgerRead(error))
          )
        case Right(Some(InEra.Of(_, ledger))) =>
          shelleyRules.announcement(
            rules,
            anchor,
            ledger,
            anchor.afterVoting,
            tip,
            anchor.protocol,
            header
          )
        case Right(None) =>
          (byron, anchor.consensus.byron.ledger) match
            case (Some(cfg), Some(ledger)) =>
              rules.announcementFromByron(config, cfg, ledger, header)
            case _ =>
              AnnouncementCheck.Unreadable(
                HeaderError.Structure(HeaderStructureProblem.MissingByronLedger)
              )
    }

  /** The onset of `slot` on the clock as `anchor` 's era history at `tip` places it
    * (`judgeHeaderArrival`'s query, `InFutureCheck.hs`), as [[forecastTime]] places a header's.
    */
  def slotOnset(anchor: S, tip: Option[BlockRef], slot: BigInt): HeaderRules.TimeForecast =
    history.forecast(anchor, tip, slot, config, byron)

  private def wrap(
      outcome: Prepared[ShelleyValidated],
      header: Header.Shelley,
      first: Option[BigInt]
  ): Prepared[NodeHeaderState] = outcome.map(next =>
    NodeHeaderState.Shelley(
      next.protocol,
      header.era,
      Some(BlockRef(header.slot, header.hash, header.blockNo)),
      first,
      next.leiosView,
      next.claimed
    )
  )

  /** The envelope of every era, against the block `previous` names. */
  private def envelope(previous: NodeHeaderState, header: Header): Either[HeaderError, Unit] =
    val (parent, kind) = previous match
      case NodeHeaderState.Byron(_, _, block) =>
        (block, HeaderEnvelope.Parent.byron(block.exists(_.boundary)))
      case NodeHeaderState.Shelley(_, _, block, _, _, _) =>
        (block, HeaderEnvelope.Parent.ShelleyBased)
    HeaderEnvelope.check(config.checkpoints)(parent, header, kind)

  /** The check of `header` from an anchor still in Byron, in the reference's order: the reach of
    * the forecast, the envelope of every era, the era the forecast has the slot in
    * ([[ByronForecast]]), then the rules of that era.
    */
  private def fromByronAnchor(
      anchor: S,
      tip: Option[BlockRef],
      previous: NodeHeaderState,
      header: Header
  ): Prepared[NodeHeaderState] =
    (byron, anchor.consensus.byron.ledger) match
      case (Some(cfg), Some(ledger)) =>
        val forecast = ByronForecast.at(config.geometry, cfg, ledger, header.slot)
        val generic = envelope(previous, header)
        def wrongEra: HeaderError = HeaderError.Envelope(
          EnvelopeError.WrongEra(
            header.era,
            forecast.era,
            forecast.epoch,
            (forecast, handOver) match
              case (_: ByronForecast.InShelley, Some(genesis)) =>
                genesis.protocolParams.protocolMajor
              case _ => BigInt(ledger.update.adoptedVersion.major)
          )
        )
        def judged: Prepared[NodeHeaderState] =
          if header.slot >= forecast.bound then
            Prepared.Unknown(ForecastReason.Horizon(header.slot, ledger.lastSlot))
          else
            (forecast, header) match
              case (_: ByronForecast.InByron, h: Header.Byron) =>
                previous match
                  case old: NodeHeaderState.Byron => validateByron(cfg, ledger, old, h, generic)
                  // the parent is in Shelley, which this anchor does not know of: there is no
                  // PBFT state to go on from until our chain advances
                  case _: NodeHeaderState.Shelley =>
                    generic
                      .flatMap(_ => boundarySlot(cfg, h))
                      .fold(
                        Prepared.Invalid(_),
                        _ => Prepared.Unknown(ForecastReason.AnchorBehindParent(ledger.lastSlot))
                      )
              case (view: ByronForecast.InShelley, h: Header.Shelley) =>
                enterShelley(anchor, tip, previous, h, view, generic)
              case (_: ByronForecast.InByron, _: Header.Shelley) |
                  (_: ByronForecast.InShelley, _: Header.Byron) =>
                Prepared.Invalid(generic.fold(identity, _ => wrongEra))
        header match
          case h: Header.Shelley =>
            dijkstraFromByron(cfg, ledger, tip, h, generic).getOrElse(judged)
          case _: Header.Byron => judged
      case _ => Prepared.Invalid(HeaderError.Structure(HeaderStructureProblem.MissingByronLedger))

  /** Byron's own envelope: a boundary block is in the first slot of an epoch
    * (`additionalEnvelopeChecks`, `Byron/Ledger/HeaderValidation.hs:54-69`, ouroboros-consensus
    * 82ecba32).
    */
  private def boundarySlot(
      cfg: ByronRules.Config,
      header: Header.Byron
  ): Either[HeaderError, Unit] =
    Either.cond(
      !header.boundary || header.slot % cfg.ledger.epochSlots == 0,
      (),
      HeaderError.Structure(
        HeaderStructureProblem.UnexpectedBoundarySlot(header.slot, cfg.ledger.epochSlots)
      )
    )

  /** The rules of Byron: its envelope, then PBFT. */
  private def validateByron(
      cfg: ByronRules.Config,
      ledger: ByronLedgerState,
      previous: NodeHeaderState.Byron,
      header: Header.Byron,
      genericEnvelope: Either[HeaderError, Unit]
  ): Prepared[NodeHeaderState] =
    genericEnvelope.flatMap(_ => boundarySlot(cfg, header)) match
      case Left(error) => Prepared.Invalid(error)
      case Right(_) =>
        val ticked = ByronLedger.tick(cfg.ledger, ledger, header.slot)
        Prepared.Check(() =>
          HeaderRules.outcome(
            ByronRules
              .validateHeader(
                PBftHeader.fromByron(header),
                previous.pbft,
                ticked.delegation,
                cfg
              )
              .leftMap[HeaderError | ProviderDefect] {
                case defect: ProviderDefect => defect
                case error: ByronChainError => HeaderError.Byron(error)
              }
              .map(next =>
                NodeHeaderState.Byron(
                  next,
                  previous.pendingShelley,
                  Some(BlockRef(header.slot, header.hash, header.blockNo, header.boundary))
                )
              )
          )
        )

  /** A Dijkstra header of the Leios build from an anchor still in Byron
    * ([[Praos2Headers.fromByron]]); none for any other header.
    */
  private def dijkstraFromByron(
      cfg: ByronRules.Config,
      ledger: ByronLedgerState,
      tip: Option[BlockRef],
      header: Header.Shelley,
      genericEnvelope: Either[HeaderError, Unit]
  ): Option[Prepared[NodeHeaderState]] =
    for
      rules <- Praos2Headers.of(globals.referenceBuild)
      prepared <- rules.fromByron(config, cfg, ledger, tip, header, genericEnvelope)
    yield prepared.map(next =>
      NodeHeaderState.Shelley(
        next,
        header.era,
        Some(BlockRef(header.slot, header.hash, header.blockNo)),
        None
      )
    )

  /** A header of the Shelley span forecast from an anchor still in Byron, whether or not its parent
    * is in Shelley already. The view is made of the Shelley genesis alone
    * (`mkInitialShelleyForecast`, cardano-ledger f649f975 `TPraos/API.hs:654-668`): its parameters
    * and delegations, and no pools; the Byron outputs do not enter it.
    */
  private def enterShelley(
      anchor: S,
      tip: Option[BlockRef],
      previous: NodeHeaderState,
      header: Header.Shelley,
      forecast: ByronForecast.InShelley,
      genericEnvelope: Either[HeaderError, Unit]
  ): Prepared[NodeHeaderState] =
    val translated = for
      context <- handOver.toRight(BlockFailure.Handover(HandoverProblem.MissingShelleyContext))
      epoch <- EpochNo
        .fromBigInt(forecast.first)
        .leftMap(v => BlockFailure.Tick(xyz.kd5ujc.scarab.ledger.rules.TickFailure.Vocab(v)))
      nes <- Handover
        .toShelley(context, epoch, Map.empty, StateLayout.of(globals.referenceBuild))
        .leftMap(BlockFailure.Tick(_))
    yield nes
    translated match
      case Left(error) =>
        Prepared.Invalid(HeaderError.Structure(HeaderStructureProblem.Transition(error)))
      case Right(nes) =>
        val (parent, state, era) = previous match
          case old: NodeHeaderState.Shelley => (old.previous, old.state, old.era)
          case old: NodeHeaderState.Byron   => (old.previous, translatedDep(old), Era.Byron)
        wrap(
          ShelleyHeaderForecast[S](
            config.copy(geometry = forecast.geometry),
            globals.copy(firstEpoch = forecast.first)
          ).prepareShelley(
            anchor,
            new MirrorEraRead(nes)(using ShelleyBasedEra.SShelley),
            0L,
            tip,
            parent,
            state,
            era,
            header,
            forecastLimit = Some(forecast.bound),
            genericEnvelope = genericEnvelope
          ),
          header,
          Some(forecast.first)
        )

  /** The chain-dependent state Shelley starts with: the genesis's, with the last slot PBFT signed
    * (`translateChainDepStateByronToShelley`, ouroboros-consensus 82ecba32
    * `Cardano/CanHardFork.hs:381-419`).
    */
  private def translatedDep(previous: NodeHeaderState.Byron): ProtocolState =
    previous.pendingShelley.dep match
      case ChainDepState.TPraos(state) =>
        previous.pendingShelley.copy(dep =
          ChainDepState.TPraos(
            state.copy(
              lastSlot = previous.pbft.lastSignedSlot
                .fold[WithOrigin[xyz.kd5ujc.scarab.ledger.state.SlotNo]](WithOrigin.Origin)(
                  WithOrigin.At(_)
                )
            )
          )
        )
      case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
        previous.pendingShelley

object NodeHeaderRules:
  /** `certRbInfo` (`HeaderValidation.hs` 638-665 at ouroboros-consensus ee9649b0): what checking
    * the certificate of a header's block takes, if the header claims that its block contains one
    * (`claimed`, which the header's validation read from the header it decoded, as the reference
    * reads `getContainsLeiosCert` of the header's `validateView`, 657-658: nothing here decodes the
    * header again), given its predecessor's slot (`None` at the origin), `view`, the Leios part of
    * the ledger view at the header's slot (that of the header state after it), and `predecessor`,
    * the header state as of its predecessor, whose chain-dependent state names the announcement the
    * certificate certifies (`getCertifiableLeiosAnnouncement`, which only a Praos2 state answers).
    * A view the node could not make leaves it [[CertRb.Unrevealed]], where the reference's
    * `SNothing` would have chain selection refuse the block: the Gap of #1589, whose backstop
    * judges the certificate instead.
    *
    * As in the reference, this does not validate the header: apply it only to a header known to be
    * valid.
    */
  def certRbInfo(
      claimed: LeiosCert,
      predecessorSlot: Option[BigInt],
      view: LeiosView,
      predecessor: NodeHeaderState
  ): CertRb =
    val certifiable = predecessor match
      case NodeHeaderState.Shelley(protocol, _, _, _, _, _) =>
        protocol.dep match
          case ChainDepState.Praos2(state) => LeiosRollForward.stateAnnouncement(state)
          case ChainDepState.Praos(_) | ChainDepState.TPraos(_) | ChainDepState.PBft(_) => None
      case _: NodeHeaderState.Byron => None
    val certifying = claimed match
      case LeiosCert.Carried => (predecessorSlot, certifiable).tupled
      case LeiosCert.Absent  => None
    certifying.fold(CertRb.Revealed(None))((slot, announcement) =>
      view match
        case of: LeiosView.Of =>
          CertRb.Revealed(Some(CertRbInfo(Word64.clamped(slot), announcement, of)))
        case LeiosView.WithoutLeios => CertRb.Revealed(None)
        case LeiosView.Unknown      => CertRb.Unrevealed
    )
