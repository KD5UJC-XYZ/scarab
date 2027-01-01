// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.HeaderRules.{ForecastReason, Prepared}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, PBftState, ProtocolState}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.ledger.rules.{FromByron, Handover, TickFailure}
import xyz.kd5ujc.scarab.ledger.state.{
  EpochNo,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  SlotNo,
  WithOrigin
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The rules of a header from a ledger still in Byron, in the reference's order: the reach of the
  * forecast, the envelope of every era, the era the forecast has the slot in ([[ByronForecast]]),
  * then the rules of that era, Byron's or Shelley's. The Dijkstra headers of a build that runs
  * Praos2 are not checked here.
  */
object ByronHeaderRules:
  /** @param handOver
    *   what the Shelley genesis gives the first Shelley ledger; without it a Shelley header gets a
    *   refusal of this node's own
    */
  final case class Config(
      byron: ByronRules.Config,
      handOver: Option[FromByron],
      praos: PraosConfig,
      globals: LedgerGlobals
  )

  /** The chain-dependent state after the parent of the checked header, which the ledger may be
    * behind of.
    */
  enum Parent:
    /** @param shelleyStart
      *   the state Shelley starts with as its genesis has it, whose last slot is not known yet
      */
    case Byron(pbft: PBftState, shelleyStart: ProtocolState)
    case Shelley(state: ProtocolState, era: Era)

  /** The chain-dependent state after a valid header. */
  enum Next:
    /** @param shelleyStart the parent's, unchanged */
    case Byron(pbft: PBftState, shelleyStart: ProtocolState)

    /** @param firstEpoch the first Shelley epoch, as the ledger knows it */
    case Shelley(state: ProtocolState, firstEpoch: BigInt)

  /** The prepared check of `header`.
    *
    * @param tip
    *   the tip of the ledger, from which the view is forecast
    * @param genericEnvelope
    *   the verdict of the envelope of every era ([[HeaderEnvelope]])
    */
  def prepare(
      config: Config,
      ledger: ByronLedgerState,
      tip: Option[BlockRef],
      parent: Parent,
      header: Header,
      genericEnvelope: Either[HeaderError, Unit]
  ): Prepared[Next] =
    val forecast =
      ByronForecast.at(config.praos.geometry, config.byron, ledger, header.slot)
    def wrongEra: HeaderError = HeaderError.Envelope(
      EnvelopeError.WrongEra(
        header.era,
        forecast.era,
        forecast.epoch,
        (forecast, config.handOver) match
          case (_: ByronForecast.InShelley, Some(genesis)) => genesis.protocolParams.protocolMajor
          case _ => BigInt(ledger.update.adoptedVersion.major)
      )
    )
    if header.slot >= forecast.bound then
      Prepared.Unknown(ForecastReason.Horizon(header.slot, ledger.lastSlot))
    else
      (forecast, header) match
        case (_: ByronForecast.InByron, h: Header.Byron) =>
          val placed = genericEnvelope.flatMap(_ => boundarySlot(config.byron, h))
          parent match
            case old: Parent.Byron =>
              placed.fold(Prepared.Invalid(_), _ => inByron(config.byron, ledger, old, h))
            // the parent is in Shelley, which this ledger does not know of: there is no PBFT
            // state to go on from until our chain advances
            case _: Parent.Shelley =>
              placed.fold(
                Prepared.Invalid(_),
                _ => Prepared.Unknown(ForecastReason.AnchorBehindParent(ledger.lastSlot))
              )
        case (view: ByronForecast.InShelley, h: Header.Shelley) =>
          inShelley(config, tip, parent, h, view, genericEnvelope)
        case (_: ByronForecast.InByron, _: Header.Shelley) |
            (_: ByronForecast.InShelley, _: Header.Byron) =>
          Prepared.Invalid(genericEnvelope.fold(identity, _ => wrongEra))

  /** Byron's own envelope: a boundary block is in the first slot of an epoch
    * (`additionalEnvelopeChecks`, `Byron/Ledger/HeaderValidation.hs:54-69`, ouroboros-consensus
    * 82ecba32).
    */
  private def boundarySlot(
      byron: ByronRules.Config,
      header: Header.Byron
  ): Either[HeaderError, Unit] =
    Either.cond(
      !header.boundary || header.slot % byron.ledger.epochSlots == 0,
      (),
      HeaderError.Structure(
        HeaderStructureProblem.UnexpectedBoundarySlot(header.slot, byron.ledger.epochSlots)
      )
    )

  /** PBFT, by the delegation of the ledger ticked to the header's slot. */
  private def inByron(
      byron: ByronRules.Config,
      ledger: ByronLedgerState,
      parent: Parent.Byron,
      header: Header.Byron
  ): Prepared[Next] =
    val ticked = ByronLedger.tick(byron.ledger, ledger, header.slot)
    Prepared.Check(() =>
      HeaderRules.outcome(
        ByronRules
          .validateHeader(PBftHeader.fromByron(header), parent.pbft, ticked.delegation, byron)
          .leftMap[HeaderError | ProviderDefect] {
            case defect: ProviderDefect => defect
            case error: ByronChainError => HeaderError.Byron(error)
          }
          .map(Next.Byron(_, parent.shelleyStart))
      )
    )

  /** A header of the Shelley span, whether or not its parent is in Shelley already. The view is
    * made of the Shelley genesis alone (`mkInitialShelleyForecast`, cardano-ledger f649f975
    * `TPraos/API.hs:654-668`): its parameters and delegations, and no pools; the Byron outputs do
    * not enter it.
    */
  private def inShelley(
      config: Config,
      tip: Option[BlockRef],
      parent: Parent,
      header: Header.Shelley,
      forecast: ByronForecast.InShelley,
      genericEnvelope: Either[HeaderError, Unit]
  ): Prepared[Next] =
    val translated = for
      context <- config.handOver
        .toRight(BlockFailure.Handover(HandoverProblem.MissingShelleyContext))
      epoch <- EpochNo
        .fromBigInt(forecast.first)
        .leftMap(v => BlockFailure.Tick(TickFailure.Vocab(v)))
      nes <- Handover
        .toShelley(context, epoch, Map.empty, StateLayout.of(config.globals.referenceBuild))
        .leftMap(BlockFailure.Tick(_))
    yield nes
    translated match
      case Left(error) =>
        Prepared.Invalid(HeaderError.Structure(HeaderStructureProblem.Transition(error)))
      case Right(nes) =>
        val (state, era) = parent match
          case Parent.Shelley(state, era)       => (state, era)
          case Parent.Byron(pbft, shelleyStart) => (startOfShelley(pbft, shelleyStart), Era.Byron)
        ShelleyHeaderRules
          .prepare(
            new MirrorForecast[Shelley]:
              val era: ShelleyBasedEra[Shelley] = ShelleyBasedEra.SShelley
              val state: NewEpochState[Shelley] = nes
            ,
            0L,
            tip,
            state,
            era,
            header,
            forecastLimit = Some(forecast.bound),
            genericEnvelope = genericEnvelope,
            config.praos.copy(geometry = forecast.geometry),
            config.globals.copy(firstEpoch = forecast.first)
          )
          .map(Next.Shelley(_, forecast.first))

  /** The chain-dependent state Shelley starts with: the genesis's, with the last slot PBFT signed
    * (`translateChainDepStateByronToShelley`, ouroboros-consensus 82ecba32
    * `Cardano/CanHardFork.hs:381-419`).
    */
  private def startOfShelley(pbft: PBftState, shelleyStart: ProtocolState): ProtocolState =
    shelleyStart.dep match
      case ChainDepState.TPraos(state) =>
        shelleyStart.copy(dep =
          ChainDepState.TPraos(
            state.copy(lastSlot =
              pbft.lastSignedSlot.fold[WithOrigin[SlotNo]](WithOrigin.Origin)(WithOrigin.At(_))
            )
          )
        )
      case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) => shelleyStart
