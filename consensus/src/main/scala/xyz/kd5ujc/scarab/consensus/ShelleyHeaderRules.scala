// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Globals, Hfc}
import xyz.kd5ujc.scarab.ledger.state.EraTag
import xyz.kd5ujc.scarab.protocol.Era

/** The header rules of the eras before Dijkstra, and of Dijkstra in a build that does not run
  * Praos2 for it, from any ledger that gives a forecast ([[LedgerForecast]]). Parameters and
  * envelope checks come from the same forecast ledger view, including at an epoch boundary. The
  * forecast horizon is exclusive; a missing forecast waits for ledger progress rather than
  * accepting an unchecked header.
  */
object ShelleyHeaderRules:
  /** The prepared check of `h` against the ledger view forecast to its slot.
    *
    * @param afterVoting
    *   the blocks of the ledger's epoch at or after its voting-deadline slot, which decide with its
    *   definite update whether the next epoch is of the next era ([[HardForkConfig.forecastEra]])
    * @param tip
    *   the tip of the ledger, from which the view is forecast
    * @param prev
    *   the chain-dependent state after the parent of `h`
    * @param parentEra
    *   the era of that parent, or the one the chain starts in; once the envelope holds, there is no
    *   verdict under a forecast of an earlier era
    * @param forecastLimit
    *   for an anchor still in Byron only, whose `ledger` is the one translated into Shelley: the
    *   exclusive bound of its forecast, which replaces the anchor's own
    * @param genericEnvelope
    *   the verdict of the envelope of every era ([[HeaderEnvelope]])
    * @param cfg
    *   with the geometry resolved for the first Shelley epoch, as `glob` is
    */
  def prepare[E <: EraTag](
      ledger: LedgerForecast[E],
      afterVoting: Long,
      tip: Option[BlockRef],
      prev: ProtocolState,
      parentEra: Era,
      h: Header.Shelley,
      forecastLimit: Option[BigInt],
      genericEnvelope: Either[HeaderError, Unit],
      cfg: PraosConfig,
      glob: LedgerGlobals
  ): HeaderRules.Prepared[ProtocolState] =
    val geometry = cfg.geometry
    val ledgerEpoch = ledger.epoch.toBigInt
    val epoch = geometry.epochOf(h.slot)
    val tipSlot = tip.fold(BigInt(0))(_.slot)
    if epoch < ledgerEpoch then
      HeaderRules.Prepared.Invalid(
        HeaderError.Structure(HeaderStructureProblem.EpochPrecedes(epoch, ledgerEpoch))
      )
    else if h.slot >= forecastLimit.getOrElse(bound(tip, geometry)) then
      HeaderRules.Prepared.Unknown(
        HeaderRules.ForecastReason.Horizon(h.slot, tipSlot)
      )
    else
      // `futureForecast` ticks with TICKF (cardano-ledger f649f975, `Shelley/Rules/Tick.hs:185-242`,
      // `Conway/Rules/Tickf.hs:34-66`; forecast range in consensus 82ecba32
      // `Shelley/Ledger/SupportsProtocol.hs:51-77, 100-125`): only into the next epoch does it take
      // the mark distribution and the next parameters; for a later epoch the current ones stay
      // (`curEpochNo /= succ (nesEL nes)`), and the genesis delegations are adopted at the slot.
      val nextEpoch = epoch == ledgerEpoch + 1
      val params = ledger.forecastParams(Globals(glob, geometry), h.slot)
      val pools = ledger.leaderPools(nextEpoch = nextEpoch)
      val anchorEra = EraNes.eraOf(ledger.era)
      // the translated ledger of a Byron anchor is already the one era its forecast may enter
      val expected =
        if forecastLimit.isDefined then anchorEra
        else forecastEra(ledger, afterVoting, epoch, cfg)
      val envelope =
        cfg.forks
          .check(
            h.era,
            expected,
            epoch,
            h.protocolVersion._1,
            params.protocolMajor,
            h.raw.size,
            params.maxBlockHeaderSize,
            h.bodySize,
            params.maxBlockBodySize
          )
          .leftMap(HeaderError.Envelope(_))
      val delegations = ledger.genDelegsAt(h.slot)
      val placed = genericEnvelope.flatMap(_ => envelope)
      def check = HeaderRules.Prepared.Check(() =>
        val checked: Either[HeaderError | ProviderDefect, ProtocolState] =
          placed.flatMap { _ =>
            ProtocolHeader
              .fromHeader(h, glob.referenceBuild)
              .leftMap(HeaderError.Structure(_))
              .flatMap {
                case ProtocolHeader.PBft(_) =>
                  Left(
                    HeaderError.Structure(
                      HeaderStructureProblem.HeaderProtocolMismatch(h.era, HeaderProtocolKind.PBft)
                    )
                  )
                case ProtocolHeader.TPraos(tpraosHeader) =>
                  // TPraos runs through Alonzo, whose `ppDG` is the parameter at every version
                  // (`Alonzo/PParams.hs:338`, cardano-ledger f649f975); Babbage runs Praos.
                  val ticked = Praos.tick(prev, h.era, epoch, params.extraEntropy)
                  ticked.dep match
                    case ChainDepState.TPraos(tpraosState) =>
                      val view = LedgerView(params.d, params.extraEntropy, delegations, pools)
                      TPraos
                        .update(tpraosState, tpraosHeader, view, cfg)
                        .map(v => ProtocolState(ChainDepState.TPraos(v.state), ticked.extras))
                        .leftMap[HeaderError | ProviderDefect] {
                          case defect: ProviderDefect => defect
                          case error: TPraosError     => HeaderError.TPraos(error)
                        }
                    case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
                      Left(HeaderError.TPraos(TPraosError.WrongState(h.era)))
                case ProtocolHeader.Praos(praosHeader: PraosHeader[e]) =>
                  given EraConsensusConfig[e] =
                    EraConsensusConfig.forEra(using praosHeader.eraWitness, glob.referenceBuild)
                  val ticked = Praos.tick(prev, h.era, epoch)
                  ticked.dep match
                    case ChainDepState.Praos(praosState) =>
                      Praos
                        .validate(
                          praosState,
                          praosHeader,
                          StakeView.Known(pools),
                          cfg
                        )
                        .map((next, _) => ProtocolState(ChainDepState.Praos(next), ticked.extras))
                        .leftMap[HeaderError | ProviderDefect] {
                          case defect: ProviderDefect => defect
                          case error: PraosError      => HeaderError.Praos(error)
                        }
                    case ChainDepState.PBft(_) | ChainDepState.TPraos(_) |
                        ChainDepState.Praos2(_) =>
                      Left(HeaderError.Praos(PraosError.WrongState(h.era)))
                case ProtocolHeader.Praos2(_) =>
                  Left(HeaderError.Praos(PraosError.WrongState(h.era)))
              }
          }
        HeaderRules.outcome(checked)
      )
      if expected.ordinal < parentEra.ordinal then
        placed.fold(
          HeaderRules.Prepared.Invalid(_),
          _ => HeaderRules.Prepared.Unknown(HeaderRules.ForecastReason.AnchorBehindParent(tipSlot))
        )
      else check

  /** The exclusive bound of the forecast of a ledger in a Shelley-based era with this tip. */
  private def bound(tip: Option[BlockRef], geometry: EpochGeometry): BigInt =
    tip.fold(BigInt(0))(_.slot + 1) + geometry.stabilityWindow.toBigInt

  private def forecastEra[E <: EraTag](
      ledger: LedgerForecast[E],
      afterVoting: Long,
      epoch: BigInt,
      cfg: PraosConfig
  ): Era =
    cfg.forks.forecastEra(cfg.geometry.k)(
      Hfc.Pending(
        EraNes.eraOf(ledger.era),
        ledger.epoch.toBigInt,
        ledger.definiteUpdateMajor,
        afterVoting
      ),
      epoch
    )

  /** The answer to a Byron header from a ledger in a Shelley-based era, whose forecast never
    * reaches back to Byron: no verdict past the forecast, and within it a refusal, by the envelope
    * of every era or else for the era (`additionalEnvelopeChecks`,
    * `HardFork/Combinator/Ledger.hs:339-349`, ouroboros-consensus 82ecba32).
    */
  def refuseByron[E <: EraTag](
      ledger: LedgerForecast[E],
      afterVoting: Long,
      tip: Option[BlockRef],
      h: Header.Byron,
      genericEnvelope: Either[HeaderError, Unit],
      cfg: PraosConfig,
      glob: LedgerGlobals
  ): HeaderRules.Prepared[Nothing] =
    if h.slot >= bound(tip, cfg.geometry) then
      HeaderRules.Prepared.Unknown(
        HeaderRules.ForecastReason.Horizon(h.slot, tip.fold(BigInt(0))(_.slot))
      )
    else
      val epoch = cfg.geometry.epochOf(h.slot)
      HeaderRules.Prepared.Invalid(
        genericEnvelope.fold(
          identity,
          _ =>
            HeaderError.Envelope(
              EnvelopeError.WrongEra(
                Era.Byron,
                forecastEra(ledger, afterVoting, epoch, cfg),
                epoch,
                ledger.forecastParams(Globals(glob, cfg.geometry), h.slot).protocolMajor
              )
            )
        )
      )
