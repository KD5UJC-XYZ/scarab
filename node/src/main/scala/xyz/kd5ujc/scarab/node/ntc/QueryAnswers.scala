// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.data.NonEmptyVector
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import java.time.{Instant, ZoneOffset}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, NtcVersionTable, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.consensus.{BlockRef, HardForkConfig}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, Placement}
import xyz.kd5ujc.scarab.ledger.*
import xyz.kd5ujc.scarab.ledger.era.{
  ConwayGovState as EraConwayGovState,
  DRepPulsingState as EraDRepPulsingState,
  FuturePParams as EraFuturePParams,
  PParams,
  PParamsError,
  PParamsUpdate,
  ProposedPPUpdates
}
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, StakeDistribution}
import xyz.kd5ujc.scarab.ledger.state as mirror
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  ConwayCertState,
  ConwayGovState,
  Dijkstra,
  EraTag,
  FuturePParams,
  Genesis,
  KeyHash,
  LeiosCommitteeError,
  MirrorEnv,
  MirrorError,
  ProtVer,
  ShelleyBasedEra,
  Sorted
}
import xyz.kd5ujc.scarab.node.read.{ChainRead, EraRead, EraViews, InEra, Read}
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellStateCodecs,
  LedgerFileCodecs,
  LeiosStateCodecs,
  Params,
  Record,
  ReferenceLayout,
  UtxoCodecs,
  Versions,
  Wire
}
import xyz.kd5ujc.scarab.codec.Rational

/** What the answers to a query depend on besides the acquired state: the chain's static
  * configuration and the era transitions this node has seen. `ledgerConfig` is the answer to
  * `DebugLedgerConfig` at each version ([[LedgerConfig]]), written once from the configuration, or
  * why it has none. `reference` is the reference build the node mirrors with its state layout
  * ([[ReferenceLayout]], [[StateLayout.of]]), so the two cannot disagree. `layout`, the state
  * layout: a Dijkstra state's answers are written with its codecs, and the 11.1 line's has none of
  * them. `referenceBuild`, the build: `GetGenesisConfig` reads the genesis numbers as its aeson
  * reads them ([[xyz.kd5ujc.scarab.ledger.json.ExponentBounds]]).
  */
final case class QueryEnv(
    systemStart: Instant,
    geometry: EpochGeometry,
    forks: HardForkConfig,
    byron: EraHistory.ByronParams,
    maxSupply: BigInt,
    shelleyGenesis: io.circe.Json,
    mirror: MirrorEnv,
    observedEras: Map[Era, BigInt] = Map.empty,
    networkMagic: Long,
    ledgerConfig: Either[Unanswered, LedgerConfig.Answer],
    reference: ReferenceLayout
):
  def layout: StateLayout = reference.layout
  def referenceBuild: ReferenceBuild = reference.build

/** Why a query has no answer: the closed set of the reasons, where the connection then ends (as a
  * decode failure ends it on the reference).
  */
enum Unanswered extends DomainError:
  /** The node does not answer this query (in this era). */
  case Unsupported

  /** The state cannot be read in the vocabulary of the mirror (a value outside the range of its
    * Haskell type).
    */
  case Refused(error: MirrorError)

  /** The answer holds a value outside the range of the Haskell type it is written as. */
  case Unwritable

  /** The ledger state (`DebugNewEpochState`, `DebugEpochState`) cannot be written in the Haskell
    * encoding of the node's state layout: the constraint it violates.
    */
  case UnwritableState(cause: xyz.kd5ujc.scarab.storage.haskell.state.StateNotWritable)

  /** Stored pool relays could not be decoded; retain every affected pool and typed cause. */
  case StoredRelays(pools: NonEmptyVector[xyz.kd5ujc.scarab.node.SkippedPool])

  /** The ledger configuration (`DebugLedgerConfig`) could not be written from the configuration. */
  case UnwritableLedgerConfig(cause: LedgerConfig.Error)

  /** The genesis configuration (`GetGenesisConfig`) could not be written from the Shelley genesis.
    */
  case UnwritableGenesisConfig(cause: GenesisConfig.Error)

  /** The mark snapshot's Leios committee (`GetLeiosCommittee`) could not be selected. */
  case UnselectableCommittee(cause: LeiosCommitteeError)

  /** A registered pool's stored metadata does not read as a pool's metadata term, so its parameters
    * cannot be written back (`GetStakePoolParams`, `GetPoolState` in Dijkstra).
    */
  case UnreadablePoolMetadata(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)

  /** Stored protocol parameters could not be validated into the era's parameter record. */
  case InvalidPParams(cause: PParamsError)

/** The result item of an answer, and, for a debug state written in another layout than the node
  * holds it in, what the node logs beside it ([[DebugStateForm.Rewritten]]).
  */
final case class Answered(bytes: Bytes, rewritten: Option[DebugStateForm.Rewritten])

/** The acquired state: the point it was taken at, the block number there and the state of the chain
  * (the mirror: [[ChainRead]] reads it).
  *
  * What several queries on the acquired state share is taken once per view, and only if a query
  * asks for it.
  */
final case class QueryView[S](point: Point, blockNo: Option[BigInt], state: S)(using
    val read: ChainRead[S]
):
  /** The era the chain is in (`GetCurrentEra`). */
  def era: Era = read.era(state)

  /** The UTxO set of the state: the handle on the diff over the backing store. */
  def utxo: Utxo = read.utxo(state)

  private def tip: Option[BlockRef] = point match
    case Point.Block(slot, hash) =>
      Some(BlockRef(slot.value, hash, blockNo.getOrElse(BigInt(0))))
    case Point.Origin => None

  /** The ledger state of the era the chain is in. */
  lazy val ledger: Read[Option[InEra]] = read.ledger(state)(tip)

  /** What the queries read of the ledger state of the Shelley-based era the chain is in, if it is
    * in one.
    */
  lazy val facts: Read[Option[InEraFacts]] = ledger.map(_.map { case InEra.Of(era, l) =>
    InEraFacts.Of(era, EraFacts.ofEra(era, l))
  })

  /** What the Conway queries read, if the chain is in Conway. */
  lazy val conway: Read[Option[ConwayFacts]] = facts.map(_.flatMap { case InEraFacts.Of(_, f) =>
    f.conway
  })

/** Cached ledger facts paired with their Shelley-based era witness. */
enum InEraFacts:
  case Of[E <: EraTag](era: ShelleyBasedEra[E], facts: EraFacts[E])

/** What the queries of a Shelley-based era `E` read of its ledger state, in the vocabulary of the
  * mirror; each part is read the first time and kept. These are the parts every era has; those only
  * Conway's queries read are [[ConwayFacts]]'.
  */
sealed class EraFacts[E <: EraTag](val l: EraRead[E]):
  lazy val scalars: Read[mirror.LedgerScalars] = l.scalars
  lazy val cert: Read[mirror.CertState[E]] = l.cert
  lazy val snapshots: Read[mirror.SnapShots] = l.snapshots
  lazy val pd: Read[mirror.PoolDistr] = l.pd
  lazy val nes: Read[mirror.NewEpochState[E]] = l.nes
  lazy val govState: Read[mirror.GovState[E]] = l.gov

  lazy val pState: Read[mirror.PState] = cert.map(EraViews.pState(_)(using l.era))
  lazy val certPools: Read[SortedMap[mirror.KeyHash[mirror.StakePool], mirror.StakePoolState]] =
    pState.map(_.stakePools)
  lazy val ledgerPeers: Read[xyz.kd5ujc.scarab.node.LedgerPools] =
    (pd, pState).mapN(xyz.kd5ujc.scarab.node.LedgerPeersSource.fromParts)

  def epoch: BigInt = l.epoch.toBigInt

  /** `currentSnapshot` (`Shelley/API/Wallet.hs:261-268`, cardano-ledger f649f975): the stake of the
    * current ledger state as a snapshot, made as SNAP makes the mark (`snapShotFromInstantStake`),
    * with the stake of the pointer addresses before Conway. The wallet queries and
    * `GetStakeDistribution2` read it.
    */
  lazy val currentStake: Read[mirror.SnapShot] = nes.map { n =>
    given ShelleyBasedEra[E] = l.era
    val ls = n.es.ls
    StakeDistribution.snapshot(EraLedger.activeStake(ls), EraLedger.pState(ls).stakePools)
  }

  /** The same view, as Conway's, if the era is Conway. */
  def conway: Option[ConwayFacts] = None

object EraFacts:
  /** The view of a ledger state, in the era its witness names: Conway's own in Conway, and in every
    * other era, Dijkstra too, the parts every era has (a Dijkstra state is not Conway's; which of
    * the queries of every era it answers, the answers say).
    */
  def of(in: InEra): InEraFacts = in match
    case InEra.Of(era, l) => InEraFacts.Of(era, ofEra(era, l))

  def ofEra[E <: EraTag](era: ShelleyBasedEra[E], l: EraRead[E]): EraFacts[E] = era match
    case ShelleyBasedEra.SConway => new ConwayFacts(l)
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SDijkstra =>
      new EraFacts(l)

/** What the queries of the Conway era read of its ledger state, besides what every era's do. */
final class ConwayFacts(conwayRead: EraRead[Conway]) extends EraFacts[Conway](conwayRead):
  override def conway: Option[ConwayFacts] = Some(this)

  override lazy val cert: Read[ConwayCertState] = l.cert
  lazy val gov: Read[ConwayGovState] = govState
  override lazy val snapshots: Read[mirror.SnapShots] = l.snapshots

  /** The accounts by credential, in the vocabulary of the node (what the queries are asked in). */
  lazy val accounts: Read[Map[Credential, mirror.ConwayAccountState]] =
    cert.map(_.dState.accounts.states.iterator.map((c, a) => EraRead.credential(c) -> a).toMap)

  /** The registered pools by id. */
  lazy val pools: Read[Map[Bytes, mirror.StakePoolState]] =
    cert.map(_.pState.stakePools.iterator.map((id, p) => id.bytes -> p).toMap)

  /** DRep state as the queries report it: expiries brought forward by the dormant epochs. */
  lazy val drepStates: Read[Map[Credential, DRepState]] = cert.map { c =>
    val dormant = c.vState.numDormantEpochs.toBigInt
    c.vState.dreps.iterator.map { (cred, d) =>
      val expiry = d.expiry.toBigInt
      val actual = expiry + dormant
      EraRead.credential(cred) -> DRepState(
        d.deposit.toBigInt,
        if dormant == 0 || actual < epoch then expiry else actual,
        d.anchor,
        d.delegators.iterator.map(EraRead.credential).toSet
      )
    }.toMap
  }

  /** The committee state by cold credential. */
  lazy val committeeState: Read[Map[Credential, CommitteeAuth]] =
    cert.map(
      _.vState.committeeState.creds.iterator
        .map { (c, a) =>
          EraRead.credential(c) -> (a match
            case mirror.CommitteeAuthorization.CommitteeHotCredential(h) =>
              CommitteeAuth.Hot(EraRead.credential(h))
            case mirror.CommitteeAuthorization.CommitteeMemberResigned(anchor) =>
              CommitteeAuth.Resigned(anchor))
        }
        .toMap
    )

/** Pure answers to node-to-client queries. `answer` returns the result item of the `MsgResult`
  * (`None` for a query this node does not answer; the connection then ends, as a decode failure
  * ends it on the reference). The UTxO queries take the entries they need as `utxo` (the caller
  * resolves them against the backing store first, see [[UtxoNeeds]]).
  *
  * The Conway era is answered, and in every Shelley-based era the ledger state, the chain-dependent
  * state, the UTxO, the reward provenance, the queries that read nothing of the era's own, those of
  * the governance state and, up to Conway, those of the certificate state, the distributions, the
  * wallet's queries and the ledger peers: their `IfCurrent` queries get `[result]`, queries naming
  * another era get the era-mismatch reply, as the reference sends. The ledger state is read through
  * [[ChainRead]]: from the mirror's records, whichever form the state is in.
  */
object QueryAnswers:
  /** What the caller must fetch from the UTxO store before calling `answer`. */
  enum UtxoNeeds:
    case Nothing
    case Whole
    case Addresses(addresses: Set[Bytes])
    case Inputs(inputs: Set[TxIn])

  def utxoNeeds[S](view: QueryView[S], q: NtcQuery): UtxoNeeds = q match
    case NtcQuery.IfCurrent(queryEra, inner)
        if QueryEra.ofShelley(queryEra) == QueryEra.of(view.era) &&
          answeredIn(queryEra, inner) =>
      ledgerNeeds(inner)
    case _ => UtxoNeeds.Nothing

  private def ledgerNeeds[E <: EraTag](q: BlockQuery[E, ?]): UtxoNeeds =
    BlockQuery.cborLayers(q) match
      case BlockQuery.Layered.Of(_, leaf) =>
        leaf match
          case BlockQuery.GetUTxOWhole()         => UtxoNeeds.Whole
          case BlockQuery.GetUTxOByAddress(some) => UtxoNeeds.Addresses(some)
          case BlockQuery.GetUTxOByTxIn(ins)     => UtxoNeeds.Inputs(ins)
          case BlockQuery.GetLedgerTip() | BlockQuery.GetEpochNo() |
              BlockQuery.GetNonMyopicMemberRewards(_) | BlockQuery.GetCurrentPParams() |
              BlockQuery.GetProposedPParamsUpdates() | BlockQuery.GetStakeDistribution() |
              BlockQuery.DebugEpochState() | BlockQuery.GetFilteredDelegationsAndRewardAccounts(_) |
              BlockQuery.GetGenesisConfig() | BlockQuery.DebugNewEpochState() |
              BlockQuery.DebugChainDepState() | BlockQuery.GetRewardProvenance() |
              BlockQuery.GetStakePools() | BlockQuery.GetStakePoolParams(_) |
              BlockQuery.GetRewardInfoPools() | BlockQuery.GetPoolState(_) |
              BlockQuery.GetStakeSnapshots(_) | BlockQuery.GetPoolDistr(_) |
              BlockQuery.GetStakeDelegDeposits(_) | BlockQuery.GetConstitution() |
              BlockQuery.GetGovState() | BlockQuery.GetDRepState(_) |
              BlockQuery.GetDRepStakeDistr(_) | BlockQuery.GetCommitteeMembersState(_, _, _) |
              BlockQuery.GetFilteredVoteDelegatees(_) | BlockQuery.GetAccountState() |
              BlockQuery.GetSPOStakeDistr(_) | BlockQuery.GetProposals(_) |
              BlockQuery.GetRatifyState() | BlockQuery.GetFuturePParams() |
              BlockQuery.GetLedgerPeerSnapshotLegacy() | BlockQuery.GetLedgerPeerSnapshot(_) |
              BlockQuery.QueryStakePoolDefaultVote(_) | BlockQuery.GetPoolDistr2(_) |
              BlockQuery.GetStakeDistribution2() | BlockQuery.GetMaxMajorProtocolVersion() |
              BlockQuery.GetDRepDelegations(_) | BlockQuery.GetStakePoolState(_, _) |
              BlockQuery.GetLeiosCommittee() | BlockQuery.GetCBOR(_) =>
            UtxoNeeds.Nothing

  /** The era history of the acquired state: a chain that starts in Byron has an open-ended Byron
    * span in the configuration until it has entered Shelley, and the state knows where it did.
    */
  def geometry[S](env: QueryEnv, view: QueryView[S]): EpochGeometry =
    view.read
      .consensus(view.state)
      .byron
      .firstShelleyEpoch
      .fold(env.geometry)(env.geometry.resolved)

  def currentEra[S](view: QueryView[S]): Era = view.era

  /** The result item of the answer, or `None` for a query that has none. */
  def answer[S](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      query: NtcQuery,
      version: NtcVersion = NtcVersion.LatestReleased
  ): Option[Bytes] = answerOrWhy(env, view, utxo, query, version).toOption

  /** The result item of the answer, or why there is none. No Shelley block query is refused for the
    * negotiated version, as the reference's server refuses none; the version selects the encoding
    * of some answers only (`encodeShelleyResult`, `Shelley/Ledger/Query.hs:1000-1043`,
    * ouroboros-consensus 82ecba32).
    */
  def answerOrWhy[S](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      query: NtcQuery,
      version: NtcVersion = NtcVersion.LatestReleased
  ): Either[Unanswered, Bytes] = answered(env, view, utxo, query, version).map(_.bytes)

  /** The answer, as [[answerOrWhy]], with what to log beside it. */
  def answered[S](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      query: NtcQuery,
      version: NtcVersion = NtcVersion.LatestReleased
  ): Either[Unanswered, Answered] =
    def plain(bytes: Either[Unanswered, Bytes]): Either[Unanswered, Answered] =
      bytes.map(Answered(_, None))
    query match
      case NtcQuery.IfCurrent(queryEra, inner) =>
        val era = view.era
        val qEra = QueryEra.ofShelley(queryEra)
        if qEra != QueryEra.of(era) then
          Right(Answered(CborOut.build(mismatch(_, qEra, era)), None))
        else if !answeredIn(queryEra, inner) then Left(Unanswered.Unsupported)
        else
          ledgerAnswer(env, view, utxo, queryEra, inner, version).map(a =>
            a.copy(bytes = CborOut.build(_.array(1).raw(a.bytes)))
          )
      case NtcQuery.SystemStart => plain(Right(CborOut.build(systemStart(_, env.systemStart))))
      case NtcQuery.ChainBlockNo =>
        plain {
          Right(CborOut.build { w =>
            view.blockNo match
              case Some(n) => w.array(2).uint(1).uint(n)
              case None    => w.array(1).uint(0)
          })
        }
      case NtcQuery.ChainPoint        => plain(Right(CborOut.build(point(_, view.point))))
      case NtcQuery.DebugLedgerConfig => plain(env.ledgerConfig.map(_.at(version)))
      case NtcQuery.HardFork(HardForkQuery.GetCurrentEra) =>
        plain {
          Right(CborOut.build(_.uint(view.era.index)))
        }
      case NtcQuery.HardFork(HardForkQuery.GetInterpreter) =>
        plain {
          // `mkInterpreter (hardForkSummary cfg st)`: the eras the state has passed and the end its
          // tip tells of its own (`interpretQueryHardFork`, `HardFork/Combinator/Ledger/Query.hs:529`)
          val placement = Placement(geometry(env, view), env.byron, env.forks)
          val eras = EraHistory
            .answered(QueryTable.of(env.layout, version), view.read.summary(view.state)(placement))
          Right(CborOut.build(EraHistory.encode(_, eras)))
        }
      case NtcQuery.EraStart(index) =>
        plain {
          // the start of an era, from the same history as `GetInterpreter`:
          // `answerQueryAnytime` (`HardFork/Combinator/Ledger/Query.hs:503-514`, ouroboros-consensus
          // 2416493b; `:484-495` at 82ecba32): a past era's start, the current era's, and the next
          // era's where the current era's transition is known (`SituatedNext`, `mkUpperBound` of the
          // current era to the transition), which is where the summary's next era starts; nothing for
          // a later era. Written as `Serialise (Maybe Bound)`, `[]` or `[bound]`
          // (`encodeQueryAnytimeResult`, `:571-572`)
          val placement = Placement(geometry(env, view), env.byron, env.forks)
          val eras = EraHistory
            .answered(QueryTable.of(env.layout, version), view.read.summary(view.state)(placement))
          Right(CborOut.build { w =>
            eras.toVector.lift(index.index) match
              case Some(e) => EraHistory.bound(w.array(1), e.start)
              case None    => w.array(0)
          })
        }
      case NtcQuery.ByronUpdateInterfaceState =>
        plain {
          // Byron's update-interface state while the ledger is in Byron (`answerPureBlockQuery`,
          // `Ouroboros/Consensus/Byron/Ledger/Ledger.hs:243-246`, ouroboros-consensus 82ecba32), the
          // era mismatch in any later era, as the reference sends. A Byron state without its ledger
          // has no update state to answer with.
          if view.era != Era.Byron then Right(CborOut.build(mismatch(_, QueryEra.Byron, view.era)))
          else
            view.read
              .consensus(view.state)
              .byron
              .ledger
              .toRight(Unanswered.Unsupported)
              .flatMap(ledger => ByronUpdateInterface.encode(ledger.update))
              .map(r => CborOut.build(_.array(1).raw(r)))
        }

  /** Whether a query of `era` is answered there: each in Conway; in Dijkstra those of every era
    * ([[inEveryEra]]) and those that read its parameters, ratify state or vote delegatees
    * ([[ofDijkstraGovernance]]); in the other eras those of every era.
    */
  private def answeredIn[E <: EraTag](era: ShelleyBasedEra[E], q: BlockQuery[E, ?]): Boolean =
    era match
      case ShelleyBasedEra.SConway   => true
      case ShelleyBasedEra.SDijkstra => inEveryEra(q) || ofDijkstraGovernance(q)
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage =>
        inEveryEra(q)

  /** The queries of Conway's governance that read the parameters or the ratify state of a Dijkstra
    * state, which the reference answers there as in Conway (`GetRatifyState`, `GetFuturePParams`:
    * `answerPureBlockQuery` and `encodeShelleyResult`, `Shelley/Ledger/Query.hs:431-434, 961-962`,
    * ouroboros-consensus 2416493b). A Leios session can also read the DRep delegatees from
    * Dijkstra's accounts (`queryDRepDelegatees`, `Api/State/Query/Account.hs:46-51`, cardano-ledger
    * 2db03976).
    */
  private def ofDijkstraGovernance[E <: EraTag](q: BlockQuery[E, ?]): Boolean =
    BlockQuery.cborLayers(q) match
      case BlockQuery.Layered.Of(_, leaf) =>
        leaf match
          case BlockQuery.GetRatifyState() | BlockQuery.GetFuturePParams() |
              BlockQuery.GetFilteredVoteDelegatees(_) =>
            true
          case BlockQuery.GetLedgerTip() | BlockQuery.GetEpochNo() |
              BlockQuery.GetNonMyopicMemberRewards(_) | BlockQuery.GetCurrentPParams() |
              BlockQuery.GetProposedPParamsUpdates() | BlockQuery.GetStakeDistribution() |
              BlockQuery.GetUTxOByAddress(_) | BlockQuery.GetUTxOWhole() |
              BlockQuery.DebugEpochState() | BlockQuery.GetFilteredDelegationsAndRewardAccounts(_) |
              BlockQuery.GetGenesisConfig() | BlockQuery.DebugNewEpochState() |
              BlockQuery.DebugChainDepState() | BlockQuery.GetRewardProvenance() |
              BlockQuery.GetUTxOByTxIn(_) | BlockQuery.GetStakePools() |
              BlockQuery.GetStakePoolParams(_) | BlockQuery.GetRewardInfoPools() |
              BlockQuery.GetPoolState(_) | BlockQuery.GetStakeSnapshots(_) |
              BlockQuery.GetPoolDistr(_) | BlockQuery.GetStakeDelegDeposits(_) |
              BlockQuery.GetConstitution() | BlockQuery.GetGovState() | BlockQuery.GetDRepState(_) |
              BlockQuery.GetDRepStakeDistr(_) | BlockQuery.GetCommitteeMembersState(_, _, _) |
              BlockQuery.GetAccountState() | BlockQuery.GetSPOStakeDistr(_) |
              BlockQuery.GetProposals(_) | BlockQuery.GetLedgerPeerSnapshotLegacy() |
              BlockQuery.GetLedgerPeerSnapshot(_) | BlockQuery.QueryStakePoolDefaultVote(_) |
              BlockQuery.GetPoolDistr2(_) | BlockQuery.GetStakeDistribution2() |
              BlockQuery.GetMaxMajorProtocolVersion() | BlockQuery.GetDRepDelegations(_) |
              BlockQuery.GetStakePoolState(_, _) | BlockQuery.GetLeiosCommittee() |
              BlockQuery.GetCBOR(_) =>
            false

  /** The queries answered in every Shelley-based era (the others are Conway's): the ledger state as
    * the Haskell node writes it, the chain-dependent state, the UTxO, the reward provenance, the
    * queries that read nothing of the era's own, the ledger tip, the epoch, the proposed parameter
    * updates, the genesis configuration, the chain account state and the maximum major protocol
    * version, those of the governance state, the current parameters and the governance state, and
    * those of the certificate state, the delegations and reward accounts, the pools, their
    * parameters, state and stake snapshots and the delegation deposits, and the distributions, the
    * wallet's queries and the ledger peers: the pool distributions, the stake distributions, the
    * reward information of the pools, the non-myopic member rewards and the ledger peer snapshots.
    * The reference answers each of them in every Shelley-based era, with the same
    * `answerPureBlockQuery` (`Ouroboros/Consensus/Shelley/Ledger/Query.hs:406-535`,
    * ouroboros-consensus 82ecba32), at every node-to-client version.
    */
  private def inEveryEra[E <: EraTag](q: BlockQuery[E, ?]): Boolean =
    BlockQuery.cborLayers(q) match
      case BlockQuery.Layered.Of(_, leaf) =>
        leaf match
          case BlockQuery.DebugEpochState() | BlockQuery.DebugNewEpochState() |
              BlockQuery.DebugChainDepState() | BlockQuery.GetUTxOWhole() |
              BlockQuery.GetUTxOByAddress(_) | BlockQuery.GetUTxOByTxIn(_) |
              BlockQuery.GetRewardProvenance() | BlockQuery.GetLedgerTip() |
              BlockQuery.GetEpochNo() | BlockQuery.GetProposedPParamsUpdates() |
              BlockQuery.GetGenesisConfig() | BlockQuery.GetAccountState() |
              BlockQuery.GetMaxMajorProtocolVersion() | BlockQuery.GetCurrentPParams() |
              BlockQuery.GetGovState() | BlockQuery.GetFilteredDelegationsAndRewardAccounts(_) |
              BlockQuery.GetStakePools() | BlockQuery.GetStakePoolParams(_) |
              BlockQuery.GetPoolState(_) | BlockQuery.GetStakeSnapshots(_) |
              BlockQuery.GetStakeDelegDeposits(_) | BlockQuery.GetNonMyopicMemberRewards(_) |
              BlockQuery.GetRewardInfoPools() | BlockQuery.GetStakeDistribution() |
              BlockQuery.GetPoolDistr(_) | BlockQuery.GetPoolDistr2(_) |
              BlockQuery.GetStakeDistribution2() | BlockQuery.GetLedgerPeerSnapshotLegacy() |
              BlockQuery.GetLedgerPeerSnapshot(_) =>
            true
          // the Leios build's two, answered in every Shelley-based era there, neither under
          // `requireCG` (`Shelley/Ledger/Query.hs:467-470, 917-921`, ouroboros-consensus 2416493b)
          case BlockQuery.GetStakePoolState(_, _) | BlockQuery.GetLeiosCommittee() => true
          case BlockQuery.GetConstitution() | BlockQuery.GetDRepState(_) |
              BlockQuery.GetDRepStakeDistr(_) | BlockQuery.GetCommitteeMembersState(_, _, _) |
              BlockQuery.GetFilteredVoteDelegatees(_) | BlockQuery.GetSPOStakeDistr(_) |
              BlockQuery.GetProposals(_) | BlockQuery.GetRatifyState() |
              BlockQuery.GetFuturePParams() | BlockQuery.QueryStakePoolDefaultVote(_) |
              BlockQuery.GetDRepDelegations(_) | BlockQuery.GetCBOR(_) =>
            false

  private def mismatch(w: CborOut, queried: QueryEra, ledger: Era): CborOut =
    w.array(2)
      .array(2)
      .uint(queried.index)
      .text(queried.name)
      .array(2)
      .uint(ledger.index)
      .text(ledger.toString)

  /** `UTCTime` as the system start is serialised: `[year, day of year, picoseconds of the day]`. */
  private def systemStart(w: CborOut, at: Instant): CborOut =
    val utc = at.atZone(ZoneOffset.UTC)
    val seconds = utc.getHour * 3600L + utc.getMinute * 60L + utc.getSecond
    val picos = BigInt(seconds) * BigInt(10).pow(12) + BigInt(utc.getNano) * 1000
    w.array(3).uint(utc.getYear).uint(utc.getDayOfYear).uint(picos)

  private def point(w: CborOut, p: Point): CborOut = p match
    case Point.Origin            => w.array(0)
    case Point.Block(slot, hash) => w.array(2).uint(slot.value).bytes(hash)

  // ---- the ledger queries

  /** The version the answers of Conway's queries are written at: the lowest of the Conway era,
    * which is how the reference encodes them (`Versions.eraLow`): rationals under tag 30, sets
    * under tag 258. The pool distributions take their own era's (`throughConway`).
    */
  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)

  import HaskellStateCodecs.{
    anchor,
    constitution,
    govActionState,
    nodeCredential,
    nodeDRep,
    nodeDRepState,
    ratifyState
  }
  import xyz.kd5ujc.scarab.storage.haskell.state.NodeOrders.given

  // the codecs of the answers: the node's own types, written in the ledger's orders

  private val coin = Wire.word(64)
  private val poolId = Wire.hash(28)
  private val protocolParams = Params.conwayCodec

  /** The version Dijkstra's answers are written at, its lowest (`toEraCBOR @DijkstraEra`, 12). */
  private val dijkstraVersion: ProtVer = Versions.eraLow(ShelleyBasedEra.SDijkstra)

  /** The future parameters of Dijkstra's record that `GetFuturePParams` answers, as Conway's are
    * answered (`FuturePParams.nextParams`): the definite ones, or the potential ones if known.
    */
  private def dijkstraNextParams(f: EraFuturePParams[Dijkstra]): Option[PParams[Dijkstra]] =
    f match
      case EraFuturePParams.NoPParamsUpdate()         => None
      case EraFuturePParams.DefinitePParamsUpdate(p)  => Some(p)
      case EraFuturePParams.PotentialPParamsUpdate(p) => p

  /** The bytes of an answer, or why there are none: its value is outside what the Haskell type
    * holds.
    */
  extension [A](codec: Codec[A])
    private def answer(a: A): Either[Unanswered, Bytes] =
      codec.write(a).leftMap(_ => Unanswered.Unwritable)

  /** A pool's share of the stake: its ratio of the total, its stake and its VRF key hash. */
  private[ntc] final case class PoolShare(ratio: Rational, stake: BigInt, vrf: Bytes)

  /** A pool distribution as the answers write it: each pool's share, then the total active stake.
    */
  private[ntc] type PoolShares = (Map[Bytes, PoolShare], BigInt)
  private type Shares = PoolShares

  /** `PoolDistr` written at `ProtVer` (`toEraCBOR @era`, `State/PoolDistr.hs:70-77, 117-122`,
    * cardano-ledger f649f975): the ratio is a plain `Rational`, under tag 30 from version 9 only
    * (`encodeRatio`, `Binary/Encoding/Encoder.hs:301-306`), so untagged before Conway.
    */
  private def poolDistribution(using ProtVer): Codec[Shares] =
    Record.of[Shares](
      (Wire.sortedMapOf(poolId, Record.of[PoolShare]((Wire.ratio, coin, Wire.hash(32)))), coin)
    )

  private enum DistributionForm[P]:
    case Earlier extends DistributionForm[PoolShares]
    case Dijkstra extends DistributionForm[QueriedPoolDistr]

    def evaluate(
        fx: EraFacts[?],
        table: QueryTable,
        ids: Option[Set[Bytes]]
    ): Either[Unanswered, P] = this match
      case Earlier =>
        fx.pd.leftMap(Unanswered.Refused(_)).map(pd => shares(restrictPd(pd, ids)))
      case Dijkstra =>
        table match
          case QueryTable.Node11_1 | QueryTable.Node11_2 => Left(Unanswered.Unsupported)
          case QueryTable.Leios | QueryTable.Node12 =>
            fx.snapshots
              .leftMap(Unanswered.Refused(_))
              .map(s => QueriedPoolDistr.of(s.set, restrictPd(s.set.poolDistr, ids)))

    def write(p: P, table: QueryTable)(using ProtVer): Either[Unanswered, Bytes] = this match
      case Earlier => poolDistribution.answer(p)
      case Dijkstra =>
        table match
          case QueryTable.Leios  => leiosSetDistribution.answer(p.poolDistr)
          case QueryTable.Node12 => Node12QueryCodecs.setDistribution.answer(p)
          case QueryTable.Node11_1 | QueryTable.Node11_2 => Left(Unanswered.Unsupported)

  private def distributionForm[E <: EraTag](
      era: ShelleyBasedEra[E]
  ): DistributionForm[QueryPoolShares[E]] =
    era match
      case ShelleyBasedEra.SShelley  => DistributionForm.Earlier
      case ShelleyBasedEra.SAllegra  => DistributionForm.Earlier
      case ShelleyBasedEra.SMary     => DistributionForm.Earlier
      case ShelleyBasedEra.SAlonzo   => DistributionForm.Earlier
      case ShelleyBasedEra.SBabbage  => DistributionForm.Earlier
      case ShelleyBasedEra.SConway   => DistributionForm.Earlier
      case ShelleyBasedEra.SDijkstra => DistributionForm.Dijkstra

  /** A pool's legacy share (`GetPoolDistr`, `GetStakeDistribution`): ratio and VRF hash only. */
  private[ntc] final case class LegacyPoolShare(ratio: Rational, vrf: Bytes)

  /** A legacy pool distribution (`GetPoolDistr`, `GetStakeDistribution`), distinct from
    * [[PoolShares]] which also carries each pool's stake and the total active stake.
    */
  private[ntc] final case class LegacyPoolDistribution(pools: Map[Bytes, LegacyPoolShare])

  /** The retired `PoolDistr`: the map alone and each pool's ratio and VRF hash, with no stake or
    * total (`Query/Types.hs:32-72` at ouroboros-consensus
    * 82ecba329d7d054340bf707d44fe6e9ac27cec40), written at `ProtVer` as the current one is.
    */
  private def legacyPoolDistribution(using ProtVer): Codec[Map[Bytes, LegacyPoolShare]] =
    Wire.sortedMapOf(poolId, Record.of[LegacyPoolShare]((Wire.ratio, Wire.hash(32))))

  /** `fromLedgerPoolDistr` (`Query/Types.hs:69-73`, ouroboros-consensus 82ecba32): each pool's
    * ratio and VRF hash.
    */
  private def legacyDistribution(distribution: LegacyPoolDistribution)(using
      ProtVer
  ): Either[Unanswered, Bytes] =
    legacyPoolDistribution.answer(distribution.pools)

  private def toLegacy(shares: Shares): LegacyPoolDistribution =
    LegacyPoolDistribution(shares._1.map { case (id, share) =>
      id -> LegacyPoolShare(share.ratio, share.vrf)
    })

  /** The shares of a `PoolDistr` of the mirror, as it holds them. */
  private def shares(pd: mirror.PoolDistr): Shares =
    (
      pd.distribution.iterator.map { (id, p) =>
        id.bytes -> PoolShare(p.stake, p.totalPoolStake.toBigInt, p.vrf.bytes)
      }.toMap,
      pd.totalActiveStake.value.value
    )

  /** `querySetSnapshotStakePoolDistr` (`Api/State/Query.hs:743-751`, cardano-ledger f649f975) as
    * `GetPoolDistr2` and `GetPoolDistr` ask it, `maybe Set.empty id`
    * (`Shelley/Ledger/Query.hs:450-451, 511-512`, ouroboros-consensus 82ecba32): `nesPd`,
    * restricted to the pools named, every pool when none are, whether the set is absent or empty
    * (#933); the total stays the whole distribution's.
    */
  private def setSnapshotDistr(pd: mirror.PoolDistr, ids: Option[Set[Bytes]]): Shares =
    val (pools, total) = shares(pd)
    (restrict(pools, ids.getOrElse(Set.empty)), total)

  /** `poolsByTotalStakeFraction` (`Shelley/API/Wallet.hs:185-202`, cardano-ledger f649f975): the
    * pool distribution of the current stake (`calculatePoolDistr`), each pool's ratio scaled by the
    * active stake's share of the lovelace in circulation (`%?`: zero when none circulates); the
    * total stays the active stake.
    */
  private def byTotalStakeFraction(current: mirror.SnapShot, circulation: BigInt): Shares =
    shares(scaledByTotalStake(current, circulation))

  /** The pool distribution of `poolsByTotalStakeFraction`, in the mirror's terms: each pool's ratio
    * scaled, its stake, VRF key hash and voting key kept (`toTotalStakeFrac`,
    * `Shelley/API/Wallet.hs:198-202`, cardano-ledger 2db03976).
    */
  private def scaledByTotalStake(current: mirror.SnapShot, circulation: BigInt): mirror.PoolDistr =
    val pd = mirror.PoolDistr.of(current)
    val active = pd.totalActiveStake.value.value
    val scale = if circulation == 0 then Rational.zero else Rational(active, circulation)
    pd.copy(distribution = pd.distribution.transform((_, s) => s.copy(stake = s.stake * scale)))

  /** `querySetSnapshotStakePoolDistr` 's restriction (`Api/State/Query.hs:955-966`, cardano-ledger
    * 2db03976): the pools named, every pool when none are; the total stays the distribution's.
    */
  private def restrictPd(pd: mirror.PoolDistr, ids: Option[Set[Bytes]]): mirror.PoolDistr =
    ids
      .filter(_.nonEmpty)
      .fold(pd)(keep => pd.copy(distribution = pd.distribution.filter((id, _) => keep(id.bytes))))

  /** `poolsByTotalStakeFraction` of the current stake, as `GetStakeDistribution2` asks it. */
  private def currentStakeFraction(
      env: QueryEnv,
      f: EraFacts[?]
  ): Either[Unanswered, QueriedPoolDistr] =
    (f.currentStake, f.scalars).tupled.leftMap(Unanswered.Refused(_)).map { (current, scalars) =>
      QueriedPoolDistr.of(
        current,
        scaledByTotalStake(current, env.maxSupply - scalars.chainAccount.reserves.value)
      )
    }

  /** W49 tag 37 uses the era's encoder (consensus d6856cd1, Shelley/Ledger/Query.hs:950). A voting
    * key is a fourth field whenever present (ledger 7e72138b, State/PoolDistr.hs:86-98).
    */
  private[ntc] def leiosPoolDistr(using ProtVer): Codec[mirror.PoolDistr] =
    LeiosStateCodecs.poolDistr

  /** `QueryResultPoolDistr` at version 12 (`Api/State/Query.hs:873-943`, cardano-ledger cf400247),
    * what `GetPoolDistr2` answers in Dijkstra of the Leios build: each pool's ratio, stake, VRF key
    * hash and voting key, the key a `StrictMaybe` in every entry (four items, `[]` for none), the
    * verification key alone (`qripsBls`, `:877`, ledger#6226), and the total active stake. Its
    * source is the set snapshot's pool distribution (`nesStakePoolDistrG`,
    * `Shelley/LedgerState/Types.hs:692-693`; `calculatePoolDistr`, `State/SnapShots.hs:676-696`).
    */
  private[ntc] val leiosSetDistribution: Codec[mirror.PoolDistr] =
    given ProtVer = dijkstraVersion
    import LeiosStateCodecs.given
    Record.of[mirror.PoolDistr](
      (
        Wire.mapOf(
          summon[Codec[mirror.KeyHash[mirror.StakePool]]],
          Record.of[mirror.IndividualPoolStake](
            (
              Wire.ratio,
              summon[Codec[mirror.CompactCoin]],
              summon[Codec[mirror.VRFVerKeyHash]],
              Wire.strictMaybe(LeiosStateCodecs.blsVerificationKey)
            )
          )
        ),
        LeiosStateCodecs.nonZero[mirror.Coin]
      )
    )

  private def restrict[K, V](m: Map[K, V], keys: Set[K]): Map[K, V] =
    if keys.isEmpty then m else m.filter { case (k, _) => keys(k) }

  private def ledgerAnswer[S, E <: EraTag](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      era: ShelleyBasedEra[E],
      q: BlockQuery[E, ?],
      version: NtcVersion
  ): Either[Unanswered, Answered] =
    BlockQuery.cborLayers(q) match
      case BlockQuery.Layered.Of(depth, leaf) =>
        // GetCBOR intentionally assumes the build's latest result encoding, independent of the
        // connection (`encodeShelleyResult maxBound`, ouroboros-consensus ee9649b0
        // `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs:370-375`),
        // the 11.1 build's in a Leios session at 16 to 22 ([[NtcVersionTable.cborEncoding]])
        val encodingVersion =
          if depth == 0 then version
          else NtcVersionTable.of(env.referenceBuild).cborEncoding(version)
        // the form of a debug state follows the negotiated version, inside GetCBOR too: the build
        // that defines V16 to V22 writes its own layout there ([[DebugStateForm]])
        val form = DebugStateForm.of(env.layout, version)
        val table = QueryTable.of(env.layout, version)
        answerLeaf(env, view, utxo, era, leaf, encodingVersion, table, form)
          .map { answer =>
            // Build inside out, then emit outside in once: repeatedly copying the encoded inner
            // result would make a legal deeply nested query quadratic in time and allocation.
            val (_, headers) = (0 until depth).foldLeft((answer.size, List.empty[Bytes])) {
              case ((size, done), _) =>
                val header = CborOut.build(_.tag(24).head(2, size))
                (size + header.size, header :: done)
            }
            CborOut.build { w =>
              headers.foreach(w.raw)
              w.raw(answer)
            }
          }
          .map(Answered(_, DebugStateForm.rewritten(debugState(leaf), form, version)))

  /** The debug state query `q` is, if it is one. */
  private def debugState[E <: EraTag](q: BlockQuery[E, ?]): Option[DebugStateForm.Query] =
    q match
      case BlockQuery.DebugNewEpochState() => Some(DebugStateForm.Query.DebugNewEpochState)
      case BlockQuery.DebugEpochState()    => Some(DebugStateForm.Query.DebugEpochState)
      case _                               => None

  private def answerLeaf[S, E <: EraTag, A](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      era: ShelleyBasedEra[E],
      leaf: BlockQuery[E, A],
      version: NtcVersion,
      table: QueryTable,
      form: DebugStateForm
  ): Either[Unanswered, Bytes] =
    evaluateLeaf(env, view, utxo, era, leaf, version, table).flatMap(
      encodeResult(env, era, leaf, _, version, table, form)
    )

  private def evaluateLeaf[S, E <: EraTag, A](
      env: QueryEnv,
      view: QueryView[S],
      utxo: Map[TxIn, TxOut],
      era: ShelleyBasedEra[E],
      q: BlockQuery[E, A],
      version: NtcVersion,
      table: QueryTable
  ): Either[Unanswered, A] =
    import BlockQuery.*
    def eraFactsFor[X <: EraTag](target: ShelleyBasedEra[X]): Either[Unanswered, EraFacts[X]] =
      view.facts.leftMap(Unanswered.Refused(_)).flatMap {
        case None => Left(Unanswered.Unsupported)
        case Some(InEraFacts.Of(fEra, fx)) =>
          def narrow[A <: EraTag, B <: EraTag](
              fa: ShelleyBasedEra[A],
              fb: ShelleyBasedEra[B],
              r: EraFacts[A]
          ): Either[Unanswered, EraFacts[B]] =
            import ShelleyBasedEra.*
            fb match
              case SShelley =>
                fa match
                  case SShelley => Right(r)
                  case SAllegra | SMary | SAlonzo | SBabbage | SConway | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SAllegra =>
                fa match
                  case SAllegra => Right(r)
                  case SShelley | SMary | SAlonzo | SBabbage | SConway | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SMary =>
                fa match
                  case SMary => Right(r)
                  case SShelley | SAllegra | SAlonzo | SBabbage | SConway | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SAlonzo =>
                fa match
                  case SAlonzo => Right(r)
                  case SShelley | SAllegra | SMary | SBabbage | SConway | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SBabbage =>
                fa match
                  case SBabbage => Right(r)
                  case SShelley | SAllegra | SMary | SAlonzo | SConway | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SConway =>
                fa match
                  case SConway => Right(r)
                  case SShelley | SAllegra | SMary | SAlonzo | SBabbage | SDijkstra =>
                    Left(Unanswered.Unsupported)
              case SDijkstra =>
                fa match
                  case SDijkstra => Right(r)
                  case SShelley | SAllegra | SMary | SAlonzo | SBabbage | SConway =>
                    Left(Unanswered.Unsupported)
          narrow(fEra, target, fx)
      }
    def facts: Either[Unanswered, EraFacts[E]] = eraFactsFor(era)
    def conwayFacts: Either[Unanswered, ConwayFacts] =
      view.conway.leftMap(Unanswered.Refused(_)).flatMap {
        case Some(cf) => Right(cf)
        case None     => Left(Unanswered.Unsupported)
      }
    def dijkstraGov: Either[Unanswered, Read[EraConwayGovState[Dijkstra]]] =
      env.layout match
        case StateLayout.Node11_1 | StateLayout.Node11_2 => Left(Unanswered.Unsupported)
        case StateLayout.Leios | StateLayout.Node12 =>
          eraFactsFor(ShelleyBasedEra.SDijkstra).map(_.govState)
    def throughConway[B](
        f: (EraFacts[E], ProtVer) => Either[Unanswered, B]
    ): Either[Unanswered, B] =
      facts.flatMap { fx =>
        fx.l.era match
          case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
              ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
            f(fx, Versions.eraLow(fx.l.era))
          case ShelleyBasedEra.SDijkstra => Left(Unanswered.Unsupported)
      }
    q match
      case GetLedgerTip() => Right(view.point)
      case GetEpochNo()   => facts.map(_.epoch)
      case GetCurrentPParams() =>
        facts.flatMap(GovStateAnswers.evaluateCurrentPParams(_, env.layout))
      case GetProposedPParamsUpdates() =>
        Right(
          ProposedPPUpdates[E](
            Sorted.fromAscending[KeyHash[Genesis], PParamsUpdate[E]](Vector.empty)
          )
        )
      case GetGenesisConfig() => Right(env.shelleyGenesis)
      case DebugChainDepState() =>
        evaluateChainDepState(era, view.read.protocol(view.state).dep, env.referenceBuild)
      case GetRewardProvenance() => Right(RewardProvenance.default)
      case DebugEpochState()     => facts.flatMap(MirrorAnswers.evaluateEpochState)
      case DebugNewEpochState()  => facts.flatMap(MirrorAnswers.evaluateNewEpochState)
      case GetUTxOWhole()        => Right(utxo)
      case GetUTxOByAddress(addresses) =>
        Right(utxo.filter { case (_, o) => addresses(o.address.raw) })
      case GetUTxOByTxIn(inputs) =>
        Right(utxo.filter { case (i, _) => inputs(i) })
      case GetRewardInfoPools() => throughConway((fx, _) => RewardQueries.poolInfo(env, fx))
      case GetNonMyopicMemberRewards(credentials) =>
        throughConway((fx, _) => RewardQueries.queryMembers(env, fx, credentials))
      case GetFilteredDelegationsAndRewardAccounts(credentials) =>
        facts.flatMap(CertStateAnswers.evaluateDelegationsAndRewards(_, credentials, table))
      case GetStakePools() => facts.flatMap(CertStateAnswers.evaluateStakePools(_, table))
      case GetStakePoolParams(ids) =>
        facts.flatMap(CertStateAnswers.evaluateStakePoolParams(_, env.mirror.network, ids, table))
      case GetPoolState(ids) =>
        facts.flatMap(CertStateAnswers.evaluatePoolState(_, env.mirror.network, ids, table))
      case GetStakeSnapshots(ids) =>
        facts.flatMap(CertStateAnswers.evaluateStakeSnapshots(_, ids, table))
      case GetStakeDelegDeposits(credentials) =>
        facts.flatMap(CertStateAnswers.evaluateStakeDelegDeposits(_, credentials, table))
      case g @ GetConstitution() =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(_.gov.leftMap(Unanswered.Refused(_)).map(_.constitution))
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case GetGovState() => facts.flatMap(GovStateAnswers.evaluateGovState(_, env.layout))
      case g @ GetDRepState(credentials) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.drepStates.leftMap(Unanswered.Refused(_)).map(restrict(_, credentials))
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case g @ GetDRepStakeDistr(dreps) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.gov
                .leftMap(Unanswered.Refused(_))
                .map(g => restrict(g.drepPulsing.snapshot.drepDistr, dreps))
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case g @ GetCommitteeMembersState(cold, hot, statuses) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap { fx =>
              (fx.gov, fx.committeeState).tupled
                .leftMap(Unanswered.Refused(_))
                .map((gv, state) => committeeMembersState(fx.epoch, gv, state, cold, hot, statuses))
            }
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case g @ GetFilteredVoteDelegatees(credentials) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.accounts
                .leftMap(Unanswered.Refused(_))
                .map(all =>
                  restrict(all, credentials)
                    .flatMap((c, a) => a.drep.map(d => c -> EraViews.drep(d)))
                )
            )
          case ConwayEraGov.DijkstraGov =>
            table match
              case QueryTable.Node11_1 | QueryTable.Node11_2 => Left(Unanswered.Unsupported)
              case QueryTable.Leios | QueryTable.Node12 =>
                eraFactsFor(ShelleyBasedEra.SDijkstra).flatMap { fx =>
                  fx.cert.leftMap(Unanswered.Refused(_)).map { cert =>
                    cert.dState.accounts.states.iterator.flatMap { (key, account) =>
                      val cred = EraRead.credential(key)
                      account.drep
                        .filter(_ => credentials.isEmpty || credentials(cred))
                        .map(d => cred -> EraViews.drep(d))
                    }.toMap
                  }
                }
      case GetAccountState() =>
        facts.flatMap(
          _.scalars
            .leftMap(Unanswered.Refused(_))
            .map(s => (s.chainAccount.treasury.value, s.chainAccount.reserves.value))
        )
      case g @ GetSPOStakeDistr(ids) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.gov
                .leftMap(Unanswered.Refused(_))
                .map(gv => restrict(gv.drepPulsing.snapshot.poolDistr, ids))
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case g @ GetProposals(ids) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.gov
                .leftMap(Unanswered.Refused(_))
                .map { gv =>
                  val all = gv.drepPulsing.snapshot.proposals
                  if ids.isEmpty then all else all.filter(a => ids(a.id))
                }
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case g @ GetRatifyState() =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(_.gov.leftMap(Unanswered.Refused(_)).map(_.drepPulsing.ratify))
          case ConwayEraGov.DijkstraGov =>
            dijkstraGov.flatMap(
              _.leftMap(Unanswered.Refused(_)).map(gv =>
                EraDRepPulsingState.extractDRepPulsingState(gv.cgsDRepPulsingState)
              )
            )
      case g @ GetFuturePParams() =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(
              _.gov.leftMap(Unanswered.Refused(_)).map(_.futurePParams.nextParams)
            )
          case ConwayEraGov.DijkstraGov =>
            dijkstraGov.flatMap(
              _.leftMap(Unanswered.Refused(_)).map(gv => dijkstraNextParams(gv.cgsFuturePParams))
            )
      case g @ QueryStakePoolDefaultVote(pool) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(fx =>
              (fx.pools, fx.accounts).tupled
                .leftMap(Unanswered.Refused(_))
                .map((pools, accounts) => defaultVote(pools, accounts, pool))
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case GetPoolDistr(ids) =>
        throughConway((fx, _) =>
          fx.pd.leftMap(Unanswered.Refused(_)).map(pd => toLegacy(setSnapshotDistr(pd, ids)))
        )
      case GetStakeDistribution() =>
        throughConway((fx, _) => currentFraction(env, fx).map(toLegacy))
      case GetPoolDistr2(ids) =>
        facts.flatMap(distributionForm(era).evaluate(_, table, ids))
      case GetStakeDistribution2() =>
        (era, table) match
          case (ShelleyBasedEra.SDijkstra, QueryTable.Node11_1 | QueryTable.Node11_2) =>
            Left(Unanswered.Unsupported)
          case _ => facts.flatMap(currentStakeFraction(env, _))
      case GetLedgerPeerSnapshotLegacy() =>
        throughConway((fx, _) =>
          PeerSnapshotQueries.evaluateLegacy(env, fx, view.point, version.number >= 22)
        )
      case GetLedgerPeerSnapshot(kind) =>
        throughConway((fx, _) => PeerSnapshotQueries.evaluateSnapshot(env, fx, view.point, kind))
      case GetMaxMajorProtocolVersion() =>
        Right(QueryTable.of(env.layout, version) match
          case QueryTable.Leios | QueryTable.Node12 => BigInt(env.forks.maxMajorProtVer)
          case QueryTable.Node11_1 | QueryTable.Node11_2 =>
            BigInt(
              env.forks.maxMajorProtVer.min(
                xyz.kd5ujc.scarab.consensus.HardForkConfig.MaxMajorProtVer
              )
            ))
      case GetStakePoolState(pools, delegators) =>
        facts.flatMap(LeiosQueryAnswers.evaluateStakePoolState(_, pools, delegators))
      case GetLeiosCommittee() => facts.flatMap(LeiosQueryAnswers.evaluateLeiosCommittee)
      case g @ GetDRepDelegations(dreps) =>
        g.gov match
          case ConwayEraGov.ConwayGov =>
            conwayFacts.flatMap(fx =>
              (fx.cert, fx.accounts).tupled
                .leftMap(Unanswered.Refused(_))
                .map((c, all) => drepDelegations(c, all, dreps))
            )
          case ConwayEraGov.DijkstraGov => Left(Unanswered.Unsupported)
      case GetCBOR(_) => Left(Unanswered.Unsupported)

  private def encodeResult[E <: EraTag, A](
      env: QueryEnv,
      era: ShelleyBasedEra[E],
      q: BlockQuery[E, A],
      result: A,
      version: NtcVersion,
      table: QueryTable,
      form: DebugStateForm
  ): Either[Unanswered, Bytes] =
    import BlockQuery.*
    def throughConwayProtVer: Either[Unanswered, ProtVer] = era match
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
        Right(Versions.eraLow(era))
      case ShelleyBasedEra.SDijkstra => Left(Unanswered.Unsupported)
    q match
      case GetLedgerTip() => Right(CborOut.build(point(_, result)))
      case GetEpochNo()   => coin.answer(result)
      case GetCurrentPParams() =>
        GovStateAnswers.encodeCurrentPParams(era, result, env.layout, version)
      case GetProposedPParamsUpdates() =>
        if result.updates.isEmpty then Right(CborOut.build(_.map(0)))
        else Left(Unanswered.Unwritable)
      case GetGenesisConfig() =>
        GenesisConfig
          .encode(result, version)(using env.referenceBuild)
          .leftMap(Unanswered.UnwritableGenesisConfig(_))
      case DebugChainDepState() => encodeChainDepState(era, result, env.referenceBuild)
      case GetRewardProvenance() =>
        RewardProvenance.codec(using Versions.eraLow(era)).answer(result)
      case DebugEpochState() =>
        form match
          case DebugStateForm.Own(layout) => MirrorAnswers.encodeEpochState(era, result, layout)
          case DebugStateForm.Release11_1 =>
            MirrorAnswers.encodeEpochState(
              era,
              DebugStateForm.epochState11_1(era, result),
              form.written
            )
      case DebugNewEpochState() =>
        form match
          case DebugStateForm.Own(layout) => MirrorAnswers.encodeNewEpochState(era, result, layout)
          case DebugStateForm.Release11_1 =>
            MirrorAnswers.encodeNewEpochState(
              era,
              DebugStateForm.newEpochState11_1(era, result),
              form.written
            )
      case GetUTxOWhole() | GetUTxOByAddress(_) | GetUTxOByTxIn(_) =>
        UtxoCodecs.utxoIn(era).answer(result)
      case GetRewardInfoPools()          => Right(RewardQueries.encodePoolInfo(result))
      case GetNonMyopicMemberRewards(_)  => Right(RewardQueries.encodeMemberRewards(result))
      case GetLedgerPeerSnapshotLegacy() => Right(PeerSnapshotQueries.encodeLegacy(result))
      case GetLedgerPeerSnapshot(_)      => Right(PeerSnapshotQueries.encodeSnapshot(result))
      case GetStakePoolState(_, _) =>
        LeiosQueryAnswers.encodeStakePoolState(era, result, env.layout)
      case GetLeiosCommittee() =>
        LeiosQueryAnswers.encodeLeiosCommittee(era, result)
      case GetFilteredDelegationsAndRewardAccounts(_) =>
        CertStateAnswers.encodeDelegationsAndRewards(era, result)
      case GetStakePools() => CertStateAnswers.encodeStakePools(era, result)
      case GetStakePoolParams(_) =>
        CertStateAnswers.encodeStakePoolParams(era, result, env.layout)
      case GetPoolState(_) =>
        CertStateAnswers.encodePoolState(era, result, env.layout)
      case GetStakeSnapshots(_)     => CertStateAnswers.encodeStakeSnapshots(era, result)
      case GetStakeDelegDeposits(_) => CertStateAnswers.encodeStakeDelegDeposits(era, result)
      case GetConstitution()        => constitution.answer(result)
      case GetGovState()            => GovStateAnswers.encodeGovState(era, result, env.layout)
      case GetDRepState(_) =>
        Wire.sortedMapOf(nodeCredential, nodeDRepState).answer(result)
      case GetDRepStakeDistr(_)              => Wire.sortedMapOf(nodeDRep, coin).answer(result)
      case GetCommitteeMembersState(_, _, _) => committeeMembers.answer(result)
      case GetFilteredVoteDelegatees(_) =>
        Wire.sortedMapOf(nodeCredential, nodeDRep).answer(result)
      case GetAccountState()   => Record.of[(BigInt, BigInt)]((coin, coin)).answer(result)
      case GetSPOStakeDistr(_) => Wire.sortedMapOf(poolId, coin).answer(result)
      case GetProposals(_)     => Wire.seqOf(govActionState).answer(result)
      case g @ GetRatifyState() =>
        g.gov match
          case ConwayEraGov.ConwayGov => ratifyState.answer(result)
          case ConwayEraGov.DijkstraGov =>
            LeiosStateCodecs.dijkstraRatifyState(using dijkstraVersion).answer(result)
      case g @ GetFuturePParams() =>
        g.gov match
          case ConwayEraGov.ConwayGov => Wire.strictMaybe(protocolParams).answer(result)
          case ConwayEraGov.DijkstraGov =>
            Wire.strictMaybe(LeiosStateCodecs.dijkstraPParams).answer(result)
      case QueryStakePoolDefaultVote(_) => Codec.intRange(0, 2).answer(result)
      case GetPoolDistr(_) | GetStakeDistribution() =>
        throughConwayProtVer.flatMap(v => legacyDistribution(result)(using v))
      case GetPoolDistr2(_) =>
        distributionForm(era).write(result, table)(using Versions.eraLow(era))
      case GetStakeDistribution2() =>
        given ProtVer = Versions.eraLow(era)
        table match
          case QueryTable.Node11_1 | QueryTable.Node11_2 =>
            poolDistribution.answer(shares(result.poolDistr))
          case QueryTable.Leios  => leiosPoolDistr.answer(result.poolDistr)
          case QueryTable.Node12 => Node12QueryCodecs.poolDistr.answer(result)
      case GetMaxMajorProtocolVersion() => coin.answer(result)
      case GetDRepDelegations(_) =>
        Wire.sortedMapOf(nodeDRep, Wire.sortedSetOf(nodeCredential)).answer(result)
      case GetCBOR(_) => Right(result.bytes)

  private def evaluateChainDepState[E <: EraTag](
      era: ShelleyBasedEra[E],
      dep: ChainDepState,
      build: ReferenceBuild
  ): Either[Unanswered, ChainDepStateResult[E]] =
    era match
      case ShelleyBasedEra.SShelley =>
        dep match
          case ChainDepState.TPraos(t) => Right(t)
          case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SAllegra =>
        dep match
          case ChainDepState.TPraos(t) => Right(t)
          case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SMary =>
        dep match
          case ChainDepState.TPraos(t) => Right(t)
          case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SAlonzo =>
        dep match
          case ChainDepState.TPraos(t) => Right(t)
          case ChainDepState.PBft(_) | ChainDepState.Praos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SBabbage =>
        dep match
          case ChainDepState.Praos(p) => Right(p)
          case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SConway =>
        dep match
          case ChainDepState.Praos(p) => Right(p)
          case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos2(_) =>
            Left(Unanswered.Unsupported)
      case ShelleyBasedEra.SDijkstra =>
        build match
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            dep match
              case ChainDepState.Praos(p) => Right(DijkstraChainDepState.Praos(p))
              case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos2(_) =>
                Left(Unanswered.Unsupported)
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            dep match
              case ChainDepState.Praos2(p) => Right(DijkstraChainDepState.Praos2(p))
              case ChainDepState.PBft(_) | ChainDepState.TPraos(_) | ChainDepState.Praos(_) =>
                Left(Unanswered.Unsupported)

  /** The chain-dependent state of the protocol the chain runs, as the reference serialises its
    * `ChainDepState` (`DebugChainDepState`): TPraos's from Shelley to Alonzo, Praos's from Babbage,
    * Praos's in Dijkstra of release builds, and Praos2's in Dijkstra of the Leios build, each in
    * the form of the build ([[chainDepCodecs]]).
    */
  private def encodeChainDepState[E <: EraTag](
      era: ShelleyBasedEra[E],
      dep: ChainDepStateResult[E],
      build: ReferenceBuild
  ): Either[Unanswered, Bytes] =
    val codecs = chainDepCodecs(build)
    era match
      case ShelleyBasedEra.SShelley => codecs.tpraosState.answer(dep)
      case ShelleyBasedEra.SAllegra => codecs.tpraosState.answer(dep)
      case ShelleyBasedEra.SMary    => codecs.tpraosState.answer(dep)
      case ShelleyBasedEra.SAlonzo  => codecs.tpraosState.answer(dep)
      case ShelleyBasedEra.SBabbage => codecs.praosState.answer(dep)
      case ShelleyBasedEra.SConway  => codecs.praosState.answer(dep)
      case ShelleyBasedEra.SDijkstra =>
        build match
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            dep match
              case DijkstraChainDepState.Praos(p)  => codecs.praosState.answer(p)
              case DijkstraChainDepState.Praos2(_) => Left(Unanswered.Unsupported)
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            dep match
              case DijkstraChainDepState.Praos(_)  => Left(Unanswered.Unsupported)
              case DijkstraChainDepState.Praos2(p) => codecs.praos2State.answer(p)

  /** The codecs whose TPraos and Praos states `build` answers with. The release builds write a
    * version around each state and Praos's last slot by its constructor
    * (`Protocol/Praos.hs:310-321`, `Protocol/TPraos.hs:283-288`, ouroboros-consensus 82ecba32 and
    * 88ae3dbc). rc-2026w51 writes neither, in every era (`Protocol/PolyPraos.hs:385-415`,
    * `Protocol/TPraos.hs:318-324`, ee9649b0), and its `cardano-cli` reads no other form; nor does
    * 12.0.0 (`Protocol/PolyPraos.hs:385-415`, `Protocol/TPraos.hs:317-327`, ea09ca5b).
    */
  private def chainDepCodecs(build: ReferenceBuild): LedgerFileCodecs = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => HaskellStateCodecs
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => LeiosStateCodecs

  /** The default vote of a pool: DefaultNo (0), DefaultAbstain (1) or DefaultNoConfidence (2), by
    * the DRep the pool's reward account delegates to.
    */
  private def defaultVote(
      pools: Map[Bytes, mirror.StakePoolState],
      accounts: Map[Credential, mirror.ConwayAccountState],
      pool: Bytes
  ): Int =
    pools.get(pool).flatMap { p =>
      accounts.get(EraRead.credential(p.accountId)).flatMap(_.drep).map(EraViews.drep)
    } match
      case Some(DRep.AlwaysAbstain)      => 1
      case Some(DRep.AlwaysNoConfidence) => 2
      case _                             => 0

  /** `queryDRepDelegations`: for a non-empty set of registered DReps their reverse delegation sets;
    * otherwise (an empty set, or a set naming always-abstain or always-no-confidence) the accounts
    * grouped by the DRep they delegate to, restricted to the set when it is not empty.
    */
  private def drepDelegations(
      c: ConwayCertState,
      accounts: Map[Credential, mirror.ConwayAccountState],
      dreps: Set[DRep]
  ): Map[DRep, Set[Credential]] =
    // sorted, as the client's set is: a hash set of the credentials asked for would cost the square
    // of those that share one hash code
    val registered = SortedSet.from(dreps.iterator.collect { case DRep.Registered(cred) => cred })
    if dreps.nonEmpty && registered.sizeIs == dreps.size then
      c.vState.dreps.iterator.collect {
        case (cred, d) if registered(EraRead.credential(cred)) =>
          DRep.Registered(EraRead.credential(cred)) -> d.delegators.iterator
            .map(EraRead.credential)
            .toSet
      }.toMap
    else
      accounts.toVector
        .flatMap((cred, a) => a.drep.map(d => EraViews.drep(d) -> cred))
        .filter((d, _) => dreps.isEmpty || dreps(d))
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.toSet)
        .toMap

  /** `poolsByTotalStakeFraction` of the view's current stake and circulation (`getTotalStake`,
    * `Shelley/API/Wallet.hs:204-209`, cardano-ledger f649f975).
    */
  private def currentFraction(env: QueryEnv, f: EraFacts[?]): Either[Unanswered, Shares] =
    (f.currentStake, f.scalars).tupled.leftMap(Unanswered.Refused(_)).map { (current, scalars) =>
      byTotalStakeFraction(current, env.maxSupply - scalars.chainAccount.reserves.value)
    }

  // ---- the committee members' state

  /** Where a committee member stands (`MemberStatus`): the code is the constructor's index. */
  private[ntc] enum MemberStatus(val code: Int):
    case Active extends MemberStatus(0)
    case Expired extends MemberStatus(1)
    case Unrecognized extends MemberStatus(2)

  /** What the next epoch holds for a member (`NextEpochChange`). */
  private[ntc] enum NextChange:
    case ToBeEnacted, ToBeRemoved, NoChangeExpected, ToBeExpired
    case TermAdjusted(epoch: BigInt)

  private[ntc] final case class MemberRow(
      auth: Option[CommitteeAuth],
      status: MemberStatus,
      expiry: Option[BigInt],
      change: NextChange
  )

  /** `MemberAuthorization`: `[0, hot credential]`, `[1]` for none, `[2, anchor?]` for resigned. */
  private val memberAuth: Codec[Option[CommitteeAuth]] =
    Wire.writeOnly("a committee member's authorization") { (auth, w) =>
      auth match
        case Some(CommitteeAuth.Hot(h)) =>
          w.arrayHead(2)
          w.uint(0L)
          nodeCredential.encode(h, w)
        case Some(CommitteeAuth.Resigned(a)) =>
          w.arrayHead(2)
          w.uint(2L)
          Wire.strictMaybe(anchor).encode(a, w)
        case None =>
          w.arrayHead(1)
          w.uint(1L)
    }

  private val nextChange: Codec[NextChange] = Wire.writeOnly("a committee member's next change") {
    (change, w) =>
      def constructor(index: Long): Unit =
        w.arrayHead(1)
        w.uint(index)
      change match
        case NextChange.ToBeEnacted      => constructor(0)
        case NextChange.ToBeRemoved      => constructor(1)
        case NextChange.NoChangeExpected => constructor(2)
        case NextChange.ToBeExpired      => constructor(3)
        case NextChange.TermAdjusted(e) =>
          w.arrayHead(2)
          w.uint(4L)
          w.uint(e)
  }

  private val memberRow: Codec[MemberRow] = Wire.writeOnly("a committee member's state") {
    (row, w) =>
      w.arrayHead(4)
      memberAuth.encode(row.auth, w)
      w.uint(row.status.code.toLong)
      Wire.strictMaybe(coin).encode(row.expiry, w)
      nextChange.encode(row.change, w)
  }

  private[ntc] type CommitteeAnswer = (Map[Credential, MemberRow], Option[Rational], BigInt)

  private val committeeMembers: Codec[CommitteeAnswer] =
    Record.of[CommitteeAnswer](
      (Wire.sortedMapOf(nodeCredential, memberRow), Wire.strictMaybe(Wire.ratio), coin)
    )

  private def committeeMembersState(
      epoch: BigInt,
      gov: ConwayGovState,
      stateMembers: Map[Credential, CommitteeAuth],
      cold: Set[Credential],
      hot: Set[Credential],
      statuses: Set[Int]
  ): CommitteeAnswer =
    val members: Map[Credential, BigInt] =
      gov.committee.fold(Map.empty[Credential, BigInt])(_.members)
    val next: Map[Credential, BigInt] =
      gov.drepPulsing.ratify.enact.committee.fold(Map.empty[Credential, BigInt])(_.members)
    def filterCold(c: Set[Credential]) = if cold.isEmpty then c else c.intersect(cold)
    val relevantCold: Set[Credential] =
      if statuses.isEmpty || statuses.contains(MemberStatus.Unrecognized.code) then
        filterCold(members.keySet ++ stateMembers.keySet ++ next.keySet)
      else filterCold(members.keySet)
    val relevantHot: Set[Credential] =
      stateMembers.collect { case (c, CommitteeAuth.Hot(h)) if hot(h) => c }.toSet
    val relevant = if hot.isEmpty then relevantCold else relevantCold.intersect(relevantHot)
    def status(c: Credential): MemberStatus = members.get(c) match
      case None                 => MemberStatus.Unrecognized
      case Some(e) if epoch > e => MemberStatus.Expired
      case Some(_)              => MemberStatus.Active
    def change(c: Credential): NextChange =
      val cur = members.get(c)
      val nxt = next.get(c)
      val expiringCurrent = cur.contains(epoch)
      val expiringNext = nxt.contains(epoch)
      (cur, nxt) match
        case (None, Some(_))                               => NextChange.ToBeEnacted
        case (_, None)                                     => NextChange.ToBeRemoved
        case (Some(a), Some(b)) if a != b && !expiringNext => NextChange.TermAdjusted(b)
        case _ if expiringCurrent || expiringNext          => NextChange.ToBeExpired
        case _                                             => NextChange.NoChangeExpected
    val rows = relevant.toVector
      .filter(c => statuses.isEmpty || statuses.contains(status(c).code))
      .map(c => c -> MemberRow(stateMembers.get(c), status(c), members.get(c), change(c)))
    (rows.toMap, gov.committee.map(_.threshold), epoch)
