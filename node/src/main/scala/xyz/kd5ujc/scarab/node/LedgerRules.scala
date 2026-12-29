// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.{BlockRef, ByronEpochStats, FollowState, FollowerEvent}
import xyz.kd5ujc.scarab.ledger.{Block, EpochGeometry, Header, Prepared, Verdicts}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.consensus.*
import xyz.kd5ujc.scarab.ledger.LeaderCheck
import xyz.kd5ujc.scarab.ledger.LedgerView
import xyz.kd5ujc.scarab.ledger.StakeView
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, ProtocolState}
import xyz.kd5ujc.scarab.node.read.{ChainRead, InEra}

/** What the block rules of the node share: decoding a block for the rules, the events a block makes
  * visible between two states, the Byron prefix of a chain (its entry into Shelley and the Byron
  * step) and the header checks. The rules themselves are [[MirrorRules]] (the old rules, on the
  * node's flat state, were removed at J2.9).
  */
object NodeRules:
  /** Decode a Shelley-based block and its transactions as the rules of its era read them, in the
    * pool parameters' `layout` (the chain state's); `None` when it does not decode (the rules then
    * report the error). One the verification cache decoded is taken ([[Verdicts.takePrepared]])
    * where it is a reading of the announced era's rules in the layout asked; otherwise the block is
    * decoded here.
    */
  def prepare(
      header: Header.Shelley,
      raw: Bytes,
      verdicts: Verdicts,
      layout: StateLayout
  ): Option[Prepared] =
    def fits(p: Prepared): Boolean = p match
      case Prepared.Shelley(read) => header.era == Era.Shelley && read.layout == layout
      case Prepared.Allegra(read) => header.era == Era.Allegra && read.layout == layout
      case Prepared.Mary(read)    => header.era == Era.Mary && read.layout == layout
      case Prepared.Alonzo(read)  => header.era == Era.Alonzo && read.layout == layout
      case Prepared.Babbage(read) => header.era == Era.Babbage && read.layout == layout
      case Prepared.Conway(read)  => header.era == Era.Conway && read.layout == layout
    verdicts
      .takePrepared(header.hash)
      .filter(fits)
      .orElse(decodeShelley(raw, layout).filter(fits))

  /** Decode a Shelley-based block and its transactions ([[Prepared.decode]]). */
  def decodeShelley(raw: Bytes, layout: StateLayout): Option[Prepared] =
    Prepared.decode(raw, layout)

  /** Era transitions and completed-epoch summaries visible between two states, read through
    * [[ChainRead]]: the epoch line is made from the ledger state of the era the chain is in, as the
    * mirror holds it (a state the mirror cannot hold has no line; the snapshot writer reports it,
    * `snapshotRefused`).
    */
  def observe[S](geometry: EpochGeometry)(using
      read: ChainRead[S]
  )(
      before: S,
      after: S,
      at: BlockRef
  ): List[FollowerEvent] =
    val was = before.consensus
    val now = after.consensus
    val era = now.follow.era
      .filter(e => !was.follow.era.contains(e))
      .map(to =>
        FollowerEvent.EraEntered(
          was.follow.era,
          to,
          at,
          now.byron.firstShelleyEpoch.fold(geometry)(geometry.resolved).epochOf(at.slot)
        )
      )
    val byron = now.byron.completed
      .filter(c => !was.byron.completed.contains(c))
      .map(c =>
        FollowerEvent.ByronEpochValidated(c.epoch, c.boundary, c.verified, c.offSchedule, c.txs)
      )
    val epoch = now.follow.completed
      .filter(c => !was.follow.completed.contains(c))
      .map(c => FollowerEvent.EpochValidated(c.epoch, c.era, c.threshold, c.overlay, c.unchecked))
    val ledger =
      if after.ledgerEpoch == before.ledgerEpoch then None
      else
        after.ledger(Some(at)).toOption.flatten.flatMap { case InEra.Of(_, l) =>
          l.scalars.toOption.map { scalars =>
            FollowerEvent.LedgerEpoch(
              l.epoch.toBigInt,
              l.utxo.size,
              l.accountCount,
              l.poolCount,
              scalars.chainAccount.treasury.value,
              scalars.chainAccount.reserves.value,
              l.params.version,
              after.plutus
            )
          }
        }
    era.toList ++ byron.toList ++ epoch.toList ++ ledger.toList

  /** From Alonzo on, the execution units of all the redeemers of a block (valid transactions or
    * not) stay within `maxBlockExUnits` of the parameters in force when the block starts.
    */
  private[node] def blockExUnits(
      params: ProtocolParams,
      units: ExUnits
  ): Either[BlockFailure, Unit] =
    Either.cond(
      params.protocolMajor < 5 || units.fits(params.maxBlockExUnits),
      (),
      BlockFailure.BlockExUnitsTooBig(units, params.maxBlockExUnits)
    )

  /** How a Shelley-based block meets the chain's Byron prefix, with the configuration and the
    * constants from then on: the epoch the chain enters Shelley is the configured one or, on a
    * public network, the one the Byron ledger's update state decided, and the configuration and the
    * globals are those of the resolved epoch history. Chains that start in Shelley pass through
    * untouched.
    */
  enum Entry:
    /** The chain is in Shelley already, its first epoch known (or it started there). */
    case Within(config: PraosConfig, globals: LedgerGlobals)

    /** This block is the first of Shelley: the Byron ledger it ends with, the epoch the chain
      * enters Shelley in, and the configuration and constants from then on.
      */
    case Entering(
        first: BigInt,
        ledger: ByronLedgerState,
        config: PraosConfig,
        globals: LedgerGlobals
    )

    def configuration: PraosConfig = this match
      case Within(c, _)         => c
      case Entering(_, _, c, _) => c

    def constants: LedgerGlobals = this match
      case Within(_, g)         => g
      case Entering(_, _, _, g) => g

  /** The entry of the chain into Shelley that the Shelley-based block `header` makes, from the
    * chain-follow state `byron` (the first Shelley epoch, once learned, and the Byron ledger).
    */
  def entry(
      byron: ByronState,
      header: Header.Shelley,
      config: PraosConfig,
      globals: LedgerGlobals,
      rules: Option[ByronRules.Config]
  ): Either[BlockFailure, Entry] =
    def resolve(first: BigInt) =
      (config.copy(geometry = config.geometry.resolved(first)), globals.copy(firstEpoch = first))
    byron.firstShelleyEpoch match
      case Some(first) =>
        val (cfg, glob) = resolve(first)
        Right(Entry.Within(cfg, glob))
      case None =>
        (rules, byron.ledger) match
          case (Some(r), Some(ledger)) =>
            for
              first <- r.configuredShelleyEpoch
                .orElse(ByronLedger.transition(r.ledger, ledger))
                .toRight(
                  BlockFailure.TransitionUndecided(header.era)
                )
              (cfg, glob) = resolve(first)
              epoch = cfg.geometry.epochOf(header.slot)
              _ <- Either.cond(
                epoch >= first && ledger.lastSlot < cfg.geometry.firstSlot(first),
                (),
                BlockFailure.ShelleyBeforeTransition(epoch, first, ledger.lastSlot)
              )
            yield Entry.Entering(first, ledger, cfg, glob)
          case _ => Right(Entry.Within(config, globals))

  /** The Byron chain-follow state and the follow state after a Byron block (Byron has no new-epoch
    * state). A Byron block after a Shelley-based one is refused.
    *
    * Every build reads a Byron block alike. A block of another era under a Byron header is refused
    * for its era where it is read: 12.0 reads it by its own decoders, the builds before it by the
    * era its tag names ([[Block.buildOfTag]]). cardano-node 12.0.0 decodes a fetched block by its
    * tag's era alone, a Dijkstra block's values without a bound on their size (`Mary/Value.hs:
    * 397-409`, cardano-ledger 48bf9494), and then refuses it as not its header's: for its point,
    * where that is another (`BlockFetchProtocolFailureWrongBlock`, `BlockFetch/Client.hs:253-254`,
    * ouroboros-network e1d9cb90), else for its era (`BlockFetchProtocolFailureInvalidBody`,
    * `:260-262`, by `blockMatchesHeader`, `HardFork/Combinator/Block.hs:62-69`, ouroboros-consensus
    * ea09ca5b).
    */
  def byronStep(
      state: ByronState,
      follow: FollowState,
      header: Header.Byron,
      raw: Bytes,
      byron: Option[ByronRules.Config],
      build: ReferenceBuild
  ): Either[BlockFailure, (ByronState, FollowState)] =
    val reading = build match
      case ReferenceBuild.Release12_0 => build
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        Block.buildOfTag(raw)
    for
      cfg <- byron.toRight(BlockFailure.NoByronGenesis)
      ledger <- state.ledger.toRight(BlockFailure.ByronAfterShelley)
      _ <- Either.cond(
        follow.era.forall(_ == Era.Byron),
        (),
        BlockFailure.ByronAfterShelley
      )
      decoded <- Block
        .decode(raw, cfg.ledger.epochSlots, reading)
        .leftMap(BlockFailure.Decode(_))
      block <- decoded match
        case b: Block.Byron => Right(b)
        case b              => Left(BlockFailure.EraAnnounced(b.era, Era.Byron))
      _ <- Either.cond(
        block.header.hash == header.hash,
        (),
        BlockFailure.HeaderDiffers
      )
      // once the transition is settled (known and stable) no Byron block may be in or after it; the
      // epoch is the flattened slot's, as the era history places a block by its slot (#818)
      _ <- cfg.configuredShelleyEpoch
        .orElse(ByronLedger.transition(cfg.ledger, ledger))
        .filter(_ <= header.slotEpoch)
        .toLeft(())
        .leftMap { first =>
          BlockFailure.ByronAfterTransition(header.slotEpoch, first)
        }
      validated <- ByronRules
        .update(ByronRules.State(state.tip, ledger, state.pbft), block, cfg)
        .leftMap {
          case defect: ProviderDefect => BlockFailure.Unverifiable(BlockRule.Byron, defect)
          case error: ByronChainError => BlockFailure.Byron(error)
        }
      (next, check) = validated
    yield
      val sameEpoch = state.stats.filter(_.epoch == header.slotEpoch)
      val base = if sameEpoch.isEmpty then state.finish else state
      (
        base.copy(
          tip = next.tip,
          ledger = Some(next.ledger),
          pbft = next.pbft,
          stats = Some(
            sameEpoch.getOrElse(ByronEpochStats(header.slotEpoch, 0, 0, 0, 0)).record(check)
          )
        ),
        follow.copy(era = Some(Era.Byron))
      )

  /** The header's own checks against the ledger as the block's slot finds it: the envelope (the
    * header and body sizes and the protocol version against the hard-fork configuration and the
    * parameters in force), then the leader check, the VRF, the operational certificate and the KES
    * signature of TPraos or Praos, with the pool distribution in force and, for TPraos, the overlay
    * schedule of the genesis delegations. What the old rules and the era-indexed ones share: the
    * ledger part is read from the state by the caller.
    *
    * @param expected
    *   the era of the ledger state ticked to the header's slot
    */
  def headerChecks(
      protocol: ProtocolState,
      header: Header.Shelley,
      expected: Era,
      bodySize: Long,
      config: PraosConfig,
      globals: LedgerGlobals,
      params: ProtocolParams,
      genDelegs: Map[Bytes, GenDelegPair],
      pools: PoolDistribution
  ): Either[BlockFailure, (ProtocolState, LeaderCheck)] =
    val geometry = config.geometry
    val epoch = geometry.epochOf(header.slot)
    for
      _ <- config.forks
        .check(
          header.era,
          expected,
          epoch,
          header.protocolVersion._1,
          params.protocolMajor,
          header.raw.size,
          params.maxBlockHeaderSize,
          bodySize,
          params.maxBlockBodySize,
          mainnet = globals.network == xyz.kd5ujc.scarab.ledger.state.Network.Mainnet
        )
        .leftMap(BlockFailure.Envelope(_))
      protocolHeader <- ShelleyProtocolHeader
        .fromShelley(header)
        .leftMap(BlockFailure.HeaderStructure(_))
      validated <- protocolHeader match
        case ShelleyProtocolHeader.TPraos(tpraosHeader) =>
          // TPraos runs through Alonzo, whose `ppDG` is the parameter at every version
          // (`Alonzo/PParams.hs:338`, cardano-ledger f649f975); Babbage runs Praos.
          val ticked = Praos.tick(protocol, header.era, epoch, params.extraEntropy)
          ticked.dep match
            case ChainDepState.TPraos(tpraosState) =>
              TPraos
                .update(
                  tpraosState,
                  tpraosHeader,
                  LedgerView(params.d, params.extraEntropy, genDelegs, pools),
                  config
                )
                .map(v => ProtocolState(ChainDepState.TPraos(v.state), ticked.extras) -> v.leader)
                .leftMap {
                  case defect: ProviderDefect => BlockFailure.Unverifiable(BlockRule.TPraos, defect)
                  case error: TPraosError     => BlockFailure.TPraos(error)
                }
            case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
              Left(BlockFailure.TPraos(TPraosError.WrongState(header.era)))
        case ShelleyProtocolHeader.Praos(praosHeader: PraosHeader[e]) =>
          given EraConsensusConfig[e] =
            EraConsensusConfig.forEra(using praosHeader.eraWitness, globals.referenceBuild)
          val ticked = Praos.tick(protocol, header.era, epoch)
          ticked.dep match
            case ChainDepState.Praos(praosState) =>
              Praos
                .validate(
                  praosState,
                  praosHeader,
                  StakeView.Known(pools),
                  config
                )
                .map((next, leader) =>
                  ProtocolState(ChainDepState.Praos(next), ticked.extras) -> leader
                )
                .leftMap {
                  case defect: ProviderDefect => BlockFailure.Unverifiable(BlockRule.Praos, defect)
                  case error: PraosError      => BlockFailure.Praos(error)
                }
            case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos2(_) =>
              Left(BlockFailure.Praos(PraosError.WrongState(header.era)))
    yield validated
