// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.codec.DomainError
import cats.Monad
import cats.syntax.all.*
import scala.annotation.tailrec
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Unique, Value}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  Constitution,
  Credential,
  DRep,
  DRepState,
  DecoderVersion,
  DetachedRecords,
  GovActionId,
  GovActionState,
  PoolParams,
  ProtocolParams,
  RatifyState,
  TxIn,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  Dijkstra,
  EpochState,
  EraTag,
  GovState,
  KeyHash,
  Mary,
  NewEpochState,
  PoolDistr,
  Shelley,
  ShelleyBasedEra,
  StakePool
}
import xyz.kd5ujc.scarab.protocol.{Era, LocalStateQuery, NtcVersion, StateLayout}

/** The two native `LedgerPeersKind` cases of a peer snapshot query. */
enum LedgerPeerKind:
  case All, Big

/** Whether `GetStakePoolState` reports each pool's delegators, its `Bool` argument
  * (`queryStakePoolState`, `Api/State/Query.hs:630-660`, cardano-ledger 9df9f98c).
  */
enum PoolDelegators:
  case Included, Omitted

/** Serialised CBOR bytes of a [[BlockQuery]] result produced by `GetCBOR`. */
opaque type SerialisedResult[A] = Bytes

object SerialisedResult:
  def apply[A](bytes: Bytes): SerialisedResult[A] = bytes
  extension [A](r: SerialisedResult[A]) def bytes: Bytes = r

/** Type-level evidence that an era uses Conway governance (`ConwayEraGov`,
  * `Shelley/Ledger/Query.hs` and `Shelley/Eras.hs:215`, ouroboros-consensus 82ecba32). Given only
  * for [[Conway]] and [[Dijkstra]], so pre-Conway governance queries cannot even be constructed.
  */
enum ConwayEraGov[E <: EraTag]:
  case ConwayGov extends ConwayEraGov[Conway]
  case DijkstraGov extends ConwayEraGov[Dijkstra]

  def era: ShelleyBasedEra[E] = this match
    case ConwayGov   => ShelleyBasedEra.SConway
    case DijkstraGov => ShelleyBasedEra.SDijkstra

object ConwayEraGov:
  given ConwayEraGov[Conway] = ConwayGov
  given ConwayEraGov[Dijkstra] = DijkstraGov

  def forEra[E <: EraTag](era: ShelleyBasedEra[E]): Option[ConwayEraGov[E]] = era match
    case ShelleyBasedEra.SConway   => Some(ConwayGov)
    case ShelleyBasedEra.SDijkstra => Some(DijkstraGov)
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage =>
      None

/** `GetRatifyState` result type indexed by governance-capable era. */
type RatifyStateResult[E <: EraTag] = E match
  case Conway   => RatifyState
  case Dijkstra => xyz.kd5ujc.scarab.ledger.era.RatifyState[Dijkstra]
  case _        => Nothing

/** `GetFuturePParams` result type indexed by governance-capable era. */
type FuturePParamsResult[E <: EraTag] = E match
  case Conway   => Option[ProtocolParams]
  case Dijkstra => Option[xyz.kd5ujc.scarab.ledger.era.PParams[Dijkstra]]
  case _        => Nothing

/** Dijkstra pool parameters can carry a Leios voting key. */
type QueryPoolParams[E <: EraTag] = E match
  case Dijkstra => xyz.kd5ujc.scarab.ledger.state.StakePoolParams
  case _        => PoolParams

/** The Dijkstra distribution also retains the pool voting keys. */
type QueryPoolShares[E <: EraTag] = E match
  case Dijkstra => xyz.kd5ujc.scarab.ledger.state.PoolDistr
  case _        => QueryAnswers.PoolShares

/** Chain-dependent state of Dijkstra in `DebugChainDepState`: `PraosState` on release builds and
  * `Praos2.State` on the Leios build.
  */
enum DijkstraChainDepState:
  case Praos(state: xyz.kd5ujc.scarab.consensus.state.PraosState)
  case Praos2(state: xyz.kd5ujc.scarab.consensus.Praos2.State)

/** `DebugChainDepState` result type indexed by era (`ChainDepState (BlockProtocol blk)`,
  * `Shelley/Ledger/Query.hs:210-213`, ouroboros-consensus 82ecba32).
  */
type ChainDepStateResult[E <: EraTag] = E match
  case Shelley | Allegra | Mary | Alonzo => xyz.kd5ujc.scarab.consensus.state.TPraosState
  case Babbage | Conway                  => xyz.kd5ujc.scarab.consensus.state.PraosState
  case Dijkstra                          => DijkstraChainDepState

/** Era-indexed ledger (Shelley-based era) query (`BlockQuery (ShelleyBlock proto era) fp result`,
  * `Ouroboros.Consensus.Shelley.Ledger.Query.hs:150-350`, ouroboros-consensus 82ecba32;
  * `GetStakePoolState` and `GetLeiosCommittee` are the Leios build's only in [[QueryTable.Leios]]).
  * `E` is invariant so GADT refinement narrows era-dependent `Result` types with no casts.
  */
enum BlockQuery[E <: EraTag, Result]:
  case GetLedgerTip[E0 <: EraTag]()
      extends BlockQuery[E0, xyz.kd5ujc.scarab.protocol.ChainSync.Point]
  case GetEpochNo[E0 <: EraTag]() extends BlockQuery[E0, BigInt]
  case GetNonMyopicMemberRewards[E0 <: EraTag](credentials: Vector[Either[BigInt, Credential]])
      extends BlockQuery[E0, RewardQueries.NonMyopicMemberRewardsResult]
  case GetCurrentPParams[E0 <: EraTag]()
      extends BlockQuery[E0, xyz.kd5ujc.scarab.ledger.era.PParams[E0]]
  case GetProposedPParamsUpdates[E0 <: EraTag]()
      extends BlockQuery[E0, xyz.kd5ujc.scarab.ledger.era.ProposedPPUpdates[E0]]
  case GetStakeDistribution[E0 <: EraTag]()
      extends BlockQuery[E0, QueryAnswers.LegacyPoolDistribution]
  case GetUTxOByAddress[E0 <: EraTag](addresses: Set[Bytes])
      extends BlockQuery[E0, Map[TxIn, TxOut]]
  case GetUTxOWhole[E0 <: EraTag]() extends BlockQuery[E0, Map[TxIn, TxOut]]
  case DebugEpochState[E0 <: EraTag]() extends BlockQuery[E0, EpochState[E0]]
  case GetCBOR[E0 <: EraTag, A](inner: BlockQuery[E0, A])
      extends BlockQuery[E0, SerialisedResult[A]]
  case GetFilteredDelegationsAndRewardAccounts[E0 <: EraTag](credentials: Set[Credential])
      extends BlockQuery[E0, CertStateAnswers.DelegationsAndRewards]
  case GetGenesisConfig[E0 <: EraTag]() extends BlockQuery[E0, io.circe.Json]
  case DebugNewEpochState[E0 <: EraTag]() extends BlockQuery[E0, NewEpochState[E0]]
  case DebugChainDepState[E0 <: EraTag]() extends BlockQuery[E0, ChainDepStateResult[E0]]
  case GetRewardProvenance[E0 <: EraTag]() extends BlockQuery[E0, RewardProvenance]
  case GetUTxOByTxIn[E0 <: EraTag](inputs: Set[TxIn]) extends BlockQuery[E0, Map[TxIn, TxOut]]
  case GetStakePools[E0 <: EraTag]() extends BlockQuery[E0, SortedSet[KeyHash[StakePool]]]
  case GetStakePoolParams[E0 <: EraTag](pools: Set[Bytes])
      extends BlockQuery[E0, Map[Bytes, QueryPoolParams[E0]]]
  case GetRewardInfoPools[E0 <: EraTag]() extends BlockQuery[E0, RewardQueries.PoolInfoResult]
  case GetPoolState[E0 <: EraTag](pools: Option[Set[Bytes]])
      extends BlockQuery[E0, CertStateAnswers.PoolStateAnswer[QueryPoolParams[E0]]]
  case GetStakeSnapshots[E0 <: EraTag](pools: Option[Set[Bytes]])
      extends BlockQuery[E0, CertStateAnswers.StakeSnapshotsAnswer]
  case GetPoolDistr[E0 <: EraTag](pools: Option[Set[Bytes]])
      extends BlockQuery[E0, QueryAnswers.LegacyPoolDistribution]
  case GetStakeDelegDeposits[E0 <: EraTag](credentials: Set[Credential])
      extends BlockQuery[E0, Map[Credential, BigInt]]
  case GetConstitution[E0 <: EraTag]()(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Constitution]
  case GetGovState[E0 <: EraTag]() extends BlockQuery[E0, GovState[E0]]
  case GetDRepState[E0 <: EraTag](credentials: Set[Credential])(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Map[Credential, DRepState]]
  case GetDRepStakeDistr[E0 <: EraTag](dreps: Set[DRep])(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Map[DRep, BigInt]]
  case GetCommitteeMembersState[E0 <: EraTag](
      cold: Set[Credential],
      hot: Set[Credential],
      statuses: Set[Int]
  )(using val gov: ConwayEraGov[E0]) extends BlockQuery[E0, QueryAnswers.CommitteeAnswer]
  case GetFilteredVoteDelegatees[E0 <: EraTag](credentials: Set[Credential])(using
      val gov: ConwayEraGov[E0]
  ) extends BlockQuery[E0, Map[Credential, DRep]]
  case GetAccountState[E0 <: EraTag]() extends BlockQuery[E0, (BigInt, BigInt)]
  case GetSPOStakeDistr[E0 <: EraTag](pools: Set[Bytes])(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Map[Bytes, BigInt]]
  case GetProposals[E0 <: EraTag](ids: Set[GovActionId])(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Vector[GovActionState]]
  case GetRatifyState[E0 <: EraTag]()(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, RatifyStateResult[E0]]
  case GetFuturePParams[E0 <: EraTag]()(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, FuturePParamsResult[E0]]
  case GetLedgerPeerSnapshotLegacy[E0 <: EraTag]()
      extends BlockQuery[E0, PeerSnapshotQueries.LegacyPeerSnapshot]
  case GetLedgerPeerSnapshot[E0 <: EraTag](kind: LedgerPeerKind)
      extends BlockQuery[E0, PeerSnapshotQueries.LedgerPeerSnapshot]
  case QueryStakePoolDefaultVote[E0 <: EraTag](pool: Bytes)(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Int]
  case GetPoolDistr2[E0 <: EraTag](pools: Option[Set[Bytes]])
      extends BlockQuery[E0, QueryPoolShares[E0]]
  case GetStakeDistribution2[E0 <: EraTag]() extends BlockQuery[E0, PoolDistr]
  case GetMaxMajorProtocolVersion[E0 <: EraTag]() extends BlockQuery[E0, BigInt]
  case GetDRepDelegations[E0 <: EraTag](dreps: Set[DRep])(using val gov: ConwayEraGov[E0])
      extends BlockQuery[E0, Map[DRep, Set[Credential]]]
  case GetStakePoolState[E0 <: EraTag](pools: Option[Set[Bytes]], delegators: PoolDelegators)
      extends BlockQuery[E0, SortedMap[KeyHash[StakePool], StakePoolStateResult]]
  case GetLeiosCommittee[E0 <: EraTag]() extends BlockQuery[E0, LeiosCommitteeResult]

object BlockQuery:
  /** A peeled `GetCBOR` wrapper stack: `depth` wrappers around a non-`GetCBOR` `leaf`. */
  enum Layered[E <: EraTag]:
    case Of[E <: EraTag, A](depth: Int, leaf: BlockQuery[E, A]) extends Layered[E]

  /** Peel the only recursive constructor without consuming the worker's call stack (`STK-1`). */
  def cborLayers[E <: EraTag](query: BlockQuery[E, ?]): Layered[E] =
    @tailrec
    def loop(current: BlockQuery[E, ?], depth: Int): Layered[E] = current match
      case GetCBOR(inner) => loop(inner, depth + 1)
      case leaf           => Layered.Of(depth, leaf)
    loop(query, 0)

/** The hard-fork-combinator specific queries. */
enum HardForkQuery:
  case GetInterpreter
  case GetCurrentEra

/** An era of the reference's `CardanoEras`, in its order: the index a query names an era by is the
  * case's ordinal (`type CardanoEras c = ByronBlock ': CardanoShelleyEras c`,
  * `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:245-257`,
  * ouroboros-consensus 82ecba32). Every node-to-client version this node speaks enables all eight
  * for queries, Dijkstra too, though the node has no Dijkstra ledger: a query of it is read and
  * answered with the era mismatch, as the reference answers it before that era (#720).
  */
enum QueryEra:
  case Byron, Shelley, Allegra, Mary, Alonzo, Babbage, Conway, Dijkstra

  def index: Int = ordinal

  /** `singleEraName`, the name an era mismatch gives the era: the ledger's `eraName`
    * (`Shelley/ShelleyHFC.hs:256`; `type EraName DijkstraEra = "Dijkstra"`,
    * `Cardano/Ledger/Internal/Definition/Era.hs:138`, cardano-ledger f649f975) and "Byron"
    * (`Byron/ByronHFC.hs:252`).
    */
  def name: String = toString

object QueryEra:
  def of(era: Era): QueryEra = era match
    case Era.Byron    => Byron
    case Era.Shelley  => Shelley
    case Era.Allegra  => Allegra
    case Era.Mary     => Mary
    case Era.Alonzo   => Alonzo
    case Era.Babbage  => Babbage
    case Era.Conway   => Conway
    case Era.Dijkstra => Dijkstra

  def ofShelley[E <: EraTag](era: ShelleyBasedEra[E]): QueryEra = era match
    case ShelleyBasedEra.SShelley  => Shelley
    case ShelleyBasedEra.SAllegra  => Allegra
    case ShelleyBasedEra.SMary     => Mary
    case ShelleyBasedEra.SAlonzo   => Alonzo
    case ShelleyBasedEra.SBabbage  => Babbage
    case ShelleyBasedEra.SConway   => Conway
    case ShelleyBasedEra.SDijkstra => Dijkstra

  def eraOf[E <: EraTag](era: ShelleyBasedEra[E]): Era = era match
    case ShelleyBasedEra.SShelley  => Era.Shelley
    case ShelleyBasedEra.SAllegra  => Era.Allegra
    case ShelleyBasedEra.SMary     => Era.Mary
    case ShelleyBasedEra.SAlonzo   => Era.Alonzo
    case ShelleyBasedEra.SBabbage  => Era.Babbage
    case ShelleyBasedEra.SConway   => Era.Conway
    case ShelleyBasedEra.SDijkstra => Era.Dijkstra

  /** The era of an index, as `nsFromIndex` finds it; none past the last. */
  def fromIndex(index: Int): Option[QueryEra] = values.lift(index)

/** A top-level node-to-client query: `Ouroboros.Consensus.Ledger.Query` (tags 0 to 4) with the
  * hard-fork-combinator block-query envelope (`QueryIfCurrent` 0, `QueryAnytime` 1, `QueryHardFork`
  * 2).
  */
enum NtcQuery:
  /** `QueryIfCurrent` of a Shelley-based era: the era witness binds `query` to its era. */
  case IfCurrent[E <: EraTag, Result](era: ShelleyBasedEra[E], query: BlockQuery[E, Result])

  /** `QueryIfCurrent` of Byron's one query, `GetUpdateInterfaceState`. */
  case ByronUpdateInterfaceState

  /** `QueryAnytime GetEraStart` for an era. */
  case EraStart(era: QueryEra)
  case HardFork(query: HardForkQuery)
  case SystemStart
  case ChainBlockNo
  case ChainPoint
  case DebugLedgerConfig

/** `QueryVersion` (`Ouroboros/Consensus/Ledger/Query/Version.hs:10-31`, ouroboros-consensus
  * 82ecba32): the top-level queries a node-to-client version reads. Versions 16 to 19 are
  * `QueryVersion2`, 20 to 23 `QueryVersion3`, which adds `DebugLedgerConfig`, and so is 24, the
  * Leios build's (ouroboros-consensus ee9649b0
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Query/Version.hs:21`).
  */
enum QueryVersion:
  case QueryVersion1, QueryVersion2, QueryVersion3

object QueryVersion:
  def of(version: NtcVersion): QueryVersion = version match
    case NtcVersion.V16 | NtcVersion.V17 | NtcVersion.V18 | NtcVersion.V19 => QueryVersion2
    case NtcVersion.V20 | NtcVersion.V21 | NtcVersion.V22 | NtcVersion.V23 | NtcVersion.V24 =>
      QueryVersion3

object NtcQuery:
  /** Whether `era` supports Conway-family governance queries, matching [[ConwayEraGov]]. */
  def supportsGovernance(era: QueryEra): Boolean =
    era match
      case QueryEra.Byron    => false
      case QueryEra.Shelley  => ConwayEraGov.forEra(ShelleyBasedEra.SShelley).isDefined
      case QueryEra.Allegra  => ConwayEraGov.forEra(ShelleyBasedEra.SAllegra).isDefined
      case QueryEra.Mary     => ConwayEraGov.forEra(ShelleyBasedEra.SMary).isDefined
      case QueryEra.Alonzo   => ConwayEraGov.forEra(ShelleyBasedEra.SAlonzo).isDefined
      case QueryEra.Babbage  => ConwayEraGov.forEra(ShelleyBasedEra.SBabbage).isDefined
      case QueryEra.Conway   => ConwayEraGov.forEra(ShelleyBasedEra.SConway).isDefined
      case QueryEra.Dijkstra => ConwayEraGov.forEra(ShelleyBasedEra.SDijkstra).isDefined

  /** The query version a top-level query needs (`requireVersion`,
    * `Ouroboros/Consensus/Ledger/Query.hs:483-501`, ouroboros-consensus 82ecba32): a block query
    * and `GetSystemStart` the first, `GetChainBlockNo` and `GetChainPoint` the second,
    * `DebugLedgerConfig` the third.
    */
  def requires(query: NtcQuery): QueryVersion = query match
    case NtcQuery.IfCurrent(_, _) | NtcQuery.ByronUpdateInterfaceState | NtcQuery.EraStart(_) |
        NtcQuery.HardFork(_) | NtcQuery.SystemStart =>
      QueryVersion.QueryVersion1
    case NtcQuery.ChainBlockNo | NtcQuery.ChainPoint => QueryVersion.QueryVersion2
    case NtcQuery.DebugLedgerConfig                  => QueryVersion.QueryVersion3

  /** Logging must not call the recursively derived `toString` before truncating it. */
  def describe(query: NtcQuery): String = query match
    case NtcQuery.IfCurrent(era, inner) =>
      BlockQuery.cborLayers(inner) match
        case BlockQuery.Layered.Of(depth, leaf) =>
          val leafShown = leaf.toString.stripSuffix("()")
          val shown = if depth == 0 then leafShown else s"GetCBOR[$depth]($leafShown)"
          s"IfCurrent(${QueryEra.ofShelley(era).index},$shown)".take(120)
    case other => other.toString.take(120)

  enum Error extends DomainError:
    case MalformedCbor(cause: Cbor.Error)
    case ExpectedArray(field: String)
    case ExpectedUnsigned(field: String)
    case ExpectedBytes(field: String)
    // `field` is a `String` like the cases around it. Typing the field names, rather than keying
    // errors by a description, is owed across this enum under #575 (#82 and #189, cited before, are
    // both closed).
    case IndefiniteBytes(field: String)
    case InvalidHash(field: String)
    case InvalidCredential
    case InvalidDRep
    case InvalidTxIn(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)
    case InvalidAddress(cause: xyz.kd5ujc.scarab.ledger.LedgerDecodeError)
    case InvalidNonMyopicCredential
    case ExpectedCoin
    case Empty(field: String)
    case Arity(field: String, expected: Int, actual: Int)

    /** A `RecD` record written as a non-empty indefinite list, which the reference refuses below
      * decoder version 12.
      */
    case IndefiniteRecord(field: String)
    case Word16Range(field: String)
    case InvalidTxId

    /** A list the reference reads with a definite length only, written indefinite (#709). */
    case IndefiniteList(field: String)

    /** A set read with `fromCBOR` without its tag 258. */
    case ExpectedSetTag(field: String)

    /** A set read with `fromCBOR` whose elements are not in strictly ascending order. */
    case NotAscending(field: String)

    /** A set read with the ledger's decoder that holds two elements alike. */
    case Duplicate(field: String)
    case MemberStatusRange

    /** A set read with the ledger's decoder below version 9 under tag 258, which it does not take.
      */
    case UnexpectedSetTag(field: String)

    /** A query that `requireCG` guards, of an era before Conway. */
    case ConwayOnly(tag: Int)
    case UnknownTag(field: String, tag: Int)
    case Constructor(field: String, tag: Int, arity: Int)

    /** An era index past the last era of `CardanoEras`, which `nsFromIndex` does not find. */
    case UnknownEra(index: Int)

    /** An unsigned integer the reference reads with `decodeWord8`, past 255. */
    case Word8Range(field: String)

    /** A top-level query that the negotiated version's query version does not read. */
    case RequiresQueryVersion(query: NtcQuery, required: QueryVersion)

    /** A `Bool` read with `fromCBOR`: neither `true` nor `false`. */
    case ExpectedBool(field: String)

    /** `GetLedgerPeerSnapshot` without its peer kind, `[34]`, which the Leios build no longer reads
      * (`Shelley/Ledger/Query.hs:903-905`, ouroboros-consensus 2416493b).
      */
    case PeerKindRequired

    def message: String = this match
      case MalformedCbor(detail)          => s"invalid query CBOR: $detail"
      case ExpectedArray(field)           => s"$field: expected array"
      case ExpectedUnsigned(field)        => s"$field: expected small unsigned integer"
      case ExpectedBytes(field)           => s"$field: expected byte string"
      case IndefiniteBytes(field)         => s"$field: expected a definite-length byte string"
      case InvalidHash(field)             => s"$field: expected 28 bytes"
      case InvalidCredential              => "credential: bad kind or hash"
      case InvalidDRep                    => "drep: bad kind or arity"
      case InvalidTxIn(detail)            => s"input: ${detail.show}"
      case InvalidAddress(detail)         => s"address: ${detail.show}"
      case InvalidNonMyopicCredential     => "non-myopic credential: expected [tag, value]"
      case ExpectedCoin                   => "non-myopic coin: expected unsigned integer"
      case Empty(field)                   => s"$field: empty"
      case Arity(field, expected, actual) => s"$field: expected $expected elements, got $actual"
      case IndefiniteRecord(field) =>
        s"$field: expected a definite list, or an empty indefinite list before its fields"
      case Word16Range(field)      => s"$field: expected an unsigned integer of 16 bits"
      case InvalidTxId             => "gov action tx id: expected 32 bytes"
      case IndefiniteList(field)   => s"$field: expected a definite list"
      case ExpectedSetTag(field)   => s"$field: expected a set under tag 258"
      case NotAscending(field)     => s"$field: expected elements in strictly ascending order"
      case Duplicate(field)        => s"$field: an element twice"
      case MemberStatusRange       => "member status: expected 0, 1 or 2"
      case UnexpectedSetTag(field) => s"$field: a set under tag 258 before version 9"
      case ConwayOnly(tag)         => s"ledger query $tag: not supported before Conway"
      case UnknownTag(field, tag)  => s"$field: unknown tag $tag"
      case Constructor(field, tag, arity) => s"$field: unknown tag $tag or arity $arity"
      case UnknownEra(index)              => s"era index: invalid index $index"
      case Word8Range(field)              => s"$field: expected an unsigned integer of 8 bits"
      case RequiresQueryVersion(query, required) =>
        s"Query: ${describe(query)} requires at least $required"
      case ExpectedBool(field) => s"$field: expected a boolean"
      case PeerKindRequired =>
        "GetLedgerPeerSnapshot takes a peer kind: send [34, 0] for all peers or [34, 1] for big peers"

  private type R[A] = Either[Error, A]

  /** A query is read with no budget but its size: the reference reads LocalStateQuery with no byte
    * or item limit (`LocalStateQueryEngine`), and the wire bounds only its nesting, as recorded in
    * docs/decisions.md (#474, #749).
    */
  private val limits = Cbor.Limits.Unbounded

  /** How a query of an era reads its arguments: at the era's lowest protocol version, as the
    * reference reads them (`fromEraCBOR @era`, `Era.hs:236-243`, cardano-ledger f649f975): its byte
    * strings (every era from Shelley to Conway is below version 12 and reads a definite string;
    * evidence #437), its addresses as the era reads an output's ([[Address.Mode.of]]), its sets by
    * the version's rules ([[set]]); and whether the era has Conway's governance, without which a
    * query that `requireCG` guards is refused (`Shelley/Ledger/Query.hs:936-942`,
    * ouroboros-consensus 82ecba32; #724).
    *
    * Dijkstra, which the node has no ledger of, reads at its own lowest version, 12
    * ([[DecoderVersion.Dijkstra]]): a chunked byte string, and a `GovActionId` as a record of its
    * own (`decodeGovActionId`, `Conway/Governance/Procedures.hs:182-190`); a credential and a DRep
    * as below 12, where `Summands` is `decodeRecordSum` too (`Decoding/Coders.hs:514`,
    * `Credential.hs:327-344`, `DRep.hs:90-110`); an address as Conway's (`fromCborBothAddr` takes
    * the version-9 branch, `Address.hs:459-467`); with Conway's governance (`getConwayEraGovDict _ =
    * Just ConwayEraGovDict`, `Shelley/Eras.hs:215`, ouroboros-consensus 82ecba32; #720).
    */
  private[ntc] final case class Reading(
      version: DecoderVersion,
      addresses: Address.Mode,
      governance: Boolean,
      strings: ByteStrings
  )

  private[ntc] object Reading:
    def of[E <: EraTag](using era: ShelleyBasedEra[E], table: QueryTable): Reading =
      val targetEra = QueryEra.eraOf(era)
      val version = DecoderVersion.of(targetEra)
      Reading(
        version,
        Address.Mode.of(targetEra),
        ConwayEraGov.forEra(era).isDefined,
        ByteStrings.forBuild(version, table.build)
      )

  /** A query as the 11.1 build's decoder reads it, whatever the version ([[QueryTable.Node11_1]]).
    */
  def decode(raw: Bytes): R[NtcQuery] = read(raw)(using QueryTable.Node11_1)

  private def read(raw: Bytes)(using QueryTable): R[NtcQuery] =
    DetachedRecords.read(raw, limits, shape)(Error.MalformedCbor(_))(top)

  /** Where a query of `MsgQuery` ends, as the reference's decoder of queries reads it from the
    * stream: one holding a detached record spans the record's fields after it, and one whose
    * record's fields have not all arrived is short ([[DetachedRecords.prefix]]); one the walk
    * refuses is refused, as the reference's stream decoder fails on it whatever follows. A query
    * without an empty indefinite list `9f ff` is one item of a tree, as before (#700).
    */
  val reader: LocalStateQuery.QueryReader = readerFor(QueryTable.Node11_1)

  /** [[reader]] of a session that reads `table`'s queries. */
  def readerFor(table: QueryTable): LocalStateQuery.QueryReader = new LocalStateQuery.QueryReader:
    type Reading = QueryReading
    val unread: Reading =
      QueryReading(DetachedRecords.Scan.Unseen(0), None, NtcQueryPrefix.Reading.Unread)

    def span(reading: Reading, input: Bytes): (Reading, LocalStateQuery.QuerySpan) =
      DetachedRecords.mayHold(input, reading.scan) match
        case scan @ DetachedRecords.Scan.Unseen(_) =>
          (reading.copy(scan = scan), LocalStateQuery.QuerySpan.Item)
        case scan @ DetachedRecords.Scan.Seen =>
          val (walk, span) = DetachedRecords.prefix(input, shape, reading.walk) match
            case (walk, DetachedRecords.Prefix.Item(end, records)) if !records.isEmpty =>
              (walk, LocalStateQuery.QuerySpan.Prefix(end))
            case (walk, DetachedRecords.Prefix.Short)   => (walk, LocalStateQuery.QuerySpan.Short)
            case (walk, DetachedRecords.Prefix.Refused) => (walk, LocalStateQuery.QuerySpan.Refused)
            case (walk, DetachedRecords.Prefix.Item(_, _)) => (walk, LocalStateQuery.QuerySpan.Item)
          (reading.copy(scan = scan, walk = walk), span)

    /** A query not all of which has arrived, as the reference's decoder of queries reads it from
      * the stream ([[NtcQueryPrefix]]).
      */
    def prefix(reading: Reading, input: Bytes): (Reading, LocalStateQuery.QueryPrefix) =
      val (judge, verdict) = NtcQueryPrefix.prefix(reading.judge, input)(using table)
      (reading.copy(judge = judge), verdict)

  /** How far [[reader]] had read a query not all of which has arrived: its search for an empty
    * indefinite list, its walk of the query once the query may hold a detached record, and its
    * judge of the query's envelopes. A longer prefix of the query is read on from it, so that each
    * of its heads is read once, as the reference's decoder of queries reads the query from the
    * stream.
    */
  final case class QueryReading(
      scan: DetachedRecords.Scan,
      walk: Option[DetachedRecords.Walking],
      judge: NtcQueryPrefix.Reading
  )

  /** The query as the reference's decoders read it, as far as it holds a `RecD` record
    * ([[DetachedRecords]]): the set of `GovActionId` of `GetProposals` (`(2, 31)`,
    * `Shelley/Ledger/Query.hs:981`, ouroboros-consensus 82ecba32), in the hard-fork combinator's
    * `QueryIfCurrent` of an era below decoder version 12, where a record written as an empty
    * indefinite list has its fields after it (#700), and in any `GetCBOR` (`(2, 9)`). The era index
    * says which: Byron's query is a bare tag (`decodeByronQuery`) and Dijkstra's reads at version
    * 12 ([[Reading.dijkstra]]), so neither holds such a record (#720). No other argument of a query
    * is a `RecD` record: a `TxIn` is `decodeRecordNamed` over its fields (`TxIn.hs:103-108`), a
    * credential and a DRep `Summands` (`Credential.hs:327-334`, `DRep.hs:90-99`), cardano-ledger
    * f649f975.
    */
  private[ntc] val shape: DetachedRecords.Shape =
    import DetachedRecords.Shape.*
    lazy val ledger: DetachedRecords.Shape = Sum {
      case 9  => List(ledger)
      case 31 => List(ListOf(DetachedRecords.Shapes.actionId))
      case _  => Nil
    }
    val below12 = Sum {
      case era if era >= QueryEra.Shelley.index && era <= QueryEra.Conway.index => List(ledger)
      case _                                                                    => Nil
    }
    val inEra = Sum {
      case 0 => List(below12)
      case _ => Nil
    }
    Sum {
      case 0 => List(inEra)
      case _ => Nil
    }

  /** A query as a session reads it at its negotiated node-to-client version. A block query is read
    * alike at every version, as the reference reads it (`decodeNodeToClient _ _ =
    * decodeShelleyQuery`, `Shelley/Node/Serialisation.hs:372`, ouroboros-consensus 82ecba32): the
    * reference's table of the versions that support each query (`blockQueryIsSupportedOnVersion`,
    * `Shelley/Ledger/Query.hs:541-593`) binds its client encoder only (`Serialisation.hs:367-371`),
    * and its server answers what it decodes (#924). A top-level query is refused below the query
    * version it needs ([[requires]]; `queryDecodeNodeToClient`, `Ledger/Query.hs:470-501`): of the
    * versions this node speaks, only `DebugLedgerConfig` below 20. The version is taken here, the
    * one entry of a session, so that a reading that depends on it goes here too (#1002).
    */
  def decode(raw: Bytes, layout: StateLayout, version: NtcVersion): R[NtcQuery] =
    decode(raw, QueryTable.of(layout, version), version)

  /** [[decode]] of a session that reads `table`'s ledger queries at `version`. */
  def decode(raw: Bytes, table: QueryTable, version: NtcVersion): R[NtcQuery] =
    read(raw)(using table).flatMap(query =>
      Either.cond(
        requires(query).ordinal <= QueryVersion.of(version).ordinal,
        query,
        Error.RequiresQueryVersion(query, requires(query))
      )
    )

  private def arr(n: Node, what: String): R[Vector[Node]] = n.value match
    case Value.Arr(xs) => Right(xs)
    case _             => Left(Error.ExpectedArray(what))

  private def uint(n: Node, what: String): R[Int] = n.value match
    case Value.UInt(v) if v.isValidInt => Right(v.toInt)
    case _                             => Left(Error.ExpectedUnsigned(what))

  private def bytes(n: Node, what: String)(using strings: ByteStrings): R[Bytes] = n.value match
    case Value.ByteString(b) =>
      // The reference joins a chunked string's chunks from decoder version 12 (`decodeBytes`), so the
      // form is refused only where the era's policy is definite. `ByteStrings.reads` is the one place
      // that answers this, shared with `CborRead.bytes`.
      Either.cond(strings.reads(n), b, Error.IndefiniteBytes(what))
    case _ => Left(Error.ExpectedBytes(what))

  /** A list the reference reads with `decodeListLen`, `enforceSize` or `decodeListLenOf`: a
    * definite list only (cborg's `decodeListLen` takes a definite length; #709). The envelopes of a
    * query are read so (`queryDecodeNodeToClient`, `Ouroboros/Consensus/Ledger/Query.hs:483`; the
    * hard-fork combinator's block query, `decodeNS` and its anytime and hard-fork queries,
    * `HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:410-478`, `Common.hs:420-423`,
    * `HardFork/Combinator/Ledger/Query.hs:545-551`; `decodeShelleyQuery`,
    * `Shelley/Ledger/Query.hs:921`; ouroboros-consensus 82ecba32), as are a plain `Maybe` and
    * `Either` of cardano-binary.
    */
  private def definite(n: Node, what: String): R[Vector[Node]] =
    arr(n, what).filterOrElse(_ => !n.isIndefinite, Error.IndefiniteList(what))

  /** A set an argument reads with the ledger's decoder at the era's lowest protocol version
    * (`LC.fromEraCBOR @era`, `decodeSet`,
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:952-976,1043-1077`,
    * cardano-ledger f649f975): a list, definite or indefinite; from version 9, optionally under tag
    * 258 and without two elements alike (`decodeSetEnforceNoDuplicates`); below it, untagged, two
    * elements alike being one (`Set.fromList` over `decodeCollection`).
    */
  private def set[A: Ordering](n: Node, what: String)(each: Node => R[A])(using
      read: Reading
  ): R[SortedSet[A]] =
    val conway = read.version.atLeast(9)
    val items = n.value match
      case Value.Tag(t, inner) if t == 258 =>
        if conway then arr(inner, what) else Left(Error.UnexpectedSetTag(what))
      case _ => arr(n, what)
    // a sorted set, as the reference's `Set`: its cost is the sort, whatever the elements' hashes
    items
      .flatMap(_.traverse(each))
      .flatMap(xs =>
        Either.cond(!conway || !Unique.repeats(xs), SortedSet.from(xs), Error.Duplicate(what))
      )

  /** A set an argument reads with `fromCBOR` of cardano-binary (`decodeSetSkel`,
    * `cardano-binary/src/Cardano/Binary/FromCBOR.hs:550-576`, cardano-base 1.9.1.0): tag 258 around
    * a definite list whose elements are in strictly ascending order, as the type's `Ord` orders
    * them. Its elements read a definite byte string in every era: a hash's `fromCBOR` is cborg's
    * `decodeBytes`, and a credential's reads at `shelleyProtVer` (`toPlainDecoder Nothing
    * shelleyProtVer decCBOR`, `Cardano/Ledger/Credential.hs:349-350`, cardano-ledger f649f975), so
    * a Dijkstra query reads them as Conway's does (#720).
    */
  private def plainSet[A](n: Node, what: String)(each: ByteStrings ?=> Node => R[A])(using
      order: Ordering[A]
  ): R[Vector[A]] = n.value match
    case Value.Tag(t, inner) if t == 258 =>
      definite(inner, what)
        .flatMap(_.traverse(each(using ByteStrings.Definite)))
        .flatMap(xs =>
          Either.cond(xs.lazyZip(xs.drop(1)).forall(order.lt), xs, Error.NotAscending(what))
        )
    case _ => Left(Error.ExpectedSetTag(what))

  // The `Ord` of a key hash, of a `Hash`, is its bytes', unsigned and lexicographic: `Bytes`'s own.
  // The `Ord` of a credential is the derived one, a script before a key: `Credential`'s given.

  /** The `Ord` of `Either Coin (Credential Staking)`: every `Left` before every `Right`. */
  private given Ordering[Either[BigInt, Credential]] = (a, b) =>
    (a, b) match
      case (Left(x), Left(y))   => x.compare(y)
      case (Left(_), Right(_))  => -1
      case (Right(_), Left(_))  => 1
      case (Right(x), Right(y)) => summon[Ordering[Credential]].compare(x, y)

  private def credential(n: Node)(using ByteStrings): R[Credential] =
    arr(n, "credential").flatMap {
      case Vector(t, h) =>
        (uint(t, "credential kind"), bytes(h, "credential hash")).tupled.flatMap {
          case (0, hash) if hash.size == 28 => Right(Credential.Key(hash))
          case (1, hash) if hash.size == 28 => Right(Credential.Script(hash))
          case _                            => Left(Error.InvalidCredential)
        }
      case xs => Left(Error.Arity("credential", 2, xs.size))
    }

  /** An address, read as the era reads an output's (`decCBOR` of `Addr`), kept as the address it
    * reads, which the UTxO's addresses are compared with.
    */
  private def address(n: Node)(using ByteStrings, Address.Mode): R[Bytes] =
    bytes(n, "address").flatMap(b =>
      Address.decode(b, summon[Address.Mode]).bimap(Error.InvalidAddress(_), _.raw)
    )

  private def keyHash(n: Node)(using ByteStrings): R[Bytes] =
    bytes(n, "key hash").filterOrElse(_.size == 28, Error.InvalidHash("key hash"))

  // Query arguments read a definite byte string, as the reference's query decoders do: consensus
  // decodes them with `fromEraCBOR @era` (the `(2, 15)` GetUTxOByTxIn case,
  // `Ouroboros/Consensus/Shelley/Ledger/Query.hs:960` at ouroboros-consensus 82ecba32), which is
  // `eraDecoder @era decCBOR` at the era's *lowest* protocol version (`Era.hs:236-243`, cardano-ledger
  // f649f975) — 2..9 for Shelley to Conway, below the version 12 where `decodeBytes` starts taking a
  // chunked string, and 12 for Dijkstra, which takes it ([[Reading.dijkstra]]). Evidence: #437, #720.
  private def txIn(n: Node)(using strings: ByteStrings): R[TxIn] =
    TxIn.decode(n)(using strings).leftMap(Error.InvalidTxIn(_))

  private def drep(n: Node)(using ByteStrings): R[DRep] =
    arr(n, "drep").flatMap { xs =>
      xs.headOption.toRight(Error.Empty("drep")).flatMap(uint(_, "drep kind")).flatMap {
        case 0 if xs.sizeIs == 2 => keyHash(xs(1)).map(h => DRep.Registered(Credential.Key(h)))
        case 1 if xs.sizeIs == 2 => keyHash(xs(1)).map(h => DRep.Registered(Credential.Script(h)))
        case 2 if xs.sizeIs == 1 => Right(DRep.AlwaysAbstain)
        case 3 if xs.sizeIs == 1 => Right(DRep.AlwaysNoConfidence)
        case _                   => Left(Error.InvalidDRep)
      }
    }

  /** `GovActionId`, the `RecD` record of a transaction id and a `Word16` index
    * (`Conway/Governance/Procedures.hs:162,182-190`, cardano-ledger f649f975): a definite list of
    * the two, or the two after an empty indefinite list ([[Node.isDetached]]); a non-empty
    * indefinite list fails the reference's check for its break before its first field (`decodeCount
    * (RecD cn) n`, `Decoding/Coders.hs:482`; `decodeListLikeT`, `Decoding/Decoder.hs:690-708`).
    * From version 12 it is `decodeRecordNamed` over the two fields (`decodeGovActionId`,
    * `Procedures.hs:184-190`): a definite or an indefinite list of the two, and no detached record,
    * which the walk of a Dijkstra query does not make ([[shape]]; #720).
    */
  private def govActionId(n: Node)(using read: Reading)(using ByteStrings): R[GovActionId] =
    val what = "gov action id"
    arr(n, what).flatMap {
      case _ if n.isIndefinite && !n.isDetached && !read.version.atLeast(12) =>
        Left(Error.IndefiniteRecord(what))
      case Vector(i, ix) =>
        (
          bytes(i, "gov action tx id").filterOrElse(_.size == 32, Error.InvalidTxId),
          uint(ix, "gov action index").filterOrElse(
            _ <= 0xffff,
            Error.Word16Range("gov action index")
          )
        ).mapN((t, k) => GovActionId(t, BigInt(k)))
      case xs => Left(Error.Arity(what, 2, xs.size))
    }

  /** `Maybe (Set a)` read with `fromCBOR`: `[]` for nothing, `[set]` for just, a definite list
    * (`decodeMaybe`, `cardano-binary/src/Cardano/Binary/FromCBOR.hs:445-453`), of a plain set.
    */
  private def maybeSet[A: Ordering](n: Node, what: String)(
      each: ByteStrings ?=> Node => R[A]
  ): R[Option[SortedSet[A]]] =
    definite(n, what).flatMap {
      case Vector()  => Right(None)
      case Vector(s) => plainSet(s, what)(each).map(xs => Some(SortedSet.from(xs)))
      case xs        => Left(Error.Arity(what, 1, xs.size))
    }

  private def top(root: Node)(using QueryTable): R[NtcQuery] =
    definite(root, "query").flatMap { xs =>
      xs.headOption.toRight(Error.Empty("query")).flatMap(uint(_, "query tag")).flatMap {
        case 0 if xs.sizeIs == 2 => hardFork(xs(1))
        case 1 if xs.sizeIs == 1 => Right(NtcQuery.SystemStart)
        case 2 if xs.sizeIs == 1 => Right(NtcQuery.ChainBlockNo)
        case 3 if xs.sizeIs == 1 => Right(NtcQuery.ChainPoint)
        case 4 if xs.sizeIs == 1 => Right(NtcQuery.DebugLedgerConfig)
        case t                   => Left(Error.Constructor("query", t, xs.size))
      }
    }

  private def hardFork(n: Node)(using QueryTable): R[NtcQuery] =
    definite(n, "block query").flatMap { xs =>
      xs.headOption
        .toRight(Error.Empty("block query"))
        .flatMap(uint(_, "block query tag"))
        .flatMap {
          case 0 if xs.sizeIs == 2 =>
            // `decodeNS`: two items, the era index and the era's own query
            definite(xs(1), "query in era").flatMap {
              case Vector(e, q) => eraIndex(e).flatMap(decodeIfCurrent(_, q))
              case qs           => Left(Error.Arity("query in era", 2, qs.size))
            }
          case 1 if xs.sizeIs == 3 =>
            // [1, <Some GetEraStart>, era index]: the query is `[0]` (GetEraStart)
            (definite(xs(1), "anytime query"), eraIndex(xs(2))).tupled.flatMap {
              // QueryAnytime's Serialise instance: Ledger/Query.hs:536-551 at 82ecba3.
              case (Vector(tag), era) =>
                uint(tag, "anytime query tag").flatMap {
                  case 0 => Right(NtcQuery.EraStart(era))
                  case t => Left(Error.UnknownTag("anytime query", t))
                }
              case (q, _) => Left(Error.Arity("anytime query", 1, q.size))
            }
          case 2 if xs.sizeIs == 2 =>
            // SerialiseNodeToClient.hs:410-417 at 82ecba3 enforces a singleton.
            definite(xs(1), "hard fork query").flatMap {
              case Vector(tag) =>
                uint(tag, "hard fork tag").flatMap {
                  case 0 => Right(NtcQuery.HardFork(HardForkQuery.GetInterpreter))
                  case 1 => Right(NtcQuery.HardFork(HardForkQuery.GetCurrentEra))
                  case t => Left(Error.UnknownTag("hard fork query", t))
                }
              case qs => Left(Error.Arity("hard fork query", 1, qs.size))
            }
          case t => Left(Error.Constructor("block query", t, xs.size))
        }
    }

  /** An era index as `decodeNS` and the `Serialise` of `EraIndex` read it: `decodeWord8`, then
    * `nsFromIndex`, which fails past the last era ("decodeNS: invalid index", "EraIndex: invalid
    * index"; `HardFork/Combinator/Serialisation/Common.hs:420-433`,
    * `HardFork/Combinator/Abstract/SingleEraBlock.hs:169-175`, ouroboros-consensus 82ecba32; #720).
    */
  private def eraIndex(n: Node): R[QueryEra] =
    uint(n, "era index")
      .filterOrElse(_ <= 0xff, Error.Word8Range("era index"))
      .flatMap(i => QueryEra.fromIndex(i).toRight(Error.UnknownEra(i)))

  /** Byron's block query, `decodeByronQuery`: a bare `decodeWord8` tag, 0 for
    * `GetUpdateInterfaceState` and nothing else
    * (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:556-561`,
    * ouroboros-consensus 82ecba32; #720).
    */
  private def byron(n: Node): R[NtcQuery] =
    uint(n, "byron query tag").flatMap {
      case 0 => Right(NtcQuery.ByronUpdateInterfaceState)
      case t => Left(Error.UnknownTag("byron query", t))
    }

  private def decodeIfCurrent(era: QueryEra, q: Node)(using QueryTable): R[NtcQuery] =
    def decodeIn[E <: EraTag](w: ShelleyBasedEra[E]): R[NtcQuery] =
      shelley[E](q)(using w, summon[QueryTable]).map(NtcQuery.IfCurrent(w, _))
    era match
      case QueryEra.Byron    => byron(q)
      case QueryEra.Shelley  => decodeIn(ShelleyBasedEra.SShelley)
      case QueryEra.Allegra  => decodeIn(ShelleyBasedEra.SAllegra)
      case QueryEra.Mary     => decodeIn(ShelleyBasedEra.SMary)
      case QueryEra.Alonzo   => decodeIn(ShelleyBasedEra.SAlonzo)
      case QueryEra.Babbage  => decodeIn(ShelleyBasedEra.SBabbage)
      case QueryEra.Conway   => decodeIn(ShelleyBasedEra.SConway)
      case QueryEra.Dijkstra => decodeIn(ShelleyBasedEra.SDijkstra)

  /** The Shelley block query, reading its byte strings under `policy`. Package-scoped: the caller
    * has already decoded the era, so this is not a query entry point of its own.
    */
  private[ntc] def shelley[E <: EraTag](n: Node)(using
      era: ShelleyBasedEra[E],
      table: QueryTable
  ): R[BlockQuery[E, ?]] =
    val read = Reading.of(using era, table)
    given Reading = read
    given ByteStrings = read.strings
    given Address.Mode = read.addresses
    final case class Pending(node: Node, depth: Int)
    Monad[R].tailRecM(Pending(n, 0)) { pending =>
      definite(pending.node, "ledger query").flatMap {
        case Vector(tag, inner) if tag.value == Value.UInt(9) =>
          Right(Left(Pending(inner, pending.depth + 1)))
        case _ =>
          shelleyLeaf[E](pending.node).map { leaf =>
            @tailrec
            def wrap(remaining: Int, acc: BlockQuery[E, ?]): BlockQuery[E, ?] =
              if remaining <= 0 then acc else wrap(remaining - 1, BlockQuery.GetCBOR(acc))
            Right(wrap(pending.depth, leaf))
          }
      }
    }

  /** The ledger queries `requireCG` guards, refused before Conway whatever their arguments
    * (`Shelley/Ledger/Query.hs:968-997`, ouroboros-consensus 82ecba32).
    */
  private[ntc] val governanceQueries: Set[Int] = Set(23, 25, 26, 27, 28, 30, 31, 32, 33, 35, 39)

  /** The sizes and tags `decodeShelleyQuery` has a case for, as [[shelleyLeaf]] reads them; `(2,
    * 9)` is `GetCBOR`. ouroboros-consensus 82ecba32 (`Shelley/Ledger/Query.hs:944-998`) for the
    * 11.1 table; 2416493b (`:866-922`) for the Leios build's, without `(1, 4)`, `(1, 5)`, `(2, 21)`
    * and `(1, 34)` and with `(3, 40)` and `(1, 41)`; 88ae3dbc (`:838-889`) for 11.2.4's, without
    * the same four and without the Leios build's two.
    */
  private[ntc] def ledgerQueryTakes(size: Long, tag: Int)(using table: QueryTable): Boolean =
    table match
      case QueryTable.Node11_1 =>
        size match
          case 1 => withoutArguments(tag)
          case 2 => withOneArgument(tag)
          case 4 => tag == 27
          case _ => false
      case QueryTable.Leios | QueryTable.Node12 =>
        size match
          case 1 => withoutArguments(tag) && !removedInLeios(tag) && tag != 34 || tag == 41
          case 2 => withOneArgument(tag) && !removedInLeios(tag)
          case 3 => tag == 40
          case 4 => tag == 27
          case _ => false
      case QueryTable.Node11_2 =>
        size match
          case 1 => withoutArguments(tag) && !removedIn11_2(tag) && tag != 34
          case 2 => withOneArgument(tag) && !removedIn11_2(tag)
          case 4 => tag == 27
          case _ => false

  private val withoutArguments: Set[Int] =
    Set(0, 1, 3, 4, 5, 7, 8, 11, 12, 13, 14, 16, 18, 23, 24, 29, 32, 33, 34, 37, 38)

  private val withOneArgument: Set[Int] =
    Set(2, 6, 9, 10, 15, 17, 19, 20, 21, 22, 25, 26, 28, 30, 31, 34, 35, 36, 39)

  /** `GetProposedPParamsUpdates`, `GetStakeDistribution` and `GetPoolDistr`, whose tags the Leios
    * build rejects (`CHANGELOG.md:141-144`, ouroboros-consensus 2416493b).
    */
  private val removedInLeios: Set[Int] = Set(4, 5, 21)

  /** `GetProposedPParamsUpdates`, `GetStakeDistribution` and `GetPoolDistr`, which cardano-node
    * 11.2.4's `decodeShelleyQuery` has no case for (`Shelley/Ledger/Query.hs:838-889`,
    * ouroboros-consensus 88ae3dbc).
    */
  private val removedIn11_2: Set[Int] = Set(4, 5, 21)

  private def shelleyLeaf[E <: EraTag](n: Node)(using
      read: Reading,
      era: ShelleyBasedEra[E],
      strings: ByteStrings,
      mode: Address.Mode,
      table: QueryTable
  ): R[BlockQuery[E, ?]] =
    definite(n, "ledger query").flatMap { xs =>
      xs.headOption
        .toRight(Error.Empty("ledger query"))
        .flatMap(uint(_, "ledger query tag"))
        .flatMap { tag =>
          if governanceQueries(tag) then
            ConwayEraGov.forEra(era) match
              case None => Left(Error.ConwayOnly(tag))
              case Some(gov) =>
                given ConwayEraGov[E] = gov
                governance11_1[E](tag, xs)
          else
            table match
              case QueryTable.Node11_1                  => ledger11_1[E](tag, xs)
              case QueryTable.Leios | QueryTable.Node12 => leios[E](tag, xs)
              case QueryTable.Node11_2                  => node11_2[E](tag, xs)
        }
    }

  /** The leaves cardano-node 11.2.4's `decodeShelleyQuery` reads differently from 11.1's
    * (`Shelley/Ledger/Query.hs:838-889`, ouroboros-consensus 88ae3dbc): tags 4, 5 and 21 have no
    * case, and `GetLedgerPeerSnapshot` without its peer kind fails (`:875-877`). The others it
    * reads as 11.1's decoder does (82ecba32 `:944-998`), tags 40 and 41 refused among them.
    */
  private def node11_2[E <: EraTag](tag: Int, xs: Vector[Node])(using
      Reading,
      ByteStrings,
      Address.Mode
  ): R[BlockQuery[E, ?]] =
    tag match
      case t if removedIn11_2(t) => Left(Error.UnknownTag("ledger query", t))
      case 34 if xs.sizeIs == 1  => Left(Error.PeerKindRequired)
      case _                     => ledger11_1[E](tag, xs)

  /** The leaves the Leios build's `decodeShelleyQuery` reads differently from 11.1's
    * (`Shelley/Ledger/Query.hs:866-922`, ouroboros-consensus 2416493b): `GetStakePoolState`, its
    * pools as a `Maybe (Set (KeyHash StakePool))` and whether to report delegators as a `Bool`,
    * both with `fromCBOR` (`:917-920`), and `GetLeiosCommittee` (`:921`) read; tags 4, 5 and 21,
    * and `GetLedgerPeerSnapshot` without its peer kind, refused (`:903-905, 922`). The others it
    * reads as 11.1's decoder does.
    */
  private def leios[E <: EraTag](tag: Int, xs: Vector[Node])(using
      Reading,
      ByteStrings,
      Address.Mode
  ): R[BlockQuery[E, ?]] =
    import BlockQuery.*
    tag match
      case 4 | 5 | 21           => Left(Error.UnknownTag("ledger query", tag))
      case 34 if xs.sizeIs == 1 => Left(Error.PeerKindRequired)
      case 40 =>
        if xs.sizeIs != 3 then Left(Error.Arity("ledger query 40", 3, xs.size))
        else
          (maybeSet(xs(1), "pools")(keyHash), bool(xs(2), "delegators")).mapN((pools, report) =>
            GetStakePoolState[E](
              pools,
              if report then PoolDelegators.Included else PoolDelegators.Omitted
            )
          )
      case 41 =>
        if xs.sizeIs == 1 then Right(GetLeiosCommittee[E]())
        else Left(Error.Arity("ledger query 41", 1, xs.size))
      case _ => ledger11_1[E](tag, xs)

  /** A `Bool` as cardano-binary's `fromCBOR` reads it, `decodeBool`: `true` or `false` only. */
  private def bool(n: Node, what: String): R[Boolean] = n.value match
    case Value.Bool(b) => Right(b)
    case _             => Left(Error.ExpectedBool(what))

  /** Conway governance leaves (`requireCG`), only callable with a [[ConwayEraGov]] witness. */
  private def governance11_1[E <: EraTag](tag: Int, xs: Vector[Node])(using
      read: Reading,
      gov: ConwayEraGov[E]
  )(using ByteStrings): R[BlockQuery[E, ?]] =
    import BlockQuery.*
    def arg1[A](f: Node => R[A]): R[A] =
      if xs.sizeIs == 2 then f(xs(1)) else Left(Error.Arity(s"ledger query $tag", 2, xs.size))
    def none(q: BlockQuery[E, ?]): R[BlockQuery[E, ?]] =
      if xs.sizeIs == 1 then Right(q) else Left(Error.Arity(s"ledger query $tag", 1, xs.size))
    tag match
      case 23 => none(GetConstitution[E]())
      case 25 =>
        arg1(plainSet(_, "credentials")(credential)).map(s => GetDRepState[E](SortedSet.from(s)))
      case 26 => arg1(set(_, "dreps")(drep)).map(GetDRepStakeDistr[E](_))
      case 27 =>
        if xs.sizeIs != 4 then Left(Error.Arity("committee members state", 4, xs.size))
        else
          (
            plainSet(xs(1), "cold credentials")(credential).map(s => SortedSet.from(s)),
            plainSet(xs(2), "hot credentials")(credential).map(s => SortedSet.from(s)),
            set(xs(3), "statuses")(
              uint(_, "member status").filterOrElse(_ <= 2, Error.MemberStatusRange)
            )
          ).mapN((c, h, s) => GetCommitteeMembersState[E](c, h, s))
      case 28 => arg1(set(_, "credentials")(credential)).map(GetFilteredVoteDelegatees[E](_))
      case 30 => arg1(set(_, "pools")(keyHash)).map(GetSPOStakeDistr[E](_))
      case 31 => arg1(set(_, "ids")(govActionId)).map(GetProposals[E](_))
      case 32 => none(GetRatifyState[E]())
      case 33 => none(GetFuturePParams[E]())
      case 35 => arg1(keyHash).map(QueryStakePoolDefaultVote[E](_))
      case 39 => arg1(set(_, "dreps")(drep)).map(GetDRepDelegations[E](_))
      case _  => Left(Error.UnknownTag("ledger query", tag))

  /** The leaves of the 11.1 build's `decodeShelleyQuery` (`Shelley/Ledger/Query.hs:944-998`,
    * ouroboros-consensus 82ecba32).
    */
  private def ledger11_1[E <: EraTag](tag: Int, xs: Vector[Node])(using
      read: Reading
  )(using
      ByteStrings,
      Address.Mode
  ): R[BlockQuery[E, ?]] =
    import BlockQuery.*
    def arg1[A](f: Node => R[A]): R[A] =
      if xs.sizeIs == 2 then f(xs(1)) else Left(Error.Arity(s"ledger query $tag", 2, xs.size))
    def none(q: BlockQuery[E, ?]): R[BlockQuery[E, ?]] =
      if xs.sizeIs == 1 then Right(q) else Left(Error.Arity(s"ledger query $tag", 1, xs.size))
    tag match
      case 0 => none(GetLedgerTip[E]())
      case 1 => none(GetEpochNo[E]())
      case 2 =>
        arg1(
          plainSet(_, "non-myopic credentials")(c =>
            definite(c, "non-myopic credential").flatMap {
              case Vector(k, v) =>
                uint(k, "non-myopic tag").flatMap {
                  case 0 =>
                    v.value match
                      case Value.UInt(coin) => Right(Left(coin))
                      case _                => Left(Error.ExpectedCoin)
                  case 1 => credential(v).map(Right(_))
                  case _ => Left(Error.InvalidNonMyopicCredential)
                }
              case _ => Left(Error.InvalidNonMyopicCredential)
            }
          )
        ).map(GetNonMyopicMemberRewards[E](_))
      case 3 => none(GetCurrentPParams[E]())
      case 4 => none(GetProposedPParamsUpdates[E]())
      case 5 => none(GetStakeDistribution[E]())
      case 6 => arg1(set(_, "addresses")(address)).map(GetUTxOByAddress[E](_))
      case 7 => none(GetUTxOWhole[E]())
      case 8 => none(DebugEpochState[E]())
      case 9 => Left(Error.Arity("ledger query 9", 2, xs.size))
      case 10 =>
        arg1(set(_, "credentials")(credential))
          .map(GetFilteredDelegationsAndRewardAccounts[E](_))
      case 11 => none(GetGenesisConfig[E]())
      case 12 => none(DebugNewEpochState[E]())
      case 13 => none(DebugChainDepState[E]())
      case 14 => none(GetRewardProvenance[E]())
      case 15 => arg1(set(_, "inputs")(txIn)).map(GetUTxOByTxIn[E](_))
      case 16 => none(GetStakePools[E]())
      case 17 =>
        arg1(plainSet(_, "pools")(keyHash)).map(s => GetStakePoolParams[E](SortedSet.from(s)))
      case 18 => none(GetRewardInfoPools[E]())
      case 19 => arg1(maybeSet(_, "pools")(keyHash)).map(GetPoolState[E](_))
      case 20 => arg1(maybeSet(_, "pools")(keyHash)).map(GetStakeSnapshots[E](_))
      case 21 => arg1(maybeSet(_, "pools")(keyHash)).map(GetPoolDistr[E](_))
      case 22 =>
        arg1(plainSet(_, "credentials")(credential))
          .map(s => GetStakeDelegDeposits[E](SortedSet.from(s)))
      case 24 => none(GetGovState[E]())
      case 29 => none(GetAccountState[E]())
      case 34 =>
        if xs.sizeIs == 1 then Right(GetLedgerPeerSnapshotLegacy[E]())
        else
          arg1(uint(_, "peer kind")).flatMap {
            case n if n == 0 => Right(GetLedgerPeerSnapshot[E](LedgerPeerKind.All))
            case n if n == 1 => Right(GetLedgerPeerSnapshot[E](LedgerPeerKind.Big))
            case kind        => Left(Error.UnknownTag("ledger peer kind", kind))
          }
      case 36    => arg1(maybeSet(_, "pools")(keyHash)).map(GetPoolDistr2[E](_))
      case 37    => none(GetStakeDistribution2[E]())
      case 38    => none(GetMaxMajorProtocolVersion[E]())
      case other => Left(Error.UnknownTag("ledger query", other))
