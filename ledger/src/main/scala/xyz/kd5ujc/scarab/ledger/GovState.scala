// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Rational
import cats.syntax.all.*
import io.circe.{ACursor, Decoder, Json}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Node}
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.ledger.state.CompactCoin
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** `[url, data_hash]` attached to certificates, proposals and the constitution. */
final case class Anchor(url: String, hash: Bytes)

object Anchor:
  /** `Anchor` (`Cardano/Ledger/BaseTypes.hs:996-1004`, cardano-ledger f649f975): `RecD` before 12
    * and `decodeRecordNamed` from 12, of a `Url` ([[CborRead.url]]) and the hash of the data.
    */
  def decode(n: Node, version: DecoderVersion)(using
      ByteStrings
  ): Either[LedgerDecodeError, Anchor] =
    CborRead
      .record(n, 2, DecodeField.Anchor, version)
      .flatMap(xs =>
        (
          CborRead.url(xs(0), DecodeField.AnchorUrl, version),
          CborRead.bytesN(xs(1), 32, DecodeField.AnchorHash)
        )
          .mapN(Anchor(_, _))
      )

  def optional(n: Node, version: DecoderVersion)(using
      ByteStrings
  ): Either[LedgerDecodeError, Option[Anchor]] =
    n.value match
      case xyz.kd5ujc.scarab.codec.Value.Null => Right(None)
      case _                                  => decode(n, version).map(Some(_))

/** The constitution: an anchor and the optional guardrails script. */
final case class Constitution(anchor: Anchor, script: Option[Bytes])

/** The constitutional committee: cold credential -> last epoch of its term, and the quorum. */
final case class Committee(members: Map[Credential, BigInt], threshold: Rational)

/** What the committee state records about a cold credential. */
enum CommitteeAuth:
  case Hot(credential: Credential)
  case Resigned(anchor: Option[Anchor])

/** The four governance lineages ("purposes"). */
enum Purposeful:
  case ParamUpdate, HardFork, Committee, Constitution

/** The last enacted action of each lineage (`PrevGovActionIds`). */
final case class PrevIds(
    paramUpdate: Option[GovActionId] = None,
    hardFork: Option[GovActionId] = None,
    committee: Option[GovActionId] = None,
    constitution: Option[GovActionId] = None
):
  def get(p: Purposeful): Option[GovActionId] = p match
    case Purposeful.ParamUpdate  => paramUpdate
    case Purposeful.HardFork     => hardFork
    case Purposeful.Committee    => committee
    case Purposeful.Constitution => constitution
  def set(p: Purposeful, id: Option[GovActionId]): PrevIds = p match
    case Purposeful.ParamUpdate  => copy(paramUpdate = id)
    case Purposeful.HardFork     => copy(hardFork = id)
    case Purposeful.Committee    => copy(committee = id)
    case Purposeful.Constitution => copy(constitution = id)

object GovActions:
  /** The lineage an action belongs to and the previous action it names, if it has a lineage. */
  def lineage(a: GovAction): Option[(Purposeful, Option[GovActionId])] = a match
    case GovAction.ParameterChange(p, _, _)    => Some(Purposeful.ParamUpdate -> p)
    case GovAction.HardFork(p, _, _)           => Some(Purposeful.HardFork -> p)
    case GovAction.NoConfidence(p)             => Some(Purposeful.Committee -> p)
    case GovAction.UpdateCommittee(p, _, _, _) => Some(Purposeful.Committee -> p)
    case GovAction.NewConstitution(p, _, _)    => Some(Purposeful.Constitution -> p)
    case _                                     => None

/** A proposal in the store with the votes cast on it. */
final case class GovActionState(
    id: GovActionId,
    committeeVotes: Map[Credential, Vote],
    drepVotes: Map[Credential, Vote],
    poolVotes: Map[Bytes, Vote],
    proposal: Proposal,
    proposedIn: BigInt,
    expiresAfter: BigInt
):
  def action: GovAction = proposal.action

  /** The vote of `voter` on this action (`proposalsAddVote`). */
  def cast(voter: Voter, vote: Vote): GovActionState = voter match
    case Voter.DRepVoter(c)    => copy(drepVotes = drepVotes.updated(c, vote))
    case Voter.Pool(h)         => copy(poolVotes = poolVotes.updated(h, vote))
    case Voter.CommitteeHot(c) => copy(committeeVotes = committeeVotes.updated(c, vote))

/** The proposal store: proposals in submission order and the roots of the four lineage trees. The
  * parent of a proposal is the action id it names; a proposal can be added when that is the root of
  * its lineage or another stored proposal of the same lineage.
  */
final case class Proposals(actions: Vector[GovActionState], roots: PrevIds):
  lazy val byId: Map[GovActionId, GovActionState] = actions.map(a => a.id -> a).toMap

  /** Add a proposal; `None` if its previous action is neither the root nor a stored proposal. A
    * proposal whose id is already stored replaces that entry where it stands, as `OMap.||>` does
    * (cardano-ledger f649f975,
    * `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:310-312`;
    * `libs/cardano-data/src/Data/OMap/Strict.hs:192-205`).
    */
  def add(gas: GovActionState): Option[Proposals] =
    val lineageOf =
      (id: GovActionId) => byId.get(id).flatMap(s => GovActions.lineage(s.action)).map(_._1)
    Option.when(Proposals.attaches(roots, lineageOf, gas))(
      copy(actions = actions.indexWhere(_.id == gas.id) match
        case -1    => actions :+ gas
        case index => actions.updated(index, gas))
    )

  def vote(voter: Voter, vote: Vote, id: GovActionId): Proposals =
    withVotes(Vector((voter, vote, id)))

  /** The votes of a transaction cast (`proposalsAddVote`), the actions walked once however many
    * votes there are: the vote of a voter on an action replaces the one it had, and of two votes of
    * a voter on one action the later counts. The store is rebuilt with one pass over its actions,
    * where casting the votes one by one maps over every action for every vote (the preprod epochs
    * 187 to 193 carry 648,752 committee votes on five proposals).
    */
  def withVotes(votes: Vector[(Voter, Vote, GovActionId)]): Proposals =
    if votes.isEmpty then this
    else
      val byAction = votes.groupMap(_._3)(v => (v._1, v._2))
      copy(actions = actions.map { g =>
        byAction.get(g.id).fold(g)(_.foldLeft(g) { case (a, (voter, v)) => a.cast(voter, v) })
      })

  private def children(id: GovActionId, purpose: Purposeful): Vector[GovActionId] =
    actions.collect {
      case g if GovActions.lineage(g.action).contains((purpose, Some(id))) => g.id
    }

  /** The ids with every descendant. */
  private def withDescendants(ids: Set[GovActionId]): Set[GovActionId] =
    @annotation.tailrec
    def loop(frontier: Vector[GovActionId], acc: Set[GovActionId]): Set[GovActionId] =
      if frontier.isEmpty then acc
      else
        val next = frontier
          .flatMap(i =>
            byId
              .get(i)
              .flatMap(g => GovActions.lineage(g.action))
              .toVector
              .flatMap { case (purpose, _) => children(i, purpose) }
          )
          .filterNot(acc)
        loop(next.distinct, acc ++ next)
    loop(ids.toVector, ids)

  /** Remove the ids and their descendants; returns what was removed. */
  def removeWithDescendants(ids: Set[GovActionId]): (Proposals, Vector[GovActionState]) =
    val all = withDescendants(ids.filter(byId.contains))
    val (gone, kept) = actions.partition(g => all(g.id))
    (copy(actions = kept), gone)

  /** `proposalsApplyEnactment`: drop the expired actions with their descendants, then promote each
    * enacted action to the root of its lineage, dropping its competitors and their descendants.
    * Returns the new store and the removed (expired, competing) actions. No rule runs it, nor
    * [[removeWithDescendants]], now that Conway's EPOCH applies the era's `proposalsApplyEnactment`
    * as Dijkstra's does: they stay as the flat oracle `EraEpochGovSuite` and
    * `ConwayEpochEnactSuite` hold the era's functions to, and `RatifySuite` tests them.
    */
  def applyEnactment(
      enacted: Vector[GovActionState],
      expired: Set[GovActionId]
  ): (Proposals, Vector[GovActionState], Vector[GovActionState]) =
    val (afterExpiry, expiredGone) = removeWithDescendants(expired)
    val (finalStore, competing) = enacted.foldLeft((afterExpiry, Vector.empty[GovActionState])) {
      case ((ps, removed), gas) =>
        GovActions.lineage(gas.action) match
          case None => (ps.copy(actions = ps.actions.filterNot(_.id == gas.id)), removed)
          case Some((purpose, _)) =>
            val siblings = ps.children0(ps.roots.get(purpose), purpose).filterNot(_ == gas.id)
            val (withoutSiblings, gone) = ps.removeWithDescendants(siblings.toSet)
            (
              withoutSiblings.copy(
                actions = withoutSiblings.actions.filterNot(_.id == gas.id),
                roots = withoutSiblings.roots.set(purpose, Some(gas.id))
              ),
              removed ++ gone
            )
    }
    (finalStore, competing, expiredGone)

  /** The children of a lineage root (the proposals naming it as previous action). */
  private def children0(root: Option[GovActionId], purpose: Purposeful): Vector[GovActionId] =
    actions.collect {
      case g if GovActions.lineage(g.action).contains((purpose, root)) => g.id
    }

  def totalDeposits: BigInt = actions.foldLeft(BigInt(0))(_ + _.proposal.deposit)

  /** `proposalsDeposits` (`Conway/Governance/Proposals.hs:566–580`, cardano-ledger f649f975):
    * non-compactible deposits become zero before grouping; compact sums wrap modulo 2^64.
    */
  def depositsByCredential: Map[Credential, CompactCoin] =
    actions.groupMapReduce(_.proposal.returnAccount.credential)(g =>
      CompactCoin.fromBigInt(g.proposal.deposit).getOrElse(CompactCoin.zero)
    )((a, b) => a.add(b))

/** Why a proposal store cannot be built from its proposals and the roots of its lineages. */
enum ProposalsError extends DomainError:
  /** `mkProposals: Could not add a proposal`: the action names as its previous action neither the
    * root of its lineage nor an action of that lineage stored before it.
    */
  case Unattached(id: GovActionId)

object Proposals:
  val empty: Proposals = Proposals(Vector.empty, PrevIds())

  /** `runProposalsAddAction` (cardano-ledger f649f975,
    * `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:305-334`): an action of no
    * lineage is always added; one of a lineage when the previous action it names is the root of
    * that lineage, or an action of the same lineage already stored (`lineageOf`).
    */
  private def attaches(
      roots: PrevIds,
      lineageOf: GovActionId => Option[Purposeful],
      gas: GovActionState
  ): Boolean =
    GovActions.lineage(gas.action).forall { (purpose, parent) =>
      parent == roots.get(purpose) || parent.exists(p => lineageOf(p).contains(purpose))
    }

  /** `mkProposals` (`Proposals.hs:338-354`, cardano-ledger f649f975): the store of `actions`, in
    * their order, over `roots`, each action added as `proposalsAddAction` adds it, or the first
    * that cannot be. The decoders of a store run it (`Proposals.hs:390-406`), as does the import of
    * a canonical ledger state
    * (`libs/cardano-ledger-canonical-state/conway/Cardano/Ledger/CanonicalState/Conway/Import.hs:396-401`).
    * The ids of `actions` are distinct, as those of the reference's `OMap` are; its check that the
    * map is rebuilt unchanged (`Proposals.hs:353`) then always holds.
    */
  def rebuild(roots: PrevIds, actions: Vector[GovActionState]): Either[ProposalsError, Proposals] =
    actions
      .foldLeftM(Map.empty[GovActionId, Purposeful]) { (lineages, gas) =>
        Either.cond(
          attaches(roots, lineages.get, gas),
          GovActions
            .lineage(gas.action)
            .fold(lineages)((purpose, _) => lineages.updated(gas.id, purpose)),
          ProposalsError.Unattached(gas.id)
        )
      }
      .as(Proposals(actions, roots))

/** What enacting the ratified actions changes (`EnactState`). */
final case class EnactState(
    committee: Option[Committee],
    constitution: Constitution,
    params: ProtocolParams,
    prevParams: ProtocolParams,
    treasury: BigInt,
    withdrawals: Map[Credential, BigInt],
    prevIds: PrevIds
)

/** The outcome of ratification: the enact state it leads to, the actions to enact in order, the
  * expired ones and whether a delaying action was enacted.
  */
final case class RatifyState(
    enact: EnactState,
    enacted: Vector[GovActionState],
    expired: Set[GovActionId],
    delayed: Boolean
)

/** The snapshot the DRep pulser works on. */
final case class PulsingSnapshot(
    proposals: Vector[GovActionState],
    drepDistr: Map[DRep, BigInt],
    drepState: Map[Credential, DRepState],
    poolDistr: Map[Bytes, BigInt]
)

object PulsingSnapshot:
  val empty: PulsingSnapshot = PulsingSnapshot(Vector.empty, Map.empty, Map.empty, Map.empty)

/** The Conway genesis: voting parameters, the initial committee and the constitution. */
object ConwayGenesis:
  val noAnchor: Anchor = Anchor("", Bytes(Vector.fill(32)(0.toByte)))
  val noConstitution: Constitution = Constitution(noAnchor, None)

  /** A threshold, a `UnitInterval` (the voting thresholds, `Conway/PParams.hs:304-307`; the
    * committee's, `Conway/Governance/Procedures.hs:563`, cardano-ledger f649f975), read as
    * `FromJSON (BoundedRatio b Word64)` reads it, a decimal or a rational object
    * ([[GenesisSchema.ratio]]).
    */
  private def unitRatio(c: ACursor, path: Vector[String])(using
      ReferenceBuild
  ): Either[ConfigError, Rational] =
    GenesisSchema.ratio(GenesisFile.Conway, json.BoundedRatio.Unit)(c, path)

  /** A whole number at `path`, read as the `FromJSON` instance of its type reads it
    * ([[GenesisSchema.numberAt]]).
    */
  private def whole(c: ACursor, path: Vector[String])(
      read: Json => Either[json.NumberError, BigInt]
  ): Either[ConfigError, BigInt] =
    GenesisSchema.numberAt(GenesisFile.Conway, read)(c, path)

  def votingParams(
      c: ACursor
  )(using
      ReferenceBuild
  ): Either[ConfigError, (PoolVotingThresholds, DRepVotingThresholds, BigInt, BigInt)] =
    // every field is required (`UpgradeConwayPParams`, Conway/PParams.hs:1082-1095 at cardano-ledger
    // f649f975); [[GenesisSchema.conway]] checks their types
    def thresholds(name: String, keys: Vector[String]) =
      keys.traverse(k => unitRatio(c.downField(name).downField(k), Vector(name, k)))
    for
      pool <- thresholds(
        "poolVotingThresholds",
        Vector(
          "motionNoConfidence",
          "committeeNormal",
          "committeeNoConfidence",
          "hardForkInitiation",
          "ppSecurityGroup"
        )
      )
      drep <- thresholds(
        "dRepVotingThresholds",
        Vector(
          "motionNoConfidence",
          "committeeNormal",
          "committeeNoConfidence",
          "updateToConstitution",
          "hardForkInitiation",
          "ppNetworkGroup",
          "ppEconomicGroup",
          "ppTechnicalGroup",
          "ppGovGroup",
          "treasuryWithdrawal"
        )
      )
      p <- PoolVotingThresholds
        .fromVector(pool)
        .leftMap(e => ConfigError(ConfigProblem.LedgerValue(e)))
      d <- DRepVotingThresholds
        .fromVector(drep)
        .leftMap(e => ConfigError(ConfigProblem.LedgerValue(e)))
      // `ucppCommitteeMinSize :: Word16` and `ucppCommitteeMaxTermLength :: EpochInterval`, a
      // `Word32` (`Conway/PParams.hs:746-757`, cardano-ledger f649f975)
      minSize <- whole(c.downField("committeeMinSize"), Vector("committeeMinSize"))(
        json.FromJson.word(16)
      )
      maxTerm <- whole(c.downField("committeeMaxTermLength"), Vector("committeeMaxTermLength"))(
        json.FromJson.word(32)
      )
    yield (p, d, minSize, maxTerm)

  private def credential(s: String): Either[ConfigError, Credential] =
    def hex(h: String) =
      Bytes
        .fromHex(h)
        .leftMap(e => ConfigError(ConfigProblem.Hex(e)))
        .filterOrElse(_.size == 28, ConfigError(ConfigProblem.ByteLength("hash", 28, h.length / 2)))
    if s.startsWith("keyHash-") then hex(s.drop(8)).map(Credential.Key(_))
    else if s.startsWith("scriptHash-") then hex(s.drop(11)).map(Credential.Script(_))
    else Left(ConfigError(ConfigProblem.Credential(s)))

  /** The genesis committee and constitution. The committee's members and threshold and the
    * constitution's anchor are required, its script optional (`FromJSON ConwayGenesis`,
    * Conway/Genesis.hs:156-165, and `Conway/Governance/Procedures.hs` at cardano-ledger f649f975).
    */
  def committeeAndConstitution(
      c: ACursor
  )(using ReferenceBuild): Either[ConfigError, (Option[Committee], Constitution)] =
    for
      members <- c
        .downField("committee")
        .downField("members")
        .as[Map[String, Json]]
        .leftMap(e =>
          ConfigError(ConfigProblem.JsonField("conway genesis", "committee members", e))
        )
      // each member's expiry an `EpochNo`, a `Word64` (`committeeMembers`,
      // `Conway/Governance/Procedures.hs:561,603-609`, cardano-ledger f649f975)
      // in aeson's key order, the first of two spellings of one credential kept (`FromJSON (Map k
      // v)`, aeson v2.2.5.0 `src/Data/Aeson/Types/FromJSON.hs:2026-2029`), as in GenesisCostModels
      parsed <- members.keys.toVector.sortBy(json.JsonKey.fromString).traverse { k =>
        (
          credential(k),
          whole(
            c.downField("committee").downField("members").downField(k),
            Vector("committee", "members", k)
          )(json.FromJson.word64(_).map(_.toBigInt))
        ).tupled
      }
      threshold <- unitRatio(
        c.downField("committee").downField("threshold"),
        Vector("committee", "threshold")
      )
      url <- c
        .downField("constitution")
        .downField("anchor")
        .downField("url")
        .as[String]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("conway genesis", "constitution url", e)))
      hash <- c
        .downField("constitution")
        .downField("anchor")
        .downField("dataHash")
        .as[String]
        .leftMap(e =>
          ConfigError(ConfigProblem.JsonField("conway genesis", "constitution dataHash", e))
        )
      hashBytes <- Bytes.fromHex(hash).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
      script <- c
        .downField("constitution")
        .downField("script")
        .as[Option[String]]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("conway genesis", "governance", e)))
      scriptBytes <- script.traverse(h =>
        Bytes.fromHex(h).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
      )
    // The ledger always has a committee after the Conway translation, possibly with no members.
    yield (
      Some(Committee(parsed.reverse.toMap, threshold)),
      Constitution(
        Anchor(url, hashBytes),
        scriptBytes
      )
    )
