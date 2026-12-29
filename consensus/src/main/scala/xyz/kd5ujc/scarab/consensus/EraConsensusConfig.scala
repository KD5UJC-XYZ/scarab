// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.consensus.state.SomeEra
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The consensus protocol family of a Cardano era (`BlockProtocol`, ouroboros-consensus 82ecba329
  * `Cardano/Block.hs`, and `Praos2` for Dijkstra at 2416493b).
  */
enum ConsensusProtocol derives CanEqual:
  case PBft, TPraos, Praos, Praos2

/** Typed consensus parameters of an era's protocol (`TPraosParams` vs `PraosParams`,
  * ouroboros-consensus 82ecba329 `Cardano/Node.hs:664-687`; `Praos2.Config` at 2416493b).
  */
enum ConsensusParams[W <: EpochGeometry.CandidateNonceWindow]:
  case TPraos(
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt,
      activeSlotsCoeff: Leader.Fraction,
      maxMajorProtVer: Int,
      stabilityWindow: EpochGeometry.StabilityWindow
  ) extends ConsensusParams[EpochGeometry.StabilityWindow]

  case Praos(
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt,
      activeSlotsCoeff: Leader.Fraction,
      maxMajorProtVer: Int,
      randomnessStabilisationWindow: W
  ) extends ConsensusParams[W]

  case Praos2(
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt,
      activeSlotsCoeff: Leader.Fraction,
      maxMajorProtVer: Int,
      randomnessStabilisationWindow: EpochGeometry.RandomnessWindow
  ) extends ConsensusParams[EpochGeometry.RandomnessWindow]

/** Per-era consensus configuration witness, mirroring `PartialConsensusConfig (BlockProtocol
  * (ShelleyBlock proto era))` (ouroboros-consensus 82ecba329 `Cardano/Node.hs:700-845`; `Praos2`
  * for Dijkstra at 2416493b).
  *
  * Shelley..Alonzo use [[ConsensusProtocol.TPraos]] with [[EpochGeometry.StabilityWindow]]
  * (`⌈3k/f⌉`); Babbage uses [[ConsensusProtocol.Praos]] with [[EpochGeometry.StabilityWindow]]
  * (`⌈3k/f⌉`, erratum 17.3 override at `Cardano/Node.hs:787-799`); Conway uses
  * [[ConsensusProtocol.Praos]] with [[EpochGeometry.RandomnessWindow]] (`⌈4k/f⌉`, `:816-818`);
  * Dijkstra uses [[ConsensusProtocol.Praos2]] with [[EpochGeometry.RandomnessWindow]] (`⌈4k/f⌉`,
  * `:835-837`).
  */
sealed trait EraConsensusConfig[E <: EraTag]:
  type Window <: EpochGeometry.CandidateNonceWindow
  def era: ShelleyBasedEra[E]
  def protocol: ConsensusProtocol
  def candidateNonceWindow(geometry: EpochGeometry): Window
  def params(config: PraosConfig): ConsensusParams[Window]

object EraConsensusConfig:
  type Aux[E <: EraTag, W <: EpochGeometry.CandidateNonceWindow] =
    EraConsensusConfig[E] { type Window = W }

  def apply[E <: EraTag](using cfg: EraConsensusConfig[E]): cfg.type = cfg

  private def tpraosOf[E <: EraTag](w: ShelleyBasedEra[E]): Aux[E, EpochGeometry.StabilityWindow] =
    new EraConsensusConfig[E]:
      type Window = EpochGeometry.StabilityWindow
      def era: ShelleyBasedEra[E] = w
      def protocol: ConsensusProtocol = ConsensusProtocol.TPraos
      def candidateNonceWindow(geometry: EpochGeometry): EpochGeometry.StabilityWindow =
        geometry.tpraosStabilityWindow
      def params(config: PraosConfig): ConsensusParams[EpochGeometry.StabilityWindow] =
        ConsensusParams.TPraos(
          config.slotsPerKesPeriod,
          config.maxKesEvolutions,
          config.activeSlotsCoeff,
          config.forks.maxMajorProtVer,
          config.geometry.tpraosStabilityWindow
        )

  given shelley: Aux[Shelley, EpochGeometry.StabilityWindow] = tpraosOf(ShelleyBasedEra.SShelley)
  given allegra: Aux[Allegra, EpochGeometry.StabilityWindow] = tpraosOf(ShelleyBasedEra.SAllegra)
  given mary: Aux[Mary, EpochGeometry.StabilityWindow] = tpraosOf(ShelleyBasedEra.SMary)
  given alonzo: Aux[Alonzo, EpochGeometry.StabilityWindow] = tpraosOf(ShelleyBasedEra.SAlonzo)

  given babbage: Aux[Babbage, EpochGeometry.StabilityWindow] = new EraConsensusConfig[Babbage]:
    type Window = EpochGeometry.StabilityWindow
    def era: ShelleyBasedEra[Babbage] = ShelleyBasedEra.SBabbage
    def protocol: ConsensusProtocol = ConsensusProtocol.Praos
    def candidateNonceWindow(geometry: EpochGeometry): EpochGeometry.StabilityWindow =
      geometry.tpraosStabilityWindow
    def params(config: PraosConfig): ConsensusParams[EpochGeometry.StabilityWindow] =
      ConsensusParams.Praos(
        config.slotsPerKesPeriod,
        config.maxKesEvolutions,
        config.activeSlotsCoeff,
        config.forks.maxMajorProtVer,
        config.geometry.tpraosStabilityWindow
      )

  given conway: Aux[Conway, EpochGeometry.RandomnessWindow] = new EraConsensusConfig[Conway]:
    type Window = EpochGeometry.RandomnessWindow
    def era: ShelleyBasedEra[Conway] = ShelleyBasedEra.SConway
    def protocol: ConsensusProtocol = ConsensusProtocol.Praos
    def candidateNonceWindow(geometry: EpochGeometry): EpochGeometry.RandomnessWindow =
      geometry.praosRandomnessWindow
    def params(config: PraosConfig): ConsensusParams[EpochGeometry.RandomnessWindow] =
      ConsensusParams.Praos(
        config.slotsPerKesPeriod,
        config.maxKesEvolutions,
        config.activeSlotsCoeff,
        config.forks.maxMajorProtVer,
        config.geometry.praosRandomnessWindow
      )

  given dijkstra(using build: ReferenceBuild): Aux[Dijkstra, EpochGeometry.RandomnessWindow] =
    new EraConsensusConfig[Dijkstra]:
      type Window = EpochGeometry.RandomnessWindow
      def era: ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
      def protocol: ConsensusProtocol = build match
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => ConsensusProtocol.Praos2
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => ConsensusProtocol.Praos
      def candidateNonceWindow(geometry: EpochGeometry): EpochGeometry.RandomnessWindow =
        geometry.praosRandomnessWindow
      def params(config: PraosConfig): ConsensusParams[EpochGeometry.RandomnessWindow] =
        build match
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            ConsensusParams.Praos2(
              config.slotsPerKesPeriod,
              config.maxKesEvolutions,
              config.activeSlotsCoeff,
              config.forks.maxMajorProtVer,
              config.geometry.praosRandomnessWindow
            )
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            ConsensusParams.Praos(
              config.slotsPerKesPeriod,
              config.maxKesEvolutions,
              config.activeSlotsCoeff,
              config.forks.maxMajorProtVer,
              config.geometry.praosRandomnessWindow
            )

  def forEra[E <: EraTag](using
      era: ShelleyBasedEra[E],
      build: ReferenceBuild
  ): EraConsensusConfig[E] = era match
    case ShelleyBasedEra.SShelley  => shelley
    case ShelleyBasedEra.SAllegra  => allegra
    case ShelleyBasedEra.SMary     => mary
    case ShelleyBasedEra.SAlonzo   => alonzo
    case ShelleyBasedEra.SBabbage  => babbage
    case ShelleyBasedEra.SConway   => conway
    case ShelleyBasedEra.SDijkstra => dijkstra

  def windowFor[E <: EraTag](geometry: EpochGeometry)(using
      era: ShelleyBasedEra[E]
  ): EpochGeometry.CandidateNonceWindow =
    era match
      case ShelleyBasedEra.SShelley => shelley.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SAllegra => allegra.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SMary    => mary.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SAlonzo  => alonzo.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SBabbage => babbage.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SConway  => conway.candidateNonceWindow(geometry)
      case ShelleyBasedEra.SDijkstra =>
        dijkstra(using ReferenceBuild.Release11_1).candidateNonceWindow(geometry)

  def windowForEra(era: Era, geometry: EpochGeometry): Option[EpochGeometry.CandidateNonceWindow] =
    SomeEra.of(era).map { case SomeEra.Of(e) => windowFor(geometry)(using e) }
